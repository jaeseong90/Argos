/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.databases;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.storage.postgres.dbm.DbmRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** PostgreSQL missing index recommendations from sequential scans (ADR-0011 C-323). */
@Tag("req:C-323")
class SeqScanIndexesTest {

  private static final Instant AT = Instant.parse("2026-12-09T10:00:00Z");

  private static String seqScan(String table, String filter, double rows) {
    return "[{\"Plan\": {\"Node Type\": \"Limit\", \"Total Cost\": 900, \"Plan Rows\": 10,"
        + " \"Plans\": [{\"Node Type\": \"Seq Scan\", \"Relation Name\": \""
        + table
        + "\", \"Filter\": \""
        + filter
        + "\", \"Total Cost\": 880, \"Plan Rows\": "
        + rows
        + "}]}}]";
  }

  private static DbmRepository.TableStatRow table(String name, long live, long seq, long idx) {
    return new DbmRepository.TableStatRow(
        "shop", "public", name, live, seq, seq * live, idx, live * 120, AT);
  }

  @Test
  @DisplayName(
      "T-SV-426 a Seq Scan with a selective filter on a large table (10,000 live rows or more,"
          + " estimated rows at most 10%) is a missing_index recommendation: equality columns"
          + " first, then range columns, the table's scan counts and size as evidence, the"
          + " queries grouped per table and columns; warning from 100,000 rows with half the"
          + " scans sequential, info below; small tables, unselective filters, scans without"
          + " a filter and index scans give none")
  void recommendations() {
    List<SeqScanIndexes.Plan> plans = new ArrayList<>();
    plans.add(
        new SeqScanIndexes.Plan(
            11L, seqScan("orders", "((status)::text = $1::text) AND (created_at > $2)", 3)));
    plans.add(
        new SeqScanIndexes.Plan(
            12L, seqScan("orders", "((status)::text = $1::text) AND (created_at > $2)", 8)));
    plans.add(new SeqScanIndexes.Plan(13L, seqScan("orders", "(customer_id = $1)", 150_000)));
    plans.add(new SeqScanIndexes.Plan(14L, seqScan("tiny", "(id = $1)", 1)));
    plans.add(new SeqScanIndexes.Plan(15L, seqScan("events", "(kind = ANY ($1))", 20)));
    plans.add(
        new SeqScanIndexes.Plan(
            16L,
            "[{\"Plan\": {\"Node Type\": \"Seq Scan\", \"Relation Name\": \"orders\","
                + " \"Total Cost\": 10, \"Plan Rows\": 300000}}]"));
    plans.add(
        new SeqScanIndexes.Plan(
            17L,
            "[{\"Plan\": {\"Node Type\": \"Index Scan\", \"Relation Name\": \"orders\","
                + " \"Index Name\": \"orders_pkey\", \"Index Cond\": \"(id = $1)\","
                + " \"Total Cost\": 8, \"Plan Rows\": 1}}]"));
    plans.add(new SeqScanIndexes.Plan(18L, "not json"));
    List<SeqScanIndexes.Scan> scans = SeqScanIndexes.scans(plans);
    assertThat(scans)
        .extracting(SeqScanIndexes.Scan::querySignature)
        .containsExactly(11L, 12L, 13L, 14L, 15L);
    assertThat(scans.get(0).equality()).containsExactly("status");
    assertThat(scans.get(0).inequality()).containsExactly("created_at");

    List<DbmRepository.TableStatRow> tables =
        List.of(
            table("orders", 300_000, 900, 100),
            table("tiny", 50, 10_000, 0),
            table("events", 20_000, 10, 90));
    List<DbmViews.Recommendation> recs = SeqScanIndexes.recommendations(tables, scans, Map.of());
    assertThat(recs).hasSize(2);
    DbmViews.Recommendation orders = recs.get(0);
    assertThat(orders.kind()).isEqualTo("missing_index");
    assertThat(orders.severity()).isEqualTo("warning");
    assertThat(orders.database()).isEqualTo("shop");
    assertThat(orders.schema()).isEqualTo("public");
    assertThat(orders.table()).isEqualTo("orders");
    assertThat(orders.signature()).isEqualTo("11");
    assertThat(orders.detail())
        .containsEntry("source", "seq_scan")
        .containsEntry("equality_columns", List.of("status"))
        .containsEntry("inequality_columns", List.of("created_at"))
        .containsEntry("live_rows", 300_000L)
        .containsEntry("seq_scans", 900L)
        .containsEntry("index_scans", 100L)
        .containsEntry("seq_scan_share", 0.9)
        .containsEntry("estimated_rows", 3.0)
        .containsEntry("queries", List.of("11", "12"));
    DbmViews.Recommendation events = recs.get(1);
    assertThat(events.table()).isEqualTo("events");
    assertThat(events.severity()).as("20,000 rows, 10% sequential").isEqualTo("info");
    assertThat(events.detail()).containsEntry("equality_columns", List.of("kind"));
  }

  @Test
  @DisplayName(
      "T-SV-426 the filter of a node's detail and its compared columns: casts, parentheses,"
          + " table prefixes and LIKE/IN/IS read; keywords and repeats skipped, at most 8")
  void columns() {
    assertThat(SeqScanIndexes.filter("Filter: (a = 1); Rows Removed by Filter: 9"))
        .isEqualTo("(a = 1)");
    assertThat(SeqScanIndexes.filter("Index Cond: (a = 1)")).isNull();
    List<String> eq = new ArrayList<>();
    List<String> ineq = new ArrayList<>();
    SeqScanIndexes.columns(
        "((o.email)::text = $1::text) AND (o.total >= $2) AND (name ~~ $3) AND (deleted_at IS"
            + " NULL) AND (total < $4) AND (x IN ($5))",
        eq,
        ineq);
    assertThat(eq).containsExactly("email", "deleted_at", "x");
    assertThat(ineq).containsExactly("total", "name");
  }
}
