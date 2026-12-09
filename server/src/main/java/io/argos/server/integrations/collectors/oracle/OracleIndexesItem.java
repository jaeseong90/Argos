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
 *   <li>Use counts (12.2 and later) come from index usage tracking: {@code
 *       DBA_INDEX_USAGE.TOTAL_ACCESS_COUNT}, kept by the database on its own (on by default,
 *       sampled) and part of no management pack: the Licensing Information User Manual lists the
 *       Diagnostics and Tuning Pack views (ASH, {@code DBA_HIST_*}, {@code DBA_ADDM_*}, {@code
 *       DBA_ADVISOR_*}, SQL Monitor) and names neither {@code DBA_INDEX_USAGE} nor {@code
 *       V$INDEX_USAGE_INFO}. Argos never runs {@code ALTER INDEX ... MONITORING USAGE} (a DDL).
 *   <li>An index without a row was not used since tracking began; it counts as 0 only when tracking
 *       is on ({@code V$INDEX_USAGE_INFO}) and the instance has run {@value #MIN_TRACKING_DAYS}
 *       days or more, else its count stays unknown (null), so the unused index recommendation needs
 *       a week of evidence. Fact {@code index_usage}: {@code tracked}, {@code tracking_too_short},
 *       {@code tracking_off} or {@code oracle_index_usage_unavailable} (before 12.2 or without
 *       SELECT on {@code DBA_INDEX_USAGE}; counts unknown); fact {@code index_usage_collection}:
 *       {@code sampled} (the default) or {@code all}.
 * </ul>
 */
public final class OracleIndexesItem extends OracleItem {

  /** The item id. */
  public static final String ID = "oracle_indexes";

  /** Indexes read per run at most. */
  static final int MAX_INDEXES = 5_000;

  private static final List<String> DBA =
      List.of("DBA_INDEXES", "DBA_IND_COLUMNS", "DBA_CONSTRAINTS");

  /** Days of instance uptime after which an index without a use row counts as unused. */
  static final int MIN_TRACKING_DAYS = 7;

  /** The fact value when the use counts cannot be read. */
  static final String USAGE_UNAVAILABLE = "oracle_index_usage_unavailable";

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
    Map<String, String> facts = new LinkedHashMap<>();
    Usage usage = runningOut(context) ? null : usage(sql, probe, facts);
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
              usage == null ? null : usage.scans(ix.owner + "." + ix.name),
              ix.leafBlocks == null ? null : ix.leafBlocks * probe.blockSize()));
    }
    boolean truncated = read.size() >= MAX_INDEXES;
    context
        .dbm()
        .indexes(context.target(), new IndexSnapshot(context.clock().instant(), out, truncated));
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

  /**
   * The use counts of index usage tracking by {@code OWNER.INDEX_NAME}, and whether an index
   * without a row counts as unused (0) or unknown (null).
   */
  record Usage(Map<String, Long> counts, boolean absentIsUnused) {

    /** The use count of an index, 0 without a row when tracking ran long enough, else null. */
    @Nullable Long scans(String ownerDotName) {
      Long n = counts.get(ownerDotName);
      if (n != null) {
        return Math.max(0, n);
      }
      return absentIsUnused ? 0L : null;
    }
  }

  /**
   * Reads index usage tracking (12.2 and later), or null when it cannot be read; the facts say
   * which.
   */
  private static @Nullable Usage usage(SqlSession sql, OracleProbe probe, Map<String, String> facts)
      throws SQLException {
    boolean v122 = probe.major() > 12 || (probe.major() == 12 && probe.minor() >= 2);
    if (!v122 || !probe.canRead("DBA_INDEX_USAGE")) {
      facts.put("index_usage", USAGE_UNAVAILABLE);
      return null;
    }
    Map<String, Long> counts = new HashMap<>();
    try {
      for (Object[] r :
          sql.query(
              OracleSql.INDEX_USAGE,
              MAX_INDEXES,
              x -> new Object[] {x.getString(1), x.getString(2), Cols.longOrNull(x, 3)},
              MAX_INDEXES)) {
        if (r[0] != null && r[1] != null) {
          counts.put(r[0] + "." + r[1], r[2] == null ? 0L : (Long) r[2]);
        }
      }
    } catch (SQLException e) {
      if (e.getErrorCode() != ORA_942 && e.getErrorCode() != ORA_1031) {
        throw e;
      }
      facts.put("index_usage", USAGE_UNAVAILABLE);
      return null;
    }
    Long enabled = null;
    Long collection = null;
    Long ageSeconds = null;
    if (probe.canRead("V$INDEX_USAGE_INFO")) {
      try {
        List<Long[]> info =
            sql.query(
                OracleSql.INDEX_USAGE_INFO,
                1,
                x ->
                    new Long[] {
                      Cols.longOrNull(x, 1), Cols.longOrNull(x, 2), Cols.longOrNull(x, 3)
                    });
        if (!info.isEmpty()) {
          enabled = info.get(0)[0];
          collection = info.get(0)[1];
          ageSeconds = info.get(0)[2];
        }
      } catch (SQLException e) {
        if (e.getErrorCode() != ORA_942 && e.getErrorCode() != ORA_1031) {
          throw e;
        }
      }
    }
    if (ageSeconds == null) {
      List<Long> age = sql.query(OracleSql.INSTANCE_AGE, 1, x -> Cols.longOrNull(x, 1));
      ageSeconds = age.isEmpty() ? null : age.get(0);
    }
    if (collection != null) {
      facts.put("index_usage_collection", collection == 0 ? "all" : "sampled");
    }
    facts.put("index_usage_rows", Integer.toString(counts.size()));
    String state = usageState(enabled, ageSeconds);
    facts.put("index_usage", state);
    // A cut list may miss the row of a used index: then an index without a row is unknown.
    boolean cut = counts.size() >= MAX_INDEXES;
    if (cut) {
      facts.put("index_usage_truncated", "true");
    }
    return new Usage(counts, state.equals("tracked") && !cut);
  }

  /**
   * {@code tracked} when an index without a use row counts as unused: tracking on (or its state not
   * readable, on by default) and the instance up {@value #MIN_TRACKING_DAYS} days or more; {@code
   * tracking_off} when it is off; else {@code tracking_too_short}.
   */
  static String usageState(@Nullable Long enabled, @Nullable Long instanceAgeSeconds) {
    if (enabled != null && enabled == 0) {
      return "tracking_off";
    }
    if (instanceAgeSeconds == null
        || instanceAgeSeconds < Duration.ofDays(MIN_TRACKING_DAYS).toSeconds()) {
      return "tracking_too_short";
    }
    return "tracked";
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
