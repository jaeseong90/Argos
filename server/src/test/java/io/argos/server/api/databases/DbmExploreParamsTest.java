/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.databases;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorBody;
import io.argos.server.api.error.ErrorCode;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/** Parameter checks of the DBM exploration reads (ADR-0011 C-306, docs/21 sections 1 and 8). */
@Tag("req:C-306")
class DbmExploreParamsTest {

  private static void refused(Executable call, ErrorCode code, String field, String reason) {
    assertThatThrownBy(call::execute)
        .isInstanceOfSatisfying(
            ApiException.class,
            e -> {
              assertThat(e.errorCode()).isEqualTo(code);
              assertThat(e.details()).containsExactly(new ErrorBody.Detail(field, reason));
            });
  }

  @Test
  @DisplayName(
      "T-SV-445a group_by: none or nothing is the flat list; a comma list of at most 3 distinct"
          + " keys of database and user in the order given; an unknown, repeated or fourth key"
          + " and a missing key where groups are asked for are 400 filter_invalid")
  void groupBy() {
    assertThat(DbmQueryGroups.groupBy(null, true)).isEmpty();
    assertThat(DbmQueryGroups.groupBy(" none ", true)).isEmpty();
    assertThat(DbmQueryGroups.groupBy("", true)).isEmpty();
    assertThat(DbmQueryGroups.groupBy("user", true)).containsExactly("user");
    assertThat(DbmQueryGroups.groupBy("user, database", false)).containsExactly("user", "database");
    refused(
        () -> DbmQueryGroups.groupBy(null, false),
        ErrorCode.FILTER_INVALID,
        "group_by",
        "required");
    refused(
        () -> DbmQueryGroups.groupBy("none", false),
        ErrorCode.FILTER_INVALID,
        "group_by",
        "required");
    refused(
        () -> DbmQueryGroups.groupBy("host", true),
        ErrorCode.FILTER_INVALID,
        "group_by",
        "unsupported_value");
    refused(
        () -> DbmQueryGroups.groupBy("database,", true),
        ErrorCode.FILTER_INVALID,
        "group_by",
        "unsupported_value");
    refused(
        () -> DbmQueryGroups.groupBy("user,user", true),
        ErrorCode.FILTER_INVALID,
        "group_by",
        "duplicate_key");
    refused(
        () -> DbmQueryGroups.groupBy("database,user,database,user", true),
        ErrorCode.FILTER_INVALID,
        "group_by",
        "too_many_keys");
    refused(
        () -> DbmQueryGroups.groupBy("none,user", true),
        ErrorCode.FILTER_INVALID,
        "group_by",
        "unsupported_value");
  }

  @Test
  @DisplayName(
      "T-SV-446a sample explorer filters: wait_group and state from their closed lists, the"
          + " signature as an unsigned decimal, free text bounded; top, top_by and sort"
          + " from their lists with their defaults; anything else 400 with the field")
  void explorerFilters() {
    DbmSampleExplorer.Filter all =
        DbmExploreController.filter(null, null, null, null, null, null, null);
    assertThat(all).isEqualTo(new DbmSampleExplorer.Filter("", "", "", "", "", "", null));
    DbmSampleExplorer.Filter some =
        DbmExploreController.filter(
            "lock", "idle_in_transaction", "app", "shop", "order-api", "10.20.30.0", "42");
    assertThat(some.waitGroup()).isEqualTo("lock");
    assertThat(some.state()).isEqualTo("idle_in_transaction");
    assertThat(some.user()).isEqualTo("app");
    assertThat(some.client()).isEqualTo("10.20.30.0");
    assertThat(some.signature()).isEqualTo(42L);
    refused(
        () -> DbmExploreController.filter("disk", null, null, null, null, null, null),
        ErrorCode.FILTER_INVALID,
        "wait_group",
        "unsupported_value");
    refused(
        () -> DbmExploreController.filter(null, "running", null, null, null, null, null),
        ErrorCode.FILTER_INVALID,
        "state",
        "unsupported_value");
    refused(
        () -> DbmExploreController.filter(null, null, null, null, null, null, "not-a-number"),
        ErrorCode.INVALID_REQUEST,
        "signature",
        "invalid");
    refused(
        () -> DbmExploreController.filter(null, null, "u".repeat(2_000), null, null, null, null),
        ErrorCode.LIMIT_EXCEEDED,
        "user",
        "too_long");
    assertThat(DbmExploreController.choice("top", null, DbmSampleExplorer.DIMENSIONS, null))
        .isNull();
    assertThat(DbmExploreController.choice("top", "client", DbmSampleExplorer.DIMENSIONS, null))
        .isEqualTo("client");
    assertThat(DbmExploreController.choice("top_by", "", DbmSampleExplorer.TOP_BY, "count"))
        .isEqualTo("count");
    refused(
        () -> DbmExploreController.choice("top", "host", DbmSampleExplorer.DIMENSIONS, null),
        ErrorCode.FILTER_INVALID,
        "top",
        "unsupported_value");
    refused(
        () -> DbmExploreController.choice("sort", "rows", DbmSampleExplorer.SORTS, "ts"),
        ErrorCode.FILTER_INVALID,
        "sort",
        "unsupported_value");
    assertThat(DbmSampleExplorer.DIMENSIONS)
        .isEqualTo(
            List.of(
                "wait_group", "state", "user", "database", "application", "client", "signature"));
  }

  @Test
  @DisplayName("T-SV-446a the series step: at most 120 buckets, a multiple of 10 s, 10 s at least")
  void step() {
    Instant from = Instant.parse("2026-12-09T00:00:00Z");
    assertThat(DbmSampleExplorer.step(from, from.plusSeconds(60))).isEqualTo(10);
    assertThat(DbmSampleExplorer.step(from, from.plus(Duration.ofMinutes(20)))).isEqualTo(10);
    assertThat(DbmSampleExplorer.step(from, from.plus(Duration.ofHours(1)))).isEqualTo(30);
    assertThat(DbmSampleExplorer.step(from, from.plus(Duration.ofHours(24)))).isEqualTo(720);
    for (long seconds : new long[] {1, 59, 1_201, 3_601, 7_777, 86_400}) {
      long step = DbmSampleExplorer.step(from, from.plusSeconds(seconds));
      assertThat(step % 10).isZero();
      assertThat((seconds + step - 1) / step).isLessThanOrEqualTo(DbmSampleExplorer.MAX_BUCKETS);
    }
  }
}
