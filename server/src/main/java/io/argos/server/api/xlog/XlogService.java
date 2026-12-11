/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.xlog;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.events.EventService;
import io.argos.server.api.events.Outages;
import io.argos.server.api.jdbc.JdbcIssueKinds;
import io.argos.server.api.query.QueryLimits;
import io.argos.server.api.query.QuerySources;
import io.argos.server.api.query.ResponseEnvelope;
import io.argos.server.api.query.Source;
import io.argos.server.api.query.UntrustedStrings;
import io.argos.server.api.transactions.Ids;
import io.argos.server.api.transactions.RemoteIps;
import io.argos.server.config.ArgosProperties;
import io.argos.server.storage.query.DictionaryNames;
import io.argos.server.storage.query.DictionaryNames.Kind;
import io.argos.server.storage.query.QueryExecutor;
import io.argos.server.storage.query.QueryOptions;
import io.argos.server.storage.query.QueryParams;
import io.argos.server.storage.query.QueryRow;
import io.argos.server.storage.query.lookup.AppDirectory;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.springframework.stereotype.Component;

/**
 * The XLog queries (14 §4.5, 13 §6.3 (3), A-5, DSN-14-08).
 *
 * <p>Points: the total of the range and filters is counted first ({@code meta.total}); with more
 * than {@code limit} points the deterministic rule {@code error OR elapsed_ms >= slow OR
 * cityHash64(tx_id) % N = 0}, {@code N = ceil(total / limit)}, keeps every error and slow point and
 * about one in N of the others ({@code meta.sampling}); the same request returns the same points.
 * The SQL's exact {@code LIMIT limit} (ADR-0007 C-64) keeps the errors and slow points first and
 * the sampled others in hash order, so an overflow of sampled points drops sampled others evenly
 * over the range, never errors, slow points or the newest points; only more errors and slow points
 * than {@code limit} drop some of them. {@code meta.truncated} (14 §2.5 "cut by the row limit") is
 * true whenever points that satisfy the rule were left out by the limit, sampled others included:
 * the points query counts up to {@code limit + 1} of them before its exact {@code LIMIT}. The slow
 * threshold is the application's {@code slow_threshold_ms}.
 *
 * <p>{@code meta.outages} (D-18) are the collection outages of the range and of the filtered
 * instances, from {@link EventService#outages} like the dashboard's, so that an empty span is not
 * read as "no traffic". Their source is the instance state events of the server's instance state
 * machine and the server's stop and start events; a range before those events were recorded has no
 * outages.
 */
@Component
public class XlogService {

  /** Largest {@code limit} (14 §4.5). */
  public static final int MAX_LIMIT = 100_000;

  /** Groups per dimension of the summary (14 §4.5: top 10). */
  static final int TOP = 10;

  /**
   * Most transactions of a summary whose percentiles are exact (nearest rank, {@code
   * quantilesExact}: 4 bytes a transaction in ClickHouse memory); above it t-digest estimates
   * (ADR-0010 C-270).
   */
  public static final long EXACT_PERCENTILE_ROWS = 2_000_000L;

  private static final long UINT32_MAX = 0xFFFF_FFFFL;

  private final QueryExecutor executor;
  private final DictionaryNames names;
  private final AppDirectory directory;
  private final QuerySources sources;
  private final EventService events;

  public XlogService(
      QueryExecutor executor,
      DictionaryNames names,
      AppDirectory directory,
      QuerySources sources,
      EventService events,
      ArgosProperties properties) {
    this.executor = executor;
    this.names = names;
    this.directory = directory;
    this.sources = sources;
    this.events = events;
  }

  /**
   * The validated filters of an XLog request.
   *
   * @param app the application
   * @param from range start
   * @param to range end (exclusive)
   * @param kind kind filter
   * @param services service keys
   * @param instances instances
   * @param error error filter, null for both
   * @param minMs elapsed at least
   * @param maxMs elapsed at most
   * @param jdbcMask the {@code xlog.jdbc_issues} bits of the filter {@code jdbc_issue} (ADR-0011
   *     C-310), 0 for none
   */
  public record Filter(
      AppDirectory.AppInfo app,
      Instant from,
      Instant to,
      QueryLimits.TxKind kind,
      List<Long> services,
      List<Integer> instances,
      Boolean error,
      long minMs,
      long maxMs,
      int jdbcMask,
      YRange y) {

    /** This filter with the Y-axis rectangle {@code range} (ADR-0011 C-331 (6)). */
    public Filter withY(YRange range) {
      return new Filter(
          app, from, to, kind, services, instances, error, minMs, maxMs, jdbcMask, range);
    }

    QueryParams params() {
      return y.apply(params0());
    }

    private QueryParams params0() {
      return QueryParams.create()
          .uint32("app", app.appId())
          .dateTime64("from", from)
          .dateTime64("to", to)
          .stringArray("kinds", kind.storedValues())
          .uint64Array("services", services)
          .int64Array("instances", instances.stream().mapToLong(Integer::longValue).toArray())
          .int64("error", error == null ? -1 : (error ? 1 : 0))
          .int64("min_ms", minMs)
          .int64("max_ms", maxMs)
          .int64("slow_ms", app.slowThresholdMs())
          .int64("jdbc_mask", jdbcMask);
    }
  }

  /**
   * Validates the common XLog parameters (14 §2.3, §7.2).
   *
   * @throws ApiException 404 for an unknown application, 400 for invalid values
   */
  public Filter filter(
      int appId,
      String from,
      String to,
      String kind,
      List<String> services,
      List<Integer> instances,
      Boolean error,
      Long minMs,
      Long maxMs,
      String jdbcIssue) {
    AppDirectory.AppInfo app = appId <= 0 ? null : directory.app(appId).orElse(null);
    if (app == null) {
      throw new ApiException(ErrorCode.NOT_FOUND).detail("appId", "unknown");
    }
    Instant f = QueryLimits.time("from", from);
    Instant t = QueryLimits.time("to", to);
    QueryLimits.range(f, t, QueryLimits.RAW_RANGE_MAX);
    List<Long> serviceKeys =
        Ids.parseUnsigned(
            "service", QueryLimits.array("service", services, QueryLimits.MAX_ARRAY_VALUES));
    List<Integer> instanceIds =
        QueryLimits.array("instance", instances, QueryLimits.MAX_ARRAY_VALUES);
    for (Integer i : instanceIds) {
      if (i == null || i < 0) {
        throw new ApiException(ErrorCode.FILTER_INVALID).detail("instance", "invalid_value");
      }
    }
    long min = bound("min_ms", minMs, 0);
    long max = bound("max_ms", maxMs, UINT32_MAX);
    if (min > max) {
      throw new ApiException(ErrorCode.FILTER_INVALID).detail("max_ms", "below_min_ms");
    }
    int jdbcMask = JdbcIssueKinds.mask(jdbcIssue);
    return new Filter(
        app,
        f,
        t,
        QueryLimits.kind(kind),
        serviceKeys,
        instanceIds,
        error,
        min,
        max,
        jdbcMask,
        YRange.NONE);
  }

  /**
   * The points of {@code filter}, at most {@code limit}, in an envelope. {@code meta.truncated} (14
   * §2.5) is true when more points satisfy the sampling rule than {@code limit}, so that some of
   * them were left out: the points query counts up to {@code limit + 1} of them before its exact
   * {@code LIMIT limit} ({@code matched}).
   */
  public ResponseEnvelope<XlogPoints> points(Filter filter, int limit) {
    return points(filter, limit, Set.of());
  }

  /**
   * As {@link #points(Filter, int)}, with the Y-axis columns of {@code fields} added to every point
   * (ADR-0011 C-331 (2); template {@code xlog/points_fields}, the same statement with the stored
   * columns, used only when {@code fields} is not empty).
   */
  public ResponseEnvelope<XlogPoints> points(Filter filter, int limit, Set<XlogFields> fields) {
    long total =
        executor
            .query("xlog/count", filter.params(), QueryOptions.defaults())
            .single()
            .getLong("total");
    long n = total <= limit ? 1 : (total + limit - 1) / limit;
    int slow = filter.app().slowThresholdMs();
    Columns c = new Columns((int) Math.min(total, limit), fields);
    Set<Long> services = new LinkedHashSet<>();
    Set<Integer> instances = new LinkedHashSet<>();
    long[] matched = {0};
    executor.forEach(
        executor.queries().get(fields.isEmpty() ? "xlog/points" : "xlog/points_fields"),
        filter.params().uint64("n", n).uint32("limit", limit).uint32("probe", limit + 1),
        // The innermost query reads limit + 1 rows (probe); the result has at most limit.
        QueryOptions.defaults().withMaxResultRows(limit + 1L),
        row -> {
          matched[0] = Math.max(matched[0], row.getLong("matched"));
          if (c.size >= limit) {
            return;
          }
          long e = row.getLong("elapsed_ms");
          boolean err = row.getBoolean("error");
          long service = row.getLong("service_id");
          int inst = (int) row.getLong("instance_id");
          c.add(
              row.getLong("tx_id"),
              row.getLong("ts_ms"),
              e,
              err ? 2 : (e >= slow ? 1 : 0),
              inst,
              service,
              (int) row.getLong("kind_n"),
              row);
          services.add(service);
          instances.add(inst);
        });
    int shown = c.size;
    XlogPoints points = c.toPoints(dictionary(filter.app().appId(), services, instances));
    boolean sampled = n > 1;
    Outages.Spans spans = spans(filter);
    return ResponseEnvelope.builder(points)
        .range(filter.from(), filter.to())
        .source(Source.RAW)
        .truncated(matched[0] > limit)
        .counts(shown, total)
        .sampling(sampled, "error OR slow OR cityHash64(tx_id) % " + n + " = 0")
        .retentionExceeded(filter.from().isBefore(sources.now().minus(sources.xlogRetention())))
        .slowThresholdMs(slow)
        .outages(outages(spans))
        .pauses(pauses(spans))
        .build();
  }

  /** The collection outages of {@code spans} (D-18, 14 §4.5). */
  static List<ResponseEnvelope.Outage> outages(Outages.Spans spans) {
    List<ResponseEnvelope.Outage> out = new ArrayList<>();
    for (Outages.Outage o : spans.outages()) {
      out.add(new ResponseEnvelope.Outage(o.from(), o.to(), o.reason()));
    }
    return out;
  }

  /** The BUSY periods of {@code spans} (ADR-0011 C-321). */
  static List<ResponseEnvelope.Pause> pauses(Outages.Spans spans) {
    List<ResponseEnvelope.Pause> out = new ArrayList<>();
    for (Outages.Pause p : spans.pauses()) {
      out.add(
          new ResponseEnvelope.Pause(p.instanceId(), p.from(), p.to(), p.cause(), p.maxPauseMs()));
    }
    return out;
  }

  /** The collection outages and pauses of the range and the filtered instances. */
  Outages.Spans spans(Filter filter) {
    return events.spans(
        filter.app().appId(), filter.from(), filter.to(), new HashSet<>(filter.instances()));
  }

  /** The collection outages of the range and the filtered instances (D-18, 14 §4.5). */
  List<ResponseEnvelope.Outage> outages(Filter filter) {
    return outages(spans(filter));
  }

  /** The summary of a dragged rectangle. */
  public ResponseEnvelope<XlogSummary> summary(Filter filter) {
    int appId = filter.app().appId();
    long total =
        executor
            .query("xlog/count", filter.params(), QueryOptions.defaults())
            .single()
            .getLong("total");
    List<QueryRow> byService = group(filter, "service_id", false);
    List<QueryRow> byInstance = group(filter, "instance_id", false);
    List<QueryRow> byClass = group(filter, "error_class_id", true);
    List<QueryRow> byStatus = group(filter, "http_status", false);
    Map<Long, String> serviceNames =
        names.names(appId, Kind.SERVICE, byService.stream().map(r -> r.getLong("k")).toList());
    Map<Long, String> classNames =
        names.names(appId, Kind.CLASS, byClass.stream().map(r -> r.getLong("k")).toList());
    Map<Integer, AppDirectory.InstanceInfo> instanceInfo =
        directory.instances(byInstance.stream().map(r -> (int) r.getLong("k")).toList());
    List<XlogSummary.ServiceGroup> services = new ArrayList<>();
    for (QueryRow r : byService) {
      long k = r.getLong("k");
      services.add(
          new XlogSummary.ServiceGroup(
              Ids.keyOrNull(k),
              name(serviceNames.get(k)),
              r.getLong("c"),
              avg(r),
              r.getLong("max_ms"),
              r.getLong("errors")));
    }
    List<XlogSummary.InstanceGroup> instances = new ArrayList<>();
    for (QueryRow r : byInstance) {
      int k = (int) r.getLong("k");
      AppDirectory.InstanceInfo info = instanceInfo.get(k);
      instances.add(
          new XlogSummary.InstanceGroup(
              k,
              info == null ? null : name(info.name()),
              r.getLong("c"),
              avg(r),
              r.getLong("max_ms"),
              r.getLong("errors")));
    }
    List<XlogSummary.ErrorClassGroup> classes = new ArrayList<>();
    for (QueryRow r : byClass) {
      long k = r.getLong("k");
      classes.add(
          new XlogSummary.ErrorClassGroup(
              Ids.keyOrNull(k), k == 0 ? null : name(classNames.get(k)), r.getLong("c")));
    }
    List<XlogSummary.StatusGroup> statuses = new ArrayList<>();
    for (QueryRow r : byStatus) {
      statuses.add(
          new XlogSummary.StatusGroup((int) r.getLong("k"), r.getLong("c"), r.getLong("errors")));
    }
    Long p50 = null;
    Long p95 = null;
    boolean estimated = total > EXACT_PERCENTILE_ROWS;
    if (total > 0) {
      QueryParams params = filter.params();
      String template = "xlog/summary_percentiles_estimated";
      if (!estimated) {
        params =
            params
                .float64("l50", nearestRankLevel(50, total))
                .float64("l95", nearestRankLevel(95, total));
        template = "xlog/summary_percentiles";
      }
      double[] q =
          executor.query(template, params, QueryOptions.defaults()).single().getDoubleArray("q");
      p50 = percentile(q, 0);
      p95 = percentile(q, 1);
    }
    return ResponseEnvelope.builder(
            new XlogSummary(total, services, instances, classes, statuses, p50, p95, estimated))
        .range(filter.from(), filter.to())
        .source(Source.RAW)
        .truncated(false)
        .retentionExceeded(filter.from().isBefore(sources.now().minus(sources.xlogRetention())))
        .build();
  }

  /** Default groups of {@code GET .../xlog/groups} (ADR-0011 C-331 (3)). */
  public static final int GROUPS_DEFAULT_LIMIT = 50;

  /** Most groups of {@code GET .../xlog/groups}. */
  public static final int GROUPS_MAX_LIMIT = 200;

  /** The dimensions of {@code group_by} (ADR-0011 C-331 (3)). */
  public enum GroupBy {
    /** By service. */
    SERVICE,
    /** By instance. */
    INSTANCE,
    /** By stored user id (plain or hashed applications only). */
    USER,
    /** By stored client address (mode {@code full} only). */
    IP,
    /** By trace id. */
    TRACE,
    /** By exception class (failed transactions). */
    ERROR,
    /** By HTTP status. */
    STATUS;

    /** The parameter value. */
    public String wire() {
      return name().toLowerCase(Locale.ROOT);
    }

    /**
     * The dimension of a parameter value.
     *
     * @throws ApiException 400 {@code invalid_request} ({@code group_by/missing} or {@code
     *     group_by/unsupported_value})
     */
    public static GroupBy parse(String value) {
      if (value == null || value.isBlank()) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail("group_by", "missing");
      }
      for (GroupBy g : values()) {
        if (g.wire().equals(value.strip().toLowerCase(Locale.ROOT))) {
          return g;
        }
      }
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("group_by", "unsupported_value");
    }
  }

  /**
   * The groups of the XLog filters and a Y-axis rectangle (14 §4.5 {@code GET .../xlog/groups},
   * ADR-0011 C-331 (3)), {@code count} descending, at most {@code limit}. {@code user} and {@code
   * ip} group the stored values only, and only when instances of the application record them
   * ({@code user_id_mode} plain or hashed; {@code ip_mode} full): otherwise 400 {@code
   * group_by/not_collected} (SEC-138: nothing is derived from masked or hashed values).
   *
   * @param y the bounded column (null: {@code elapsed_ms})
   * @param yMin the column at least (null: 0, which leaves out an unmeasured CPU time of -1)
   * @param yMax the column at most (null: no bound)
   * @throws ApiException 400 for an unknown {@code group_by} or {@code y}, a dimension the
   *     application does not collect, or bounds out of order
   */
  public ResponseEnvelope<XlogGroups> groups(
      Filter filter, GroupBy groupBy, String y, Long yMin, Long yMax, int limit) {
    Filter rect = filter.withY(YRange.parse(y, yMin, yMax));
    int appId = filter.app().appId();
    if (groupBy == GroupBy.USER || groupBy == GroupBy.IP) {
      requireCollected(appId, groupBy);
    }
    QueryParams params = rect.params().uint32("top", limit);
    String template =
        switch (groupBy) {
          case USER -> "xlog/groups.user";
          case IP -> "xlog/groups.ip";
          case TRACE -> "xlog/groups.trace";
          default -> "xlog/groups";
        };
    if (template.equals("xlog/groups")) {
      params =
          params
              .identifier(
                  "dim",
                  switch (groupBy) {
                    case SERVICE -> "service_id";
                    case INSTANCE -> "instance_id";
                    case ERROR -> "error_class_id";
                    default -> "http_status";
                  })
              .int64("errors_only", groupBy == GroupBy.ERROR ? 1 : 0);
    }
    List<QueryRow> rows =
        executor.query(template, params, QueryOptions.defaults().withMaxResultRows(limit)).rows();
    long total = rows.isEmpty() ? 0 : rows.get(0).getLong("groups");
    Map<String, String> labels = labels(appId, groupBy, rows);
    List<XlogGroups.Group> groups = new ArrayList<>(rows.size());
    for (QueryRow r : rows) {
      String raw = r.getString("k");
      String key = groupBy == GroupBy.IP ? RemoteIps.display(raw) : raw;
      groups.add(
          new XlogGroups.Group(
              key == null ? raw : key,
              labels.get(raw),
              r.getLong("c"),
              r.getLong("errors"),
              avg(r),
              r.getLong("max_ms"),
              r.getLong("sum_ms")));
    }
    boolean truncated = total > limit;
    return ResponseEnvelope.builder(new XlogGroups(groups, total, truncated))
        .range(filter.from(), filter.to())
        .source(Source.RAW)
        .truncated(truncated)
        .counts(groups.size(), total)
        .retentionExceeded(filter.from().isBefore(sources.now().minus(sources.xlogRetention())))
        .slowThresholdMs(filter.app().slowThresholdMs())
        .build();
  }

  /** 400 {@code group_by/not_collected} unless an instance of the application records the value. */
  private void requireCollected(int appId, GroupBy groupBy) {
    boolean collected = false;
    for (AppDirectory.InstanceInfo i : directory.instancesOfApp(appId).values()) {
      if (groupBy == GroupBy.USER
          ? "plain".equals(i.userIdMode()) || "hashed".equals(i.userIdMode())
          : "full".equals(i.ipMode())) {
        collected = true;
        break;
      }
    }
    if (!collected) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("group_by", "not_collected");
    }
  }

  /** The names of service, instance and exception class keys, by the key text of the rows. */
  private Map<String, String> labels(int appId, GroupBy groupBy, List<QueryRow> rows) {
    Map<String, String> out = new HashMap<>();
    switch (groupBy) {
      case SERVICE, ERROR -> {
        List<Long> keys = new ArrayList<>();
        for (QueryRow r : rows) {
          long k = Long.parseUnsignedLong(r.getString("k"));
          if (k != 0) {
            keys.add(k);
          }
        }
        names
            .names(appId, groupBy == GroupBy.SERVICE ? Kind.SERVICE : Kind.CLASS, keys)
            .forEach((k, v) -> out.put(Long.toUnsignedString(k), name(v)));
      }
      case INSTANCE -> {
        List<Integer> ids = new ArrayList<>();
        for (QueryRow r : rows) {
          ids.add(Integer.parseInt(r.getString("k")));
        }
        directory.instances(ids).forEach((k, v) -> out.put(Integer.toString(k), name(v.name())));
      }
      default -> {}
    }
    return out;
  }

  private List<QueryRow> group(Filter filter, String dimension, boolean errorsOnly) {
    return executor
        .query(
            "xlog/summary_group",
            filter
                .params()
                .identifier("dim", dimension)
                .int64("errors_only", errorsOnly ? 1 : 0)
                .uint32("top", TOP),
            QueryOptions.defaults().withMaxResultRows(TOP))
        .rows();
  }

  private XlogPoints.Dictionary dictionary(int appId, Set<Long> services, Set<Integer> instances) {
    Map<String, String> serviceNames = new TreeMap<>();
    names
        .names(appId, Kind.SERVICE, services)
        .forEach((k, v) -> serviceNames.put(Ids.text(k), name(v)));
    Map<String, String> instanceNames = new TreeMap<>();
    directory
        .instances(instances)
        .forEach((k, v) -> instanceNames.put(Integer.toString(k), name(v.name())));
    return new XlogPoints.Dictionary(serviceNames, instanceNames);
  }

  /**
   * The {@code quantileExact} level that selects the nearest-rank value: index {@code ceil(percent
   * * n / 100) - 1} of the sorted values, as {@code floor(level * n)}. The rank is integer
   * arithmetic (no rounding of 0.95 * n); the level keeps half a rank of margin.
   */
  static double nearestRankLevel(int percent, long n) {
    long rank = Math.max(1, (percent * n + 99) / 100);
    return (rank - 0.5) / n;
  }

  private static Long percentile(double[] q, int index) {
    if (q == null || q.length <= index || !Double.isFinite(q[index])) {
      return null;
    }
    return Math.round(q[index]);
  }

  private static double avg(QueryRow r) {
    Double d = r.getDoubleOrNull("avg_ms");
    return d == null ? 0 : d;
  }

  private static String name(String raw) {
    return raw == null ? null : UntrustedStrings.name(raw).value();
  }

  private static long bound(String field, Long value, long fallback) {
    if (value == null) {
      return fallback;
    }
    if (value < 0 || value > UINT32_MAX) {
      throw new ApiException(ErrorCode.FILTER_INVALID).detail(field, "out_of_range");
    }
    return value;
  }

  /** Growing primitive columns of the points (100,000 points without boxing). */
  private static final class Columns {

    private final List<String> txIds;
    private final List<String> serviceIds;
    private long[] ts;
    private long[] elapsed;
    private int[] status;
    private long[] instance;
    private int[] kind;
    private final XlogFields[] fields;
    private final int[][] extra;
    private int size;

    Columns(int expected, Set<XlogFields> fields) {
      int capacity = Math.max(16, expected);
      this.fields = fields.toArray(new XlogFields[0]);
      this.extra = new int[this.fields.length][capacity];
      txIds = new ArrayList<>(capacity);
      serviceIds = new ArrayList<>(capacity);
      ts = new long[capacity];
      elapsed = new long[capacity];
      status = new int[capacity];
      instance = new long[capacity];
      kind = new int[capacity];
    }

    void add(long txId, long t, long e, int s, int i, long service, int k, QueryRow row) {
      if (size == ts.length) {
        int grown = size * 2;
        ts = Arrays.copyOf(ts, grown);
        elapsed = Arrays.copyOf(elapsed, grown);
        status = Arrays.copyOf(status, grown);
        instance = Arrays.copyOf(instance, grown);
        kind = Arrays.copyOf(kind, grown);
        for (int f = 0; f < extra.length; f++) {
          extra[f] = Arrays.copyOf(extra[f], grown);
        }
      }
      for (int f = 0; f < fields.length; f++) {
        extra[f][size] = (int) row.getLong(fields[f].wire());
      }
      txIds.add(Ids.text(txId));
      serviceIds.add(Ids.text(service));
      ts[size] = t;
      elapsed[size] = e;
      status[size] = s;
      instance[size] = i;
      kind[size] = k;
      size++;
    }

    XlogPoints toPoints(XlogPoints.Dictionary dictionary) {
      Map<XlogFields, int[]> columns = new EnumMap<>(XlogFields.class);
      for (int f = 0; f < fields.length; f++) {
        columns.put(fields[f], Arrays.copyOf(extra[f], size));
      }
      return new XlogPoints(
          txIds,
          Arrays.copyOf(ts, size),
          Arrays.copyOf(elapsed, size),
          Arrays.copyOf(status, size),
          Arrays.copyOf(instance, size),
          serviceIds,
          Arrays.copyOf(kind, size),
          columns,
          dictionary);
    }
  }
}
