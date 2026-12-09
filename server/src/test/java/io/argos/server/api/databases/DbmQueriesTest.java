/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.databases;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.storage.postgres.dbm.DbmRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The pure parts of the Database Monitoring reads (ADR-0011 C-306). */
@Tag("req:C-306")
class DbmQueriesTest {

  private static final Instant AT = Instant.parse("2026-12-08T10:00:00Z");

  private static DbmViews.Sample sample(String id, boolean root, String... blockedBy) {
    return new DbmViews.Sample(
        AT,
        id,
        "shop",
        "app",
        "order-api",
        "10.0.0.0",
        "active",
        false,
        blockedBy.length > 0 ? "lock" : "cpu",
        "",
        null,
        null,
        false,
        1L,
        null,
        null,
        List.of(blockedBy),
        0,
        root,
        null);
  }

  @Test
  @DisplayName(
      "T-SV-159a the blocking tree: each root blocker with the sessions waiting for it,"
          + " recursively; a session listed twice or a wait cycle is shown once")
  void blockingTree() {
    List<DbmViews.Sample> sessions =
        List.of(
            sample("1", true),
            sample("2", false, "1"),
            sample("3", false, "2", "2"),
            sample("4", false, "1"),
            sample("5", false, "3"),
            sample("9", false));
    List<DbmViews.TreeNode> tree = DbmQueries.blockingTree(sessions);
    assertThat(tree).singleElement().satisfies(r -> assertThat(r.sessionId()).isEqualTo("1"));
    DbmViews.TreeNode root = tree.get(0);
    assertThat(root.children()).extracting(DbmViews.TreeNode::sessionId).containsExactly("2", "4");
    assertThat(root.children().get(0).children())
        .singleElement()
        .satisfies(n -> assertThat(n.sessionId()).isEqualTo("3"));
    List<DbmViews.TreeNode> cycle =
        DbmQueries.blockingTree(List.of(sample("a", true, "b"), sample("b", false, "a")));
    assertThat(cycle).hasSize(1);
    assertThat(cycle.get(0).children()).hasSize(1);
    assertThat(cycle.get(0).children().get(0).children()).isEmpty();
  }

  private static DbmRepository.IndexRow index(
      String name, List<String> columns, boolean unique, Long scans) {
    return new DbmRepository.IndexRow(
        "shop", "public", "orders", name, columns, unique, false, scans, 2L << 30, AT);
  }

  @Test
  @DisplayName(
      "T-SV-159b index recommendations: an unused non-unique index (0 scans), an index whose"
          + " columns are a prefix of another's or equal to a unique one is a duplicate; unique"
          + " and primary indexes are never reported")
  void indexRecommendations() {
    List<DbmViews.Recommendation> out = new ArrayList<>();
    DbmQueries.indexRecommendations(
        List.of(
            index("orders_pkey", List.of("id"), true, 100L),
            index("orders_customer_idx", List.of("customer_id"), false, 50L),
            index("orders_customer_created_idx", List.of("customer_id", "created_at"), false, 9L),
            index("orders_unused_idx", List.of("status"), false, 0L),
            index("orders_id_copy", List.of("id"), false, 3L)),
        out);
    assertThat(out)
        .filteredOn(r -> r.kind().equals("unused_index"))
        .extracting(DbmViews.Recommendation::index)
        .containsExactly("orders_unused_idx");
    assertThat(out)
        .filteredOn(r -> r.kind().equals("unused_index"))
        .singleElement()
        .satisfies(r -> assertThat(r.severity()).isEqualTo("warning"));
    assertThat(out)
        .filteredOn(r -> r.kind().equals("duplicate_index"))
        .extracting(DbmViews.Recommendation::index)
        .containsExactlyInAnyOrder("orders_customer_idx", "orders_id_copy");
  }

  @Test
  @DisplayName(
      "T-SV-159c missing index suggestions (SQL Server optimizer): one recommendation per"
          + " suggestion in the engine's order, with the table, the equality, inequality and"
          + " included columns and the improvement measure (cost x impact x uses); warning from"
          + " 100,000, info below; the connection's database is null")
  void missingIndexRecommendations() {
    List<DbmViews.Recommendation> out = new ArrayList<>();
    DbmQueries.missingIndexRecommendations(
        List.of(
            new DbmRepository.MissingIndexRow(
                "shop",
                "dbo",
                "orders",
                List.of("customer_id"),
                List.of("created_at"),
                List.of("amount"),
                900,
                100,
                250.0,
                80.0,
                AT),
            new DbmRepository.MissingIndexRow(
                "",
                "dbo",
                "lines",
                List.of("order_id"),
                List.of(),
                List.of(),
                3,
                0,
                1.5,
                40.0,
                AT)),
        out);
    assertThat(out).hasSize(2);
    DbmViews.Recommendation first = out.get(0);
    assertThat(first.kind()).isEqualTo("missing_index");
    assertThat(first.severity()).isEqualTo("warning");
    assertThat(first.database()).isEqualTo("shop");
    assertThat(first.table()).isEqualTo("orders");
    assertThat(first.index()).isNull();
    assertThat(first.detail())
        .containsEntry("equality_columns", List.of("customer_id"))
        .containsEntry("inequality_columns", List.of("created_at"))
        .containsEntry("included_columns", List.of("amount"))
        .containsEntry("improvement_measure", 250.0 * 0.8 * 1000)
        .containsEntry("source", "optimizer");
    DbmViews.Recommendation second = out.get(1);
    assertThat(second.severity()).isEqualTo("info");
    assertThat(second.database()).isNull();
    assertThat(second.detail()).containsEntry("seeks", 3L).containsEntry("scans", 0L);
  }
}
