/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.hosts;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.Envelope;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.api.openapi.ArgosSource;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.argos.server.api.query.QueryLimits;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.entity.EntityCatalog;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityView;
import io.argos.server.metricstore.api.Aggregation;
import io.argos.server.metricstore.api.MetricQuery;
import io.argos.server.metricstore.api.MetricQueryResult;
import io.argos.server.metricstore.api.MetricQueryService;
import io.argos.server.storage.query.QueryExecutor;
import io.argos.server.storage.query.QueryOptions;
import io.argos.server.storage.query.QueryParams;
import io.argos.server.storage.query.QueryResult;
import io.argos.server.storage.query.QueryRow;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * What the host agent's top, check and self pipelines report of a host (docs/27 section 3.3.12,
 * ADR-0011 C-343): the top processes at a time ({@code host_processes}), the local HTTP checks and
 * the agent's own health (metric store). Same visibility as the host: a host the caller cannot see
 * is 404.
 */
@RestController
@RequiresRole(Role.VIEWER)
public class HostAgentDataController {

  private static final Logger LOG = LoggerFactory.getLogger(HostAgentDataController.class);

  /** A process snapshot is looked for this long before {@code at}. */
  public static final Duration SNAPSHOT_LOOKBACK = Duration.ofMinutes(2);

  /** Rows of one snapshot at most: the top 50 by CPU and the top 50 by memory. */
  public static final int MAX_PROCESSES = 100;

  /** The window of a check's state history ({@code since}). */
  public static final Duration CHECK_WINDOW = Duration.ofHours(12);

  /** A check without a value for this long is stale (the agent stopped running it). */
  public static final Duration CHECK_STALE = Duration.ofMinutes(3);

  /** Checks of one host at most (the agent's 20). */
  public static final int MAX_CHECKS = 20;

  private static final Duration LATEST = Duration.ofMinutes(5);
  private static final int TIMEOUT_SECONDS = 10;
  private static final long WARN_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(1);
  private static final AtomicLong LAST_WARN = new AtomicLong();

  private final EntityCatalog catalog;
  private final ObjectProvider<MetricQueryService> metrics;
  private final QueryExecutor executor;
  private final Clock clock;

  public HostAgentDataController(
      EntityCatalog catalog,
      ObjectProvider<MetricQueryService> metrics,
      QueryExecutor executor,
      Clock clock) {
    this.catalog = catalog;
    this.metrics = metrics;
    this.executor = executor;
    this.clock = clock;
  }

  // --- DTOs ------------------------------------------------------------------------------------

  /** One executable name of a process snapshot. */
  public record HostProcess(
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description =
                  "The executable name (never a pid, command line or owner); the processes of one"
                      + " name are added up")
          @ArgosUntrusted
          String name,
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "Processes of this name")
          int processes,
      @Schema(
              description =
                  "CPU of the processes in percent of one core (over 100 on several cores); null"
                      + " when the agent could not read it")
          @JsonProperty("cpu_percent")
          @Nullable Double cpuPercent,
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "Resident memory in bytes")
          @JsonProperty("rss_bytes")
          long rssBytes) {}

  /** The top processes of a host at a time. */
  public record HostProcesses(
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("entity_id") String entityId,
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "The time asked for") Instant at,
      @Schema(
              description =
                  "The scrape shown: the newest at or before at within 2 minutes; null when there"
                      + " is none (the host sends no top processes, or at is outside the 8 days"
                      + " kept)")
          @JsonProperty("snapshot_at")
          @Nullable Instant snapshotAt,
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "cpu or memory") String sort,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description =
                  "The names of the scrape: the top n by CPU and the top n by memory, n the host's"
                      + " --top-processes")
          List<HostProcess> processes) {}

  /** One local HTTP check of a host. */
  public record HostHttpCheck(
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "The check name") @ArgosUntrusted
          String name,
      @Schema(description = "Whether the last response had status 100 to 399; null without a value")
          @Nullable Boolean up,
      @Schema(description = "The last status code, 0 when there was no response")
          @Nullable Integer status,
      @Schema(description = "How long the last request took") @JsonProperty("duration_ms")
          @Nullable Double durationMs,
      @Schema(description = "The start of the newest minute with a value") @JsonProperty("last_at")
          @Nullable Instant lastAt,
      @Schema(
              description =
                  "The first minute of the current state (up or down) within the last 12 hours:"
                      + " the last change, or the check's first value when it is newer")
          @Nullable Instant since,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description =
                  "The state held for the whole 12 hours (values from the window start, no"
                      + " change): since is the window start")
          @JsonProperty("since_window_start")
          boolean sinceWindowStart,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description = "No value for 3 minutes: the agent stopped running the check")
          boolean stale) {}

  /** The local HTTP checks of a host. */
  public record HostHttpChecks(
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("entity_id") String entityId,
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "By name")
          List<HostHttpCheck> checks) {}

  /** One sending queue of the host agent. */
  public record HostAgentQueue(
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "The collector's exporter name")
          @ArgosUntrusted
          String exporter,
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "metrics, logs or traces")
          String signal,
      @Schema(description = "Items (bytes for the log queue) waiting") @Nullable Double size,
      @Schema(description = "The queue's capacity in the same unit") @Nullable Double capacity,
      @Schema(description = "size / capacity in percent") @Nullable Double percent) {}

  /** The host agent's own health. */
  public record HostAgentHealth(
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("entity_id") String entityId,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description = "Whether the agent sent its own telemetry in the last 5 minutes")
          boolean reporting,
      @Schema(requiredMode = RequiredMode.REQUIRED) List<HostAgentQueue> queues,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description = "Items the agent gave up sending in the last hour, by signal")
          @JsonProperty("send_failed_1h")
          Map<String, Double> sendFailed1h,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description = "Items its receivers refused in the last hour, by signal")
          @JsonProperty("refused_1h")
          Map<String, Double> refused1h,
      @Schema(description = "The agent's resident memory") @JsonProperty("memory_bytes")
          @Nullable Double memoryBytes,
      @Schema(description = "Seconds since the agent started") @JsonProperty("uptime_seconds")
          @Nullable Double uptimeSeconds) {}

  // --- endpoints -------------------------------------------------------------------------------

  /** The top processes of host {@code entityId} at {@code at}. */
  @GetMapping("/api/v1/hosts/{entityId}/processes")
  @Operation(
      operationId = "hosts_processes",
      summary = "The top processes of a host at a time",
      description =
          "The scrape of the host agent's top processes newest at or before at (default now)"
              + " within 2 minutes: per executable name the processes, CPU and resident memory,"
              + " sorted by cpu (default) or memory. Kept 8 days. 404 for a host the caller cannot"
              + " see.")
  @ArgosLimits(rangeMax = "2m", rowsMax = MAX_PROCESSES, timeoutS = TIMEOUT_SECONDS)
  @ArgosSource({"host_processes"})
  public Envelope<HostProcesses> processes(
      @PathVariable("entityId") String entityId,
      @RequestParam(value = "at", required = false) @Nullable String at,
      @RequestParam(value = "sort", required = false) @Nullable String sort) {
    long id = host(entityId).id();
    String order = sort == null || sort.isBlank() ? "cpu" : sort.strip().toLowerCase(Locale.ROOT);
    if (!order.equals("cpu") && !order.equals("memory")) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "sort is cpu or memory")
          .detail("sort", "invalid");
    }
    Instant a = QueryLimits.optionalTime("at", at);
    Instant when = (a == null ? clock.instant() : a).truncatedTo(ChronoUnit.MILLIS);
    QueryResult result =
        executor.query(
            "hosts/processes",
            QueryParams.create()
                .uint64("entity", id)
                .dateTime64("from", when.minus(SNAPSHOT_LOOKBACK))
                .dateTime64("at", when)
                .uint32("limit", MAX_PROCESSES),
            QueryOptions.defaults()
                .withTimeoutSeconds(TIMEOUT_SECONDS)
                .withMaxResultRows(MAX_PROCESSES));
    Instant snapshot = null;
    List<HostProcess> rows = new ArrayList<>();
    for (QueryRow r : result.rows()) {
      Instant ts = r.getInstant("ts");
      if (snapshot == null || ts.isAfter(snapshot)) {
        snapshot = ts;
      }
      double cpu = r.getDouble("cpu_percent");
      rows.add(
          new HostProcess(
              r.getString("name"),
              (int) Math.min(Integer.MAX_VALUE, r.getLong("processes")),
              Double.isFinite(cpu) ? round(cpu) : null,
              r.getLong("rss_bytes")));
    }
    rows.sort(order(order));
    return Envelope.of(new HostProcesses(EntityIds.format(id), when, snapshot, order, rows));
  }

  /** The local HTTP checks of host {@code entityId}. */
  @GetMapping("/api/v1/hosts/{entityId}/checks")
  @Operation(
      operationId = "hosts_checks",
      summary = "The local HTTP checks of a host",
      description =
          "Each check the host agent ran in the last 12 hours: up, the last status code (0 without"
              + " a response), the last duration, since when it is in its state, and whether it is"
              + " stale (no value for 3 minutes). 404 for a host the caller cannot see.")
  @ArgosLimits(rangeMax = "12h", rowsMax = MAX_CHECKS, timeoutS = TIMEOUT_SECONDS)
  @ArgosSource({"metric_point", "metric_point_1m", "postgres:metric_series"})
  public Envelope<HostHttpChecks> checks(@PathVariable("entityId") String entityId) {
    EntityView v = host(entityId);
    ArgosPrincipal principal = principal();
    Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
    String host = hostTag(v);
    Map<String, List<Double>> up = new TreeMap<>();
    List<Instant> grid = new ArrayList<>();
    // The current (partial) minute is a bucket too: 12 h of whole minutes plus it would be 721
    // one-minute buckets, over the store's 720.
    Instant windowStart =
        now.truncatedTo(ChronoUnit.MINUTES).minus(CHECK_WINDOW).plus(Duration.ofMinutes(1));
    MetricQueryResult history =
        query(principal, "host_http_check_up", host, List.of("check"), windowStart, now, false);
    if (history != null) {
      grid.addAll(history.timestamps());
      for (MetricQueryResult.Series s : history.series()) {
        String name = s.group().get("check");
        if (name != null && up.size() < MAX_CHECKS) {
          up.put(name, s.values());
        }
      }
    }
    Map<String, Double> status = latest(principal, "host_http_check_status", host, "check", now);
    Map<String, Double> duration =
        latest(principal, "host_http_check_duration_ms", host, "check", now);
    List<HostHttpCheck> out = new ArrayList<>();
    for (Map.Entry<String, List<Double>> e : up.entrySet()) {
      out.add(check(e.getKey(), e.getValue(), grid, status, duration, now));
    }
    return Envelope.of(new HostHttpChecks(EntityIds.format(v.id()), out));
  }

  /** The host agent's own health on host {@code entityId}. */
  @GetMapping("/api/v1/hosts/{entityId}/agent-health")
  @Operation(
      operationId = "hosts_agent_health",
      summary = "The host agent's own health",
      description =
          "From the agent's own telemetry: its sending queues (size, capacity, percent), the items"
              + " it gave up sending and its receivers refused in the last hour by signal, its"
              + " memory and uptime. reporting is false when the agent sent none in 5 minutes."
              + " 404 for a host the caller cannot see.")
  @ArgosLimits(rangeMax = "1h", rowsMax = 64, timeoutS = TIMEOUT_SECONDS)
  @ArgosSource({"metric_point", "metric_point_1m", "postgres:metric_series"})
  public Envelope<HostAgentHealth> agentHealth(@PathVariable("entityId") String entityId) {
    EntityView v = host(entityId);
    ArgosPrincipal principal = principal();
    Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
    String host = hostTag(v);
    Map<List<String>, Double[]> queues =
        new TreeMap<>(Comparator.comparing(k -> String.join("\u0000", k)));
    String[] gauges = {
      "host_agent_queue_size", "host_agent_queue_capacity", "host_agent_queue_percent"
    };
    for (int i = 0; i < gauges.length; i++) {
      MetricQueryResult r =
          query(
              principal,
              gauges[i],
              host,
              List.of("exporter", "signal"),
              now.truncatedTo(ChronoUnit.MINUTES).minus(LATEST),
              now,
              false);
      if (r == null) {
        continue;
      }
      for (MetricQueryResult.Series s : r.series()) {
        String exporter = s.group().get("exporter");
        String signal = s.group().get("signal");
        Double last = last(s.values());
        if (exporter == null || signal == null || last == null) {
          continue;
        }
        queues.computeIfAbsent(List.of(exporter, signal), k -> new Double[3])[i] = last;
      }
    }
    List<HostAgentQueue> queueViews = new ArrayList<>();
    for (Map.Entry<List<String>, Double[]> e : queues.entrySet()) {
      Double[] g = e.getValue();
      queueViews.add(
          new HostAgentQueue(
              e.getKey().get(0), e.getKey().get(1), g[0], g[1], g[2] == null ? null : round(g[2])));
    }
    Map<String, Double> failed = hourSum(principal, "host_agent_send_failed", host, now);
    Map<String, Double> refused = hourSum(principal, "host_agent_refused", host, now);
    Double memory = latestOne(principal, "host_agent_memory_bytes", host, now);
    Double uptime = latestOne(principal, "host_agent_uptime_seconds", host, now);
    boolean reporting = uptime != null || memory != null || !queueViews.isEmpty();
    return Envelope.of(
        new HostAgentHealth(
            EntityIds.format(v.id()), reporting, queueViews, failed, refused, memory, uptime));
  }

  // --- helpers ---------------------------------------------------------------------------------

  /**
   * One check's view from its up values per minute of the window.
   *
   * @param grid the minute starts of {@code values}
   */
  static HostHttpCheck check(
      String name,
      List<Double> values,
      List<Instant> grid,
      Map<String, Double> status,
      Map<String, Double> duration,
      Instant now) {
    int lastIndex = -1;
    for (int i = values.size() - 1; i >= 0; i--) {
      Double d = values.get(i);
      if (d != null && !d.isNaN()) {
        lastIndex = i;
        break;
      }
    }
    if (lastIndex < 0 || lastIndex >= grid.size()) {
      return new HostHttpCheck(name, null, null, null, null, null, false, true);
    }
    boolean up = values.get(lastIndex) >= 0.5;
    int first = lastIndex;
    boolean whole = true;
    for (int i = lastIndex - 1; i >= 0; i--) {
      Double d = values.get(i);
      if (d == null || d.isNaN()) {
        continue;
      }
      if ((d >= 0.5) != up) {
        whole = false;
        break;
      }
      first = i;
    }
    // Without a change the state held through the window only when the check had values from the
    // window start (a gap there up to the stale time is tolerated); a check whose first value came
    // later is new, and since is its first point.
    if (whole && grid.get(first).isAfter(grid.get(0).plus(CHECK_STALE))) {
      whole = false;
    }
    Instant lastAt = grid.get(lastIndex);
    Double code = status.get(name);
    Double ms = duration.get(name);
    return new HostHttpCheck(
        name,
        up,
        code == null ? null : (int) Math.round(code),
        ms == null ? null : round(ms),
        lastAt,
        whole ? grid.get(0) : grid.get(first),
        whole,
        lastAt.isBefore(now.minus(CHECK_STALE).truncatedTo(ChronoUnit.MINUTES)));
  }

  private static Comparator<HostProcess> order(String sort) {
    Comparator<HostProcess> byName = Comparator.comparing(HostProcess::name);
    if (sort.equals("memory")) {
      return Comparator.comparingLong(HostProcess::rssBytes).reversed().thenComparing(byName);
    }
    return Comparator.comparingDouble(
            (HostProcess p) -> p.cpuPercent() == null ? -1 : p.cpuPercent())
        .reversed()
        .thenComparing(byName);
  }

  private @Nullable MetricQueryResult query(
      ArgosPrincipal principal,
      String metric,
      String host,
      List<String> groupBy,
      Instant from,
      Instant to,
      boolean counter) {
    MetricQueryService q = metrics.getIfAvailable();
    if (q == null) {
      return null;
    }
    try {
      return q.query(
          new MetricQuery(
              metric,
              Map.of("host", List.of(host)),
              counter ? Aggregation.SUM : Aggregation.LAST,
              counter ? Aggregation.SUM : Aggregation.MAX,
              groupBy,
              from,
              to,
              Duration.ofMinutes(1)),
          principal);
    } catch (RuntimeException e) {
      warn(metric, e);
      return null;
    }
  }

  /** The newest value of each group of the last five minutes. */
  private Map<String, Double> latest(
      ArgosPrincipal principal, String metric, String host, String key, Instant now) {
    Map<String, Double> out = new LinkedHashMap<>();
    MetricQueryResult r =
        query(
            principal,
            metric,
            host,
            List.of(key),
            now.truncatedTo(ChronoUnit.MINUTES).minus(LATEST),
            now,
            false);
    if (r != null) {
      for (MetricQueryResult.Series s : r.series()) {
        String group = s.group().get(key);
        Double last = last(s.values());
        if (group != null && last != null) {
          out.put(group, last);
        }
      }
    }
    return out;
  }

  private @Nullable Double latestOne(
      ArgosPrincipal principal, String metric, String host, Instant now) {
    MetricQueryResult r =
        query(
            principal,
            metric,
            host,
            List.of(),
            now.truncatedTo(ChronoUnit.MINUTES).minus(LATEST),
            now,
            false);
    if (r == null || r.series().isEmpty()) {
      return null;
    }
    return last(r.series().get(0).values());
  }

  /** The sum of a counter over the last hour, by signal. */
  private Map<String, Double> hourSum(
      ArgosPrincipal principal, String metric, String host, Instant now) {
    Map<String, Double> out = new TreeMap<>();
    MetricQueryResult r =
        query(
            principal,
            metric,
            host,
            List.of("signal"),
            now.truncatedTo(ChronoUnit.MINUTES).minus(Duration.ofHours(1)),
            now,
            true);
    if (r != null) {
      for (MetricQueryResult.Series s : r.series()) {
        String signal = s.group().get("signal");
        if (signal == null) {
          continue;
        }
        double sum = 0;
        for (Double d : s.values()) {
          if (d != null && !d.isNaN()) {
            sum += d;
          }
        }
        out.put(signal, sum);
      }
    }
    return out;
  }

  private static @Nullable Double last(List<Double> values) {
    for (int i = values.size() - 1; i >= 0; i--) {
      Double d = values.get(i);
      if (d != null && !d.isNaN()) {
        return d;
      }
    }
    return null;
  }

  private static double round(double v) {
    return Math.round(v * 100.0) / 100.0;
  }

  /** The visible host entity of {@code entityId}, else 400 or 404. */
  private EntityView host(String entityId) {
    ArgosPrincipal principal = principal();
    long id;
    try {
      id = EntityIds.parse(entityId);
    } catch (IllegalArgumentException e) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("entityId", "invalid");
    }
    return catalog
        .find(id)
        .filter(v -> v.kind() == EntityKind.HOST && catalog.canSee(principal, id))
        .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
  }

  private static String hostTag(EntityView v) {
    return v.tags().getOrDefault("host", v.identityKey());
  }

  private static ArgosPrincipal principal() {
    return ArgosPrincipal.current().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
  }

  private static void warn(String metric, RuntimeException e) {
    long now = System.nanoTime();
    long last = LAST_WARN.get();
    if ((last == 0 || now - last >= WARN_INTERVAL_NANOS) && LAST_WARN.compareAndSet(last, now)) {
      LOG.warn(
          "A host agent figure query of {} failed; it is shown empty: {}",
          metric,
          e.getClass().getSimpleName());
    }
  }
}
