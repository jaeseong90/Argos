/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.oracle;

import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.collectors.Cols;
import io.argos.server.integrations.spi.CollectionContext;
import io.argos.server.integrations.spi.FixedSql;
import io.argos.server.integrations.spi.ItemResult;
import io.argos.server.integrations.spi.SqlSession;
import io.argos.server.integrations.spi.dbm.IndexInfo;
import io.argos.server.integrations.spi.dbm.IndexSnapshot;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The Oracle item {@value #ID} (docs/21 sections 2 and 3.1): the indexes of the application schemas
 * (Oracle's own schemas left out: {@code ORACLE_MAINTAINED} on 12c and later, a fixed list on 11g)
 * with their key columns, whether they enforce a primary key and their size from the optimizer
 * statistics ({@code LEAF_BLOCKS} times the block size), every hour, for the duplicate index
 * recommendation.
 *
 * <ul>
 *   <li>With SELECT on {@code DBA_INDEXES}, {@code DBA_IND_COLUMNS} and {@code DBA_CONSTRAINTS}
 *       every index is listed; without, only those of tables the account may access ({@code ALL_*}
 *       views) and the result warns ({@code oracle_index_scope_limited}).
 *   <li>Use counts are not read: Oracle tracks index use only through {@code ALTER INDEX ...
 *       MONITORING USAGE} (a DDL) or 12.2's {@code DBA_INDEX_USAGE}, which Argos leaves out until
 *       its licensing is confirmed; the unused index recommendation is not given for Oracle.
 * </ul>
 */
public final class OracleIndexesItem extends OracleItem {

  /** The item id. */
  public static final String ID = "oracle_indexes";

  /** Indexes read per run at most. */
  static final int MAX_INDEXES = 5_000;

  private static final List<String> DBA =
      List.of("DBA_INDEXES", "DBA_IND_COLUMNS", "DBA_CONSTRAINTS");

  /** A new item on {@code shared}. */
  public OracleIndexesItem(OracleShared shared) {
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
    return Duration.ofMinutes(5);
  }

  @Override
  List<String> views() {
    return List.of();
  }

  @Override
  public ItemResult collect(CollectionContext context) throws SQLException {
    OracleProbe probe = probe(context);
    ItemResult skipped = throttled(context);
    if (skipped != null) {
      return skipped;
    }
    SqlSession sql = metered(context);
    boolean dba = probe.missing(DBA).isEmpty();
    List<Ix> read;
    try {
      read = indexes(sql, dba, probe.twelve());
    } catch (SQLException e) {
      if (!dba || (e.getErrorCode() != ORA_942 && e.getErrorCode() != ORA_1031)) {
        throw e;
      }
      // The grant list could not be read and the account has no DBA_* views after all.
      dba = false;
      read = indexes(sql, false, probe.twelve());
    }
    FixedSql columns = columns(dba, probe.twelve());
    Map<String, List<String>> keyColumns = new HashMap<>();
    if (!read.isEmpty() && !runningOut(context)) {
      for (String[] c :
          sql.query(
              columns,
              SqlSession.MAX_ROWS,
              r -> new String[] {r.getString(1) + "." + r.getString(2), r.getString(3)},
              SqlSession.MAX_ROWS)) {
        if (c[1] != null) {
          keyColumns.computeIfAbsent(c[0], k -> new ArrayList<>()).add(c[1]);
        }
      }
    }
    String database = probe.containerName();
    List<IndexInfo> out = new ArrayList<>(read.size());
    for (Ix ix : read) {
      String index = ix.owner.equals(ix.tableOwner) ? ix.name : ix.owner + "." + ix.name;
      out.add(
          new IndexInfo(
              database,
              ix.tableOwner,
              ix.table,
              index,
              keyColumns.getOrDefault(ix.owner + "." + ix.name, List.of()),
              ix.unique,
              ix.primary,
              null,
              ix.leafBlocks == null ? null : ix.leafBlocks * probe.blockSize()));
    }
    boolean truncated = read.size() >= MAX_INDEXES;
    context
        .dbm()
        .indexes(context.target(), new IndexSnapshot(context.clock().instant(), out, truncated));
    Map<String, String> facts = new LinkedHashMap<>();
    facts.put("indexes", Integer.toString(out.size()));
    facts.put("scope", dba ? "dba" : "all");
    if (truncated) {
      facts.put("truncated", "true");
    }
    if (!dba) {
      return ItemResult.warning(
          Reasons.ORACLE_INDEX_SCOPE_LIMITED,
          Reasons.hint(Reasons.ORACLE_INDEX_SCOPE_LIMITED),
          null,
          facts);
    }
    return ItemResult.ok(facts);
  }

  /** One index row. */
  private record Ix(
      String owner,
      String name,
      String tableOwner,
      String table,
      boolean unique,
      @Nullable Long leafBlocks,
      boolean primary) {}

  private static List<Ix> indexes(SqlSession sql, boolean dba, boolean twelve) throws SQLException {
    FixedSql indexes =
        dba
            ? (twelve ? OracleSql.INDEXES_DBA_12 : OracleSql.INDEXES_DBA_11)
            : (twelve ? OracleSql.INDEXES_ALL_12 : OracleSql.INDEXES_ALL_11);
    return sql.query(
        indexes,
        MAX_INDEXES,
        r ->
            new Ix(
                nz(r.getString(1)),
                nz(r.getString(2)),
                nz(r.getString(3)),
                nz(r.getString(4)),
                "UNIQUE".equals(r.getString(5)),
                Cols.longOrNull(r, 7),
                r.getLong(8) > 0),
        MAX_INDEXES);
  }

  private static FixedSql columns(boolean dba, boolean twelve) {
    return dba
        ? (twelve ? OracleSql.INDEX_COLUMNS_DBA_12 : OracleSql.INDEX_COLUMNS_DBA_11)
        : (twelve ? OracleSql.INDEX_COLUMNS_ALL_12 : OracleSql.INDEX_COLUMNS_ALL_11);
  }

  private static String nz(@Nullable String s) {
    return s == null ? "" : s;
  }
}
