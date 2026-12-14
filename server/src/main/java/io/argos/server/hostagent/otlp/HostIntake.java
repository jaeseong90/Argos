/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.otlp;

import io.argos.server.collector.CollectorMetrics;
import io.argos.server.collector.grpc.Inbound;
import io.argos.server.collector.limits.SlidingWindowCounter;
import io.argos.server.entity.HostNames;
import io.argos.server.hostagent.HostAgentTracker;
import io.argos.server.hostagent.HostEntityResolver;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.metricstore.api.MetricSink;
import io.argos.server.otlp.proto.collector.metrics.v1.ExportMetricsPartialSuccess;
import io.argos.server.otlp.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.argos.server.otlp.proto.collector.metrics.v1.ExportMetricsServiceResponse;
import io.argos.server.otlp.proto.common.v1.KeyValue;
import io.argos.server.otlp.proto.metrics.v1.Metric;
import io.argos.server.otlp.proto.metrics.v1.ResourceMetrics;
import io.argos.server.otlp.proto.metrics.v1.ScopeMetrics;
import io.argos.server.storage.postgres.hostagent.HostTokenRepository.StoredHostToken;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The OTLP metrics intake of the host agent (docs/27 section 3.3.2, ADR-0011 C-336, SEC-142).
 *
 * <p>A request (authenticated by {@link HostTokenAuthInterceptor}, decompressed and decoded within
 * {@code argos.collector.max-message-bytes} by the collector's bounded marshaller) is checked as a
 * whole first: more than {@value #MAX_DATA_POINTS} data points is {@code RESOURCE_EXHAUSTED}. Its
 * resources are grouped by host ({@code host.name}, normalised); per host:
 *
 * <ul>
 *   <li>at most {@value #MAX_REQUESTS_PER_SECOND} requests a second (more: that host's points are
 *       rejected in the partial success),
 *   <li>at most {@value #MAX_HOSTS_PER_TOKEN} hosts per token (a further host is rejected),
 *   <li>the host entity ({@link HostEntityResolver}), the {@code host_*}/{@code nginx_*} points
 *       ({@link HostMetricsConverter}) and the liveness record ({@link HostAgentTracker}).
 * </ul>
 *
 * Resources without a usable {@code host.name} are rejected. Rejected data points are answered as
 * an OTLP partial success (the collector logs them and does not retry). Process command lines,
 * arguments, owners and pids are never read or logged (SEC-143).
 */
public final class HostIntake {

  private static final Logger LOG = LoggerFactory.getLogger(HostIntake.class);

  /** Most data points in one request (docs/27 section 3.3.2). */
  public static final int MAX_DATA_POINTS = 20_000;

  /**
   * Most requests per host and second (docs/27 section 3.3.2), as an average over {@value
   * #RATE_WINDOW_SECONDS} seconds: the pipelines of one agent (host, processes, up to 8 nginx
   * endpoints) scrape on aligned 15 s ticks and send their requests together.
   */
  public static final int MAX_REQUESTS_PER_SECOND = 5;

  /** The window of the request rate. */
  public static final int RATE_WINDOW_SECONDS = 10;

  /** Most hosts per host token (docs/27 section 3.3.2). */
  public static final int MAX_HOSTS_PER_TOKEN = 1_000;

  /** Reason of a request with too many data points. */
  public static final String DATA_POINTS = "host_data_points";

  /** Reason of a malformed or oversized request (the marshaller's violation reason follows). */
  static final String PREFIX = "host_";

  /** Resource attribute: the environment the agent was installed with. */
  public static final String ENV_ATTRIBUTE = "argos.env";

  /** Resource attribute: the collector version (the installer or the configuration sets it). */
  public static final String VERSION_ATTRIBUTE = "argos.agent.version";

  /** Resource attribute: the comma-separated nginx endpoints the agent reads. */
  public static final String NGINX_WATCH_ATTRIBUTE = "argos.nginx.watch";

  private static final Pattern ENV = Pattern.compile("[A-Za-z0-9._-]{1,32}");
  private static final Pattern VERSION = Pattern.compile("[A-Za-z0-9._+-]{1,64}");
  private static final long WARN_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(1);

  private final HostEntityResolver entities;
  private final HostMetricsConverter converter;
  private final HostAgentTracker tracker;
  private final @Nullable MetricSink sink;
  private final CollectorMetrics metrics;
  private final Clock clock;
  private final SlidingWindowCounter<String> rate =
      new SlidingWindowCounter<>(
          MAX_REQUESTS_PER_SECOND * RATE_WINDOW_SECONDS,
          Duration.ofSeconds(RATE_WINDOW_SECONDS),
          25_000,
          Duration.ofMinutes(1));
  private final Map<UUID, Set<String>> hostsByToken = new ConcurrentHashMap<>();
  private final AtomicLong lastWarn = new AtomicLong();

  public HostIntake(
      HostEntityResolver entities,
      HostMetricsConverter converter,
      HostAgentTracker tracker,
      @Nullable MetricSink sink,
      CollectorMetrics metrics,
      Clock clock) {
    this.entities = Objects.requireNonNull(entities, "entities");
    this.converter = Objects.requireNonNull(converter, "converter");
    this.tracker = Objects.requireNonNull(tracker, "tracker");
    this.sink = sink;
    this.metrics = Objects.requireNonNull(metrics, "metrics");
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  /** The unary handler of {@code MetricsService/Export}. */
  public void export(
      Inbound<ExportMetricsServiceRequest> inbound,
      StreamObserver<ExportMetricsServiceResponse> response) {
    if (inbound.rejected()) {
      metrics.rejected(PREFIX + inbound.violation().reason());
      response.onError(inbound.violation().status().asRuntimeException());
      return;
    }
    StoredHostToken token = HostTokenAuthInterceptor.TOKEN.get();
    if (token == null) {
      response.onError(
          Status.UNAUTHENTICATED.withDescription("Host token rejected").asRuntimeException());
      return;
    }
    try {
      response.onNext(handle(inbound.message(), token));
      response.onCompleted();
    } catch (RejectedException e) {
      metrics.rejected(e.reason);
      response.onError(e.status.asRuntimeException());
    } catch (RuntimeException e) {
      warn(e);
      response.onError(
          Status.INTERNAL.withDescription("The host agent report failed").asRuntimeException());
    }
  }

  /** A request refused as a whole. */
  static final class RejectedException extends RuntimeException {
    private static final long serialVersionUID = 1L;
    final transient Status status;
    final String reason;

    RejectedException(Status status, String reason) {
      super(reason, null, false, false);
      this.status = status;
      this.reason = reason;
    }
  }

  /** Converts and stores one request; the response tells the rejected data points. */
  ExportMetricsServiceResponse handle(ExportMetricsServiceRequest request, StoredHostToken token) {
    long dataPoints = Otlp.dataPoints(request);
    if (dataPoints > MAX_DATA_POINTS) {
      throw new RejectedException(
          Status.RESOURCE_EXHAUSTED.withDescription(
              "At most " + MAX_DATA_POINTS + " data points per request"),
          DATA_POINTS);
    }
    Instant now = clock.instant();
    Map<String, List<ResourceMetrics>> byHost = new LinkedHashMap<>();
    long rejected = 0;
    String why = null;
    for (ResourceMetrics rm : request.getResourceMetricsList()) {
      String host =
          HostNames.normalize(Otlp.attribute(rm.getResource().getAttributesList(), "host.name"));
      if (host == null) {
        rejected += points(rm);
        why = "resources without a usable host.name";
        continue;
      }
      byHost.computeIfAbsent(host, h -> new ArrayList<>()).add(rm);
    }
    List<MetricPoint> points = new ArrayList<>();
    for (Map.Entry<String, List<ResourceMetrics>> e : byHost.entrySet()) {
      String host = e.getKey();
      List<ResourceMetrics> resources = e.getValue();
      String rateKey = token.id() + "/" + host;
      long nowMs = now.toEpochMilli();
      if (rate.atLimit(rateKey, nowMs)) {
        rejected += points(resources);
        why = "more than " + MAX_REQUESTS_PER_SECOND + " requests per second of a host";
        metrics.rejected("host_rate");
        continue;
      }
      rate.record(rateKey, nowMs);
      Set<String> known =
          hostsByToken.computeIfAbsent(token.id(), id -> ConcurrentHashMap.newKeySet());
      if (!known.contains(host) && known.size() >= MAX_HOSTS_PER_TOKEN) {
        rejected += points(resources);
        why = "more than " + MAX_HOSTS_PER_TOKEN + " hosts for one host token";
        metrics.rejected("host_token_hosts");
        continue;
      }
      Description d = describe(resources);
      long entityId = entities.resolve(host, d.env(), d.tags(), d.ec2InstanceId(), now);
      if (!tracker.accepts(entityId)) {
        rejected += points(resources);
        why = "the host agent host limit is reached";
        metrics.rejected("host_limit");
        continue;
      }
      known.add(host);
      HostMetricsConverter.Converted c = converter.convert(entityId, resources, now);
      points.addAll(c.points());
      tracker.reported(
          entityId, host, token.id(), d.version(), d.os(), c.nginx(), d.nginxConfigured());
    }
    if (!points.isEmpty() && sink != null) {
      sink.write(points);
    }
    ExportMetricsServiceResponse.Builder out = ExportMetricsServiceResponse.newBuilder();
    if (rejected > 0) {
      out.setPartialSuccess(
          ExportMetricsPartialSuccess.newBuilder()
              .setRejectedDataPoints(rejected)
              .setErrorMessage("Rejected by the Argos server: " + why));
    }
    return out.build();
  }

  /**
   * What a host's resources say about the host.
   *
   * @param env the environment, or null
   * @param version the collector version, or null
   * @param os the operating system, or null
   * @param tags the host agent's entity tags
   * @param ec2InstanceId the EC2 instance id, or null
   * @param nginxConfigured the configured nginx endpoints, or null when not said
   */
  record Description(
      @Nullable String env,
      @Nullable String version,
      @Nullable String os,
      Map<String, String> tags,
      @Nullable String ec2InstanceId,
      @Nullable Set<String> nginxConfigured) {}

  /** Reads the host attributes the resource detection put on the resources. */
  static Description describe(List<ResourceMetrics> resources) {
    String env = null;
    String version = null;
    String os = null;
    String ec2 = null;
    Set<String> nginx = null;
    Map<String, String> tags = new LinkedHashMap<>();
    for (ResourceMetrics rm : resources) {
      List<KeyValue> a = rm.getResource().getAttributesList();
      env = env != null ? env : valid(Otlp.attribute(a, ENV_ATTRIBUTE), ENV);
      version = version != null ? version : valid(Otlp.attribute(a, VERSION_ATTRIBUTE), VERSION);
      if (os == null) {
        String description = Otlp.attribute(a, "os.description");
        String type = Otlp.attribute(a, "os.type");
        os = cut(description != null && !description.isBlank() ? description : type, 128);
      }
      String provider = Otlp.attribute(a, "cloud.provider");
      putTag(tags, "cloud_provider", provider);
      putTag(tags, "cloud_region", Otlp.attribute(a, "cloud.region"));
      putTag(tags, "availability_zone", Otlp.attribute(a, "cloud.availability_zone"));
      putTag(tags, "aws_account", Otlp.attribute(a, "cloud.account.id"));
      putTag(tags, "instance_type", Otlp.attribute(a, "host.type"));
      String hostId = Otlp.attribute(a, "host.id");
      if (ec2 == null
          && ("aws".equals(provider) || provider == null)
          && HostEntityResolver.isEc2InstanceId(hostId)) {
        ec2 = hostId;
        putTag(tags, "aws_instance_id", hostId);
      }
      String watch = Otlp.attribute(a, NGINX_WATCH_ATTRIBUTE);
      if (watch != null && nginx == null && hasSystemMetrics(rm)) {
        nginx = new LinkedHashSet<>();
        for (String w : watch.split(",", -1)) {
          String label = w.strip();
          if (HostMetricsConverter.NGINX_LABEL.matcher(label).matches()
              && nginx.size() < HostAgentTracker.MAX_NGINX) {
            nginx.add(label);
          }
        }
      }
    }
    if (os != null) {
      tags.putIfAbsent("os", os);
    }
    return new Description(env, version, os, tags, ec2, nginx);
  }

  private static boolean hasSystemMetrics(ResourceMetrics rm) {
    for (ScopeMetrics sm : rm.getScopeMetricsList()) {
      for (Metric m : sm.getMetricsList()) {
        if (m.getName().startsWith("system.")) {
          return true;
        }
      }
    }
    return false;
  }

  private static void putTag(Map<String, String> tags, String key, @Nullable String value) {
    if (value != null && !value.isBlank() && !tags.containsKey(key)) {
      tags.put(key, cut(value.strip(), 128));
    }
  }

  private static @Nullable String valid(@Nullable String value, Pattern pattern) {
    return value != null && pattern.matcher(value).matches() ? value : null;
  }

  private static @Nullable String cut(@Nullable String s, int max) {
    if (s == null) {
      return null;
    }
    StringBuilder b = new StringBuilder(Math.min(s.length(), max));
    for (int i = 0; i < s.length() && b.length() < max; i++) {
      char c = s.charAt(i);
      b.append(Character.isISOControl(c) ? ' ' : c);
    }
    String out = b.toString().strip();
    return out.isEmpty() ? null : out;
  }

  private static long points(ResourceMetrics rm) {
    long n = 0;
    for (ScopeMetrics sm : rm.getScopeMetricsList()) {
      for (Metric m : sm.getMetricsList()) {
        n += Otlp.dataPoints(m);
      }
    }
    return n;
  }

  private static long points(List<ResourceMetrics> resources) {
    long n = 0;
    for (ResourceMetrics rm : resources) {
      n += points(rm);
    }
    return n;
  }

  private void warn(RuntimeException e) {
    long now = System.nanoTime();
    long last = lastWarn.get();
    if ((last == 0 || now - last >= WARN_INTERVAL_NANOS) && lastWarn.compareAndSet(last, now)) {
      LOG.warn("A host agent report could not be processed: {}", e.getClass().getSimpleName(), e);
    }
  }
}
