/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.embedded.aws;

import io.argos.server.integrations.aws.AwsFailure;
import io.argos.server.integrations.aws.AwsGateway;
import io.argos.server.integrations.aws.AwsReasons;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import javax.net.ssl.SSLException;
import org.jspecify.annotations.Nullable;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.exception.ApiCallAttemptTimeoutException;
import software.amazon.awssdk.core.exception.ApiCallTimeoutException;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.Dimension;
import software.amazon.awssdk.services.cloudwatch.model.GetMetricDataRequest;
import software.amazon.awssdk.services.cloudwatch.model.GetMetricDataResponse;
import software.amazon.awssdk.services.cloudwatch.model.Metric;
import software.amazon.awssdk.services.cloudwatch.model.MetricDataQuery;
import software.amazon.awssdk.services.cloudwatch.model.MetricDataResult;
import software.amazon.awssdk.services.cloudwatch.model.MetricStat;
import software.amazon.awssdk.services.cloudwatch.model.ScanBy;
import software.amazon.awssdk.services.cloudwatch.model.StatusCode;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DBCluster;
import software.amazon.awssdk.services.rds.model.DBClusterMember;
import software.amazon.awssdk.services.rds.model.DBInstance;
import software.amazon.awssdk.services.rds.model.DbClusterNotFoundException;
import software.amazon.awssdk.services.rds.model.DbInstanceNotFoundException;
import software.amazon.awssdk.services.rds.model.DescribeDbClustersRequest;
import software.amazon.awssdk.services.rds.model.DescribeDbInstancesRequest;
import software.amazon.awssdk.services.rds.model.DescribeEventsRequest;
import software.amazon.awssdk.services.rds.model.Event;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.GetCallerIdentityRequest;
import software.amazon.awssdk.services.sts.model.GetCallerIdentityResponse;

/**
 * {@link AwsGateway} on the AWS SDK for Java v2: read calls only ({@code GetMetricData}, {@code
 * DescribeDBInstances}, {@code DescribeDBClusters}, {@code DescribeEvents}, {@code
 * GetCallerIdentity}; ArchUnit keeps it so). SDK exceptions become {@link AwsFailure} with the AWS
 * error code and HTTP status as detail, never the SDK message (it may quote the request).
 */
final class SdkAwsGateway implements AwsGateway {

  /** Pages of one {@code GetMetricData} answer at most. */
  static final int MAX_PAGES = 10;

  private final AutoCloseable http;
  private final StsClient sts;
  private final CloudWatchClient cloudWatch;

  /**
   * Null for the CloudWatch and STS calls of an account connection ({@link SdkAwsAccountGateway}).
   */
  private final @Nullable RdsClient rds;

  private final AwsCredentialsProvider baseCredentials;
  private final AwsCredentialsProvider credentials;

  SdkAwsGateway(
      AutoCloseable http,
      StsClient sts,
      CloudWatchClient cloudWatch,
      @Nullable RdsClient rds,
      AwsCredentialsProvider baseCredentials,
      AwsCredentialsProvider credentials) {
    this.http = http;
    this.sts = sts;
    this.cloudWatch = cloudWatch;
    this.rds = rds;
    this.baseCredentials = baseCredentials;
    this.credentials = credentials;
  }

  @Override
  public List<MetricSeries> metricData(List<MetricQuery> queries, Instant start, Instant end) {
    if (queries.isEmpty()) {
      return List.of();
    }
    List<MetricDataQuery> q = new ArrayList<>();
    for (MetricQuery m : queries) {
      List<Dimension> dims = new ArrayList<>();
      m.dimensions().forEach((k, v) -> dims.add(Dimension.builder().name(k).value(v).build()));
      q.add(
          MetricDataQuery.builder()
              .id(m.id())
              .returnData(true)
              .metricStat(
                  MetricStat.builder()
                      .metric(
                          Metric.builder()
                              .namespace(m.namespace())
                              .metricName(m.metricName())
                              .dimensions(dims)
                              .build())
                      .period(m.periodSeconds())
                      .stat(m.stat())
                      .build())
              .build());
    }
    Map<String, List<Instant>> times = new LinkedHashMap<>();
    Map<String, List<Double>> values = new LinkedHashMap<>();
    Map<String, Boolean> complete = new LinkedHashMap<>();
    String token = null;
    int pages = 0;
    do {
      GetMetricDataRequest.Builder request =
          GetMetricDataRequest.builder()
              .metricDataQueries(q)
              .startTime(start)
              .endTime(end)
              .scanBy(ScanBy.TIMESTAMP_ASCENDING);
      if (token != null) {
        request.nextToken(token);
      }
      GetMetricDataRequest built = request.build();
      GetMetricDataResponse r = call("GetMetricData", () -> cloudWatch.getMetricData(built));
      for (MetricDataResult res : r.metricDataResults()) {
        String id = res.id();
        times.computeIfAbsent(id, k -> new ArrayList<>()).addAll(res.timestamps());
        values.computeIfAbsent(id, k -> new ArrayList<>()).addAll(res.values());
        complete.merge(id, res.statusCode() == StatusCode.COMPLETE, Boolean::logicalAnd);
      }
      token = r.nextToken();
      pages++;
    } while (token != null && pages < MAX_PAGES);
    List<MetricSeries> out = new ArrayList<>();
    for (Map.Entry<String, List<Instant>> e : times.entrySet()) {
      List<Instant> ts = e.getValue();
      List<Double> vs = values.getOrDefault(e.getKey(), List.of());
      if (ts.size() != vs.size()) {
        continue;
      }
      out.add(sorted(e.getKey(), ts, vs, complete.getOrDefault(e.getKey(), false)));
    }
    return out;
  }

  private static MetricSeries sorted(
      String id, List<Instant> ts, List<Double> vs, boolean complete) {
    Integer[] order = new Integer[ts.size()];
    for (int i = 0; i < order.length; i++) {
      order[i] = i;
    }
    Arrays.sort(order, (a, b) -> ts.get(a).compareTo(ts.get(b)));
    List<Instant> t = new ArrayList<>(order.length);
    List<Double> v = new ArrayList<>(order.length);
    for (Integer i : order) {
      t.add(ts.get(i));
      v.add(vs.get(i));
    }
    return new MetricSeries(id, t, v, complete);
  }

  @Override
  public @Nullable DbInstanceInfo describeInstance(String identifier) {
    List<DBInstance> found;
    try {
      found =
          call(
              "DescribeDBInstances",
              () ->
                  rds.describeDBInstances(
                          DescribeDbInstancesRequest.builder()
                              .dbInstanceIdentifier(identifier)
                              .build())
                      .dbInstances());
    } catch (NotFound e) {
      return null;
    }
    if (found.isEmpty()) {
      return null;
    }
    DBInstance i = found.get(0);
    return new DbInstanceInfo(
        i.dbInstanceIdentifier() == null ? identifier : i.dbInstanceIdentifier(),
        i.dbInstanceClass(),
        i.engine(),
        i.engineVersion(),
        i.dbInstanceStatus(),
        i.allocatedStorage(),
        i.maxAllocatedStorage(),
        i.storageType(),
        i.iops(),
        Boolean.TRUE.equals(i.multiAZ()),
        i.availabilityZone(),
        i.secondaryAvailabilityZone(),
        i.dbClusterIdentifier(),
        i.readReplicaSourceDBInstanceIdentifier());
  }

  @Override
  public @Nullable DbClusterInfo describeCluster(String identifier) {
    List<DBCluster> found;
    try {
      found =
          call(
              "DescribeDBClusters",
              () ->
                  rds.describeDBClusters(
                          DescribeDbClustersRequest.builder()
                              .dbClusterIdentifier(identifier)
                              .build())
                      .dbClusters());
    } catch (NotFound e) {
      return null;
    }
    if (found.isEmpty()) {
      return null;
    }
    DBCluster c = found.get(0);
    List<ClusterMember> members = new ArrayList<>();
    for (DBClusterMember m : c.dbClusterMembers()) {
      if (m.dbInstanceIdentifier() != null) {
        members.add(
            new ClusterMember(
                m.dbInstanceIdentifier().toLowerCase(Locale.ROOT),
                Boolean.TRUE.equals(m.isClusterWriter())));
      }
    }
    return new DbClusterInfo(
        c.dbClusterIdentifier() == null ? identifier : c.dbClusterIdentifier(),
        c.engine(),
        c.status(),
        Boolean.TRUE.equals(c.multiAZ()),
        members);
  }

  @Override
  public List<RdsEvent> events(
      String sourceIdentifier, String sourceType, Instant start, Instant end, int max) {
    List<Event> found =
        call(
            "DescribeEvents",
            () ->
                rds.describeEvents(
                        DescribeEventsRequest.builder()
                            .sourceIdentifier(sourceIdentifier)
                            .sourceType(sourceType)
                            .startTime(start)
                            .endTime(end)
                            .maxRecords(Math.max(20, Math.min(100, max)))
                            .build())
                    .events());
    List<RdsEvent> out = new ArrayList<>();
    for (Event e : found) {
      if (e.date() == null || e.message() == null) {
        continue;
      }
      out.add(
          new RdsEvent(
              e.sourceIdentifier() == null ? sourceIdentifier : e.sourceIdentifier(),
              e.sourceTypeAsString() == null ? sourceType : e.sourceTypeAsString(),
              e.date(),
              e.hasEventCategories() ? e.eventCategories() : List.of(),
              e.message()));
    }
    out.sort((a, b) -> a.at().compareTo(b.at()));
    return out;
  }

  @Override
  public CallerIdentity callerIdentity() {
    GetCallerIdentityResponse r =
        call(
            "GetCallerIdentity",
            // With the effective credentials: the assumed role's identity when a role is set.
            () ->
                sts.getCallerIdentity(
                    GetCallerIdentityRequest.builder()
                        .overrideConfiguration(o -> o.credentialsProvider(credentials))
                        .build()));
    return new CallerIdentity(
        r.account() == null ? "" : r.account(), r.arn() == null ? "" : r.arn());
  }

  @Override
  public void close() {
    closeQuietly(cloudWatch);
    closeQuietly(rds);
    // The role provider wraps the base one (the same object without a role).
    if (!Objects.equals(credentials, baseCredentials)) {
      closeQuietly(credentials);
    }
    closeQuietly(sts);
    closeQuietly(baseCredentials);
    closeQuietly(http);
  }

  /** Closes an SDK object if it is closeable (never throws). */
  static void closeQuietly(@Nullable Object o) {
    if (o instanceof AutoCloseable c) {
      try {
        c.close();
      } catch (Exception e) {
        // Closing is best effort.
      }
    }
  }

  /** A resource AWS says does not exist. */
  private static final class NotFound extends RuntimeException {
    private static final long serialVersionUID = 1L;

    NotFound() {
      super(null, null, false, false);
    }
  }

  static <T> T call(String operation, Supplier<T> s) {
    try {
      return s.get();
    } catch (DbInstanceNotFoundException | DbClusterNotFoundException e) {
      throw new NotFound();
    } catch (AwsServiceException e) {
      throw service(operation, e);
    } catch (SdkClientException e) {
      Throwable cause = e.getCause();
      while (cause != null) {
        if (cause instanceof AwsServiceException ase) {
          throw service(operation, ase);
        }
        cause = cause.getCause();
      }
      throw new AwsFailure(client(e), operation + ": " + rootName(e));
    } catch (SdkException e) {
      throw new AwsFailure(AwsReasons.SERVICE_ERROR, operation + ": " + rootName(e));
    }
  }

  private static AwsFailure service(String operation, AwsServiceException e) {
    AwsErrorDetails d = e.awsErrorDetails();
    String code = d == null ? null : d.errorCode();
    String service = d == null ? null : d.serviceName();
    int status = e.statusCode();
    return new AwsFailure(
        AwsFailure.classify(service, status, code),
        operation + ": " + AwsFailure.detail(service, status, code));
  }

  /** The reason of a client-side failure (no AWS answer). */
  static String client(SdkClientException e) {
    if (e instanceof ApiCallTimeoutException || e instanceof ApiCallAttemptTimeoutException) {
      return AwsReasons.REGION_UNREACHABLE;
    }
    Throwable t = e;
    while (t != null) {
      if (t instanceof UnknownHostException
          || t instanceof ConnectException
          || t instanceof NoRouteToHostException
          || t instanceof SocketTimeoutException
          || t instanceof InterruptedIOException
          || t instanceof SSLException
          || t instanceof SocketException) {
        return AwsReasons.REGION_UNREACHABLE;
      }
      t = t.getCause();
    }
    String message = e.getMessage() == null ? "" : e.getMessage().toLowerCase(Locale.ROOT);
    if (message.contains("unable to load credentials")
        || (message.contains("credentials")
            && (message.contains("unable") || message.contains("failed")))) {
      return AwsReasons.CREDENTIALS_UNAVAILABLE;
    }
    return AwsReasons.SERVICE_ERROR;
  }

  private static String rootName(Throwable e) {
    Throwable t = e;
    for (int depth = 0; depth < 16 && t.getCause() != null; depth++) {
      t = t.getCause();
    }
    return t.getClass().getSimpleName();
  }
}
