/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.sqlserver;

import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.collectors.Cols;
import io.argos.server.integrations.spi.Capability;
import io.argos.server.integrations.spi.CollectionContext;
import io.argos.server.integrations.spi.ItemResult;
import io.argos.server.integrations.spi.SqlSession;
import io.argos.server.integrations.spi.dbm.IndexInfo;
import io.argos.server.integrations.spi.dbm.IndexSnapshot;
import io.argos.server.integrations.spi.dbm.MissingIndex;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The SQL Server item {@value #ID} (docs/21 sections 2 and 3.1): the indexes of the user tables and
 * views of the connection's database with their use since the last start ({@code
 * sys.dm_db_index_usage_stats}: seeks, scans and lookups) and size, every hour, for the unused and
 * duplicate index recommendations; and the optimizer's missing index suggestions of every database
 * ({@code sys.dm_db_missing_index_*}) for the missing index recommendation.
 *
 * <ul>
 *   <li>Catalog views are per database and statements are fixed: the list covers the database the
 *       target connects to. Another database is covered by a target that connects to it.
 *   <li>Without VIEW DEFINITION the catalog shows only the objects the login has a permission on,
 *       without an error: the item checks it and warns ({@code sqlserver_definition_missing}).
 *   <li>Without the server state permission the use counts are unknown (null).
 *   <li>The missing index suggestions (the 100 most valuable: average cost times impact times uses)
 *       go to the DBM core with the snapshot ({@link IndexSnapshot#missing()}): database, schema
 *       and table, the equality, inequality and included columns, seeks, scans, average cost and
 *       impact (docs/21 section 1, missing indexes). The top {@value #MISSING_FACTS} are also facts
 *       of the result.
 * </ul>
 */
public final class SqlServerIndexesItem extends SqlServerItem {

  /** The item id. */
  public static final String ID = "sqlserver_indexes";

  /** Indexes read per run at most. */
  static final int MAX_INDEXES = 5_000;

  /** Missing index suggestions kept as facts. */
  static final int MISSING_FACTS = 8;

  /** A new item on {@code shared}. */
  public SqlServerIndexesItem(SqlServerShared shared) {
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
  Capability capability(SqlServerProbe probe) {
    if (!probe.serverState()) {
      return Capability.degraded(
          Reasons.SQLSERVER_SERVER_STATE_MISSING,
          Reasons.hint(Reasons.SQLSERVER_SERVER_STATE_MISSING) + " " + probe.serverStateGrant());
    }
    return Capability.available();
  }

  @Override
  public ItemResult collect(CollectionContext context) throws SQLException {
    SqlServerProbe probe = probe(context);
    ItemResult skipped = throttled(context);
    if (skipped != null) {
      return skipped;
    }
    SqlSession sql = metered(context);
    List<Integer> perm = sql.query(SqlServerSql.DEFINITION_PERMISSION, 1, r -> r.getInt(1));
    boolean definition = !perm.isEmpty() && perm.get(0) == 1;

    record Ix(
        @Nullable String database,
        String schema,
        String table,
        String index,
        int indexId,
        boolean unique,
        boolean primary,
        @Nullable Long uses,
        @Nullable Long pages,
        long objectId) {}
    List<Ix> read =
        sql.query(
            probe.serverState() ? SqlServerSql.INDEXES : SqlServerSql.INDEXES_NO_USE,
            MAX_INDEXES,
            r ->
                new Ix(
                    r.getString(1),
                    nz(r.getString(2)),
                    nz(r.getString(3)),
                    nz(r.getString(4)),
                    r.getInt(5),
                    r.getBoolean(6),
                    r.getBoolean(7),
                    Cols.longOrNull(r, 8),
                    Cols.longOrNull(r, 9),
                    r.getLong(10)),
            MAX_INDEXES);
    Map<String, List<String>> columns = new HashMap<>();
    if (!read.isEmpty() && !runningOut(context)) {
      for (String[] c :
          sql.query(
              SqlServerSql.INDEX_COLUMNS,
              SqlSession.MAX_ROWS,
              r -> new String[] {r.getLong(1) + ":" + r.getInt(2), r.getString(3)},
              SqlSession.MAX_ROWS)) {
        if (c[1] != null) {
          columns.computeIfAbsent(c[0], k -> new ArrayList<>()).add(c[1]);
        }
      }
    }
    List<IndexInfo> indexes = new ArrayList<>(read.size());
    for (Ix ix : read) {
      Long uses = probe.serverState() ? (ix.uses == null ? 0L : ix.uses) : null;
      indexes.add(
          new IndexInfo(
              ix.database,
              ix.schema,
              ix.table,
              ix.index,
              columns.getOrDefault(ix.objectId + ":" + ix.indexId, List.of()),
              ix.unique,
              ix.primary,
              uses,
              ix.pages == null ? null : ix.pages * 8192L));
    }
    boolean truncated = read.size() >= MAX_INDEXES;
    Map<String, String> facts = new LinkedHashMap<>();
    facts.put("indexes", Integer.toString(indexes.size()));
    if (truncated) {
      facts.put("truncated", "true");
    }
    List<MissingIndex> missing = new ArrayList<>();
    if (probe.serverState() && !runningOut(context)) {
      List<MissingRow> rows =
          sql.query(SqlServerSql.MISSING_INDEXES, 100, SqlServerIndexesItem::missingRow);
      facts.put("missing_index_suggestions", Integer.toString(rows.size()));
      for (int i = 0; i < rows.size(); i++) {
        MissingRow m = rows.get(i);
        if (i < MISSING_FACTS) {
          facts.put(
              String.format(Locale.ROOT, "missing_index_%d", i + 1),
              missingFact(
                  m.statement, m.equality, m.inequality, m.included, m.seeks + m.scans, m.impact));
        }
        MissingIndex suggestion = m.suggestion();
        if (suggestion != null) {
          missing.add(suggestion);
        }
      }
    }
    context
        .dbm()
        .indexes(
            context.target(),
            new IndexSnapshot(context.clock().instant(), indexes, truncated, missing));
    if (!definition) {
      return ItemResult.warning(
          Reasons.SQLSERVER_DEFINITION_MISSING,
          Reasons.hint(Reasons.SQLSERVER_DEFINITION_MISSING),
          null,
          facts);
    }
    return ItemResult.ok(facts);
  }

  private static MissingRow missingRow(java.sql.ResultSet r) throws SQLException {
    return new MissingRow(
        r.getString(1),
        r.getString(2),
        r.getString(3),
        r.getString(4),
        r.getString(5),
        r.getLong(6),
        r.getLong(7),
        Cols.doubleOrNull(r, 8),
        Cols.doubleOrNull(r, 9));
  }

  /**
   * One row of {@code sys.dm_db_missing_index_details} with its group statistics: the database, the
   * bracketed {@code [db].[schema].[table]} and the bracketed, comma-separated column lists.
   */
  record MissingRow(
      @Nullable String database,
      @Nullable String statement,
      @Nullable String equality,
      @Nullable String inequality,
      @Nullable String included,
      long seeks,
      long scans,
      @Nullable Double cost,
      @Nullable Double impact) {

    /** The suggestion for the DBM core, or null when the table or the columns cannot be read. */
    @Nullable MissingIndex suggestion() {
      List<String> parts = bracketed(statement);
      if (parts.size() < 2) {
        return null;
      }
      String table = parts.get(parts.size() - 1);
      String schema = parts.get(parts.size() - 2);
      String db = parts.size() >= 3 ? parts.get(parts.size() - 3) : database;
      List<String> eq = bracketed(equality);
      List<String> ineq = bracketed(inequality);
      if (table.isEmpty() || (eq.isEmpty() && ineq.isEmpty())) {
        return null;
      }
      return new MissingIndex(
          db,
          schema,
          table,
          eq,
          ineq,
          bracketed(included),
          Math.max(0, seeks),
          Math.max(0, scans),
          cost,
          impact);
    }
  }

  /**
   * The identifiers of a bracketed list as SQL Server writes them in the missing index views
   * ({@code [a], [b]} or {@code [db].[schema].[table]}; {@code ]]} is a {@code ]} in a name). Text
   * outside brackets is a separator; an unclosed bracket ends the list.
   */
  static List<String> bracketed(@Nullable String text) {
    List<String> out = new ArrayList<>();
    if (text == null) {
      return out;
    }
    int n = text.length();
    int i = 0;
    while (i < n) {
      if (text.charAt(i) != '[') {
        i++;
        continue;
      }
      StringBuilder name = new StringBuilder();
      int j = i + 1;
      boolean closed = false;
      while (j < n) {
        char c = text.charAt(j);
        if (c == ']') {
          if (j + 1 < n && text.charAt(j + 1) == ']') {
            name.append(']');
            j += 2;
            continue;
          }
          closed = true;
          break;
        }
        name.append(c);
        j++;
      }
      if (!closed) {
        break;
      }
      out.add(name.toString());
      i = j + 1;
    }
    return out;
  }

  /** The fact text of one missing index suggestion. */
  static String missingFact(
      @Nullable String table,
      @Nullable String equality,
      @Nullable String inequality,
      @Nullable String included,
      long seeks,
      @Nullable Double impact) {
    StringBuilder sb = new StringBuilder(nz(table));
    if (equality != null) {
      sb.append(" eq(").append(equality).append(')');
    }
    if (inequality != null) {
      sb.append(" ineq(").append(inequality).append(')');
    }
    if (included != null) {
      sb.append(" incl(").append(included).append(')');
    }
    sb.append(" seeks=").append(seeks);
    if (impact != null) {
      sb.append(" impact=").append(Math.round(impact)).append('%');
    }
    return sb.toString();
  }

  private static String nz(@Nullable String s) {
    return s == null ? "" : s;
  }
}
