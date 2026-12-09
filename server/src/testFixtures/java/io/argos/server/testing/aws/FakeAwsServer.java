/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.testing.aws;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;

/**
 * An in-process fake of the AWS endpoints the CloudWatch collection calls (docs/21 section 5.4):
 * CloudWatch {@code GetMetricData} (Smithy RPC v2 CBOR), RDS {@code DescribeDBInstances}, {@code
 * DescribeDBClusters}, {@code DescribeEvents} and STS {@code GetCallerIdentity}, {@code AssumeRole}
 * (AWS Query, XML). A JDK {@code HttpServer} on 127.0.0.1 and a free port; no request leaves the
 * machine. Every request's Signature Version 4 is verified with {@link SigV4} against the
 * registered keys, and its credential scope region and service are recorded, so tests can prove the
 * collector signs correctly, talks to its own region only and never sends the secret.
 *
 * <p>The server's own region is {@link #REGION} unless given. Point the server under test at it
 * with {@code argos.testing.aws-endpoint=}{@link #endpoint()}.
 */
public final class FakeAwsServer implements AutoCloseable {

  /** The default region. */
  public static final String REGION = "ap-northeast-2";

  /** The default account. */
  public static final String ACCOUNT = "123456789012";

  private static final DateTimeFormatter ISO = DateTimeFormatter.ISO_INSTANT;

  /** A scripted failure. */
  public enum Fault {
    /** 400 {@code Throttling} (CloudWatch, RDS, STS). */
    THROTTLING(400, "Throttling", "Rate exceeded"),
    /** 403 {@code AccessDenied}. */
    ACCESS_DENIED(403, "AccessDenied", "User is not authorized to perform this action"),
    /** 400 {@code ExpiredToken}. */
    EXPIRED_TOKEN(400, "ExpiredToken", "The security token included in the request is expired"),
    /** 500 {@code InternalFailure}. */
    INTERNAL(500, "InternalFailure", "Internal failure"),
    /** 403 {@code InvalidClientTokenId}. */
    INVALID_KEY(
        403, "InvalidClientTokenId", "The security token included in the request is invalid");

    final int status;
    final String code;
    final String message;

    Fault(int status, String code, String message) {
      this.status = status;
      this.code = code;
      this.message = message;
    }
  }

  /**
   * One received request.
   *
   * @param at when it arrived
   * @param operation the API operation ({@code GetMetricData}, {@code DescribeDBInstances}, ...)
   * @param accessKeyId the signing key id
   * @param region the signing region
   * @param service the signing service
   * @param host the {@code Host} header
   * @param signatureValid whether the signature matched a registered key
   * @param status the HTTP status answered
   * @param metrics the metric queries of a {@code GetMetricData}, else 0
   * @param raw the request line, headers and body as text (secret leak checks)
   */
  public record Request(
      Instant at,
      String operation,
      @Nullable String accessKeyId,
      @Nullable String region,
      @Nullable String service,
      @Nullable String host,
      boolean signatureValid,
      int status,
      int metrics,
      String raw) {}

  /**
   * An RDS DB instance.
   *
   * @param identifier the DB instance identifier
   * @param instanceClass e.g. {@code db.r6g.large}
   * @param engine e.g. {@code postgres}, {@code aurora-postgresql}
   * @param clusterIdentifier the Aurora cluster, or null
   */
  public record DbInstance(
      String identifier,
      String instanceClass,
      String engine,
      String engineVersion,
      String status,
      @Nullable Integer allocatedStorageGib,
      @Nullable Integer maxAllocatedStorageGib,
      String storageType,
      boolean multiAz,
      String availabilityZone,
      @Nullable String clusterIdentifier) {

    /** An RDS for PostgreSQL instance (100 GiB gp3, Multi-AZ). */
    public static DbInstance rdsPostgres(String id) {
      return new DbInstance(
          id,
          "db.m6g.large",
          "postgres",
          "16.4",
          "available",
          100,
          200,
          "gp3",
          true,
          REGION + "a",
          null);
    }

    /** An Aurora PostgreSQL instance of {@code cluster}. */
    public static DbInstance auroraPostgres(String id, String cluster) {
      return new DbInstance(
          id,
          "db.r6g.large",
          "aurora-postgresql",
          "16.4",
          "available",
          null,
          null,
          "aurora",
          false,
          REGION + "a",
          cluster);
    }
  }

  /** An RDS event. */
  public record Event(
      String sourceIdentifier,
      String sourceType,
      Instant date,
      List<String> categories,
      String message) {}

  private record Key(String secret, String account, String arn, @Nullable String sessionToken) {}

  private final HttpServer server;
  private final ExecutorService executor;
  private final String region;
  private final Map<String, Key> keys = new ConcurrentHashMap<>();
  private final Set<String> disabledKeys = ConcurrentHashMap.newKeySet();
  private final Set<String> expiredSessions = ConcurrentHashMap.newKeySet();
  private final Map<String, String> roles = new ConcurrentHashMap<>();
  private final Map<String, DbInstance> instances = new ConcurrentHashMap<>();
  private final Map<String, Map<String, Boolean>> clusters = new ConcurrentHashMap<>();
  private final List<Event> events = new CopyOnWriteArrayList<>();
  private final Map<String, Double> metricValues = new ConcurrentHashMap<>();
  private final Set<String> denied = ConcurrentHashMap.newKeySet();
  private final Map<String, Deque<Fault>> faults = new ConcurrentHashMap<>();
  private final List<Request> requests = new CopyOnWriteArrayList<>();
  private final AtomicInteger sessions = new AtomicInteger();
  private volatile Duration lag = Duration.ofMinutes(1);
  private volatile int pageSize = Integer.MAX_VALUE;
  private volatile Duration sessionDuration = Duration.ofHours(1);

  private FakeAwsServer(String region) throws IOException {
    this.region = region;
    this.server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    this.executor =
        Executors.newFixedThreadPool(
            4,
            r -> {
              Thread t = new Thread(r, "fake-aws");
              t.setDaemon(true);
              return t;
            });
    server.setExecutor(executor);
    server.createContext("/", this::handle);
    server.start();
  }

  /** Starts a fake for {@link #REGION}. */
  public static FakeAwsServer start() throws IOException {
    return new FakeAwsServer(REGION);
  }

  /** Starts a fake for another region. */
  public static FakeAwsServer start(String region) throws IOException {
    return new FakeAwsServer(region);
  }

  /** {@code http://127.0.0.1:<port>}. */
  public URI endpoint() {
    return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
  }

  /** The region the fake accepts. */
  public String region() {
    return region;
  }

  /** Registers an IAM user's access key ({@code AKIA...}) of {@link #ACCOUNT}. */
  public FakeAwsServer user(String accessKeyId, String secretAccessKey) {
    keys.put(
        accessKeyId,
        new Key(
            secretAccessKey, ACCOUNT, "arn:aws:iam::" + ACCOUNT + ":user/argos-monitoring", null));
    return this;
  }

  /** Makes a registered key invalid (403 {@code InvalidClientTokenId}). */
  public FakeAwsServer disable(String accessKeyId) {
    disabledKeys.add(accessKeyId);
    return this;
  }

  /** Registers a role that the registered users may assume; {@code externalId} may be null. */
  public FakeAwsServer role(String roleArn, @Nullable String externalId) {
    roles.put(roleArn, externalId == null ? "" : externalId);
    return this;
  }

  /** Expires every session issued so far (400 {@code ExpiredToken} on their next use). */
  public FakeAwsServer expireSessions() {
    for (Map.Entry<String, Key> e : keys.entrySet()) {
      if (e.getValue().sessionToken() != null) {
        expiredSessions.add(e.getKey());
      }
    }
    return this;
  }

  /** The lifetime of issued sessions (default 1 hour). */
  public FakeAwsServer sessionDuration(Duration d) {
    sessionDuration = d;
    return this;
  }

  /** Adds or replaces a DB instance. */
  public FakeAwsServer instance(DbInstance i) {
    instances.put(i.identifier(), i);
    if (i.clusterIdentifier() != null) {
      Map<String, Boolean> m =
          clusters.computeIfAbsent(
              i.clusterIdentifier(), k -> Collections.synchronizedMap(new LinkedHashMap<>()));
      synchronized (m) {
        // The first member is the writer.
        m.putIfAbsent(i.identifier(), m.isEmpty());
      }
    }
    return this;
  }

  /** Makes {@code instance} the writer of its cluster. */
  public FakeAwsServer writer(String cluster, String instance) {
    Map<String, Boolean> m = clusters.get(cluster);
    if (m != null) {
      m.replaceAll((k, v) -> k.equals(instance));
    }
    return this;
  }

  /** Removes a DB instance (then 404 {@code DBInstanceNotFound}). */
  public FakeAwsServer removeInstance(String identifier) {
    instances.remove(identifier);
    return this;
  }

  /** Adds an RDS event. */
  public FakeAwsServer event(Event e) {
    events.add(e);
    return this;
  }

  /**
   * The constant value of a CloudWatch metric ({@code AWS/RDS} name) for every dimension and
   * minute; metrics without a value have no data points.
   */
  public FakeAwsServer metric(String name, double value) {
    metricValues.put(name, value);
    return this;
  }

  /** Data points exist up to now minus this (default 1 minute). */
  public FakeAwsServer lag(Duration d) {
    lag = d;
    return this;
  }

  /** At most this many points per series in one page (default unlimited). */
  public FakeAwsServer pageSize(int n) {
    pageSize = n;
    return this;
  }

  /** Denies an operation ({@code GetMetricData}, {@code DescribeEvents}, ...) until allowed. */
  public FakeAwsServer deny(String operation) {
    denied.add(operation);
    return this;
  }

  /** Allows a denied operation again. */
  public FakeAwsServer allow(String operation) {
    denied.remove(operation);
    return this;
  }

  /** Answers the next {@code times} calls of {@code operation} with {@code fault}. */
  public FakeAwsServer fail(String operation, Fault fault, int times) {
    Deque<Fault> q = faults.computeIfAbsent(operation, k -> new ArrayDeque<>());
    synchronized (q) {
      for (int i = 0; i < times; i++) {
        q.add(fault);
      }
    }
    return this;
  }

  /** Every request so far. */
  public List<Request> requests() {
    return List.copyOf(requests);
  }

  /** The requests of one operation. */
  public List<Request> requests(String operation) {
    return requests.stream().filter(r -> r.operation().equals(operation)).toList();
  }

  /** The metric queries requested so far ({@code GetMetricData} bills per metric). */
  public int metricsRequested() {
    return requests.stream().mapToInt(Request::metrics).sum();
  }

  /** Forgets the recorded requests. */
  public void clearRequests() {
    requests.clear();
  }

  @Override
  public void close() {
    server.stop(0);
    executor.shutdownNow();
  }

  // ---------------------------------------------------------------------------------------------

  private void handle(HttpExchange ex) throws IOException {
    try (ex) {
      byte[] body;
      try (InputStream in = ex.getRequestBody()) {
        body = in.readAllBytes();
      }
      Map<String, List<String>> headers = new HashMap<>();
      ex.getRequestHeaders()
          .forEach((k, v) -> headers.put(k.toLowerCase(Locale.ROOT), List.copyOf(v)));
      String path = ex.getRequestURI().getRawPath();
      String query = ex.getRequestURI().getRawQuery();
      boolean cbor = path.startsWith("/service/GraniteServiceVersion20100801/operation/");
      Map<String, String> form = cbor ? Map.of() : form(body);
      String operation =
          cbor ? path.substring(path.lastIndexOf('/') + 1) : form.getOrDefault("Action", "unknown");
      String raw = rawText(ex, headers, body);
      SigV4.Authorization auth = SigV4.Authorization.parse(first(headers, "authorization"));
      Key key = auth == null ? null : keys.get(auth.accessKeyId());
      boolean valid =
          auth != null
              && key != null
              && SigV4.verify(
                  auth, key.secret(), ex.getRequestMethod(), path, query, headers, body);
      Reply reply;
      if (auth == null) {
        reply = error(cbor, 403, "MissingAuthenticationToken", "Request is missing authentication");
      } else if (key == null || disabledKeys.contains(auth.accessKeyId())) {
        reply =
            error(
                cbor,
                403,
                cbor ? "UnrecognizedClientException" : "InvalidClientTokenId",
                "The security token included in the request is invalid");
      } else if (!valid) {
        reply = error(cbor, 403, "SignatureDoesNotMatch", "The request signature does not match");
      } else if (!region.equals(auth.region())) {
        reply =
            error(
                cbor,
                403,
                "SignatureDoesNotMatch",
                "Credential should be scoped to a valid region");
      } else if (key.sessionToken() != null
          && !key.sessionToken().equals(first(headers, "x-amz-security-token"))) {
        reply = error(cbor, 403, "InvalidClientTokenId", "The security token is invalid");
      } else if (expiredSessions.contains(auth.accessKeyId())) {
        reply = error(cbor, Fault.EXPIRED_TOKEN);
      } else if (skewed(headers)) {
        reply = error(cbor, 403, "RequestTimeTooSkewed", "Signature expired");
      } else if (!expectedService(operation).equals(auth.service())) {
        reply =
            error(
                cbor,
                403,
                "SignatureDoesNotMatch",
                "Credential should be scoped to the right service");
      } else {
        Fault f = nextFault(operation);
        if (f != null) {
          reply = error(cbor, f);
        } else if (denied.contains(operation)) {
          reply = error(cbor, Fault.ACCESS_DENIED);
        } else {
          reply = dispatch(operation, cbor, body, form, key, auth);
        }
      }
      int metrics = 0;
      if (cbor && operation.equals("GetMetricData") && valid) {
        metrics = queries(body).size();
      }
      requests.add(
          new Request(
              Instant.now(),
              operation,
              auth == null ? null : auth.accessKeyId(),
              auth == null ? null : auth.region(),
              auth == null ? null : auth.service(),
              first(headers, "host"),
              valid,
              reply.status,
              reply.status == 200 ? metrics : 0,
              raw));
      ex.getResponseHeaders().add("Content-Type", reply.contentType);
      ex.getResponseHeaders().add("x-amzn-RequestId", UUID.randomUUID().toString());
      reply.headers.forEach((k, v) -> ex.getResponseHeaders().add(k, v));
      ex.sendResponseHeaders(reply.status, reply.body.length);
      try (OutputStream out = ex.getResponseBody()) {
        out.write(reply.body);
      }
    } catch (RuntimeException e) {
      ex.sendResponseHeaders(500, -1);
    }
  }

  private static final class Reply {
    final int status;
    final String contentType;
    final byte[] body;
    final Map<String, String> headers = new LinkedHashMap<>();

    Reply(int status, String contentType, byte[] body) {
      this.status = status;
      this.contentType = contentType;
      this.body = body;
    }
  }

  private static String expectedService(String operation) {
    return switch (operation) {
      case "GetMetricData" -> "monitoring";
      case "GetCallerIdentity", "AssumeRole" -> "sts";
      default -> "rds";
    };
  }

  private boolean skewed(Map<String, List<String>> headers) {
    Instant t = SigV4.requestTime(headers);
    return t == null
        || Duration.between(t, Instant.now()).abs().compareTo(Duration.ofMinutes(15)) > 0;
  }

  private @Nullable Fault nextFault(String operation) {
    Deque<Fault> q = faults.get(operation);
    if (q == null) {
      return null;
    }
    synchronized (q) {
      return q.poll();
    }
  }

  private Reply dispatch(
      String operation,
      boolean cbor,
      byte[] body,
      Map<String, String> form,
      Key key,
      SigV4.Authorization auth) {
    return switch (operation) {
      case "GetMetricData" -> getMetricData(body);
      case "DescribeDBInstances" -> describeInstances(form);
      case "DescribeDBClusters" -> describeClusters(form);
      case "DescribeEvents" -> describeEvents(form);
      case "GetCallerIdentity" -> callerIdentity(key);
      case "AssumeRole" -> assumeRole(form, auth);
      default -> error(cbor, 400, "InvalidAction", "Unknown action");
    };
  }

  // --- CloudWatch --------------------------------------------------------------------------------

  @SuppressWarnings("unchecked")
  private static List<Map<String, Object>> queries(byte[] body) {
    Object decoded = Cbor.decode(body);
    if (!(decoded instanceof Map<?, ?> m)) {
      return List.of();
    }
    Object q = m.get("MetricDataQueries");
    return q instanceof List<?> l ? (List<Map<String, Object>>) l : List.of();
  }

  @SuppressWarnings("unchecked")
  private Reply getMetricData(byte[] body) {
    Map<String, Object> in = (Map<String, Object>) Cbor.decode(body);
    Instant start = Cbor.instant(in.get("StartTime"));
    Instant end = Cbor.instant(in.get("EndTime"));
    int page = 0;
    Object token = in.get("NextToken");
    if (token instanceof String s && s.startsWith("page-")) {
      page = Integer.parseInt(s.substring(5));
    }
    Instant newest = Instant.now().minus(lag).truncatedTo(ChronoUnit.MINUTES);
    List<Object> results = new ArrayList<>();
    boolean more = false;
    for (Map<String, Object> q : queries(body)) {
      Map<String, Object> stat = (Map<String, Object>) q.get("MetricStat");
      Map<String, Object> metric = (Map<String, Object>) stat.get("Metric");
      String name = (String) metric.get("MetricName");
      long period = ((Number) stat.get("Period")).longValue();
      Double value = metricValues.get(name);
      List<Object> timestamps = new ArrayList<>();
      List<Object> values = new ArrayList<>();
      if (value != null) {
        long first = Math.floorDiv(start.getEpochSecond() + period - 1, period) * period;
        List<Instant> all = new ArrayList<>();
        for (long t = first; t < end.getEpochSecond(); t += period) {
          Instant i = Instant.ofEpochSecond(t);
          if (!i.isAfter(newest)) {
            all.add(i);
          }
        }
        // Newest first, like CloudWatch's default order.
        Collections.reverse(all);
        int from = (int) Math.min((long) page * pageSize, all.size());
        int to = (int) Math.min((long) from + pageSize, all.size());
        if (to < all.size()) {
          more = true;
        }
        for (Instant i : all.subList(from, to)) {
          timestamps.add(i);
          values.add(value);
        }
      }
      Map<String, Object> r = new LinkedHashMap<>();
      r.put("Id", q.get("Id"));
      r.put("Label", name);
      r.put("Timestamps", timestamps);
      r.put("Values", values);
      r.put("StatusCode", "Complete");
      results.add(r);
    }
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("MetricDataResults", results);
    if (more) {
      out.put("NextToken", "page-" + (page + 1));
      for (Object r : results) {
        ((Map<String, Object>) r).put("StatusCode", "PartialData");
      }
    }
    out.put("Messages", List.of());
    Reply reply = new Reply(200, "application/cbor", Cbor.encode(out));
    reply.headers.put("smithy-protocol", "rpc-v2-cbor");
    return reply;
  }

  // --- RDS ---------------------------------------------------------------------------------------

  private Reply describeInstances(Map<String, String> form) {
    String id = form.get("DBInstanceIdentifier");
    List<DbInstance> found = new ArrayList<>();
    if (id != null) {
      DbInstance i = instances.get(id);
      if (i == null) {
        return queryError(404, "DBInstanceNotFound", "DBInstance " + id + " not found.");
      }
      found.add(i);
    } else {
      found.addAll(instances.values());
    }
    StringBuilder sb = new StringBuilder();
    for (DbInstance i : found) {
      sb.append("<DBInstance>")
          .append(tag("DBInstanceIdentifier", i.identifier()))
          .append(tag("DBInstanceClass", i.instanceClass()))
          .append(tag("Engine", i.engine()))
          .append(tag("EngineVersion", i.engineVersion()))
          .append(tag("DBInstanceStatus", i.status()))
          .append(tag("AllocatedStorage", i.allocatedStorageGib()))
          .append(tag("MaxAllocatedStorage", i.maxAllocatedStorageGib()))
          .append(tag("StorageType", i.storageType()))
          .append(tag("MultiAZ", i.multiAz()))
          .append(tag("AvailabilityZone", i.availabilityZone()))
          .append(tag("DBClusterIdentifier", i.clusterIdentifier()))
          .append("</DBInstance>");
    }
    return query(
        "DescribeDBInstances",
        "http://rds.amazonaws.com/doc/2014-10-31/",
        "<DBInstances>" + sb + "</DBInstances>");
  }

  private Reply describeClusters(Map<String, String> form) {
    String id = form.get("DBClusterIdentifier");
    Map<String, Boolean> members = id == null ? null : clusters.get(id);
    if (members == null) {
      return queryError(404, "DBClusterNotFoundFault", "DBCluster " + id + " not found.");
    }
    StringBuilder m = new StringBuilder();
    synchronized (members) {
      members.forEach(
          (instance, writer) ->
              m.append("<DBClusterMember>")
                  .append(tag("DBInstanceIdentifier", instance))
                  .append(tag("IsClusterWriter", writer))
                  .append("</DBClusterMember>"));
    }
    String engine =
        members.keySet().stream()
            .map(instances::get)
            .filter(java.util.Objects::nonNull)
            .map(DbInstance::engine)
            .findFirst()
            .orElse("aurora-postgresql");
    String body =
        "<DBClusters><DBCluster>"
            + tag("DBClusterIdentifier", id)
            + tag("Engine", engine)
            + tag("Status", "available")
            + tag("MultiAZ", members.size() > 1)
            + "<DBClusterMembers>"
            + m
            + "</DBClusterMembers></DBCluster></DBClusters>";
    return query("DescribeDBClusters", "http://rds.amazonaws.com/doc/2014-10-31/", body);
  }

  private Reply describeEvents(Map<String, String> form) {
    String source = form.get("SourceIdentifier");
    String type = form.get("SourceType");
    Instant start =
        form.containsKey("StartTime") ? parseTime(form.get("StartTime")) : Instant.EPOCH;
    Instant end = form.containsKey("EndTime") ? parseTime(form.get("EndTime")) : Instant.now();
    int max = form.containsKey("MaxRecords") ? Integer.parseInt(form.get("MaxRecords")) : 100;
    StringBuilder sb = new StringBuilder();
    int n = 0;
    for (Event e : events) {
      if ((source != null && !source.equals(e.sourceIdentifier()))
          || (type != null && !type.equals(e.sourceType()))
          || e.date().isBefore(start)
          || e.date().isAfter(end)) {
        continue;
      }
      if (n++ >= max) {
        break;
      }
      StringBuilder cats = new StringBuilder();
      for (String c : e.categories()) {
        cats.append(tag("EventCategory", c));
      }
      sb.append("<Event>")
          .append(tag("SourceIdentifier", e.sourceIdentifier()))
          .append(tag("SourceType", e.sourceType()))
          .append(tag("Message", e.message()))
          .append("<EventCategories>")
          .append(cats)
          .append("</EventCategories>")
          .append(tag("Date", ISO.format(e.date())))
          .append("</Event>");
    }
    return query(
        "DescribeEvents",
        "http://rds.amazonaws.com/doc/2014-10-31/",
        "<Events>" + sb + "</Events>");
  }

  // --- STS ---------------------------------------------------------------------------------------

  private Reply callerIdentity(Key key) {
    return query(
        "GetCallerIdentity",
        "https://sts.amazonaws.com/doc/2011-06-15/",
        tag("Arn", key.arn()) + tag("UserId", "AIDAFAKEUSER") + tag("Account", key.account()));
  }

  private Reply assumeRole(Map<String, String> form, SigV4.Authorization auth) {
    String arn = form.get("RoleArn");
    String expected = arn == null ? null : roles.get(arn);
    if (expected == null
        || (!expected.isEmpty() && !expected.equals(form.get("ExternalId")))
        || keys.get(auth.accessKeyId()).sessionToken() != null) {
      return queryError(403, "AccessDenied", "Not authorized to perform sts:AssumeRole");
    }
    int n = sessions.incrementAndGet();
    String keyId = String.format(Locale.ROOT, "ASIAFAKESESSION%05d", n);
    String secret = UUID.randomUUID().toString().replace("-", "") + "SESSIONSECRET";
    String token = "FwoGZXIvYXdzE" + UUID.randomUUID().toString().replace("-", "");
    String account = arn.split(":", -1)[4];
    String session = form.getOrDefault("RoleSessionName", "session");
    String roleName = arn.substring(arn.indexOf(":role/") + 6);
    keys.put(
        keyId,
        new Key(
            secret,
            account,
            "arn:aws:sts::" + account + ":assumed-role/" + roleName + "/" + session,
            token));
    Instant expires = Instant.now().plus(sessionDuration).truncatedTo(ChronoUnit.SECONDS);
    String body =
        "<Credentials>"
            + tag("AccessKeyId", keyId)
            + tag("SecretAccessKey", secret)
            + tag("SessionToken", token)
            + tag("Expiration", ISO.format(expires))
            + "</Credentials><AssumedRoleUser>"
            + tag("AssumedRoleId", "AROAFAKEROLE:" + session)
            + tag("Arn", "arn:aws:sts::" + account + ":assumed-role/" + roleName + "/" + session)
            + "</AssumedRoleUser>";
    return query("AssumeRole", "https://sts.amazonaws.com/doc/2011-06-15/", body);
  }

  // --- helpers -----------------------------------------------------------------------------------

  private static Reply query(String action, String namespace, String result) {
    String xml =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?><"
            + action
            + "Response xmlns=\""
            + namespace
            + "\"><"
            + action
            + "Result>"
            + result
            + "</"
            + action
            + "Result><ResponseMetadata><RequestId>"
            + UUID.randomUUID()
            + "</RequestId></ResponseMetadata></"
            + action
            + "Response>";
    return new Reply(200, "text/xml", xml.getBytes(StandardCharsets.UTF_8));
  }

  private static Reply queryError(int status, String code, String message) {
    String xml =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?><ErrorResponse><Error><Type>"
            + (status >= 500 ? "Receiver" : "Sender")
            + "</Type><Code>"
            + code
            + "</Code><Message>"
            + escape(message)
            + "</Message></Error><RequestId>"
            + UUID.randomUUID()
            + "</RequestId></ErrorResponse>";
    return new Reply(status, "text/xml", xml.getBytes(StandardCharsets.UTF_8));
  }

  private static Reply error(boolean cbor, Fault f) {
    return error(cbor, f.status, f.code, f.message);
  }

  private static Reply error(boolean cbor, int status, String code, String message) {
    if (!cbor) {
      return queryError(status, code, message);
    }
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("__type", "com.amazonaws.cloudwatch#" + code);
    body.put("message", message);
    Reply r = new Reply(status, "application/cbor", Cbor.encode(body));
    r.headers.put("smithy-protocol", "rpc-v2-cbor");
    r.headers.put("x-amzn-query-error", code + ";" + (status >= 500 ? "Receiver" : "Sender"));
    return r;
  }

  private static String tag(String name, @Nullable Object value) {
    return value == null
        ? ""
        : "<" + name + ">" + escape(String.valueOf(value)) + "</" + name + ">";
  }

  private static String escape(String s) {
    return s.replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;");
  }

  private static Instant parseTime(String s) {
    try {
      return Instant.parse(s);
    } catch (RuntimeException e) {
      return java.time.OffsetDateTime.parse(s).toInstant();
    }
  }

  private static Map<String, String> form(byte[] body) {
    Map<String, String> m = new HashMap<>();
    String s = new String(body, StandardCharsets.UTF_8);
    if (s.isEmpty()) {
      return m;
    }
    for (String pair : s.split("&", -1)) {
      int eq = pair.indexOf('=');
      String k = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
      String v = eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
      m.put(k, v);
    }
    return m;
  }

  private static @Nullable String first(Map<String, List<String>> headers, String name) {
    List<String> v = headers.get(name);
    return (v == null || v.isEmpty()) ? null : v.get(0);
  }

  private static String rawText(HttpExchange ex, Map<String, List<String>> headers, byte[] body) {
    StringBuilder sb = new StringBuilder();
    sb.append(ex.getRequestMethod()).append(' ').append(ex.getRequestURI()).append('\n');
    Set<String> names = new HashSet<>(headers.keySet());
    for (String n : names) {
      sb.append(n).append(": ").append(String.join(",", headers.get(n))).append('\n');
    }
    sb.append('\n').append(new String(body, StandardCharsets.ISO_8859_1));
    return sb.toString();
  }
}
