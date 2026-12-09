/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.sqlserver;

import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.collectors.Cols;
import io.argos.server.integrations.collectors.sqlserver.SqlServerShared.SqlServerTargetState;
import io.argos.server.integrations.spi.Capability;
import io.argos.server.integrations.spi.CollectionContext;
import io.argos.server.integrations.spi.FixedSql;
import io.argos.server.integrations.spi.ItemResult;
import io.argos.server.integrations.spi.SqlSession;
import io.argos.server.integrations.spi.TargetInfo;
import io.argos.server.integrations.spi.dbm.DbmSink;
import io.argos.server.integrations.spi.dbm.ProcedureStatRow;
import io.argos.server.integrations.spi.dbm.QueryStatColumn;
import io.argos.server.integrations.spi.dbm.QueryStatPoll;
import io.argos.server.integrations.spi.dbm.QueryStatRow;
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
 * The SQL Server item {@value #ID} (docs/21 sections 2, 3.1 and 3.2): the cumulative statistics of
 * the statements in the plan cache ({@code sys.dm_exec_query_stats}; Query Store is not used, it is
 * per database and off on many servers) every 60 seconds, handed to the DBM core as they are.
 *
 * <ul>
 *   <li>Only rows executed recently are read ({@code last_execution_time} within twice the time
 *       since the previous poll, at least five minutes): a row missing from a poll did not run. The
 *       most total time first, at most {@value SqlSession#MAX_ROWS} rows (else the poll is
 *       truncated: {@code query_stats_truncated}).
 *   <li>A row is one statement of one cached plan: {@code sourceId} = query hash, a hash of the
 *       plan handle and the statement offset ({@link SqlServerRows#sourceId}); {@code entrySince} =
 *       {@code creation_time}, which changes when the statement recompiles ({@code
 *       plan_generation_num} grows and the counters restart), so the core sees the restart.
 *   <li>Columns: calls, total time ({@code total_elapsed_time}), rows ({@code total_rows}), worker
 *       (CPU) time, logical and physical reads, logical writes, memory grant (2016, 2014 SP2, 2012
 *       SP3) and spills (2017, 2016 SP2), by the probe's column checks. SQL Server counts no errors
 *       per statement ({@code errors} null), and the user is not given (the plan's {@code user_id}
 *       attribute does not name a login).
 *   <li>Texts are read only for rows the core asks for ({@link DbmSink#needsText}), one {@code
 *       sys.dm_exec_sql_text} call per row, at most {@value #MAX_TEXTS} per poll and while a
 *       quarter of the time budget is left; the rest are asked again next poll. Texts of encrypted
 *       modules cannot be read and are not asked again.
 *   <li>Each statement row names the module it belongs to ({@code schema.name} of a stored
 *       procedure, function or trigger, from the text lookup, remembered per row), and the poll
 *       carries the cumulative statistics of the cached stored procedures as whole modules ({@code
 *       sys.dm_exec_procedure_stats}, same lookback, at most {@value #MAX_PROCEDURES} rows): the
 *       "stored procedure" view of the top queries (docs/21 section 1).
 *   <li>The poll's reset time is the instance's start time: a restart empties the plan cache.
 * </ul>
 */
public final class SqlServerQueryMetricsItem extends SqlServerItem {

  /** The item id. */
  public static final String ID = "sqlserver_query_metrics";

  /** Texts read per poll at most. */
  static final int MAX_TEXTS = 1_000;

  /** Module (stored procedure) rows read per poll at most. */
  static final int MAX_PROCEDURES = 2_000;

  /** The shortest lookback of a poll. */
  static final Duration MIN_LOOKBACK = Duration.ofMinutes(5);

  /** The longest lookback of a poll. */
  static final Duration MAX_LOOKBACK = Duration.ofHours(6);

  /** A new item on {@code shared}. */
  public SqlServerQueryMetricsItem(SqlServerShared shared) {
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
  Capability capability(SqlServerProbe probe) {
    return probe.serverState() ? Capability.available() : noServerState(probe);
  }

  @Override
  public ItemResult collect(CollectionContext context) throws SQLException {
    SqlServerProbe probe = probe(context);
    ItemResult skipped = throttled(context);
    if (skipped != null) {
      return skipped;
    }
    TargetInfo target = context.target();
    SqlServerTargetState st = shared.state(target);
    SqlSession sql = metered(context);
    Instant at = context.clock().instant();
    Instant previous = st.statementsPolledAt;
    Duration lookback = lookback(previous, at);
    List<Row> read =
        sql.query(
            statistics(probe),
            SqlSession.MAX_ROWS,
            SqlServerQueryMetricsItem::row,
            SqlSession.MAX_ROWS,
            (int) lookback.toSeconds());
    st.statementsPolledAt = at;
    @Nullable Instant startedAt = null;
    List<Instant> start = sql.query(SqlServerSql.START_TIME, 1, r -> SqlServerRows.utc(r, 1));
    if (!start.isEmpty()) {
      startedAt = start.get(0);
    }
    DbmSink sink = context.dbm();
    int texts = 0;
    int pending = 0;
    List<QueryStatRow> rows = new ArrayList<>(read.size());
    for (Row r : read) {
      String text = null;
      boolean truncated = false;
      if (!st.noText.contains(r.sourceId) && sink.needsText(target, r.sourceId)) {
        if (texts < MAX_TEXTS && !runningOut(context)) {
          Text t = text(sql, r);
          texts++;
          String module = t == null ? null : module(t.schema, t.module);
          if (module != null) {
            st.modules.put(r.sourceId, module);
          }
          if (t == null || t.text == null) {
            st.noText.add(r.sourceId);
          } else {
            text = SqlServerRows.cut(t.text, SqlServerSql.TEXT_LIMIT);
            truncated = SqlServerRows.wasCut(t.text, SqlServerSql.TEXT_LIMIT);
          }
        } else {
          pending++;
        }
      }
      rows.add(
          new QueryStatRow(
              r.sourceId,
              r.database,
              null,
              text,
              truncated,
              r.created,
              r.calls,
              r.elapsedMicros / 1000.0,
              r.rows,
              null,
              r.extra,
              st.modules.get(r.sourceId)));
    }
    boolean full = read.size() >= SqlSession.MAX_ROWS;
    List<ProcedureStatRow> procedures = List.of();
    if (!runningOut(context)) {
      procedures =
          sql.query(
              SqlServerSql.PROCEDURE_STATS,
              MAX_PROCEDURES,
              SqlServerQueryMetricsItem::procedure,
              MAX_PROCEDURES,
              (int) lookback.toSeconds());
    }
    sink.queryStats(target, new QueryStatPoll(at, startedAt, rows, full, procedures));
    Map<String, String> facts = new LinkedHashMap<>();
    facts.put("rows", Integer.toString(rows.size()));
    facts.put("procedures", Integer.toString(procedures.size()));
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
              + " statements ran in the last "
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

  /** The statistics statement for the probe's columns. */
  static FixedSql statistics(SqlServerProbe probe) {
    if (probe.spillsColumn() && probe.grantColumn()) {
      return SqlServerSql.QUERY_STATS_SPILLS;
    }
    return probe.grantColumn() ? SqlServerSql.QUERY_STATS_GRANT : SqlServerSql.QUERY_STATS_2012;
  }

  private static Row row(java.sql.ResultSet r) throws SQLException {
    byte[] queryHash = r.getBytes(1);
    byte[] planHandle = r.getBytes(2);
    int start = r.getInt(3);
    byte[] sqlHandle = r.getBytes(5);
    String sourceId = SqlServerRows.sourceId(queryHash, planHandle, start);
    if (sourceId == null) {
      sourceId =
          "nohash:"
              + SqlServerRows.hash64(sqlHandle == null ? new byte[0] : sqlHandle)
              + ":"
              + start;
    }
    EnumMap<QueryStatColumn, Double> extra = new EnumMap<>(QueryStatColumn.class);
    put(extra, QueryStatColumn.WORKER_TIME_MS, Cols.doubleOrNull(r, 12), 1000.0);
    put(extra, QueryStatColumn.LOGICAL_READS, Cols.doubleOrNull(r, 13), 1);
    put(extra, QueryStatColumn.PHYSICAL_READS, Cols.doubleOrNull(r, 14), 1);
    put(extra, QueryStatColumn.LOGICAL_WRITES, Cols.doubleOrNull(r, 15), 1);
    put(extra, QueryStatColumn.MEMORY_GRANT_KB, Cols.doubleOrNull(r, 16), 1);
    put(extra, QueryStatColumn.SPILLS, Cols.doubleOrNull(r, 17), 1);
    return new Row(
        sourceId,
        sqlHandle,
        start,
        r.getInt(4),
        SqlServerRows.utc(r, 7),
        r.getLong(9),
        r.getLong(10),
        r.getLong(11),
        r.getString(18),
        extra);
  }

  /** One row of {@code sys.dm_exec_procedure_stats}. */
  private static ProcedureStatRow procedure(java.sql.ResultSet r) throws SQLException {
    int databaseId = r.getInt(1);
    int objectId = r.getInt(2);
    String type = r.getString(3);
    String name = r.getString(5);
    EnumMap<QueryStatColumn, Double> extra = new EnumMap<>(QueryStatColumn.class);
    put(extra, QueryStatColumn.WORKER_TIME_MS, Cols.doubleOrNull(r, 10), 1000.0);
    put(extra, QueryStatColumn.LOGICAL_READS, Cols.doubleOrNull(r, 11), 1);
    put(extra, QueryStatColumn.PHYSICAL_READS, Cols.doubleOrNull(r, 12), 1);
    put(extra, QueryStatColumn.LOGICAL_WRITES, Cols.doubleOrNull(r, 13), 1);
    return new ProcedureStatRow(
        "proc:" + databaseId + ":" + objectId,
        r.getString(6),
        r.getString(4),
        // The name is null when the login cannot see the database's metadata.
        name == null ? "object_id " + objectId : name,
        type == null ? null : type.strip(),
        SqlServerRows.utc(r, 7),
        r.getLong(8),
        r.getLong(9) / 1000.0,
        extra);
  }

  /** {@code schema.name} of a module, or null for a batch that is not one. */
  static @Nullable String module(@Nullable String schema, @Nullable String name) {
    if (name == null || name.isBlank()) {
      return null;
    }
    return schema == null || schema.isBlank() ? name : schema + "." + name;
  }

  private static void put(
      Map<QueryStatColumn, Double> extra, QueryStatColumn c, @Nullable Double v, double divisor) {
    if (v != null) {
      extra.put(c, v / divisor);
    }
  }

  private static @Nullable Text text(SqlSession sql, Row r) throws SQLException {
    if (r.sqlHandle == null) {
      return null;
    }
    List<Text> t =
        sql.query(
            SqlServerSql.STATEMENT_TEXT,
            1,
            x -> new Text(x.getString(1), x.getString(3), x.getString(4)),
            r.start,
            r.end,
            r.end,
            r.start,
            r.sqlHandle);
    return t.isEmpty() ? null : t.get(0);
  }

  /** One statistics row as read (the handle is kept only for the text lookup of this poll). */
  @SuppressWarnings("ArrayRecordComponent") // a JDBC parameter, never compared or hashed
  private record Row(
      String sourceId,
      byte @Nullable [] sqlHandle,
      int start,
      int end,
      @Nullable Instant created,
      long calls,
      long elapsedMicros,
      long rows,
      @Nullable String database,
      Map<QueryStatColumn, Double> extra) {}

  /** A statement text and the module it belongs to. */
  private record Text(@Nullable String text, @Nullable String schema, @Nullable String module) {}
}
