/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.oracle;

import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.collectors.Cols;
import io.argos.server.integrations.collectors.oracle.OracleShared.OracleTargetState;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The Oracle item {@value #ID} (docs/21 sections 2, 3.1 and 3.2): the cumulative statistics of the
 * statements in the shared pool ({@code V$SQLSTATS}, which Oracle keeps cheaply apart from the
 * library cache; no AWR, no {@code DBA_HIST_*}) every 60 seconds, handed to the DBM core as they
 * are.
 *
 * <ul>
 *   <li>Only rows active recently are read ({@code LAST_ACTIVE_TIME} within twice the time since
 *       the previous poll, at least five minutes), the most elapsed time first, at most {@value
 *       SqlSession#MAX_ROWS} rows (else {@code query_stats_truncated}).
 *   <li>A row is one statement and plan ({@code sourceId} = {@code sql_id:plan_hash_value}, with
 *       {@code :con_id} on 12c and later, so the rows of pluggable databases stay apart when Argos
 *       reads from the root). {@code V$SQLSTATS} has no load time: a statement aged out and loaded
 *       again shows as a lower execution count, which the core treats as a restart. The {@code
 *       DELTA_*} columns are not read (the core computes increases).
 *   <li>Columns: executions, elapsed time, rows processed, CPU time, buffer gets, disk reads,
 *       fetches, parse calls, the user IO, application (row locks), concurrency, cluster and PL/SQL
 *       times, physical read and write bytes and direct writes. The user is not given ({@code
 *       V$SQLSTATS} has no parsing schema) and Oracle counts no errors per statement.
 *   <li>Texts ({@code SQL_FULLTEXT}) are read only for rows the core asks for, at most {@value
 *       #MAX_TEXTS} per poll; a statement no longer in the shared pool is not asked again.
 *   <li>The poll's reset time is the instance's start time.
 * </ul>
 */
public final class OracleQueryMetricsItem extends OracleItem {

  /** The item id. */
  public static final String ID = "oracle_query_metrics";

  /** Texts read per poll at most. */
  static final int MAX_TEXTS = 1_000;

  /** The shortest lookback of a poll. */
  static final Duration MIN_LOOKBACK = Duration.ofMinutes(5);

  /** The longest lookback of a poll. */
  static final Duration MAX_LOOKBACK = Duration.ofHours(6);

  /** A new item on {@code shared}. */
  public OracleQueryMetricsItem(OracleShared shared) {
    super(shared);
  }

  @Override
  public String id() {
    return ID;
  }

  @Override
  public Duration defaultInterval() {
    return Duration.ofSeconds(60);
  }

  @Override
  public Duration minimumInterval() {
    return Duration.ofSeconds(30);
  }

  @Override
  List<String> views() {
    return List.of("V$SQLSTATS", "V$INSTANCE");
  }

  @Override
  Capability capability(OracleProbe probe) {
    if (!probe.timedStatistics()) {
      return Capability.degraded(
          Reasons.ORACLE_TIMED_STATISTICS_OFF, Reasons.hint(Reasons.ORACLE_TIMED_STATISTICS_OFF));
    }
    return Capability.available();
  }

  @Override
  public ItemResult collect(CollectionContext context) throws SQLException {
    OracleProbe probe = probe(context);
    ItemResult skipped = throttled(context);
    if (skipped != null) {
      return skipped;
    }
    TargetInfo target = context.target();
    OracleTargetState st = shared.state(target);
    SqlSession sql = metered(context);
    Instant at = context.clock().instant();
    Duration lookback = lookback(st.statementsPolledAt, at);
    List<Row> read =
        sql.query(
            probe.containerColumns() ? OracleSql.QUERY_STATS_12 : OracleSql.QUERY_STATS_11,
            SqlSession.MAX_ROWS,
            OracleQueryMetricsItem::row,
            lookback.toSeconds(),
            SqlSession.MAX_ROWS);
    st.statementsPolledAt = at;
    List<Instant> started = sql.query(OracleSql.STARTED, 1, r -> utc(r, 1));
    Instant startedAt = started.isEmpty() ? null : started.get(0);
    DbmSink sink = context.dbm();
    int texts = 0;
    int pending = 0;
    List<QueryStatRow> rows = new ArrayList<>(read.size());
    for (Row r : read) {
      String text = null;
      boolean truncated = false;
      if (!st.noText.contains(r.sqlId) && sink.needsText(target, r.sourceId)) {
        if (texts < MAX_TEXTS && !runningOut(context)) {
          List<String> t = sql.query(OracleSql.STATEMENT_TEXT, 1, x -> x.getString(1), r.sqlId);
          texts++;
          if (t.isEmpty() || t.get(0) == null) {
            st.noText.add(r.sqlId);
          } else {
            text = cut(t.get(0), OracleSql.TEXT_LIMIT);
            truncated = wasCut(t.get(0), OracleSql.TEXT_LIMIT);
          }
        } else {
          pending++;
        }
      }
      rows.add(
          new QueryStatRow(
              r.sourceId,
              probe.container(r.conId),
              null,
              text,
              truncated,
              null,
              r.executions,
              r.elapsedMicros / 1000.0,
              r.rows,
              null,
              r.extra,
              null));
    }
    boolean full = read.size() >= SqlSession.MAX_ROWS;
    sink.queryStats(target, new QueryStatPoll(at, startedAt, rows, full));
    Map<String, String> facts = new LinkedHashMap<>();
    facts.put("rows", Integer.toString(rows.size()));
    facts.put("texts_read", Integer.toString(texts));
    if (pending > 0) {
      facts.put("texts_pending", Integer.toString(pending));
    }
    facts.put("lookback_seconds", Long.toString(lookback.toSeconds()));
    if (full) {
      return ItemResult.warning(
          Reasons.QUERY_STATS_TRUNCATED,
          Reasons.hint(Reasons.QUERY_STATS_TRUNCATED),
          "more than "
              + SqlSession.MAX_ROWS
              + " statements were active in the last "
              + lookback.toSeconds()
              + " seconds",
          facts);
    }
    return ItemResult.ok(facts);
  }

  /** The lookback of a poll: twice the time since the previous one, within the bounds. */
  static Duration lookback(@Nullable Instant previous, Instant now) {
    if (previous == null || !now.isAfter(previous)) {
      return MIN_LOOKBACK;
    }
    Duration twice = Duration.between(previous, now).multipliedBy(2);
    if (twice.compareTo(MIN_LOOKBACK) < 0) {
      return MIN_LOOKBACK;
    }
    return twice.compareTo(MAX_LOOKBACK) > 0 ? MAX_LOOKBACK : twice;
  }

  private static Row row(ResultSet r) throws SQLException {
    String sqlId = r.getString(1);
    Long plan = Cols.longOrNull(r, 2);
    Long con = Cols.longOrNull(r, 19);
    Integer conId = con == null ? null : con.intValue();
    EnumMap<QueryStatColumn, Double> extra = new EnumMap<>(QueryStatColumn.class);
    Double cpu = Cols.doubleOrNull(r, 6);
    if (cpu != null) {
      extra.put(QueryStatColumn.CPU_TIME_MS, cpu / 1000.0);
    }
    put(extra, QueryStatColumn.BUFFER_GETS, Cols.doubleOrNull(r, 7));
    put(extra, QueryStatColumn.DISK_READS, Cols.doubleOrNull(r, 8));
    put(extra, QueryStatColumn.FETCHES, Cols.doubleOrNull(r, 9));
    put(extra, QueryStatColumn.PARSE_CALLS, Cols.doubleOrNull(r, 10));
    // wait times are microseconds in V$SQLSTATS, milliseconds in the contract
    micros(extra, QueryStatColumn.USER_IO_WAIT_TIME_MS, Cols.doubleOrNull(r, 11));
    micros(extra, QueryStatColumn.APPLICATION_WAIT_TIME_MS, Cols.doubleOrNull(r, 12));
    micros(extra, QueryStatColumn.CONCURRENCY_WAIT_TIME_MS, Cols.doubleOrNull(r, 13));
    micros(extra, QueryStatColumn.CLUSTER_WAIT_TIME_MS, Cols.doubleOrNull(r, 14));
    micros(extra, QueryStatColumn.PLSQL_EXEC_TIME_MS, Cols.doubleOrNull(r, 15));
    put(extra, QueryStatColumn.PHYSICAL_READ_BYTES, Cols.doubleOrNull(r, 16));
    put(extra, QueryStatColumn.PHYSICAL_WRITE_BYTES, Cols.doubleOrNull(r, 17));
    put(extra, QueryStatColumn.DIRECT_WRITES, Cols.doubleOrNull(r, 18));
    String id = sourceId(sqlId, plan, conId);
    return new Row(
        id == null ? "unknown" : id,
        sqlId == null ? "" : sqlId,
        conId,
        r.getLong(3),
        r.getLong(4),
        r.getLong(5),
        extra);
  }

  /** A {@code TIMESTAMP} column that holds UTC, as an instant; null for SQL NULL. */
  static @Nullable Instant utc(ResultSet rs, int column) throws SQLException {
    java.sql.Timestamp t =
        rs.getTimestamp(
            column, java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC")));
    return t == null ? null : t.toInstant();
  }

  private static void put(
      Map<QueryStatColumn, Double> extra, QueryStatColumn c, @Nullable Double v) {
    if (v != null) {
      extra.put(c, v);
    }
  }

  private static void micros(
      Map<QueryStatColumn, Double> extra, QueryStatColumn c, @Nullable Double v) {
    if (v != null) {
      extra.put(c, v / 1000.0);
    }
  }

  /** One statistics row as read. */
  private record Row(
      String sourceId,
      String sqlId,
      @Nullable Integer conId,
      long executions,
      long elapsedMicros,
      long rows,
      Map<QueryStatColumn, Double> extra) {}
}
