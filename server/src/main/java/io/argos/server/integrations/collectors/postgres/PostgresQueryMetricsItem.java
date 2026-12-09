/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.postgres;

import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.collectors.Cols;
import io.argos.server.integrations.collectors.Points;
import io.argos.server.integrations.collectors.postgres.PostgresShared.PostgresTargetState;
import io.argos.server.integrations.spi.Capability;
import io.argos.server.integrations.spi.CollectionContext;
import io.argos.server.integrations.spi.ItemResult;
import io.argos.server.integrations.spi.SqlSession;
import io.argos.server.integrations.spi.TargetInfo;
import io.argos.server.integrations.spi.dbm.DbmSink;
import io.argos.server.integrations.spi.dbm.QueryStatColumn;
import io.argos.server.integrations.spi.dbm.QueryStatPoll;
import io.argos.server.integrations.spi.dbm.QueryStatRow;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * {@code pg_query_metrics} (docs/21 section 3.1, "쿼리 통계"): the cumulative statement statistics of
 * {@code pg_stat_statements}, every row the account may see (at most {@value
 * PostgresStatementsSql#MAX_ROWS}, by total time), handed to the core, which keeps the increases.
 * Texts are read only for rows the core lacks (at most {@value #MAX_TEXTS} a poll; the rest next
 * time), in the same statement. Also reports the view's size, its evictions ({@code dealloc}, 14+)
 * and, from 16 on, keeps the normalized texts of the top statements of the connected database for
 * {@code pg_plans} ({@code EXPLAIN (GENERIC_PLAN)} plans them with their {@code $n}).
 */
public final class PostgresQueryMetricsItem extends PostgresItem {

  /** The item id. */
  public static final String ID = "pg_query_metrics";

  /** Most texts read per poll. */
  public static final int MAX_TEXTS = 1_000;

  /** Top statements of the connected database whose text is kept for plans (16+). */
  static final int PLAN_CANDIDATES = 20;

  /** Polls in a row with evictions before the warning. */
  static final int EVICTING_POLLS = 6;

  /** The share of {@code pg_stat_statements.max} from which an older server is taken as full. */
  static final double FULL_SHARE = 0.95;

  /** Texts are read only with at least this much of the run's budget left. */
  static final Duration TEXT_RESERVE = Duration.ofSeconds(1);

  /** Creates the item. */
  public PostgresQueryMetricsItem(PostgresShared shared) {
    super(shared);
  }

  @Override
  public String id() {
    return ID;
  }

  @Override
  public Duration defaultInterval() {
    return Duration.ofSeconds(10);
  }

  @Override
  public Duration minimumInterval() {
    return Duration.ofSeconds(10);
  }

  @Override
  public boolean enabledByDefault() {
    return true;
  }

  @Override
  Capability capability(PostgresProbe p) {
    return statements(p);
  }

  /** Whether {@code pg_stat_statements} can be read, and what to do when not. */
  static Capability statements(PostgresProbe p) {
    PostgresProbe.Statements s = p.statements();
    if (!s.installed()) {
      return Capability.unavailable(Reasons.PG_STAT_STATEMENTS_MISSING, PostgresHints.missing(p));
    }
    if (s.call() == PostgresProbe.Call.NOT_LOADED) {
      return Capability.unavailable(
          Reasons.PG_STAT_STATEMENTS_NOT_LOADED, PostgresHints.notLoaded(p));
    }
    if (!s.wrapper96() && !s.resolvable()) {
      return Capability.unavailable(
          Reasons.PG_STAT_STATEMENTS_NOT_IN_PATH, PostgresHints.notInPath(p));
    }
    if (!s.wrapper96() && !s.trusted()) {
      return Capability.unavailable(
          Reasons.PG_STAT_STATEMENTS_UNTRUSTED, PostgresHints.untrusted(p));
    }
    if (s.call() == PostgresProbe.Call.DENIED) {
      return Capability.unavailable(Reasons.PRIVILEGE_MISSING, PostgresHints.privilege(p));
    }
    if (!s.usable()) {
      return Capability.unavailable(Reasons.PG_STAT_STATEMENTS_MISSING, PostgresHints.missing(p));
    }
    if (!p.seesAllStatements()) {
      return Capability.degraded(Reasons.PG_MONITOR_MISSING, PostgresHints.monitor(p));
    }
    return Capability.available();
  }

  @Override
  ItemResult run(
      CollectionContext context, SqlSession sql, PostgresProbe probe, PostgresTargetState state)
      throws SQLException {
    TargetInfo target = context.target();
    DbmSink sink = context.dbm();
    Instant at = context.clock().instant();
    PostgresProbe.Statements st = probe.statements();
    PostgresStatementsSql.Layout layout = st.layout();

    Map<String, Text> texts = new HashMap<>();
    List<Stat> stats =
        sql.query(
            layout.stats(st.wrapper96()),
            PostgresStatementsSql.MAX_ROWS,
            PostgresQueryMetricsItem::stat);
    long inView = stats.isEmpty() ? 0 : stats.get(0).inView();
    boolean truncated = inView > stats.size();

    List<Stat> visible = new ArrayList<>(stats.size());
    int hidden = 0;
    for (Stat s : stats) {
      if (s.queryId() == null) {
        // another user's statement without pg_read_all_stats: no id, no text
        hidden++;
      } else {
        visible.add(s);
      }
    }

    // texts: the rows the core lacks, then (16+) the top statements of the connected database
    Set<String> wanted = new LinkedHashSet<>();
    int deferred = 0;
    for (Stat s : visible) {
      if (sink.needsText(target, s.key())) {
        if (wanted.size() < MAX_TEXTS) {
          wanted.add(s.key());
        } else {
          deferred++;
        }
      }
    }
    boolean planTexts = probe.versionNum() >= 160_000;
    List<Stat> topHere = new ArrayList<>();
    if (planTexts) {
      for (Stat s : visible) {
        if (topHere.size() >= PLAN_CANDIDATES) {
          break;
        }
        if (probe.database().equals(s.database())) {
          topHere.add(s);
        }
      }
    }
    Set<String> toRead = new LinkedHashSet<>();
    for (String k : wanted) {
      if (!texts.containsKey(k)) {
        toRead.add(k);
      }
    }
    for (Stat s : topHere) {
      if (!state.texts.contains(s.key()) && !texts.containsKey(s.key())) {
        toRead.add(s.key());
      }
    }
    boolean textsLate = false;
    if (!toRead.isEmpty()) {
      if (context.remaining().compareTo(TEXT_RESERVE) < 0) {
        textsLate = true;
      } else {
        try {
          texts.putAll(texts(sql, layout, st.wrapper96(), toRead));
        } catch (SQLException e) {
          if (!timedOut(e)) {
            throw e;
          }
          // the statement timeout or the run's deadline: the rows go without texts this time
          textsLate = true;
        }
      }
      if (textsLate) {
        // the core asks for them again on the next poll
        deferred += wanted.size();
      }
    }
    if (planTexts) {
      // the most expensive statement last, so that it is the newest the plans item takes first
      for (int i = topHere.size() - 1; i >= 0; i--) {
        Stat s = topHere.get(i);
        Text t = texts.get(s.key());
        if (t != null && !t.cut()) {
          state.texts.put(s.key(), t.text());
        } else {
          state.texts.touch(s.key());
        }
      }
    }

    List<QueryStatRow> rows = new ArrayList<>(visible.size());
    int textsSent = 0;
    for (Stat s : visible) {
      Text t = wanted.contains(s.key()) ? texts.get(s.key()) : null;
      if (t != null) {
        textsSent++;
      }
      rows.add(
          new QueryStatRow(
              s.key(),
              s.database(),
              s.user(),
              t == null ? null : PostgresShared.redact(t.text()),
              t != null && t.cut(),
              layout.entrySince() ? s.since() : null,
              s.calls(),
              s.totalMs(),
              s.rows(),
              null,
              s.extra()));
    }

    // pg_stat_statements_info (14+): the last full reset and the evictions
    Instant resetAt = null;
    Long dealloc = null;
    if (st.info()) {
      List<Object[]> info;
      try {
        info =
            sql.query(
                PostgresStatementsSql.INFO,
                1,
                r -> new Object[] {Cols.instant(r, 1), Cols.longOrNull(r, 2)});
      } catch (SQLException e) {
        if (!timedOut(e)) {
          throw e;
        }
        info = List.of();
      }
      if (!info.isEmpty()) {
        resetAt = (Instant) info.get(0)[0];
        dealloc = (Long) info.get(0)[1];
      }
    }
    Long max = null;
    List<String> maxRows;
    try {
      maxRows = sql.query(PostgresStatementsSql.MAX, 1, r -> r.getString(1));
    } catch (SQLException e) {
      if (!timedOut(e)) {
        throw e;
      }
      maxRows = List.of();
    }
    if (!maxRows.isEmpty() && maxRows.get(0) != null) {
      try {
        max = Long.parseLong(maxRows.get(0).strip());
      } catch (NumberFormatException e) {
        max = null;
      }
    }

    sink.queryStats(target, new QueryStatPoll(at, resetAt, rows, truncated));

    boolean evicting;
    synchronized (state) {
      if (resetAt != null && !resetAt.equals(state.statsResetAt)) {
        // pg_stat_statements_reset(): dealloc starts again
        state.lastDealloc = -1;
        state.evictingPolls = 0;
      }
      state.statsResetAt = resetAt;
      boolean grew;
      if (dealloc != null) {
        grew = state.lastDealloc >= 0 && dealloc > state.lastDealloc;
        state.lastDealloc = dealloc;
      } else {
        grew = max != null && max > 0 && inView >= FULL_SHARE * max;
      }
      state.evictingPolls = grew ? state.evictingPolls + 1 : 0;
      evicting = state.evictingPolls >= EVICTING_POLLS;
    }

    Points points = new Points(target.entityId(), at, state.counters);
    points.gauge("postgresql_pg_stat_statements_count", "1", inView);
    points.gauge("postgresql_pg_stat_statements_max", "1", max);
    points.counter("postgresql_pg_stat_statements_dealloc", "1", dealloc);
    if (points.size() > 0) {
      context.metrics().write(points.list());
    }

    Map<String, String> facts = new LinkedHashMap<>();
    facts.put("rows", Integer.toString(rows.size()));
    facts.put("rows_in_view", Long.toString(inView));
    if (hidden > 0) {
      facts.put("hidden_rows", Integer.toString(hidden));
    }
    facts.put("texts_read", Integer.toString(textsSent));
    if (deferred > 0) {
      facts.put("texts_deferred", Integer.toString(deferred));
    }
    if (textsLate) {
      facts.put("texts_late", "true");
    }
    if (st.version() != null) {
      facts.put("extension_version", st.version());
    }
    if (max != null) {
      facts.put("statements_max", Long.toString(max));
    }
    if (evicting) {
      return ItemResult.warning(
          Reasons.PG_STAT_STATEMENTS_EVICTING, PostgresHints.evicting(probe), null, facts);
    }
    if (truncated) {
      facts.put("truncated", "true");
      return ItemResult.warning(
          Reasons.QUERY_STATS_TRUNCATED, Reasons.hint(Reasons.QUERY_STATS_TRUNCATED), null, facts);
    }
    return ItemResult.ok(facts);
  }

  /** A statement cancelled by its timeout, or one not started because the run's budget is spent. */
  static boolean timedOut(SQLException e) {
    return e instanceof java.sql.SQLTimeoutException || "57014".equals(e.getSQLState());
  }

  /** Reads the texts of the given rows in one statement (by query id, then matched by key). */
  private static Map<String, Text> texts(
      SqlSession sql, PostgresStatementsSql.Layout layout, boolean wrapper96, Set<String> keys)
      throws SQLException {
    Set<Long> ids = new LinkedHashSet<>();
    for (String k : keys) {
      int colon = k.lastIndexOf(':');
      if (colon > 0) {
        try {
          ids.add(Long.parseLong(k.substring(colon + 1)));
        } catch (NumberFormatException e) {
          // not a key of this item
        }
      }
    }
    if (ids.isEmpty()) {
      return Map.of();
    }
    StringBuilder list = new StringBuilder();
    for (Long id : ids) {
      if (list.length() > 0) {
        list.append(',');
      }
      list.append(id);
    }
    Map<String, Text> out = new HashMap<>();
    for (Object[] r :
        sql.query(
            layout.texts(wrapper96),
            PostgresStatementsSql.MAX_ROWS,
            rs ->
                new Object[] {
                  key(rs.getLong(1), rs.getLong(2), rs.getLong(3)),
                  rs.getString(4),
                  rs.getBoolean(5)
                },
            list.toString())) {
      String key = (String) r[0];
      String text = (String) r[1];
      if (keys.contains(key) && text != null) {
        out.put(key, new Text(text, (Boolean) r[2]));
      }
    }
    return out;
  }

  /** The row key: {@code userid:dbid:queryid}, as pg_stat_activity's ids give it too (14+). */
  static String key(long userId, long dbId, long queryId) {
    return userId + ":" + dbId + ":" + queryId;
  }

  private static Stat stat(ResultSet r) throws SQLException {
    long userId = r.getLong(1);
    long dbId = r.getLong(2);
    Long queryId = Cols.longOrNull(r, 3);
    Map<QueryStatColumn, Double> extra = new EnumMap<>(QueryStatColumn.class);
    put(extra, QueryStatColumn.SHARED_BLKS_HIT, Cols.doubleOrNull(r, 9));
    put(extra, QueryStatColumn.SHARED_BLKS_READ, Cols.doubleOrNull(r, 10));
    put(extra, QueryStatColumn.TEMP_BLKS_READ, Cols.doubleOrNull(r, 11));
    put(extra, QueryStatColumn.TEMP_BLKS_WRITTEN, Cols.doubleOrNull(r, 12));
    put(extra, QueryStatColumn.BLK_READ_TIME_MS, Cols.doubleOrNull(r, 13));
    put(extra, QueryStatColumn.BLK_WRITE_TIME_MS, Cols.doubleOrNull(r, 14));
    put(extra, QueryStatColumn.SHARED_BLKS_DIRTIED, Cols.doubleOrNull(r, 17));
    put(extra, QueryStatColumn.SHARED_BLKS_WRITTEN, Cols.doubleOrNull(r, 18));
    put(extra, QueryStatColumn.LOCAL_BLKS_HIT, Cols.doubleOrNull(r, 19));
    put(extra, QueryStatColumn.LOCAL_BLKS_READ, Cols.doubleOrNull(r, 20));
    put(extra, QueryStatColumn.WAL_RECORDS, Cols.doubleOrNull(r, 21));
    put(extra, QueryStatColumn.WAL_FPI, Cols.doubleOrNull(r, 22));
    put(extra, QueryStatColumn.WAL_BYTES, Cols.doubleOrNull(r, 23));
    put(extra, QueryStatColumn.PLANS, Cols.doubleOrNull(r, 24));
    put(extra, QueryStatColumn.PLAN_TIME_MS, Cols.doubleOrNull(r, 25));
    return new Stat(
        queryId == null ? "" : key(userId, dbId, queryId),
        queryId,
        r.getString(4),
        r.getString(5),
        r.getLong(6),
        r.getDouble(7),
        r.getLong(8),
        Cols.instant(r, 15),
        r.getLong(16),
        extra);
  }

  private static void put(
      Map<QueryStatColumn, Double> extra, QueryStatColumn column, @Nullable Double value) {
    if (value != null) {
      extra.put(column, value);
    }
  }

  private record Stat(
      String key,
      @Nullable Long queryId,
      @Nullable String database,
      @Nullable String user,
      long calls,
      double totalMs,
      long rows,
      @Nullable Instant since,
      long inView,
      Map<QueryStatColumn, Double> extra) {}

  private record Text(String text, boolean cut) {}
}
