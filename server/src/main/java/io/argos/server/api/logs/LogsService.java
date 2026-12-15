/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.logs;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.query.CursorCodec;
import io.argos.server.api.query.QueryLimits;
import io.argos.server.api.query.QuerySources;
import io.argos.server.api.query.UntrustedStrings;
import io.argos.server.api.transactions.Ids;
import io.argos.server.auth.VisibleApps;
import io.argos.server.entity.EntityCatalog;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityView;
import io.argos.server.storage.query.QueryExecutor;
import io.argos.server.storage.query.QueryOptions;
import io.argos.server.storage.query.QueryParams;
import io.argos.server.storage.query.QueryRow;
import io.argos.server.storage.query.lookup.AppDirectory;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * The log queries of 14 §4.20 (ADR-0010 C-280 (7), ADR-0011 C-340) on the ClickHouse {@code logs}
 * table: the search with keyset paging, the CSV rows, the level histogram, the loggers of a range,
 * the lines of a trace, and the same search over every visible application and host with the filter
 * choices of a range. Every request value is a query parameter of a template in {@code sql/logs};
 * ranges up to 24 h; the text search is by token (hasToken, indexed) or by substring.
 *
 * <p>Scopes: an application search reads the lines of one application ({@code app_id}); the {@code
 * /logs} search reads the Java agent lines of the applications the caller may see and the host
 * agent lines ({@code app_id} 0) of the hosts the caller may see (the host entity's teams, ADR-0011
 * C-289), narrowed by the {@code app_id} and {@code host_entity_id} filters.
 */
@Component
public class LogsService {

  /** Largest page. */
  public static final int MAX_LIMIT = 500;

  /** Default page. */
  public static final int DEFAULT_LIMIT = 100;

  /** Words of the search text used in token mode (the template's {@code t0..t7}). */
  public static final int MAX_TOKENS = 8;

  /** Loggers listed at most. */
  public static final int MAX_LOGGERS = 200;

  /** Lines of one trace at most. */
  public static final int MAX_TRACE_LINES = 1_000;

  /** Buckets of the histogram at most. */
  static final int MAX_BUCKETS = 500;

  /** Bucket widths of the histogram, about 60 buckets over the range. */
  static final int[] STEPS = {10, 30, 60, 300, 600, 900, 1800, 3600};

  static final List<String> LEVELS = List.of("ERROR", "WARN", "INFO");

  /** The operation id, the scope of its cursors. */
  static final String OPERATION = "logs_search";

  /** The operation id of the search over applications and hosts. */
  static final String SCOPE_OPERATION = "logs_search_all";

  /** Sources filtered at most. */
  static final int MAX_SOURCES = 20;

  /** Combinations of source, host and file read for the facets. */
  static final int MAX_FACET_ROWS = 2_000;

  /** Sources, hosts and files listed by the facets at most. */
  static final int MAX_FACET_VALUES = 200;

  /** Hosts a scope names at most (beyond: every host the caller sees is checked one by one). */
  static final int MAX_SCOPE_HOSTS = 10_000;

  /** A source name: {@code java}, {@code file}, a {@code --log} name, nginx, journald. */
  static final Pattern SOURCE = Pattern.compile("[a-z][a-z0-9_.-]{0,31}");

  private static final Instant CURSOR_TOP = Instant.parse("2100-01-01T00:00:00Z");

  private final QueryExecutor executor;
  private final AppDirectory directory;
  private final CursorCodec cursors;
  private final QuerySources sources;
  private final ObjectProvider<EntityCatalog> catalog;

  public LogsService(
      QueryExecutor executor,
      AppDirectory directory,
      CursorCodec cursors,
      QuerySources sources,
      ObjectProvider<EntityCatalog> catalog) {
    this.executor = executor;
    this.directory = directory;
    this.cursors = cursors;
    this.sources = sources;
    this.catalog = catalog;
  }

  /**
   * What a caller may read with the {@code /logs} endpoints.
   *
   * @param apps the applications the caller may see
   * @param allHosts whether the caller sees every host
   * @param hosts the host entities the caller sees (when not {@code allHosts})
   * @param instancesOn the Java agent instances that run on a host ({@code runs_on}), instance id
   *     to application id (ADR-0011 C-345 (6))
   */
  public record Visible(
      VisibleApps apps, boolean allHosts, Set<Long> hosts, HostInstances instancesOn) {

    /** A caller's applications and hosts without the instances of hosts. */
    public Visible(VisibleApps apps, boolean allHosts, Set<Long> hosts) {
      this(apps, allHosts, hosts, HostInstances.NONE);
    }
  }

  /** The Java agent instances that run on a host. */
  @FunctionalInterface
  public interface HostInstances {

    /** No instances. */
    HostInstances NONE = host -> Map.of();

    /** The instances of {@code hostEntityId}: instance id to application id. */
    Map<Integer, Integer> of(long hostEntityId);
  }

  /** At most this many instances of the named hosts are read with their Java lines. */
  static final int MAX_HOST_INSTANCES = QueryLimits.MAX_ARRAY_VALUES;

  /**
   * The applications and hosts of one {@code /logs} request: the caller's, narrowed by the {@code
   * app_id} and {@code host_entity_id} filters, and the instances of the named hosts whose Java
   * lines the caller may read ({@code hostInstances}: they run on a named host, ADR-0011 C-345
   * (6)).
   */
  record Scope(
      boolean appsAll,
      Set<Integer> apps,
      boolean hostsAll,
      Set<Long> hosts,
      Set<Integer> hostInstances) {

    Scope(boolean appsAll, Set<Integer> apps, boolean hostsAll, Set<Long> hosts) {
      this(appsAll, apps, hostsAll, hosts, Set.of());
    }

    void into(QueryParams p) {
      p.uint32("apps_all", appsAll ? 1 : 0)
          .int64Array("apps", apps.stream().mapToLong(Integer::longValue).toArray())
          .uint32("hosts_all", hostsAll ? 1 : 0)
          .uint64Array("hosts", hosts)
          .int64Array(
              "host_instances", hostInstances.stream().mapToLong(Integer::longValue).toArray());
    }

    @Override
    public String toString() {
      return appsAll
          + "|"
          + new TreeSet<>(apps)
          + "|"
          + hostsAll
          + "|"
          + new TreeSet<>(hosts)
          + "|"
          + new TreeSet<>(hostInstances);
    }
  }

  /**
   * A validated search.
   *
   * @param appId application
   * @param from range start
   * @param to range end (exclusive)
   * @param limit page size
   * @param params the filter parameters (without cursor and limit)
   * @param filterNames the filters that are set (audit)
   * @param scope the cursor scope
   * @param cursor the decoded keyset values, or null for the first page
   * @param retentionExceeded part of the range is older than the logs retention
   */
  public record Plan(
      int appId,
      Instant from,
      Instant to,
      int limit,
      QueryParams params,
      List<String> filterNames,
      String scope,
      List<String> cursor,
      boolean retentionExceeded) {

    /** The template of {@code kind} for this plan's scope (one application, or the scope). */
    String template(String kind) {
      return appId > 0 ? "logs/" + kind : "logs/scope_" + kind;
    }
  }

  /**
   * One page.
   *
   * @param rows the rows
   * @param total lines matching the filters
   * @param nextCursor the cursor of the next page, null on the last page
   */
  public record Page(List<LogSearch.Row> rows, long total, String nextCursor) {}

  /**
   * Validates a request (14 §7.2 limits).
   *
   * @throws ApiException 400 for invalid input
   */
  public Plan plan(int appId, LogSearch.Request body, int maxLimit) {
    LogSearch.Filters f =
        body == null || body.filters() == null ? LogSearch.Filters.none() : body.filters();
    if (f.appId() != null && !f.appId().isEmpty()) {
      throw new ApiException(
              ErrorCode.FILTER_INVALID, "app_id is a filter of POST /logs/search, not of an app")
          .detail("app_id", "not_applicable");
    }
    if (f.hostEntityId() != null && !f.hostEntityId().isEmpty()) {
      throw new ApiException(
              ErrorCode.FILTER_INVALID,
              "host_entity_id is a filter of POST /logs/search, not of an app")
          .detail("host_entity_id", "not_applicable");
    }
    return plan(appId, null, body, maxLimit);
  }

  /**
   * Validates a request over applications and hosts (the {@code /logs} endpoints): the caller's
   * {@code visible} applications and hosts, narrowed by the {@code app_id} and {@code
   * host_entity_id} filters (a value the caller may not see selects nothing).
   *
   * @throws ApiException 400 for invalid input
   */
  public Plan plan(Visible visible, LogSearch.Request body, int maxLimit) {
    LogSearch.Filters f =
        body == null || body.filters() == null ? LogSearch.Filters.none() : body.filters();
    return plan(0, scope(visible, f), body, maxLimit);
  }

  /** The scope of a {@code /logs} request. */
  static Scope scope(Visible visible, LogSearch.Filters f) {
    List<Integer> appFilter = QueryLimits.array("app_id", f.appId(), QueryLimits.MAX_ARRAY_VALUES);
    Set<Integer> apps = new LinkedHashSet<>();
    for (Integer a : appFilter) {
      if (a == null || a <= 0) {
        throw new ApiException(ErrorCode.FILTER_INVALID).detail("app_id", "invalid_value");
      }
      if (visible.apps().contains(a)) {
        apps.add(a);
      }
    }
    List<String> hostFilter =
        QueryLimits.array("host_entity_id", f.hostEntityId(), QueryLimits.MAX_ARRAY_VALUES);
    Set<Long> hosts = new LinkedHashSet<>();
    for (String h : hostFilter) {
      long id;
      try {
        id = EntityIds.parse(h == null ? "" : h.strip());
      } catch (IllegalArgumentException e) {
        throw new ApiException(ErrorCode.FILTER_INVALID).detail("host_entity_id", "invalid_value");
      }
      if (visible.allHosts() || visible.hosts().contains(id)) {
        hosts.add(id);
      }
    }
    if (appFilter.isEmpty() && hostFilter.isEmpty()) {
      return new Scope(
          visible.apps().all(),
          visible.apps().all() ? Set.of() : Set.copyOf(visible.apps().ids()),
          visible.allHosts(),
          visible.allHosts() ? Set.of() : Set.copyOf(visible.hosts()));
    }
    // A host is also the Java agent instances that run on it (ADR-0011 C-345 (6)): their lines
    // keep their application scope, so only those of applications the caller may see.
    Set<Integer> hostInstances = new TreeSet<>();
    for (Long host : hosts) {
      for (Map.Entry<Integer, Integer> e : visible.instancesOn().of(host).entrySet()) {
        Integer instance = e.getKey();
        Integer app = e.getValue();
        if (instance == null
            || app == null
            || instance <= 0
            || !visible.apps().contains(app)
            || hostInstances.size() >= MAX_HOST_INSTANCES) {
          continue;
        }
        hostInstances.add(instance);
      }
    }
    return new Scope(false, Set.copyOf(apps), false, Set.copyOf(hosts), Set.copyOf(hostInstances));
  }

  private Plan plan(int appId, @Nullable Scope scope, LogSearch.Request body, int maxLimit) {
    if (body == null) {
      throw new ApiException(ErrorCode.RANGE_INVALID, "A time parameter is missing")
          .detail("from", "missing");
    }
    LogSearch.Filters f = body.filters() == null ? LogSearch.Filters.none() : body.filters();
    Instant from = QueryLimits.optionalTime("from", body.from());
    Instant to = QueryLimits.optionalTime("to", body.to());
    if (from == null || to == null) {
      throw new ApiException(ErrorCode.RANGE_INVALID, "A time parameter is missing")
          .detail(from == null ? "from" : "to", "missing");
    }
    QueryLimits.range(from, to, QueryLimits.RAW_RANGE_MAX);
    int limit =
        QueryLimits.limit("limit", body.limit(), Math.min(DEFAULT_LIMIT, maxLimit), maxLimit);
    String env = blankToEmpty(QueryLimits.text("env", f.env()));
    List<Integer> instances =
        QueryLimits.array("instance_id", f.instanceId(), QueryLimits.MAX_ARRAY_VALUES);
    for (Integer i : instances) {
      if (i == null || i < 0) {
        throw new ApiException(ErrorCode.FILTER_INVALID).detail("instance_id", "invalid_value");
      }
    }
    List<String> levels = levels(f.level());
    String logger = blankToEmpty(QueryLimits.text("logger", f.logger()));
    String q = blankToEmpty(QueryLimits.text("q", f.q()));
    boolean substring = match(f.match());
    long tx =
        f.txId() == null ? 0 : Ids.parseUnsigned("tx_id", QueryLimits.text("tx_id", f.txId()));
    String trace =
        f.traceId() == null
            ? ""
            : Ids.traceId("trace_id", QueryLimits.text("trace_id", f.traceId()));
    List<String> sourceFilter = sources(f.source());
    String file = blankToEmpty(QueryLimits.text("file", f.file()));
    List<String> tokens = substring ? List.of() : tokens(q);
    if (!substring && !q.isEmpty() && tokens.isEmpty()) {
      throw new ApiException(ErrorCode.FILTER_INVALID, "The search text has no word")
          .detail("q", "no_token");
    }

    List<String> set = new ArrayList<>();
    note(set, "env", !env.isEmpty());
    note(set, "instance_id", !instances.isEmpty());
    note(set, "level", levels.size() < LEVELS.size());
    note(set, "logger", !logger.isEmpty());
    note(set, "q", !q.isEmpty());
    note(set, "tx_id", tx != 0);
    note(set, "trace_id", !trace.isEmpty());
    note(set, "source", !sourceFilter.isEmpty());
    note(set, "file", !file.isEmpty());
    if (scope != null) {
      note(set, "app_id", f.appId() != null && !f.appId().isEmpty());
      note(set, "host_entity_id", f.hostEntityId() != null && !f.hostEntityId().isEmpty());
    }

    QueryParams params = QueryParams.create();
    if (scope == null) {
      params.uint32("app", appId);
    } else {
      scope.into(params);
    }
    params
        .dateTime64("from", from)
        .dateTime64("to", to)
        .string("env", env)
        .int64Array("instances", instances.stream().mapToLong(Integer::longValue).toArray())
        .stringArray("levels", levels)
        .string("logger", logger)
        .uint64("tx", tx)
        .string("trace", trace)
        .string("sub", substring ? q : "")
        .stringArray("sources", sourceFilter)
        .string("file", file);
    for (int i = 0; i < MAX_TOKENS; i++) {
      params.string("t" + i, i < tokens.size() ? tokens.get(i) : "");
    }
    String cursorScope =
        (scope == null ? OPERATION : SCOPE_OPERATION)
            + "|"
            + digest(
                appId,
                scope,
                from,
                to,
                env,
                instances,
                levels,
                logger,
                q,
                substring,
                tx,
                trace,
                sourceFilter,
                file);
    List<String> cursor = null;
    if (body.cursor() != null && !body.cursor().isEmpty()) {
      List<String> values = cursors.decode(cursorScope, body.cursor());
      if (values.size() != 2) {
        throw invalidCursor();
      }
      cursor = List.copyOf(values);
    }
    boolean exceeded = from.isBefore(sources.now().minus(sources.logsRetention()));
    return new Plan(
        appId, from, to, limit, params, List.copyOf(set), cursorScope, cursor, exceeded);
  }

  /** The sources of the filter; none or empty: every source. */
  static List<String> sources(@Nullable List<String> values) {
    List<String> in = QueryLimits.array("source", values, MAX_SOURCES);
    Set<String> out = new LinkedHashSet<>();
    for (String v : in) {
      String source = v == null ? "" : v.strip();
      if (!SOURCE.matcher(source).matches()) {
        throw new ApiException(ErrorCode.FILTER_INVALID).detail("source", "invalid_value");
      }
      out.add(source);
    }
    return List.copyOf(out);
  }

  /** The total of the plan's filters. */
  public long count(Plan plan) {
    return executor
        .query(plan.template("count"), plan.params().copy(), QueryOptions.defaults())
        .single()
        .getLong("total");
  }

  /** One page: {@code limit} rows after the cursor, the total and the next cursor. */
  public Page page(Plan plan) {
    List<QueryRow> rows = rows(plan, plan.limit() + 1);
    long total = count(plan);
    String next = null;
    if (rows.size() > plan.limit()) {
      rows = rows.subList(0, plan.limit());
      QueryRow last = rows.get(rows.size() - 1);
      next =
          cursors.encode(
              plan.scope(), List.of(Long.toString(last.getLong("ts_ms")), last.getUInt64("h")));
    }
    return new Page(convert(rows), total, next);
  }

  /** At most {@code max} rows of the plan from its cursor (CSV: the cap + 1). */
  public List<QueryRow> rows(Plan plan, int max) {
    QueryParams p = plan.params().copy();
    List<String> c = plan.cursor();
    try {
      p.dateTime64("c_ts", c == null ? CURSOR_TOP : Instant.ofEpochMilli(Long.parseLong(c.get(0))));
      p.uint64("c_h", c == null ? -1L : Long.parseUnsignedLong(c.get(1)));
    } catch (NumberFormatException e) {
      throw invalidCursor();
    }
    p.uint32("limit", max);
    return executor
        .query(plan.template("search"), p, QueryOptions.defaults().withMaxResultRows(max))
        .rows();
  }

  /** The level histogram of the plan's filters (cursor and limit ignored). */
  public LogSearch.Histogram histogram(Plan plan) {
    int step = step(Duration.between(plan.from(), plan.to()));
    QueryParams p = plan.params().copy().uint32("step_seconds", step).uint32("limit", MAX_BUCKETS);
    List<LogSearch.Bucket> buckets = new ArrayList<>();
    for (QueryRow r :
        executor.query(
            plan.template("histogram"),
            p,
            QueryOptions.defaults().withMaxResultRows(MAX_BUCKETS))) {
      buckets.add(
          new LogSearch.Bucket(
              r.getInstant("b"), r.getLong("error"), r.getLong("warn"), r.getLong("info")));
    }
    return new LogSearch.Histogram(step, List.copyOf(buckets));
  }

  /** The bucket width for a range: the first step that gives at most about 60 buckets. */
  static int step(Duration range) {
    long seconds = Math.max(1, range.toSeconds());
    for (int s : STEPS) {
      if (seconds / s <= 60) {
        return s;
      }
    }
    return STEPS[STEPS.length - 1];
  }

  /** The loggers of {@code [from, to)} of an application, most lines first. */
  public List<LogSearch.LoggerCount> loggers(int appId, Instant from, Instant to) {
    QueryParams p =
        QueryParams.create()
            .uint32("app", appId)
            .dateTime64("from", from)
            .dateTime64("to", to)
            .uint32("limit", MAX_LOGGERS);
    List<LogSearch.LoggerCount> out = new ArrayList<>();
    for (QueryRow r :
        executor.query("logs/loggers", p, QueryOptions.defaults().withMaxResultRows(MAX_LOGGERS))) {
      out.add(new LogSearch.LoggerCount(nullToEmpty(r.getString("logger")), r.getLong("c")));
    }
    return out;
  }

  /**
   * The filter choices of {@code [from, to)} over the caller's visible applications and hosts: the
   * sources, the hosts and the files with lines, most lines first.
   */
  public LogSearch.Facets facets(Visible visible, Instant from, Instant to) {
    QueryParams p =
        QueryParams.create()
            .dateTime64("from", from)
            .dateTime64("to", to)
            .uint32("limit", MAX_FACET_ROWS + 1);
    scope(visible, LogSearch.Filters.none()).into(p);
    List<QueryRow> rows =
        executor
            .query(
                "logs/scope_facets",
                p,
                QueryOptions.defaults().withMaxResultRows(MAX_FACET_ROWS + 1))
            .rows();
    boolean truncated = rows.size() > MAX_FACET_ROWS;
    Map<String, Long> bySource = new LinkedHashMap<>();
    Map<Long, Long> byHost = new LinkedHashMap<>();
    Map<String, Long> byFile = new LinkedHashMap<>();
    for (QueryRow r : truncated ? rows.subList(0, MAX_FACET_ROWS) : rows) {
      long c = r.getLong("c");
      bySource.merge(nullToEmpty(r.getString("source")), c, Long::sum);
      long entity = Long.parseUnsignedLong(r.getUInt64("entity_id"));
      if (entity != 0) {
        byHost.merge(entity, c, Long::sum);
      }
      String file = nullToEmpty(r.getString("file"));
      if (!file.isEmpty()) {
        byFile.merge(file, c, Long::sum);
      }
    }
    List<LogSearch.FacetValue> sourceList = top(bySource);
    List<LogSearch.FacetValue> fileList = top(byFile);
    List<LogSearch.FacetHost> hostList = new ArrayList<>();
    byHost.entrySet().stream()
        .sorted(Map.Entry.<Long, Long>comparingByValue().reversed())
        .limit(MAX_FACET_VALUES)
        .forEach(
            e ->
                hostList.add(
                    new LogSearch.FacetHost(
                        EntityIds.format(e.getKey()), hostName(e.getKey()), e.getValue())));
    return new LogSearch.Facets(sourceList, List.copyOf(hostList), fileList, truncated);
  }

  private static List<LogSearch.FacetValue> top(Map<String, Long> counts) {
    return counts.entrySet().stream()
        .sorted(
            Map.Entry.<String, Long>comparingByValue()
                .reversed()
                .thenComparing(Map.Entry.comparingByKey()))
        .limit(MAX_FACET_VALUES)
        .map(e -> new LogSearch.FacetValue(e.getKey(), e.getValue()))
        .toList();
  }

  private @Nullable String hostName(long entityId) {
    EntityCatalog c = catalog.getIfAvailable();
    if (c == null) {
      return null;
    }
    return c.find(entityId)
        .map(EntityView::name)
        .map(n -> UntrustedStrings.name(n).value())
        .orElse(null);
  }

  /** The lines of trace {@code traceHex} in {@code [from, to)} of the applications {@code apps}. */
  public List<LogSearch.Row> trace(String traceHex, Instant from, Instant to, VisibleApps apps) {
    QueryParams p =
        QueryParams.create()
            .dateTime64("from", from)
            .dateTime64("to", to)
            .uint32("all", apps.all() ? 1 : 0)
            .int64Array("apps", apps.idArray())
            .string("trace", traceHex)
            .uint32("limit", MAX_TRACE_LINES);
    return convert(
        executor
            .query("logs/trace", p, QueryOptions.defaults().withMaxResultRows(MAX_TRACE_LINES))
            .rows());
  }

  /** Rows with their instance and host names. */
  public List<LogSearch.Row> convert(List<QueryRow> rows) {
    Map<Long, String> hostNames = new LinkedHashMap<>();
    Set<Integer> instances = new LinkedHashSet<>();
    for (QueryRow r : rows) {
      instances.add((int) r.getLong("instance_id"));
    }
    Map<Integer, AppDirectory.InstanceInfo> info =
        instances.isEmpty() ? Map.of() : directory.instances(instances);
    List<LogSearch.Row> out = new ArrayList<>(rows.size());
    for (QueryRow r : rows) {
      int instance = (int) r.getLong("instance_id");
      AppDirectory.InstanceInfo i = info.get(instance);
      long tx = r.getLong("tx_id");
      String exceptionClass = r.getString("exception_class");
      String stack = r.getString("stack");
      long entity = Long.parseUnsignedLong(r.getUInt64("entity_id"));
      String host = null;
      if (entity != 0) {
        host = hostNames.computeIfAbsent(entity, this::hostName);
      }
      String file = r.getString("file");
      out.add(
          new LogSearch.Row(
              Instant.ofEpochMilli(r.getLong("ts_ms")),
              (int) r.getLong("app_id"),
              nullToEmpty(r.getString("env")),
              instance,
              i == null ? null : UntrustedStrings.name(i.name()).value(),
              r.getString("level"),
              nullToEmpty(r.getString("logger")),
              nullToEmpty(r.getString("thread")),
              nullToEmpty(r.getString("message")),
              tx == 0 ? null : Ids.text(tx),
              tx == 0 ? null : r.getString("trace_hex").toLowerCase(Locale.ROOT),
              exceptionClass == null || exceptionClass.isEmpty() ? null : exceptionClass,
              stack == null || stack.isEmpty() ? null : stack,
              r.getBoolean("truncated"),
              mdc(r.get("mdc")),
              nullToEmpty(r.getString("source")),
              entity == 0 ? null : EntityIds.format(entity),
              host,
              file == null || file.isEmpty() ? null : file,
              mdc(r.get("attributes"))));
    }
    return out;
  }

  private static Map<String, String> mdc(Object value) {
    Map<String, String> out = new LinkedHashMap<>();
    if (value instanceof Map<?, ?> m) {
      m.forEach((k, v) -> out.put(String.valueOf(k), v == null ? "" : String.valueOf(v)));
    }
    return out;
  }

  /** The levels of the filter (upper case); none or empty: every level. */
  static List<String> levels(List<String> values) {
    List<String> in = QueryLimits.array("level", values, LEVELS.size() * 2);
    if (in.isEmpty()) {
      return LEVELS;
    }
    Set<String> out = new LinkedHashSet<>();
    for (String v : in) {
      String level = v == null ? "" : v.strip().toUpperCase(Locale.ROOT);
      if (!LEVELS.contains(level)) {
        throw new ApiException(ErrorCode.FILTER_INVALID).detail("level", "invalid_value");
      }
      out.add(level);
    }
    return List.copyOf(out);
  }

  /** Whether the match mode is {@code substring} ({@code token}, the default, otherwise). */
  static boolean match(String value) {
    if (value == null || value.isBlank() || value.strip().equalsIgnoreCase("token")) {
      return false;
    }
    if (value.strip().equalsIgnoreCase("substring")) {
      return true;
    }
    throw new ApiException(ErrorCode.FILTER_INVALID).detail("match", "invalid_value");
  }

  /**
   * The words of a search text as ClickHouse tokens: maximal runs of {@code [0-9A-Za-z_]} or
   * non-ASCII characters, at most {@value #MAX_TOKENS} distinct ones, each at most 128 characters.
   */
  static List<String> tokens(String text) {
    Set<String> out = new LinkedHashSet<>();
    StringBuilder token = new StringBuilder();
    for (int i = 0; i <= text.length(); i++) {
      char c = i < text.length() ? text.charAt(i) : ' ';
      boolean part =
          (c >= '0' && c <= '9')
              || (c >= 'A' && c <= 'Z')
              || (c >= 'a' && c <= 'z')
              || c == '_'
              || c > 0x7F;
      if (part && token.length() < 128) {
        token.append(c);
      } else if (!part) {
        if (token.length() > 0 && out.size() < MAX_TOKENS) {
          out.add(token.toString());
        }
        token.setLength(0);
      }
    }
    return List.copyOf(out);
  }

  private static ApiException invalidCursor() {
    return new ApiException(ErrorCode.FILTER_INVALID, "The cursor is invalid")
        .detail("cursor", "invalid");
  }

  private static String blankToEmpty(String value) {
    return value == null ? "" : value.strip();
  }

  private static String nullToEmpty(String value) {
    return value == null ? "" : value;
  }

  private static void note(List<String> set, String name, boolean present) {
    if (present) {
      set.add(name);
    }
  }

  /** SHA-256 of the request's normalized values (the cursor scope; never the values). */
  private static String digest(Object... values) {
    StringBuilder sb = new StringBuilder();
    for (Object v : values) {
      sb.append(v == null ? "\u0001" : String.valueOf(v)).append('\u0000');
    }
    try {
      byte[] hash =
          MessageDigest.getInstance("SHA-256")
              .digest(sb.toString().getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(hash, 0, 16);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is not available", e);
    }
  }
}
