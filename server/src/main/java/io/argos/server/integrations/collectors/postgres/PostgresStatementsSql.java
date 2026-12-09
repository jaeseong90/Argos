/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.postgres;

import io.argos.server.integrations.spi.FixedSql;

/**
 * The fixed statements that read {@code pg_stat_statements} (docs/21 section 3.1), one set per
 * column layout of its SQL API (the layout is read from the installed function's output columns,
 * not from the server version: an extension not updated after {@code pg_upgrade} keeps its old
 * columns). Statistics are read with {@code showtext => false} (no query text file read) ordered by
 * total time, top-level rows only from 1.9 on (nested statements under {@code
 * pg_stat_statements.track = all} would count their time twice); texts are read only for the rows
 * the core lacks, cut at {@link #MAX_TEXT} characters.
 *
 * <table>
 *   <caption>Layouts</caption>
 *   <tr><th>Layout</th><th>Extension</th><th>PostgreSQL</th><th>Differences read</th></tr>
 *   <tr><td>V1_4</td><td>1.4 to 1.7</td><td>9.6 to 12</td><td>{@code total_time},
 *       {@code blk_read_time}</td></tr>
 *   <tr><td>V1_8</td><td>1.8</td><td>13</td><td>{@code total_exec_time}</td></tr>
 *   <tr><td>V1_9</td><td>1.9, 1.10</td><td>14 to 16</td><td>+ {@code toplevel},
 *       {@code pg_stat_statements_info}</td></tr>
 *   <tr><td>V1_11</td><td>1.11+</td><td>17+</td><td>{@code shared_/local_blk_read_time},
 *       {@code stats_since}</td></tr>
 * </table>
 *
 * <p>Result columns of {@link Layout#stats}: userid, dbid, queryid, database, user, calls, total
 * time (ms), rows, shared blocks hit, shared blocks read, temp blocks read, temp blocks written,
 * block read time (ms), block write time (ms), entry since, rows in the view, shared blocks
 * dirtied, shared blocks written, local blocks hit, local blocks read, WAL records, WAL full page
 * images, WAL bytes, plans, plan time (ms) (the last five null before 1.8). Of {@link
 * Layout#texts}: userid, dbid, queryid, text (cut), cut.
 */
public final class PostgresStatementsSql {
  private PostgresStatementsSql() {}

  /** Most rows read per poll. */
  public static final int MAX_ROWS = 10_000;

  /** Longest text read. */
  public static final int MAX_TEXT = 16_384;

  // Columns 17 to 25: shared_blks_dirtied, shared_blks_written, local_blks_hit, local_blks_read,
  // wal_records, wal_fpi, wal_bytes, plans, total_plan_time (the last five from 1.8, PostgreSQL
  // 13).
  private static final String EXTRA_1_4 =
      ", s.shared_blks_dirtied, s.shared_blks_written, s.local_blks_hit, s.local_blks_read,"
          + " NULL::bigint, NULL::bigint, NULL::float8, NULL::bigint, NULL::float8";

  private static final String EXTRA_1_8 =
      ", s.shared_blks_dirtied, s.shared_blks_written, s.local_blks_hit, s.local_blks_read,"
          + " s.wal_records, s.wal_fpi, s.wal_bytes::float8, s.plans, s.total_plan_time";

  private static final String JOINS =
      " LEFT JOIN pg_database d ON d.oid = s.dbid LEFT JOIN pg_roles r ON r.oid = s.userid";

  private static final FixedSql STATS_1_4 =
      FixedSql.of(
          "SELECT s.userid::bigint, s.dbid::bigint, s.queryid, d.datname::text, r.rolname::text,"
              + " s.calls, s.total_time, s.rows, s.shared_blks_hit, s.shared_blks_read,"
              + " s.temp_blks_read, s.temp_blks_written, s.blk_read_time, s.blk_write_time,"
              + " NULL::timestamptz, count(*) OVER ()"
              + EXTRA_1_4
              + " FROM pg_stat_statements(false) s"
              + JOINS
              + " ORDER BY s.total_time DESC LIMIT 10000");

  private static final FixedSql STATS_1_4_WRAPPER =
      FixedSql.of(
          "SELECT s.userid::bigint, s.dbid::bigint, s.queryid, d.datname::text, r.rolname::text,"
              + " s.calls, s.total_time, s.rows, s.shared_blks_hit, s.shared_blks_read,"
              + " s.temp_blks_read, s.temp_blks_written, s.blk_read_time, s.blk_write_time,"
              + " NULL::timestamptz, count(*) OVER ()"
              + EXTRA_1_4
              + " FROM argos.pg_stat_statements(false) s"
              + JOINS
              + " ORDER BY s.total_time DESC LIMIT 10000");

  private static final FixedSql STATS_1_8 =
      FixedSql.of(
          "SELECT s.userid::bigint, s.dbid::bigint, s.queryid, d.datname::text, r.rolname::text,"
              + " s.calls, s.total_exec_time, s.rows, s.shared_blks_hit, s.shared_blks_read,"
              + " s.temp_blks_read, s.temp_blks_written, s.blk_read_time, s.blk_write_time,"
              + " NULL::timestamptz, count(*) OVER ()"
              + EXTRA_1_8
              + " FROM pg_stat_statements(false) s"
              + JOINS
              + " ORDER BY s.total_exec_time DESC LIMIT 10000");

  private static final FixedSql STATS_1_9 =
      FixedSql.of(
          "SELECT s.userid::bigint, s.dbid::bigint, s.queryid, d.datname::text, r.rolname::text,"
              + " s.calls, s.total_exec_time, s.rows, s.shared_blks_hit, s.shared_blks_read,"
              + " s.temp_blks_read, s.temp_blks_written, s.blk_read_time, s.blk_write_time,"
              + " NULL::timestamptz, count(*) OVER ()"
              + EXTRA_1_8
              + " FROM pg_stat_statements(false) s"
              + JOINS
              + " WHERE s.toplevel ORDER BY s.total_exec_time DESC LIMIT 10000");

  private static final FixedSql STATS_1_11 =
      FixedSql.of(
          "SELECT s.userid::bigint, s.dbid::bigint, s.queryid, d.datname::text, r.rolname::text,"
              + " s.calls, s.total_exec_time, s.rows, s.shared_blks_hit, s.shared_blks_read,"
              + " s.temp_blks_read, s.temp_blks_written,"
              + " s.shared_blk_read_time + s.local_blk_read_time,"
              + " s.shared_blk_write_time + s.local_blk_write_time,"
              + " s.stats_since, count(*) OVER ()"
              + EXTRA_1_8
              + " FROM pg_stat_statements(false) s"
              + JOINS
              + " WHERE s.toplevel ORDER BY s.total_exec_time DESC LIMIT 10000");

  private static final FixedSql TEXTS =
      FixedSql.of(
          "SELECT s.userid::bigint, s.dbid::bigint, s.queryid, left(s.query, 16384),"
              + " length(s.query) > 16384"
              + " FROM pg_stat_statements(true) s"
              + " WHERE s.queryid = ANY (string_to_array(?, ',')::bigint[])");

  private static final FixedSql TEXTS_WRAPPER =
      FixedSql.of(
          "SELECT s.userid::bigint, s.dbid::bigint, s.queryid, left(s.query, 16384),"
              + " length(s.query) > 16384"
              + " FROM argos.pg_stat_statements(true) s"
              + " WHERE s.queryid = ANY (string_to_array(?, ',')::bigint[])");

  private static final FixedSql TEXTS_TOPLEVEL =
      FixedSql.of(
          "SELECT s.userid::bigint, s.dbid::bigint, s.queryid, left(s.query, 16384),"
              + " length(s.query) > 16384"
              + " FROM pg_stat_statements(true) s"
              + " WHERE s.toplevel AND s.queryid = ANY (string_to_array(?, ',')::bigint[])");

  /** When the statistics were last reset and how many entries were discarded (1.9+). */
  static final FixedSql INFO =
      FixedSql.of("SELECT stats_reset, dealloc FROM pg_stat_statements_info");

  /** The entry limit (pg_stat_statements.max), or null when the library is not loaded. */
  static final FixedSql MAX = FixedSql.of("SELECT current_setting('pg_stat_statements.max', true)");

  /** A column layout. */
  public enum Layout {
    V1_4,
    V1_8,
    V1_9,
    V1_11;

    /** The statistics statement (9.6: the wrapper's when {@code wrapper96}). */
    public FixedSql stats(boolean wrapper96) {
      return switch (this) {
        case V1_4 -> wrapper96 ? STATS_1_4_WRAPPER : STATS_1_4;
        case V1_8 -> STATS_1_8;
        case V1_9 -> STATS_1_9;
        case V1_11 -> STATS_1_11;
      };
    }

    /** The text statement. */
    public FixedSql texts(boolean wrapper96) {
      return switch (this) {
        case V1_4 -> wrapper96 ? TEXTS_WRAPPER : TEXTS;
        case V1_8 -> TEXTS;
        case V1_9, V1_11 -> TEXTS_TOPLEVEL;
      };
    }

    /** Whether rows carry {@code stats_since}. */
    public boolean entrySince() {
      return this == V1_11;
    }
  }
}
