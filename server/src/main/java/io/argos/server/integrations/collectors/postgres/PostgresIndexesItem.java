/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.postgres;

import io.argos.server.integrations.collectors.Cols;
import io.argos.server.integrations.collectors.postgres.PostgresShared.PostgresTargetState;
import io.argos.server.integrations.spi.Capability;
import io.argos.server.integrations.spi.CollectionContext;
import io.argos.server.integrations.spi.FixedSql;
import io.argos.server.integrations.spi.ItemResult;
import io.argos.server.integrations.spi.SqlSession;
import io.argos.server.integrations.spi.dbm.IndexInfo;
import io.argos.server.integrations.spi.dbm.IndexSnapshot;
import io.argos.server.integrations.spi.dbm.TableStat;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * {@code pg_indexes} (docs/21 section 3.1, "인덱스"): the indexes of the connected database outside
 * the system schemas, largest first, at most {@value #MAX_INDEXES}: key columns (expressions as the
 * server prints them, {@code INCLUDE} columns left out from 11), unique and primary flags, scans
 * since the statistics reset ({@code pg_stat_all_indexes.idx_scan}, local to this server: a standby
 * counts its own) and the size from {@code pg_class.relpages} (as of the last VACUUM or ANALYZE; no
 * file is read). The core finds unused and duplicate indexes. Catalogs are readable by every
 * account: no privilege is needed.
 *
 * <p>With the indexes it reads the scan statistics of the largest {@value #MAX_TABLES} user tables
 * ({@code pg_stat_user_tables}: live rows, sequential scans and the rows they read, index scans,
 * and the size from {@code relpages}), the evidence of the missing index recommendation besides the
 * stored plans (ADR-0011 C-323, Datadog DBM "Missing Index"). The statistics view is readable by
 * every account.
 */
public final class PostgresIndexesItem extends PostgresItem {

  /** The item id. */
  public static final String ID = "pg_indexes";

  /** Most indexes per snapshot. */
  public static final int MAX_INDEXES = 5_000;

  /** Most tables with scan statistics per snapshot. */
  public static final int MAX_TABLES = 5_000;

  /** The scan statistics of the user tables, largest first (ADR-0011 C-323). */
  static final FixedSql TABLES =
      FixedSql.of(
          "SELECT s.schemaname::text, s.relname::text, s.n_live_tup, s.seq_scan, s.seq_tup_read,"
              + " s.idx_scan, c.relpages::bigint * current_setting('block_size')::bigint"
              + " FROM pg_stat_user_tables s JOIN pg_class c ON c.oid = s.relid"
              + " ORDER BY c.relpages DESC, c.oid LIMIT 5001");

  private static final String COLUMNS =
      "SELECT n.nspname::text, t.relname::text, c.relname::text, i.indisunique, i.indisprimary,"
          + " s.idx_scan, c.relpages::bigint * current_setting('block_size')::bigint,"
          + " ARRAY(SELECT pg_get_indexdef(i.indexrelid, k, true)"
          + " FROM generate_series(1, ";

  private static final String TAIL =
      ") AS k ORDER BY k)"
          + " FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid"
          + " JOIN pg_class t ON t.oid = i.indrelid"
          + " JOIN pg_namespace n ON n.oid = c.relnamespace"
          + " LEFT JOIN pg_stat_all_indexes s ON s.indexrelid = i.indexrelid"
          + " WHERE n.nspname NOT IN ('pg_catalog', 'information_schema')"
          + " AND n.nspname !~ '^pg_toast' AND n.nspname !~ '^pg_temp_'"
          + " ORDER BY c.relpages DESC, c.oid LIMIT 5001";

  private static final FixedSql INDEXES_11 = FixedSql.of(COLUMNS + "i.indnkeyatts" + TAIL);

  private static final FixedSql INDEXES_96 = FixedSql.of(COLUMNS + "i.indnatts" + TAIL);

  /** Creates the item. */
  public PostgresIndexesItem(PostgresShared shared) {
    super(shared);
  }

  @Override
  public String id() {
    return ID;
  }

  @Override
  public Duration defaultInterval() {
    return Duration.ofHours(1);
  }

  @Override
  public Duration minimumInterval() {
    return Duration.ofMinutes(10);
  }

  @Override
  public boolean enabledByDefault() {
    return true;
  }

  @Override
  Capability capability(PostgresProbe p) {
    return Capability.available();
  }

  @Override
  ItemResult run(
      CollectionContext context, SqlSession sql, PostgresProbe probe, PostgresTargetState state)
      throws SQLException {
    Instant at = context.clock().instant();
    String database = probe.database();
    List<IndexInfo> indexes =
        sql.query(
            probe.versionNum() >= 110_000 ? INDEXES_11 : INDEXES_96,
            MAX_INDEXES + 1,
            r ->
                new IndexInfo(
                    database,
                    r.getString(1),
                    r.getString(2),
                    r.getString(3),
                    Cols.strings(r, 8),
                    r.getBoolean(4),
                    r.getBoolean(5),
                    Cols.longOrNull(r, 6),
                    Cols.longOrNull(r, 7)));
    boolean truncated = indexes.size() > MAX_INDEXES;
    if (truncated) {
      indexes = indexes.subList(0, MAX_INDEXES);
    }
    List<TableStat> tables =
        sql.query(
            TABLES,
            MAX_TABLES + 1,
            r ->
                new TableStat(
                    database,
                    r.getString(1),
                    r.getString(2),
                    Cols.longOrNull(r, 3),
                    Cols.longOrNull(r, 4),
                    Cols.longOrNull(r, 5),
                    Cols.longOrNull(r, 6),
                    Cols.longOrNull(r, 7)));
    if (tables.size() > MAX_TABLES) {
      tables = tables.subList(0, MAX_TABLES);
    }
    context
        .dbm()
        .indexes(context.target(), new IndexSnapshot(at, indexes, truncated, List.of(), tables));
    return ItemResult.ok(
        Map.of(
            "indexes", Integer.toString(indexes.size()),
            "tables", Integer.toString(tables.size()),
            "database", database,
            "truncated", Boolean.toString(truncated)));
  }
}
