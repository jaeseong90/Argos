/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.jdbc;

import io.argos.server.api.dashboard.TimeQueries;
import io.argos.server.api.dashboard.Values;
import io.argos.server.api.query.UntrustedStrings;
import io.argos.server.api.stats.StatsSupport;
import io.argos.server.session.JdbcLeakEventSink;
import io.argos.server.storage.postgres.catalog.CatalogRepository;
import io.argos.server.storage.query.DictionaryNames;
import io.argos.server.storage.query.QueryParams;
import io.argos.server.storage.query.QueryRow;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The JDBC resource issues of an application (14 §4.8 {@code GET /apps/{appId}/jdbc-issues}, 15
 * §9.6, ADR-0011 C-310).
 *
 * <ul>
 *   <li>{@code totals}: transactions per kind from {@code xlog.jdbc_issues} (every transaction);
 *   <li>{@code groups}: the {@code JDBC_ISSUE} steps of {@code profile_step} (profiled transactions
 *       only, a sample), grouped by kind, statement or pool, pool or service. {@code transactions}
 *       of a kind or service group counts every transaction (xlog); of a statement or pool group
 *       the profiled ones;
 *   <li>{@code held_long_now}: the latest {@code jdbc_connections_held_long{pool}} sample of the
 *       last minute per instance and pool;
 *   <li>{@code outside_tx}: the {@code jdbc_leak_suspected} events of the range, newest first.
 * </ul>
 */
@Service
public class JdbcIssuesService {

  /** Most days of a range (14 §4.8). */
  public static final Duration RANGE_MAX = Duration.ofDays(7);

  /** Groups of a response at most (14 §4.8 {@code limit ≤ 200}). */
  public static final int MAX_GROUPS = 200;

  /** Groups by default. */
  public static final int DEFAULT_GROUPS = 100;

  /** Connections held outside a transaction listed at most. */
  public static final int MAX_OUTSIDE_TX = 100;

  /** How far back the "right now" sample of {@code held_long_now} may be. */
  static final Duration HELD_LONG_WINDOW = Duration.ofMinutes(1);

  /** The {@code group_by} values and their template number. */
  static final List<String> GROUP_BY = List.of("kind", "sql", "pool", "service");

  private static final Pattern POOL_LABEL = Pattern.compile("pool=\"([^\"]*)\"");

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final StatsSupport support;
  private final TimeQueries queries;
  private final CatalogRepository catalog;

  public JdbcIssuesService(StatsSupport support, CatalogRepository catalog) {
    this.support = support;
    this.queries = support.queries();
    this.catalog = catalog;
  }

  /**
   * The issues and whether the group list was cut at {@code limit}.
   *
   * @param view the issues
   * @param truncated whether more groups exist
   * @param retentionExceeded whether {@code from} is before the profile retention
   */
  public record Answer(JdbcIssuesView view, boolean truncated, boolean retentionExceeded) {}

  /**
   * Reads the issues of {@code [from, to)}.
   *
   * @param appId the application
   * @param kinds the kind numbers of the groups (all when empty)
   * @param instances the instances (all when empty)
   * @param groupBy one of {@link #GROUP_BY}
   * @param limit groups at most
   */
  public Answer read(
      int appId,
      Instant from,
      Instant to,
      List<Integer> kinds,
      List<Integer> instances,
      String groupBy,
      int limit) {
    int by = GROUP_BY.indexOf(groupBy) + 1;
    long[] instanceIds = instances.stream().mapToLong(Integer::longValue).toArray();
    QueryParams base =
        QueryParams.create()
            .uint32("app", appId)
            .dateTime64("from", from)
            .dateTime64("to", to)
            .int64Array("instances", instanceIds);

    long[] totals = new long[JdbcIssueKinds.MAX_KIND + 1];
    QueryRow t = queries.run("jdbc/totals", base).single();
    for (int k = 1; k <= JdbcIssueKinds.MAX_KIND; k++) {
      totals[k] = t.getLong("k" + k);
    }

    long[] kindNumbers =
        (kinds.isEmpty() ? allKinds() : kinds).stream().mapToLong(Integer::longValue).toArray();
    List<QueryRow> rows =
        queries
            .run(
                "jdbc/groups",
                base.copy()
                    .int64("by", by)
                    .int64Array("kinds", kindNumbers)
                    .int64("limit", limit + 1L))
            .rows();
    boolean truncated = rows.size() > limit;
    if (truncated) {
      rows = rows.subList(0, limit);
    }

    // group_by service: every transaction of the service with the kind (xlog).
    Map<Long, long[]> serviceTx = new HashMap<>();
    if (by == 4 && !rows.isEmpty()) {
      Set<Long> services = new LinkedHashSet<>();
      rows.forEach(r -> services.add(r.getLong("service_key")));
      for (QueryRow r :
          queries.run("jdbc/service_tx", base.copy().uint64Array("services", services))) {
        long[] byKind = new long[JdbcIssueKinds.MAX_KIND + 1];
        for (int k = 1; k <= JdbcIssueKinds.MAX_KIND; k++) {
          byKind[k] = r.getLong("k" + k);
        }
        serviceTx.put(r.getLong("sv"), byKind);
      }
    }
    List<JdbcIssuesView.Group> groups = groups(appId, by, rows, totals, serviceTx);
    List<JdbcIssuesView.HeldLong> heldLong = heldLong(appId, instanceIds);
    List<JdbcIssuesView.OutsideTx> outside = outsideTx(appId, from, to, instances);
    boolean exceeded = from.isBefore(queries.now().minus(support.profileRetention()));
    return new Answer(
        new JdbcIssuesView(JdbcIssuesView.Totals.of(totals), groups, heldLong, outside),
        truncated,
        exceeded);
  }

  private List<JdbcIssuesView.Group> groups(
      int appId, int by, List<QueryRow> rows, long[] totals, Map<Long, long[]> serviceTx) {
    Set<Long> sqls = new LinkedHashSet<>();
    Set<Long> pools = new LinkedHashSet<>();
    Set<Long> dbs = new LinkedHashSet<>();
    Set<Long> services = new LinkedHashSet<>();
    for (QueryRow r : rows) {
      int kind = (int) r.getLong("kind");
      long name = r.getLong("name_key");
      if (name != 0) {
        (JdbcIssueKinds.namedBySql(kind) ? sqls : pools).add(name);
      }
      if (r.getLong("db_key") != 0) {
        dbs.add(r.getLong("db_key"));
      }
      if (by == 4) {
        services.add(r.getLong("service_key"));
      }
    }
    Map<Long, String> sqlNames = support.names(appId, DictionaryNames.Kind.SQL, sqls);
    Map<Long, String> poolNames = support.names(appId, DictionaryNames.Kind.POOL, pools);
    Map<Long, String> dbNames = support.names(appId, DictionaryNames.Kind.DB_TARGET, dbs);
    Map<Long, String> serviceNames = support.names(appId, DictionaryNames.Kind.SERVICE, services);
    List<JdbcIssuesView.Group> out = new ArrayList<>(rows.size());
    for (QueryRow r : rows) {
      int kind = (int) r.getLong("kind");
      String kindName = JdbcIssueKinds.name(kind);
      if (kindName == null) {
        continue;
      }
      boolean bySql = JdbcIssueKinds.namedBySql(kind);
      long name = r.getLong("name_key");
      long db = r.getLong("db_key");
      long service = r.getLong("service_key");
      boolean connection = kind == 1 || kind == 4 || kind == 6;
      long transactions =
          switch (by) {
            case 1 -> totals[kind];
            case 4 -> {
              long[] byKind = serviceTx.get(service);
              yield byKind == null ? r.getLong("tx") : byKind[kind];
            }
            default -> r.getLong("tx");
          };
      long held = r.getLong("max_held_ms");
      long maxRows = r.getLong("max_rows");
      out.add(
          new JdbcIssuesView.Group(
              kindName,
              name != 0 && bySql ? Values.id(name) : null,
              name != 0 && bySql ? text(sqlNames, name) : null,
              name != 0 && !bySql ? text(poolNames, name) : null,
              by == 4 ? Values.id(service) : null,
              by == 4 ? text(serviceNames, service) : null,
              db != 0 ? text(dbNames, db) : null,
              r.getLong("cnt"),
              transactions,
              r.getInstant("first_ts"),
              r.getInstant("last_ts"),
              connection && held > 0 ? held : null,
              !connection && maxRows > 0 ? maxRows : null,
              r.getUInt64("example_tx"),
              r.getInstant("last_ts"),
              r.getLong("has_stack") != 0));
    }
    return out;
  }

  private static String text(Map<Long, String> names, long key) {
    String name = names.get(key);
    return name == null ? DictionaryNames.unknown(key) : name;
  }

  private List<JdbcIssuesView.HeldLong> heldLong(int appId, long[] instances) {
    QueryParams params =
        QueryParams.create()
            .uint32("app", appId)
            .dateTime("since", queries.now().minus(HELD_LONG_WINDOW))
            .int64Array("instances", instances);
    List<JdbcIssuesView.HeldLong> out = new ArrayList<>();
    for (QueryRow r : queries.run("jdbc/held_long_now", params)) {
      Matcher m = POOL_LABEL.matcher(r.getString("name"));
      String pool = m.find() ? m.group(1) : "";
      out.add(
          new JdbcIssuesView.HeldLong(
              (int) r.getLong("instance_id"),
              UntrustedStrings.name(pool).value(),
              Math.round(r.getDouble("v"))));
    }
    return out;
  }

  private List<JdbcIssuesView.OutsideTx> outsideTx(
      int appId, Instant from, Instant to, List<Integer> instances) {
    Set<Integer> wanted = Set.copyOf(instances);
    List<JdbcIssuesView.OutsideTx> out = new ArrayList<>();
    for (CatalogRepository.EventRecord e :
        catalog.events(
            appId,
            from,
            to,
            List.of(JdbcLeakEventSink.TYPE),
            wanted.isEmpty() ? MAX_OUTSIDE_TX : MAX_OUTSIDE_TX * 10)) {
      if (e.instanceId() == null || (!wanted.isEmpty() && !wanted.contains(e.instanceId()))) {
        continue;
      }
      JdbcIssuesView.OutsideTx row = outside(e);
      if (row != null) {
        out.add(row);
        if (out.size() >= MAX_OUTSIDE_TX) {
          break;
        }
      }
    }
    return out;
  }

  /** One event row as an {@code outside_tx} item, null when its detail is not readable. */
  static JdbcIssuesView.OutsideTx outside(CatalogRepository.EventRecord e) {
    if (e.detailJson() == null) {
      return null;
    }
    JsonNode d;
    try {
      d = JSON.readTree(e.detailJson());
    } catch (RuntimeException ex) {
      return null;
    }
    if (d == null || !d.isObject() || !d.path("pool").isString()) {
      return null;
    }
    return new JdbcIssuesView.OutsideTx(
        e.ts(),
        e.instanceId(),
        UntrustedStrings.name(d.path("pool").asString()).value(),
        d.path("held_s").asLong(0),
        d.path("count").asLong(0));
  }

  private static List<Integer> allKinds() {
    List<Integer> all = new ArrayList<>();
    for (int k = 1; k <= JdbcIssueKinds.MAX_KIND; k++) {
      all.add(k);
    }
    return all;
  }
}
