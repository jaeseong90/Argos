/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.otlp;

import com.google.protobuf.Any;
import com.google.rpc.Code;
import com.google.rpc.RetryInfo;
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
import io.argos.server.hostagent.logs.HostLogConverter;
import io.argos.server.hostagent.logs.NginxLogMetrics;
import io.argos.server.logs.api.LogIntake;
import io.argos.server.logs.api.LogOrigin;
import io.argos.server.otlp.proto.collector.logs.v1.ExportLogsPartialSuccess;
import io.argos.server.otlp.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.argos.server.otlp.proto.collector.logs.v1.ExportLogsServiceResponse;
import io.argos.server.otlp.proto.common.v1.KeyValue;
import io.argos.server.otlp.proto.logs.v1.ResourceLogs;
import io.argos.server.session.api.IpMode;
import io.argos.server.storage.postgres.hostagent.HostTokenRepository.StoredHostToken;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.StatusProto;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The OTLP logs intake of the host agent (ADR-0011 C-340, docs/23 section 2.2, SEC-142): on the
 * collector port, with the same address failure limiter and host token check as the metrics intake
 * ({@link HostTokenAuthInterceptor}, {@link HostAuthFailures}), the same host binding and token
 * host limits ({@link HostAgentTracker#claim}, {@link HostAgentTracker#admit}) and the C-339 (3)
 * style limits for log lines:
 *
 * <ul>
 *   <li>more than {@value #MAX_LOG_RECORDS} records in a request, or a request larger than a full
 *       budget: {@code RESOURCE_EXHAUSTED} without retry ({@code host_log_records});
 *   <li>the log component's queue full ({@code host_log_queue_full}), more than {@value
 *       #MAX_REQUESTS_PER_SECOND} requests a second of one host over {@value #RATE_WINDOW_SECONDS}
 *       s, or lines and bytes beyond the token's ({@code argos.host-agent.log-lines-per-second},
 *       {@code log-bytes-per-second}, {@code host_log_token_rate}) or the host's budget ({@code
 *       log-lines-per-host-per-second}, {@code log-bytes-per-host-per-second}, {@code
 *       host_log_host_rate}): the request is refused as a whole with {@code RESOURCE_EXHAUSTED} and
 *       a retry delay, which the collector retries (its queue on disk keeps the lines, nothing is
 *       lost while it holds them); nothing of a refused request is taken;
 *   <li>a host bound to another token, beyond the token's or the server's hosts, or a resource
 *       without a usable {@code host.name}: its records are rejected in the OTLP partial success
 *       (the collector does not retry them), counted by reason, an hourly audit record for a
 *       binding refusal.
 * </ul>
 *
 * The accepted records become log lines of the host entity ({@link HostLogConverter}: {@code
 * app_id} and {@code instance_id} 0, the host's environment, the server's default IP mode) for the
 * log component ({@link LogIntake}), which masks and stores them; nginx access lines also feed
 * {@link NginxLogMetrics}. The log intake never marks a host up or down: {@code host_agent_up}
 * follows the metrics reports only. Every refusal is counted in {@code
 * argos_collector_rejected_total{reason}}; nothing here logs a token or a line.
 */
public final class HostLogIntake {

  private static final Logger LOG = LoggerFactory.getLogger(HostLogIntake.class);

  /** Most log records in one request (the template batches at most 1,000). */
  public static final int MAX_LOG_RECORDS = 10_000;

  /** Most log requests per host and second, averaged over {@value #RATE_WINDOW_SECONDS} s. */
  public static final int MAX_REQUESTS_PER_SECOND = 20;

  /** The window of the request rate. */
  public static final int RATE_WINDOW_SECONDS = 10;

  /** The retry delay of a budget refusal. */
  static final Duration BUDGET_RETRY = Duration.ofSeconds(5);

  /** The retry delay of a full queue. */
  static final Duration QUEUE_RETRY = Duration.ofSeconds(2);

  /** The intake label of the log component's origin. */
  public static final String INTAKE = "otlp";

  private static final long WARN_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(1);

  private final HostEntityResolver entities;
  private final HostAgentTracker tracker;
  private final LogIntake logs;
  private final @Nullable NginxLogMetrics nginx;
  private final CollectorMetrics metrics;
  private final HostAgentAudit audit;
  private final Supplier<IpMode> ipMode;
  private final Clock clock;
  private final int newHostsPerMinute;
  private final int maxHostsPerToken;
  private final LogBudget<UUID> tokenBudget;
  private final LogBudget<String> hostBudget;
  private final SlidingWindowCounter<String> rate =
      new SlidingWindowCounter<>(
          MAX_REQUESTS_PER_SECOND * RATE_WINDOW_SECONDS,
          Duration.ofSeconds(RATE_WINDOW_SECONDS),
          25_000,
          Duration.ofMinutes(1));
  private final AtomicLong lastWarn = new AtomicLong();

  /**
   * @param logs the log component
   * @param nginx the nginx log metrics, or null
   * @param ipMode the server's default IP mode (cached by the caller)
   * @param limits the per-token and per-host limits ({@code argos.host-agent.*})
   */
  public HostLogIntake(
      HostEntityResolver entities,
      HostAgentTracker tracker,
      LogIntake logs,
      @Nullable NginxLogMetrics nginx,
      CollectorMetrics metrics,
      HostAgentAudit audit,
      Supplier<IpMode> ipMode,
      ArgosProperties.HostAgent limits,
      Clock clock) {
    this.entities = Objects.requireNonNull(entities, "entities");
    this.tracker = Objects.requireNonNull(tracker, "tracker");
    this.logs = Objects.requireNonNull(logs, "logs");
    this.nginx = nginx;
    this.metrics = Objects.requireNonNull(metrics, "metrics");
    this.audit = Objects.requireNonNull(audit, "audit");
    this.ipMode = Objects.requireNonNull(ipMode, "ipMode");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.newHostsPerMinute = limits.newHostsPerMinute();
    this.maxHostsPerToken = limits.maxHostsPerToken();
    this.tokenBudget =
        new LogBudget<>(limits.logLinesPerSecond(), limits.logBytesPerSecond().toBytes(), 10_000);
    this.hostBudget =
        new LogBudget<>(
            limits.logLinesPerHostPerSecond(), limits.logBytesPerHostPerSecond().toBytes(), 25_000);
  }

  /** The unary handler of {@code LogsService/Export}. */
  public void export(
      Inbound<ExportLogsServiceRequest> inbound,
      StreamObserver<ExportLogsServiceResponse> response) {
    if (inbound.rejected()) {
      metrics.rejected(HostIntake.PREFIX + inbound.violation().reason());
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
    } catch (Refused e) {
      metrics.rejected(e.reason);
      response.onError(e.exception);
    } catch (RuntimeException e) {
      warn(e);
      response.onError(
          Status.INTERNAL.withDescription("The host agent logs failed").asRuntimeException());
    }
  }

  /** A request refused as a whole. */
  static final class Refused extends RuntimeException {
    private static final long serialVersionUID = 1L;
    final transient StatusRuntimeException exception;
    final String reason;

    Refused(StatusRuntimeException exception, String reason) {
      super(reason, null, false, false);
      this.exception = exception;
      this.reason = reason;
    }

    /** Whether the collector retries the request (a retry delay is attached). */
    boolean retryable() {
      com.google.rpc.Status status = StatusProto.fromThrowable(exception);
      if (status == null) {
        return false;
      }
      for (Any detail : status.getDetailsList()) {
        if (detail.is(RetryInfo.class)) {
          return true;
        }
      }
      return false;
    }
  }

  /** A refusal the collector retries after {@code delay}: RESOURCE_EXHAUSTED with RetryInfo. */
  static Refused retry(String reason, String message, Duration delay) {
    com.google.rpc.Status status =
        com.google.rpc.Status.newBuilder()
            .setCode(Code.RESOURCE_EXHAUSTED_VALUE)
            .setMessage(message)
            .addDetails(
                Any.pack(
                    RetryInfo.newBuilder()
                        .setRetryDelay(
                            com.google.protobuf.Duration.newBuilder()
                                .setSeconds(delay.toSeconds())
                                .build())
                        .build()))
            .build();
    return new Refused(StatusProto.toStatusRuntimeException(status), reason);
  }

  /** A refusal the collector does not retry. */
  static Refused permanent(String reason, String message) {
    return new Refused(
        Status.RESOURCE_EXHAUSTED.withDescription(message).asRuntimeException(), reason);
  }

  /** One host's part of a request. */
  private static final class HostPart {
    final List<ResourceLogs> resources = new ArrayList<>();
    int records;
  }

  /** Takes one request; the response tells the rejected records. */
  ExportLogsServiceResponse handle(ExportLogsServiceRequest request, StoredHostToken token) {
    List<ResourceLogs> all = request.getResourceLogsList();
    int records = HostLogConverter.records(all);
    if (records > MAX_LOG_RECORDS) {
      throw permanent(
          HostAgentReasons.LOG_RECORDS, "At most " + MAX_LOG_RECORDS + " log records per request");
    }
    long bytes = request.getSerializedSize();
    if (!tokenBudget.everFits(records, bytes) || !hostBudget.everFits(records, bytes)) {
      throw permanent(
          HostAgentReasons.LOG_RECORDS,
          "The log request is larger than a host token's or a host's log budget");
    }
    Instant now = clock.instant();
    long nowMs = now.toEpochMilli();
    long rejected = 0;
    Set<String> why = new LinkedHashSet<>();
    Map<String, HostPart> byHost = new LinkedHashMap<>();
    for (ResourceLogs rl : all) {
      String host =
          HostNames.normalize(Otlp.attribute(rl.getResource().getAttributesList(), "host.name"));
      int n = HostLogConverter.records(List.of(rl));
      if (host == null) {
        if (n > 0) {
          metrics.rejected(HostAgentReasons.NO_HOST_NAME);
          rejected += n;
          why.add("resources without a usable host.name");
        }
        continue;
      }
      HostPart part = byHost.computeIfAbsent(host, h -> new HostPart());
      part.resources.add(rl);
      part.records += n;
    }
    int lines = records - (int) rejected;
    if (lines == 0) {
      return response(rejected, why);
    }
    for (String host : byHost.keySet()) {
      if (rate.atLimit(token.id() + "/" + host, nowMs)) {
        throw retry(
            HostAgentReasons.LOG_HOST_RATE,
            "More than " + MAX_REQUESTS_PER_SECOND + " log requests per second of a host",
            BUDGET_RETRY);
      }
    }
    if (!logs.hasRoom(lines, 2 * bytes)) {
      throw retry(HostAgentReasons.LOG_QUEUE_FULL, "The server's log queue is full", QUEUE_RETRY);
    }
    if (!tokenBudget.take(token.id(), lines, bytes, nowMs)) {
      throw retry(
          HostAgentReasons.LOG_TOKEN_RATE,
          "More log lines or bytes per second than the host token's budget",
          BUDGET_RETRY);
    }
    List<Map.Entry<String, long[]>> taken = new ArrayList<>();
    for (Map.Entry<String, HostPart> e : byHost.entrySet()) {
      long hostBytes = Math.max(1, bytes * e.getValue().records / Math.max(1, lines));
      String key = token.id() + "/" + e.getKey();
      if (!hostBudget.take(key, e.getValue().records, hostBytes, nowMs)) {
        for (Map.Entry<String, long[]> t : taken) {
          hostBudget.giveBack(t.getKey(), t.getValue()[0], t.getValue()[1]);
        }
        tokenBudget.giveBack(token.id(), lines, bytes);
        throw retry(
            HostAgentReasons.LOG_HOST_RATE,
            "More log lines or bytes per second than a host's budget",
            BUDGET_RETRY);
      }
      taken.add(Map.entry(key, new long[] {e.getValue().records, hostBytes}));
    }
    IpMode mode = ipMode.get();
    for (Map.Entry<String, HostPart> e : byHost.entrySet()) {
      String host = e.getKey();
      HostPart part = e.getValue();
      rate.record(token.id() + "/" + host, nowMs);
      Admission claim = tracker.claim(host, token.id());
      if (claim != Admission.ACCEPTED) {
        rejected += refuse(claim, host, token, part.records, why);
        continue;
      }
      List<List<KeyValue>> attributes = new ArrayList<>(part.resources.size());
      for (ResourceLogs rl : part.resources) {
        attributes.add(rl.getResource().getAttributesList());
      }
      HostIntake.Description d = HostIntake.describeAttributes(attributes);
      long entityId = entities.resolve(host, d.env(), d.tags(), d.ec2InstanceId(), now);
      Admission admission = tracker.admit(entityId, host, token.id());
      if (admission != Admission.ACCEPTED) {
        rejected += refuse(admission, host, token, part.records, why);
        continue;
      }
      // the settings markers of the log pipeline (ADR-0011 C-342): a host that only sends logs
      // still shows which settings it runs
      HostPipelines.Settings settings = HostPipelines.settingsOf(attributes);
      if (settings != null) {
        tracker.settingsReported(entityId, host, settings.version(), settings.mode());
      }
      HostLogConverter.Converted c =
          HostLogConverter.convert(entityId, part.resources, mode, nowMs, nginx);
      if (c.empty() > 0) {
        metrics.dropped("host_log_empty", c.empty());
      }
      if (!c.lines().isEmpty()) {
        String env = d.env() == null ? "" : d.env();
        LogIntake.Result result =
            logs.accept(LogOrigin.host(INTAKE, entityId, env, mode, nowMs), c.lines());
        if (result.dropped() > 0) {
          // the queue filled between hasRoom and accept (another intake); counted by the log
          // component as well (argos_logs_dropped_total)
          metrics.dropped("host_log_intake", result.dropped());
        }
      }
    }
    return response(rejected, why);
  }

  private long refuse(
      Admission verdict, String host, StoredHostToken token, int records, Set<String> why) {
    String reason = Objects.requireNonNull(verdict.reason());
    metrics.rejected(reason);
    switch (verdict) {
      case BOUND_TO_OTHER_TOKEN -> {
        why.add("the host is bound to another host token");
        String peer = Objects.requireNonNullElse(CollectorCalls.PEER.get(), "unknown");
        audit.bindingRefused(
            host, token.prefix(), token.id(), tracker.boundToken(host).orElse(null), peer);
      }
      case NEW_HOSTS ->
          why.add("more than " + newHostsPerMinute + " new hosts per minute for one host token");
      case TOKEN_HOSTS -> why.add("more than " + maxHostsPerToken + " hosts for one host token");
      default ->
          why.add("more than " + HostAgentTracker.MAX_HOSTS + " host agent hosts on the server");
    }
    return records;
  }

  private static ExportLogsServiceResponse response(long rejected, Set<String> why) {
    ExportLogsServiceResponse.Builder out = ExportLogsServiceResponse.newBuilder();
    if (rejected > 0 || !why.isEmpty()) {
      out.setPartialSuccess(
          ExportLogsPartialSuccess.newBuilder()
              .setRejectedLogRecords(rejected)
              .setErrorMessage("Rejected by the Argos server: " + String.join("; ", why)));
    }
    return out.build();
  }

  private void warn(RuntimeException e) {
    long now = System.nanoTime();
    long last = lastWarn.get();
    if ((last == 0 || now - last >= WARN_INTERVAL_NANOS) && lastWarn.compareAndSet(last, now)) {
      LOG.warn("Host agent logs could not be processed: {}", e.getClass().getSimpleName(), e);
    }
  }
}
