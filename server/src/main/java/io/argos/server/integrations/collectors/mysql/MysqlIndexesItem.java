/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.mysql;

import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.collectors.Cols;
import io.argos.server.integrations.spi.Capability;
import io.argos.server.integrations.spi.CollectionContext;
import io.argos.server.integrations.spi.FixedSql;
import io.argos.server.integrations.spi.ItemResult;
import io.argos.server.integrations.spi.SqlSession;
import io.argos.server.integrations.spi.dbm.IndexInfo;
import io.argos.server.integrations.spi.dbm.IndexSnapshot;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * {@code mysql_indexes} (docs/21 section 2, for the unused and duplicate index recommendations):
 * every hour the indexes of the user schemas with their key columns ({@code
 * information_schema.STATISTICS}; an expression of a functional index, 8.0.13+, as MySQL prints
 * it), their use since the server started ({@code
 * performance_schema.table_io_waits_summary_by_index_usage.COUNT_STAR}, as {@code
 * sys.schema_unused_indexes}) and their size ({@code mysql.innodb_index_stats}, when the optional
 * grant of the setup SQL allows it).
 *
 * <p>Index definitions are visible only for schemas the account has a privilege on: the setup SQL
 * grants REFERENCES, which shows definitions without the data. Without it the item does not run: an
 * index list without columns and uniqueness would make the core recommend dropping unique indexes.
 */
final class MysqlIndexesItem extends MysqlItem {

  /** The item id. */
  static final String ID = "mysql_indexes";

  private static final String SYSTEM =
      " NOT IN ('mysql', 'performance_schema', 'information_schema', 'sys', 'argos')";

  static final FixedSql COLUMNS =
      FixedSql.of(
          "SELECT TABLE_SCHEMA, TABLE_NAME, INDEX_NAME, NON_UNIQUE, SEQ_IN_INDEX, COLUMN_NAME, NULL"
              + " FROM information_schema.STATISTICS WHERE TABLE_SCHEMA"
              + SYSTEM
              + " ORDER BY TABLE_SCHEMA, TABLE_NAME, INDEX_NAME, SEQ_IN_INDEX");

  /** With the expressions of functional key parts (MySQL 8.0.13+). */
  static final FixedSql COLUMNS_EXPRESSION =
      FixedSql.of(
          "SELECT TABLE_SCHEMA, TABLE_NAME, INDEX_NAME, NON_UNIQUE, SEQ_IN_INDEX, COLUMN_NAME,"
              + " EXPRESSION FROM information_schema.STATISTICS WHERE TABLE_SCHEMA"
              + SYSTEM
              + " ORDER BY TABLE_SCHEMA, TABLE_NAME, INDEX_NAME, SEQ_IN_INDEX");

  static final FixedSql USAGE =
      FixedSql.of(
          "SELECT OBJECT_SCHEMA, OBJECT_NAME, INDEX_NAME, COUNT_STAR FROM"
              + " performance_schema.table_io_waits_summary_by_index_usage WHERE INDEX_NAME IS NOT"
              + " NULL AND OBJECT_SCHEMA"
              + SYSTEM);

  static final FixedSql SIZES =
      FixedSql.of(
          "SELECT database_name, table_name, index_name, stat_value * @@innodb_page_size FROM"
              + " mysql.innodb_index_stats WHERE stat_name = 'size' AND database_name"
              + SYSTEM);

  MysqlIndexesItem(MysqlTargets targets) {
    super(targets);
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
    return Duration.ofMinutes(5);
  }

  @Override
  public boolean enabledByDefault() {
    return true;
  }

  @Override
  Capability capability(MysqlProbe probe) {
    if (probe.metadataHidden()) {
      return Capability.unavailable(
          Reasons.MYSQL_METADATA_HIDDEN, MysqlHints.metadataHidden(probe));
    }
    if (!probe.performanceSchemaUsable()) {
      return Capability.degraded(
          probe.performanceSchema()
              ? Reasons.PRIVILEGE_MISSING
              : Reasons.MYSQL_PERFORMANCE_SCHEMA_OFF,
          (probe.performanceSchema()
                  ? MysqlHints.performanceSchemaGrant(probe)
                  : MysqlHints.performanceSchemaOff(probe))
              + " Without it index use is not known.");
    }
    return Capability.available();
  }

  @Override
  ItemResult run(
      CollectionContext context, SqlSession sql, MysqlProbe probe, MysqlTargets.State state)
      throws SQLException {
    Instant at = context.clock().instant();
    boolean expression = probe.version().mysql80() && probe.version().atLeast(8, 0, 13);
    List<Object[]> rows =
        sql.query(
            expression ? COLUMNS_EXPRESSION : COLUMNS,
            SqlSession.MAX_ROWS,
            r ->
                new Object[] {
                  r.getString(1),
                  r.getString(2),
                  r.getString(3),
                  r.getLong(4),
                  r.getString(6),
                  r.getString(7)
                });
    boolean truncated = rows.size() >= SqlSession.MAX_ROWS;

    Map<String, Long> usage = new HashMap<>();
    boolean usageKnown = false;
    if (probe.performanceSchemaUsable()) {
      for (Object[] u :
          sql.query(
              USAGE,
              SqlSession.MAX_ROWS,
              r ->
                  new Object[] {
                    r.getString(1), r.getString(2), r.getString(3), Cols.longOrNull(r, 4)
                  })) {
        if (u[3] != null) {
          usage.put(key((String) u[0], (String) u[1], (String) u[2]), (Long) u[3]);
        }
      }
      usageKnown = true;
    }

    Map<String, Long> sizes = new HashMap<>();
    boolean sizesKnown = true;
    try {
      for (Object[] s :
          sql.query(
              SIZES,
              SqlSession.MAX_ROWS,
              r ->
                  new Object[] {
                    r.getString(1), r.getString(2), r.getString(3), Cols.longOrNull(r, 4)
                  })) {
        if (s[3] != null) {
          sizes.put(key((String) s[0], (String) s[1], (String) s[2]), (Long) s[3]);
        }
      }
    } catch (SQLException e) {
      MysqlProbe.rethrowBroken(e);
      if (!MysqlProbe.refusedOrMissing(e)) {
        throw e;
      }
      sizesKnown = false;
    }

    // Rows come ordered by schema, table, index and position.
    Map<String, Building> indexes = new LinkedHashMap<>();
    for (Object[] r : rows) {
      String schema = (String) r[0];
      String table = (String) r[1];
      String index = (String) r[2];
      if (schema == null || table == null || index == null) {
        continue;
      }
      String k = key(schema, table, index);
      Building b =
          indexes.computeIfAbsent(k, x -> new Building(schema, table, index, ((Long) r[3]) == 0L));
      String column = r[4] != null ? (String) r[4] : (String) r[5];
      if (column != null) {
        b.columns.add(column);
      }
    }
    List<IndexInfo> out = new ArrayList<>(indexes.size());
    for (Map.Entry<String, Building> e : indexes.entrySet()) {
      Building b = e.getValue();
      boolean primary = b.index.equals("PRIMARY");
      Long scans = usageKnown ? usage.getOrDefault(e.getKey(), 0L) : null;
      out.add(
          new IndexInfo(
              b.schema,
              b.schema,
              b.table,
              b.index,
              b.columns,
              b.unique || primary,
              primary,
              scans,
              sizes.get(e.getKey())));
    }
    context.dbm().indexes(context.target(), new IndexSnapshot(at, out, truncated));
    Map<String, String> facts = new LinkedHashMap<>();
    facts.put("indexes", Integer.toString(out.size()));
    facts.put("usage", usageKnown ? "performance_schema" : "unknown");
    facts.put("sizes", sizesKnown ? "innodb_index_stats" : "not readable");
    if (truncated) {
      facts.put("truncated", "true");
    }
    return ItemResult.ok(facts);
  }

  private static String key(
      @Nullable String schema, @Nullable String table, @Nullable String index) {
    return schema + "\u0000" + table + "\u0000" + index;
  }

  /** An index while its columns are read. */
  private static final class Building {
    final String schema;
    final String table;
    final String index;
    final boolean unique;
    final List<String> columns = new ArrayList<>();

    Building(String schema, String table, String index, boolean unique) {
      this.schema = schema;
      this.table = table;
      this.index = index;
      this.unique = unique;
    }
  }
}
