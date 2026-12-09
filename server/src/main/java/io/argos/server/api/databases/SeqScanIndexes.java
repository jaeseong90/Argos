/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.databases;

import io.argos.server.dbm.text.PlanDocuments;
import io.argos.server.dbm.text.SqlSignatures;
import io.argos.server.integrations.spi.dbm.PlanFormat;
import io.argos.server.storage.postgres.dbm.DbmRepository;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The PostgreSQL missing index recommendation (ADR-0011 C-323, docs/21 §5.5), as Datadog DBM's
 * "Missing Index: the execution plan performs expensive sequential scans": a {@code Seq Scan} node
 * with a {@code Filter} in a plan stored in the last 24 hours, on a large table (at least {@value
 * #LARGE_TABLE_ROWS} live rows in {@code pg_stat_user_tables}), whose filter keeps at most a tenth
 * of the table (the optimizer's row estimate of the node against the live rows: an index helps a
 * selective filter only). One recommendation per table and filter column set with the queries that
 * scan it; warning when the table has at least {@value #WARNING_TABLE_ROWS} live rows and
 * sequential scans are at least half of its scans since the statistics reset, info otherwise. Pure:
 * the inputs come from {@code dbm_plan} and {@code dbm_table_stats}.
 */
final class SeqScanIndexes {

  /** Live rows from which a table is large. */
  static final long LARGE_TABLE_ROWS = 10_000;

  /** Live rows from which a recommendation is a warning (with sequential scans dominating). */
  static final long WARNING_TABLE_ROWS = 100_000;

  /** The share of the table a filter may keep at most for an index to help. */
  static final double MAX_SELECTIVITY = 0.1;

  /** Queries listed per recommendation. */
  static final int MAX_QUERIES = 5;

  /** Columns per recommendation. */
  static final int MAX_COLUMNS = 8;

  /** A column compared in a masked filter: {@code col = ?}, {@code (t.col)::text ~~ ?}, ... */
  private static final Pattern COMPARISON =
      Pattern.compile(
          "(?:\\b[a-z_][a-z0-9_$]*\\.)?\\b([a-z_][a-z0-9_$]*)\\)?(?:::[a-z ]+(?:\\[\\])?)?\\s*"
              + "(=|<>|!=|<=|>=|<|>|~~\\*|~~|!~~|\\bIS\\b|\\bLIKE\\b|\\bIN\\b|= ANY)",
          Pattern.CASE_INSENSITIVE);

  /** The separator of a node's detail parts ({@code Key: value; Key: value}). */
  private static final Pattern DETAIL_PARTS = Pattern.compile("; (?=[A-Z][A-Za-z -]*: )");

  private static final Set<String> NOT_COLUMNS =
      Set.of("and", "or", "not", "null", "true", "false", "any", "all", "is", "in", "like");

  private SeqScanIndexes() {}

  /**
   * One stored plan.
   *
   * @param querySignature the query
   * @param document the masked PostgreSQL JSON plan
   */
  record Plan(long querySignature, String document) {}

  /** One Seq Scan with a filter. */
  record Scan(
      long querySignature,
      String schema,
      String table,
      List<String> equality,
      List<String> inequality,
      @Nullable Double estimatedRows) {}

  /** The Seq Scan nodes with a filter of the plans. */
  static List<Scan> scans(List<Plan> plans) {
    List<Scan> out = new ArrayList<>();
    for (Plan p : plans) {
      List<PlanDocuments.PlanNode> nodes;
      try {
        nodes = PlanDocuments.nodes(PlanFormat.POSTGRESQL_JSON, p.document());
      } catch (RuntimeException e) {
        continue;
      }
      for (PlanDocuments.PlanNode n : nodes) {
        if (!"Seq Scan".equals(n.operation()) && !"Parallel Seq Scan".equals(n.operation())) {
          continue;
        }
        if (n.object() == null || n.detail() == null) {
          continue;
        }
        String filter = filter(n.detail());
        if (filter == null) {
          continue;
        }
        List<String> equality = new ArrayList<>();
        List<String> inequality = new ArrayList<>();
        columns(filter, equality, inequality);
        if (equality.isEmpty() && inequality.isEmpty()) {
          continue;
        }
        String object = n.object();
        int dot = object.lastIndexOf('.');
        String schema = dot > 0 ? object.substring(0, dot) : "";
        String table = dot > 0 ? object.substring(dot + 1) : object;
        out.add(
            new Scan(p.querySignature(), schema, table, equality, inequality, n.estimatedRows()));
      }
    }
    return out;
  }

  /** The {@code Filter} part of a node's detail ({@code Key: value; Key: value}), or null. */
  static @Nullable String filter(String detail) {
    for (String part : DETAIL_PARTS.split(detail, -1)) {
      if (part.startsWith("Filter: ")) {
        return part.substring("Filter: ".length());
      }
    }
    return null;
  }

  /** The columns compared in a filter: equality first, then the others, distinct, at most 8. */
  static void columns(String filter, List<String> equality, List<String> inequality) {
    Matcher m = COMPARISON.matcher(filter);
    Set<String> seen = new LinkedHashSet<>();
    while (m.find() && seen.size() < MAX_COLUMNS) {
      String column = m.group(1).toLowerCase(Locale.ROOT);
      if (NOT_COLUMNS.contains(column) || !seen.add(column)) {
        continue;
      }
      String op = m.group(2).strip().toUpperCase(Locale.ROOT);
      if (op.equals("=") || op.equals("IN") || op.equals("= ANY") || op.equals("IS")) {
        equality.add(column);
      } else {
        inequality.add(column);
      }
    }
  }

  /**
   * The recommendations of the scans on the large tables.
   *
   * @param tables the table statistics of the last index read
   * @param scans the Seq Scan nodes of the recent plans
   * @param texts the masked texts of the queries (for the first query of each)
   */
  static List<DbmViews.Recommendation> recommendations(
      List<DbmRepository.TableStatRow> tables,
      List<Scan> scans,
      Map<Long, DbmRepository.TextRow> texts) {
    Map<List<String>, DbmRepository.TableStatRow> byTable = new LinkedHashMap<>();
    for (DbmRepository.TableStatRow t : tables) {
      byTable.putIfAbsent(List.of(t.schema(), t.table()), t);
      byTable.putIfAbsent(List.of("", t.table()), t);
    }
    Map<List<Object>, List<Scan>> groups = new LinkedHashMap<>();
    for (Scan s : scans) {
      DbmRepository.TableStatRow t = byTable.get(List.of(s.schema(), s.table()));
      if (t == null || t.liveRows() == null || t.liveRows() < LARGE_TABLE_ROWS) {
        continue;
      }
      if (s.estimatedRows() != null && s.estimatedRows() > t.liveRows() * MAX_SELECTIVITY) {
        continue;
      }
      List<Object> key = List.of(t.schema(), t.table(), s.equality(), s.inequality());
      groups.computeIfAbsent(key, k -> new ArrayList<>()).add(s);
    }
    List<DbmViews.Recommendation> out = new ArrayList<>();
    for (List<Scan> g : groups.values()) {
      Scan first = g.get(0);
      DbmRepository.TableStatRow t =
          java.util.Objects.requireNonNull(byTable.get(List.of(first.schema(), first.table())));
      long live = t.liveRows() == null ? 0 : t.liveRows();
      long seq = t.seqScans() == null ? 0 : t.seqScans();
      long idx = t.indexScans() == null ? 0 : t.indexScans();
      Double seqShare = seq + idx == 0 ? null : seq / (double) (seq + idx);
      Set<String> queries = new LinkedHashSet<>();
      for (Scan s : g) {
        if (queries.size() < MAX_QUERIES) {
          queries.add(SqlSignatures.format(s.querySignature()));
        }
      }
      Map<String, Object> detail = new LinkedHashMap<>();
      detail.put("source", "seq_scan");
      detail.put("equality_columns", first.equality());
      detail.put("inequality_columns", first.inequality());
      detail.put("live_rows", live);
      if (t.seqScans() != null) {
        detail.put("seq_scans", seq);
      }
      if (t.seqRowsRead() != null) {
        detail.put("seq_rows_read", t.seqRowsRead());
      }
      if (t.indexScans() != null) {
        detail.put("index_scans", idx);
      }
      if (seqShare != null) {
        detail.put("seq_scan_share", seqShare);
      }
      if (t.sizeBytes() != null) {
        detail.put("size_bytes", t.sizeBytes());
      }
      if (first.estimatedRows() != null) {
        detail.put("estimated_rows", first.estimatedRows());
      }
      detail.put("queries", List.copyOf(queries));
      boolean warning = live >= WARNING_TABLE_ROWS && seqShare != null && seqShare >= 0.5;
      DbmRepository.TextRow text = texts.get(first.querySignature());
      out.add(
          new DbmViews.Recommendation(
              "missing_index",
              warning ? "warning" : "info",
              t.database().isEmpty() ? null : t.database(),
              t.schema(),
              t.table(),
              null,
              SqlSignatures.format(first.querySignature()),
              text == null ? null : text.text(),
              detail));
    }
    return out;
  }
}
