/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.jdbc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.storage.postgres.catalog.CatalogRepository;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The JDBC issue kinds of the API (ADR-0011 C-310, 14 §4.5, §4.6, §4.8): names, bits, the {@code
 * jdbc_issue} filter mask and the {@code kind} list of {@code GET /apps/{id}/jdbc-issues}; an
 * {@code outside_tx} item read from an event row.
 */
@Tag("req:C-310")
class JdbcIssueKindsTest {

  @Test
  @DisplayName("names by kind number, the xlog.jdbc_issues bit of each kind and back")
  void namesAndBits() {
    assertThat(JdbcIssueKinds.name(1)).isEqualTo("connection_not_closed");
    assertThat(JdbcIssueKinds.name(6)).isEqualTo("connection_held_long");
    assertThat(JdbcIssueKinds.name(0)).isNull();
    assertThat(JdbcIssueKinds.name(7)).isNull();
    assertThat(JdbcIssueKinds.bit(5)).isEqualTo(16);
    assertThat(JdbcIssueKinds.names(0x21))
        .containsExactly("connection_not_closed", "connection_held_long");
    assertThat(JdbcIssueKinds.names(0)).isEmpty();
    assertThat(JdbcIssueKinds.namedBySql(2)).isTrue();
    assertThat(JdbcIssueKinds.namedBySql(3)).isTrue();
    assertThat(JdbcIssueKinds.namedBySql(5)).isTrue();
    assertThat(JdbcIssueKinds.namedBySql(1)).isFalse();
    assertThat(JdbcIssueKinds.namedBySql(4)).isFalse();
    assertThat(JdbcIssueKinds.namedBySql(6)).isFalse();
  }

  @Test
  @DisplayName(
      "jdbc_issue filter: absent 0, true every bit, a kind name its bit (any case), else 400"
          + " filter_invalid")
  void mask() {
    assertThat(JdbcIssueKinds.mask(null)).isZero();
    assertThat(JdbcIssueKinds.mask(" ")).isZero();
    assertThat(JdbcIssueKinds.mask("true")).isEqualTo(0x3F);
    assertThat(JdbcIssueKinds.mask("Commit_Missing")).isEqualTo(0x08);
    for (String bad : List.of("false", "leak", "1", "connection_not_closed,fetch_excess")) {
      assertThatThrownBy(() -> JdbcIssueKinds.mask(bad))
          .isInstanceOfSatisfying(
              ApiException.class,
              e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.FILTER_INVALID));
    }
  }

  @Test
  @DisplayName("kind list of jdbc-issues: comma list without duplicates, an unknown name is 400")
  void kindList() {
    assertThat(JdbcIssuesController.kinds(null)).isEmpty();
    assertThat(JdbcIssuesController.kinds("fetch_excess,connection_not_closed,fetch_excess"))
        .containsExactly(5, 1);
    assertThatThrownBy(() -> JdbcIssuesController.kinds("fetch_excess,"))
        .isInstanceOf(ApiException.class);
    assertThatThrownBy(() -> JdbcIssuesController.kinds("table_scan"))
        .isInstanceOf(ApiException.class);
  }

  @Test
  @DisplayName("outside_tx item of a jdbc_leak_suspected event; an unreadable detail is skipped")
  void outsideTx() {
    Instant ts = Instant.parse("2026-12-08T10:00:00Z");
    JdbcIssuesView.OutsideTx row =
        JdbcIssuesService.outside(
            event("{\"pool\":\"HikariPool-1\",\"held_s\":75,\"count\":2}", ts));
    assertThat(row).isNotNull();
    assertThat(row.pool()).isEqualTo("HikariPool-1");
    assertThat(row.heldS()).isEqualTo(75);
    assertThat(row.count()).isEqualTo(2);
    assertThat(row.ts()).isEqualTo(ts);
    assertThat(JdbcIssuesService.outside(event(null, ts))).isNull();
    assertThat(JdbcIssuesService.outside(event("[1]", ts))).isNull();
    assertThat(JdbcIssuesService.outside(event("{\"held_s\":1}", ts))).isNull();
  }

  private static CatalogRepository.EventRecord event(String detail, Instant ts) {
    return new CatalogRepository.EventRecord(
        UUID.randomUUID(), 3, 30, "jdbc_leak_suspected", "t", detail, null, ts, null);
  }
}
