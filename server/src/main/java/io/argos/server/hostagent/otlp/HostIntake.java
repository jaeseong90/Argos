/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.otlp;

import io.argos.server.collector.CollectorCalls;
import io.argos.server.collector.CollectorMetrics;
import io.argos.server.collector.grpc.Inbound;
import io.argos.server.collector.limits.SlidingWindowCounter;
import io.argos.server.config.ArgosProperties;
import io.argos.server.entity.HostNames;
import io.argos.server.hostagent.HostAgentAudit;
import io.argos.server.hostagent.HostAgentReasons;
import io.argos.server.hostagent.HostAgentTracker;
import io.argos.server.hostagent.HostAgentTracker.Admission;
import io.argos.server.hostagent.HostEntityResolver;
import io.argos.server.hostagent.HostProcessSink;
import io.argos.server.hostagent.otlp.HostPipelines.Pipeline;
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
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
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
 * whole first: more than {@value #MAX_DATA_POINTS} data points is {@code RESOURCE_EXHAUSTED}; a
 * request beyond the token's data point budget ({@code argos.host-agent.points-per-second}, a
 * minute's worth, ADR-0011 C-339 (3)) is rejected as a whole in the partial success. Its resources
 * are grouped by host ({@code host.name}, normalised); per host:
 *
 * <ul>
 *   <li>at most {@value #MAX_REQUESTS_PER_SECOND} requests a second (more: that host's points are
 *       rejected in the partial success),
 *   <li>the binding and the token's host limits ({@link HostAgentTracker#claim}, before the host
 *       entity exists): a host bound to another token ({@code host_bound_to_other_token}, an hourly
 *       audit record), a new host beyond the token's new hosts a minute or hosts, or beyond the
 *       server's hosts, is rejected,
 *   <li>the host entity ({@link HostEntityResolver}), the {@code host_*}/{@code nginx_*} points
 *       ({@link HostMetricsConverter}) without points whose label value is longer than {@value
 *       #MAX_LABEL_CHARS} characters or that name a file system, disk or network interface beyond
 *       the first {@value #MAX_LABEL_VALUES} of the report, and the liveness record ({@link
 *       HostAgentTracker}).
 * </ul>
 *
 * <p>The resource attribute {@code argos.pipeline} ({@link HostPipelines}, docs/27 section 3.3.12,
 * ADR-0011 C-343) routes a host's resources: the host metrics as above; the top processes to {@code
 * host_processes} ({@link TopProcesses}, {@link HostProcessSink}); the HTTP checks ({@link
 * HttpChecks}), the local custom metrics ({@link CustomMetrics}) and the collector's own telemetry
 * ({@link SelfTelemetry}) to the metric store; an unknown pipeline is rejected ({@code
 * host_pipeline}). The host's attributes (environment, version, cloud tags, EC2 instance) are read
 * only from the agent's own pipelines, never from custom resources, whose attributes a local
 * application chose. A request of custom resources only has its own request rate per host, so a
 * local application flooding the custom intake never refuses the host's metrics. The settings
 * markers of every resource go to the host tracker (C-342).
 *
 * <p>Resources without a usable {@code host.name} are rejected. Rejected data points are answered
 * as an OTLP partial success (the collector logs them and does not retry) and counted by reason
 * ({@code argos_collector_rejected_total}, {@link HostAgentReasons}). The metric store bounds the
 * host agent's active series per host and in all ({@code cap_origin_entity}, {@code cap_origin}).
 * Process command lines, arguments, owners and pids are never read or logged (SEC-143). Nothing
 * here writes to PostgreSQL synchronously except the first EC2 alias of a new host.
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

  /** Longest label value of a stored point (ADR-0011 C-339 (3)). */
  public static final int MAX_LABEL_CHARS = 128;

  /** File systems, disks and network interfaces of one host report at most (C-339 (3)). */
  public static final int MAX_LABEL_VALUES = 64;

  /** The labels whose distinct values {@link #MAX_LABEL_VALUES} bounds. */
  static final List<String> COUNTED_LABELS = List.of("mountpoint", "disk_device", "net_interface");

  /** Reason of a request with too many data points. */
  public static final String DATA_POINTS = "host_data_points";

  /** Reason of resources of a pipeline the server does not know. */
  public static final String PIPELINE = "host_pipeline";

  /** Reason of top-process resources without a usable name. */
  public static final String PROCESS_NAME = "host_process_name";

  /** Reason of HTTP check points without a valid check name or beyond 20 checks. */
  public static final String CHECK_NAME = "host_check_name";

  /** Reason of top-process rows the writer's full queue refused. */
  public static final String PROCESS_QUEUE = "host_process_queue_full";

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
  private final CustomMetrics custom = new CustomMetrics();
  private final SelfTelemetry self = new SelfTelemetry();
  private final @Nullable HostProcessSink processes;
  private final HostAgentTracker tracker;
  private final @Nullable MetricSink sink;
  private final CollectorMetrics metrics;
  private final HostAgentAudit audit;
  private final TokenPointBudget budget;
  private final int pointsPerSecond;
  private final int newHostsPerMinute;
  private final int maxHostsPerToken;
  private final Clock clock;
  private final SlidingWindowCounter<String> rate =
      new SlidingWindowCounter<>(
          MAX_REQUESTS_PER_SECOND * RATE_WINDOW_SECONDS,
          Duration.ofSeconds(RATE_WINDOW_SECONDS),
          25_000,
          Duration.ofMinutes(1));
  private final AtomicLong lastWarn = new AtomicLong();

  /**
   * @param audit the hourly audit of refused bindings
   * @param limits the per-token limits ({@code argos.host-agent.*})
   */
  public HostIntake(
      HostEntityResolver entities,
      HostMetricsConverter converter,
      HostAgentTracker tracker,
      @Nullable MetricSink sink,
      CollectorMetrics metrics,
      HostAgentAudit audit,
      ArgosProperties.HostAgent limits,
      Clock clock) {
    this(entities, converter, tracker, sink, null, metrics, audit, limits, clock);
  }

  /**
   * @param processes where the top-process rows go ({@code host_processes}), or null to drop them
   * @param audit the hourly audit of refused bindings
   * @param limits the per-token limits ({@code argos.host-agent.*})
   */
  public HostIntake(
      HostEntityResolver entities,
      HostMetricsConverter converter,
      HostAgentTracker tracker,
      @Nullable MetricSink sink,
      @Nullable HostProcessSink processes,
      CollectorMetrics metrics,
      HostAgentAudit audit,
      ArgosProperties.HostAgent limits,
      Clock clock) {
    this.entities = Objects.requireNonNull(entities, "entities");
    this.converter = Objects.requireNonNull(converter, "converter");
    this.processes = processes;
    this.tracker = Objects.requireNonNull(tracker, "tracker");
    this.sink = sink;
    this.metrics = Objects.requireNonNull(metrics, "metrics");
    this.audit = Objects.requireNonNull(audit, "audit");
    this.pointsPerSecond = limits.pointsPerSecond();
    this.newHostsPerMinute = limits.newHostsPerMinute();
    this.maxHostsPerToken = limits.maxHostsPerToken();
    this.budget = new TokenPointBudget(pointsPerSecond);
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

  /** The rejected data points of one request and why (the partial success). */
  private static final class Rejections {
    long points;
    final Set<String> why = new LinkedHashSet<>();

    void add(long n, String reason) {
      points += n;
      why.add(reason);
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
    long nowMs = now.toEpochMilli();
    Rejections rejected = new Rejections();
    if (!budget.take(token.id(), dataPoints, nowMs)) {
      metrics.rejected(HostAgentReasons.TOKEN_POINTS);
      rejected.add(
          dataPoints,
          "more than " + pointsPerSecond + " data points per second for one host token");
      return response(rejected);
    }
    Map<String, List<ResourceMetrics>> byHost = new LinkedHashMap<>();
    for (ResourceMetrics rm : request.getResourceMetricsList()) {
      String host =
          HostNames.normalize(Otlp.attribute(rm.getResource().getAttributesList(), "host.name"));
      if (host == null) {
        metrics.rejected(HostAgentReasons.NO_HOST_NAME);
        rejected.add(points(rm), "resources without a usable host.name");
        continue;
      }
      byHost.computeIfAbsent(host, h -> new ArrayList<>()).add(rm);
    }
    List<MetricPoint> points = new ArrayList<>();
    for (Map.Entry<String, List<ResourceMetrics>> e : byHost.entrySet()) {
      String host = e.getKey();
      List<ResourceMetrics> resources = e.getValue();
      Split split = split(resources);
      if (split.of(Pipeline.UNKNOWN).size() == resources.size()) {
        // nothing the server knows: no host entity, no binding
        metrics.rejected(PIPELINE);
        rejected.add(points(resources), "resources of an unknown argos.pipeline");
        continue;
      }
      String rateKey = token.id() + "/" + host + (split.customOnly() ? "/custom" : "");
      if (rate.atLimit(rateKey, nowMs)) {
        metrics.rejected(HostAgentReasons.RATE);
        rejected.add(
            points(resources),
            "more than " + MAX_REQUESTS_PER_SECOND + " requests per second of a host");
        continue;
      }
      rate.record(rateKey, nowMs);
      Admission claim = tracker.claim(host, token.id());
      if (claim != Admission.ACCEPTED) {
        refuse(claim, host, token, resources, rejected);
        continue;
      }
      Description d = describe(split.agent());
      long entityId = entities.resolve(host, d.env(), d.tags(), d.ec2InstanceId(), now);
      Admission admission = tracker.admit(entityId, host, token.id());
      if (admission != Admission.ACCEPTED) {
        refuse(admission, host, token, resources, rejected);
        continue;
      }
      List<MetricPoint> hostPoints = new ArrayList<>();
      Set<String> nginx = Set.of();
      if (!split.of(Pipeline.HOST).isEmpty()) {
        HostMetricsConverter.Converted c =
            converter.convert(entityId, split.of(Pipeline.HOST), now);
        hostPoints.addAll(c.points());
        nginx = c.nginx();
      }
      pipelines(entityId, split, now, hostPoints, rejected);
      Filtered f = filter(hostPoints);
      if (f.tooLong() > 0) {
        metrics.rejected(HostAgentReasons.LABEL_TOO_LONG);
        rejected.add(f.tooLong(), "label values longer than " + MAX_LABEL_CHARS + " characters");
      }
      if (f.tooMany() > 0) {
        metrics.rejected(HostAgentReasons.LABEL_VALUES);
        rejected.add(
            f.tooMany(),
            "more than "
                + MAX_LABEL_VALUES
                + " file systems, disks or network interfaces of a host");
      }
      points.addAll(f.kept());
      tracker.reported(entityId, host, d.version(), d.os(), nginx, d.nginxConfigured());
      HostPipelines.Settings settings = split.settings();
      if (settings != null) {
        tracker.settingsReported(entityId, host, settings.version(), settings.mode());
      }
    }
    if (!points.isEmpty() && sink != null) {
      sink.write(points);
    }
    return response(rejected);
  }

  /**
   * The resources of one host by pipeline.
   *
   * @param byPipeline the resources of each pipeline
   * @param agent the resources of the agent's own pipelines (all but custom): the host attributes
   *     are read from these only
   * @param settings the settings markers of the resources, or null
   */
  record Split(
      Map<Pipeline, List<ResourceMetrics>> byPipeline,
      List<ResourceMetrics> agent,
      HostPipelines.@Nullable Settings settings) {

    List<ResourceMetrics> of(Pipeline p) {
      return byPipeline.getOrDefault(p, List.of());
    }

    /** Whether every resource is a custom one (the request has its own rate). */
    boolean customOnly() {
      return agent.isEmpty() && byPipeline.containsKey(Pipeline.CUSTOM);
    }
  }

  static Split split(List<ResourceMetrics> resources) {
    Map<Pipeline, List<ResourceMetrics>> by = new EnumMap<>(Pipeline.class);
    List<ResourceMetrics> agent = new ArrayList<>(resources.size());
    HostPipelines.Settings settings = null;
    for (ResourceMetrics rm : resources) {
      List<KeyValue> attrs = rm.getResource().getAttributesList();
      Pipeline p = HostPipelines.of(attrs);
      by.computeIfAbsent(p, k -> new ArrayList<>()).add(rm);
      if (p != Pipeline.CUSTOM && p != Pipeline.UNKNOWN) {
        agent.add(rm);
      }
      if (settings == null && p != Pipeline.UNKNOWN) {
        settings = HostPipelines.settings(attrs);
      }
    }
    return new Split(by, agent, settings);
  }

  /** Converts the top, check, custom and self resources of one host; rejects unknown ones. */
  private void pipelines(
      long entityId, Split split, Instant now, List<MetricPoint> out, Rejections rejected) {
    if (!split.of(Pipeline.UNKNOWN).isEmpty()) {
      metrics.rejected(PIPELINE);
      rejected.add(points(split.of(Pipeline.UNKNOWN)), "resources of an unknown argos.pipeline");
    }
    if (!split.of(Pipeline.TOP).isEmpty()) {
      TopProcesses.Result top = TopProcesses.convert(entityId, split.of(Pipeline.TOP), now);
      if (top.unnamed() > 0) {
        metrics.dropped(PROCESS_NAME, top.unnamed());
      }
      HostProcessSink sink = processes;
      if (sink != null && !top.rows().isEmpty()) {
        int refused = sink.add(top.rows());
        if (refused > 0) {
          metrics.dropped(PROCESS_QUEUE, refused);
        }
      }
    }
    if (!split.of(Pipeline.CHECK).isEmpty()) {
      HttpChecks.Result checks = HttpChecks.convert(entityId, split.of(Pipeline.CHECK), now);
      out.addAll(checks.points());
      if (checks.dropped() > 0) {
        metrics.rejected(CHECK_NAME);
        rejected.add(
            checks.dropped(),
            "HTTP check points without a valid argos.check or beyond "
                + HttpChecks.MAX_CHECKS
                + " checks of a host");
      }
    }
    if (!split.of(Pipeline.CUSTOM).isEmpty()) {
      CustomMetrics.Result c = custom.convert(entityId, split.of(Pipeline.CUSTOM), now);
      out.addAll(c.points());
      for (Map.Entry<String, Integer> d : c.dropped().entrySet()) {
        metrics.dropped(d.getKey(), d.getValue());
        rejected.add(d.getValue(), customReason(d.getKey()));
      }
    }
    if (!split.of(Pipeline.SELF).isEmpty()) {
      out.addAll(self.convert(entityId, split.of(Pipeline.SELF), now));
    }
  }

  private static String customReason(String reason) {
    return switch (reason) {
      case CustomMetrics.TOO_MANY_LABELS ->
          "custom metric points with more than " + CustomMetrics.MAX_LABELS + " labels";
      case CustomMetrics.VALUE_TOO_LONG ->
          "custom metric label values longer than " + CustomMetrics.MAX_VALUE_CHARS + " characters";
      default -> "custom metrics of an unsupported type (summary) or without a usable name";
    };
  }

  private void refuse(
      Admission verdict,
      String host,
      StoredHostToken token,
      List<ResourceMetrics> resources,
      Rejections rejected) {
    String reason = Objects.requireNonNull(verdict.reason());
    metrics.rejected(reason);
    switch (verdict) {
      case BOUND_TO_OTHER_TOKEN -> {
        rejected.add(points(resources), "the host is bound to another host token");
        String peer = Objects.requireNonNullElse(CollectorCalls.PEER.get(), "unknown");
        audit.bindingRefused(
            host, token.prefix(), token.id(), tracker.boundToken(host).orElse(null), peer);
      }
      case NEW_HOSTS ->
          rejected.add(
              points(resources),
              "more than " + newHostsPerMinute + " new hosts per minute for one host token");
      case TOKEN_HOSTS ->
          rejected.add(
              points(resources), "more than " + maxHostsPerToken + " hosts for one host token");
      default ->
          rejected.add(
              points(resources),
              "more than " + HostAgentTracker.MAX_HOSTS + " host agent hosts on the server");
    }
  }

  private static ExportMetricsServiceResponse response(Rejections rejected) {
    ExportMetricsServiceResponse.Builder out = ExportMetricsServiceResponse.newBuilder();
    if (rejected.points > 0 || !rejected.why.isEmpty()) {
      out.setPartialSuccess(
          ExportMetricsPartialSuccess.newBuilder()
              .setRejectedDataPoints(rejected.points)
              .setErrorMessage("Rejected by the Argos server: " + String.join("; ", rejected.why)));
    }
    return out.build();
  }

  /**
   * The converted points of one host report that may be stored.
   *
   * @param kept the points to store
   * @param tooLong points dropped for a label value over {@value #MAX_LABEL_CHARS} characters
   * @param tooMany points dropped for a file system, disk or interface beyond {@value
   *     #MAX_LABEL_VALUES}
   */
  record Filtered(List<MetricPoint> kept, int tooLong, int tooMany) {}

  /** Drops the points with an over-long label value or a label value beyond the report's 64. */
  static Filtered filter(List<MetricPoint> points) {
    List<MetricPoint> kept = new ArrayList<>(points.size());
    Map<String, Set<String>> seen = new HashMap<>();
    int tooLong = 0;
    int tooMany = 0;
    outer:
    for (MetricPoint p : points) {
      for (String v : p.labels().values()) {
        if (v.length() > MAX_LABEL_CHARS) {
          tooLong++;
          continue outer;
        }
      }
      for (String key : COUNTED_LABELS) {
        String v = p.labels().get(key);
        if (v == null) {
          continue;
        }
        Set<String> values = seen.computeIfAbsent(key, k -> new HashSet<>());
        if (!values.contains(v)) {
          if (values.size() >= MAX_LABEL_VALUES) {
            tooMany++;
            continue outer;
          }
          values.add(v);
        }
      }
      kept.add(p);
    }
    return new Filtered(kept, tooLong, tooMany);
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
    List<List<KeyValue>> attributes = new ArrayList<>(resources.size());
    List<Boolean> system = new ArrayList<>(resources.size());
    for (ResourceMetrics rm : resources) {
      attributes.add(rm.getResource().getAttributesList());
      system.add(hasSystemMetrics(rm));
    }
    return describe(attributes, system);
  }

  /**
   * Reads the host attributes of resources given by their attributes (the log intake, ADR-0011
   * C-340: no nginx endpoints, which only the metrics report says).
   */
  static Description describeAttributes(List<List<KeyValue>> attributes) {
    List<Boolean> system = new ArrayList<>(attributes.size());
    for (int i = 0; i < attributes.size(); i++) {
      system.add(Boolean.FALSE);
    }
    return describe(attributes, system);
  }

  private static Description describe(List<List<KeyValue>> resources, List<Boolean> system) {
    String env = null;
    String version = null;
    String os = null;
    String ec2 = null;
    Set<String> nginx = null;
    Map<String, String> tags = new LinkedHashMap<>();
    for (int i = 0; i < resources.size(); i++) {
      List<KeyValue> a = resources.get(i);
      env = env != null ? env : valid(Otlp.attribute(a, ENV_ATTRIBUTE), ENV);
      version = version != null ? version : valid(Otlp.attribute(a, VERSION_ATTRIBUTE), VERSION);
      if (os == null) {
        os = osName(Otlp.attribute(a, "os.description"), Otlp.attribute(a, "os.type"));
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
        // The resolver tags aws_instance_id or ec2_instance_id (whether the alias is free).
        ec2 = hostId;
      }
      String watch = Otlp.attribute(a, NGINX_WATCH_ATTRIBUTE);
      if (watch != null && nginx == null && system.get(i)) {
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

  /** Kernel names of {@code uname -s} that start a pure uname description. */
  private static final Set<String> UNAME_SYSNAMES =
      Set.of("Linux", "Darwin", "FreeBSD", "NetBSD", "OpenBSD", "SunOS", "AIX", "DragonFly");

  /**
   * The {@code os} tag (ADR-0011 C-341 (5)): the distribution's name and version, not the whole
   * {@code uname}. The collector's {@code os.description} is {@code <os-release PRETTY_NAME>
   * (<uname -a>)} on Linux, or the bare uname without an os-release file: the uname group is
   * dropped, then a trailing code name group ({@code Rocky Linux 9.4 (Blue Onyx)} gives {@code
   * Rocky Linux 9.4}); a bare uname gives the kernel name and release ({@code Linux
   * 5.14.0-427.el9.x86_64}, never the host name). Without a description: {@code os.type}.
   */
  static @Nullable String osName(@Nullable String description, @Nullable String type) {
    String d = description == null ? "" : description.strip();
    if (d.isEmpty()) {
      return cut(type, 128);
    }
    int open = trailingGroup(d);
    if (open > 0 && isUname(d.substring(open + 1, d.length() - 1).strip())) {
      d = d.substring(0, open).strip();
    }
    if (isUname(d)) {
      String[] t = d.split("\\s+", -1);
      return cut(t[0] + " " + t[2], 128);
    }
    open = trailingGroup(d);
    if (open > 0) {
      d = d.substring(0, open).strip();
    }
    String out = cut(d, 128);
    return out != null ? out : cut(type, 128);
  }

  /** The index of the {@code (} of a trailing parenthesised group, or -1. */
  private static int trailingGroup(String s) {
    if (!s.endsWith(")")) {
      return -1;
    }
    int depth = 0;
    for (int i = s.length() - 1; i >= 0; i--) {
      char c = s.charAt(i);
      if (c == ')') {
        depth++;
      } else if (c == '(') {
        depth--;
        if (depth == 0) {
          return i;
        }
      }
    }
    return -1;
  }

  private static boolean isUname(String s) {
    String[] t = s.split("\\s+", -1);
    return t.length >= 5 && UNAME_SYSNAMES.contains(t[0]);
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
