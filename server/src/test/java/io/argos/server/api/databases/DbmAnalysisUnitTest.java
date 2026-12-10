/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.databases;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.auth.AuthTestProperties;
import io.argos.server.config.ConfigValidation;
import io.argos.server.ops.dbm.DbmRecommendationCleanupJob;
import io.argos.server.storage.postgres.dbm.DbmRecommendationStore;
import io.argos.server.storage.postgres.dbm.DbmRecommendationStoreAccess;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The pure parts of the database analysis reads and the recommendation storage (docs/26 §2.5, §2.6,
 * ADR-0011 C-326): the stored identity and detail, the density band's bucket width, the severity of
 * a cloud event, the period comparison's change of a query and the cleanup's cutoff and
 * configuration.
 */
@Tag("req:C-326")
class DbmAnalysisUnitTest {

  @Test
  @DisplayName(
      "T-SV-497 a stored recommendation's target key is the first 32 hexadecimal digits of the"
          + " SHA-256 of its identity (no collected text is stored as the key); a detail within"
          + " 4 KiB is stored as it is, a larger one keeps only its numbers, booleans and short"
          + " strings and says truncated, and never exceeds 4 KiB")
  void storedIdentityAndDetail() {
    String key = DbmRecommendationStore.targetKey("session:1:SELECT secret FROM t");
    assertThat(key).matches("[0-9a-f]{32}");
    assertThat(DbmRecommendationStore.targetKey("session:1:SELECT secret FROM t")).isEqualTo(key);
    assertThat(DbmRecommendationStore.targetKey("session:2:SELECT secret FROM t"))
        .isNotEqualTo(key);
    assertThat(key).doesNotContain("secret");
    // SHA-256("abc") = ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad
    assertThat(DbmRecommendationStore.targetKey("abc"))
        .isEqualTo("ba7816bf8f01cfea414140de5dae2223");

    Map<String, Object> small = new LinkedHashMap<>();
    small.put("max_seconds", 45);
    small.put("session_id", "17");
    assertThat(DbmRecommendationStoreAccess.detailJson(small))
        .isEqualTo("{\"max_seconds\":45,\"session_id\":\"17\"}");

    Map<String, Object> large = new LinkedHashMap<>();
    large.put("max_seconds", 45);
    large.put("blocked", true);
    large.put("short", "x".repeat(256));
    large.put("long", "y".repeat(5_000));
    large.put("list", List.of("z".repeat(3_000), "w".repeat(3_000)));
    String cut = DbmRecommendationStoreAccess.detailJson(large);
    assertThat(cut.getBytes(StandardCharsets.UTF_8).length)
        .isLessThanOrEqualTo(DbmRecommendationStore.MAX_DETAIL_BYTES);
    assertThat(cut)
        .contains("\"max_seconds\":45", "\"blocked\":true", "\"truncated\":true")
        .contains("\"short\":\"" + "x".repeat(256) + "\"")
        .doesNotContain("yyyy", "zzzz", "\"list\"");

    Map<String, Object> manyShort = new LinkedHashMap<>();
    for (int i = 0; i < 40; i++) {
      manyShort.put("k" + i, "v".repeat(200));
    }
    assertThat(DbmRecommendationStoreAccess.detailJson(manyShort))
        .isEqualTo("{\"truncated\":true}");
  }

  @Test
  @DisplayName(
      "T-SV-498 the events density band uses whole-minute buckets, at most 720 of them (1 minute"
          + " up to 12 hours, then wider); a cloud event is critical for failover or failure,"
          + " warning for low storage, availability or recovery, info otherwise; a worst-item code"
          + " outside 0..3 is unknown")
  void densityAndSeverity() {
    Instant t0 = Instant.parse("2026-12-10T00:00:00Z");
    assertThat(DbmAnalysisQueries.densityStep(t0, t0.plusSeconds(10))).isEqualTo(60);
    assertThat(DbmAnalysisQueries.densityStep(t0, t0.plus(Duration.ofHours(1)))).isEqualTo(60);
    assertThat(DbmAnalysisQueries.densityStep(t0, t0.plus(Duration.ofHours(12)))).isEqualTo(60);
    assertThat(DbmAnalysisQueries.densityStep(t0, t0.plus(Duration.ofHours(12)).plusSeconds(1)))
        .isEqualTo(120);
    assertThat(DbmAnalysisQueries.densityStep(t0, t0.plus(Duration.ofDays(1)))).isEqualTo(120);
    for (Duration range : List.of(Duration.ofDays(7), Duration.ofDays(30), Duration.ofDays(31))) {
      long step = DbmAnalysisQueries.densityStep(t0, t0.plus(range));
      assertThat(step % 60).isZero();
      assertThat((range.toSeconds() + step - 1) / step).isLessThanOrEqualTo(720);
    }

    assertThat(DbmAnalysisQueries.awsSeverity("failover")).isEqualTo("critical");
    assertThat(DbmAnalysisQueries.awsSeverity("Failure")).isEqualTo("critical");
    assertThat(DbmAnalysisQueries.awsSeverity("low storage")).isEqualTo("warning");
    assertThat(DbmAnalysisQueries.awsSeverity("availability")).isEqualTo("warning");
    assertThat(DbmAnalysisQueries.awsSeverity("recovery")).isEqualTo("warning");
    assertThat(DbmAnalysisQueries.awsSeverity("backup")).isEqualTo("info");
    assertThat(DbmAnalysisQueries.awsSeverity(null)).isEqualTo("info");

    assertThat(DbmAnalysisQueries.statusName(0)).isEqualTo("ok");
    assertThat(DbmAnalysisQueries.statusName(2)).isEqualTo("critical");
    assertThat(DbmAnalysisQueries.statusName(7)).isEqualTo("unknown");
    assertThat(DbmAnalysisQueries.statusName(-1)).isEqualTo("unknown");
  }

  @Test
  @DisplayName(
      "T-SV-498b the period comparison's change of a query: new when it did not run in the earlier"
          + " period, gone when it does not run now, up or down by rank inside both top lists (with"
          + " the rank delta), up when it entered the top list and down when it left it, same at"
          + " the same rank; the ratios are now / before and absent when the earlier value is 0")
  void queryChange() {
    DbmAnalysisViews.Period now = new DbmAnalysisViews.Period(2, 100, 4_000.0, 40.0, 100);
    DbmAnalysisViews.Period before = new DbmAnalysisViews.Period(5, 50, 1_000.0, 20.0, 50);
    DbmAnalysisViews.Period idle = new DbmAnalysisViews.Period(0, 0, 0.0, null, 0);

    DbmAnalysisViews.QueryChange up = DbmAnalysisQueries.change(7L, 42L, null, now, before);
    assertThat(up.change()).isEqualTo("up");
    assertThat(up.rankDelta()).isEqualTo(3);
    assertThat(up.totalTimeRatio()).isEqualTo(4.0);
    assertThat(up.avgRatio()).isEqualTo(2.0);
    assertThat(up.callsRatio()).isEqualTo(2.0);
    assertThat(up.entityId()).isEqualTo("7");

    DbmAnalysisViews.QueryChange down = DbmAnalysisQueries.change(7L, 42L, null, before, now);
    assertThat(down.change()).isEqualTo("down");
    assertThat(down.rankDelta()).isEqualTo(-3);

    assertThat(DbmAnalysisQueries.change(7L, 42L, null, now, now).change()).isEqualTo("same");
    assertThat(DbmAnalysisQueries.change(7L, 42L, null, now, null).change()).isEqualTo("new");
    assertThat(DbmAnalysisQueries.change(7L, 42L, null, now, idle).change()).isEqualTo("new");
    assertThat(DbmAnalysisQueries.change(7L, 42L, null, null, before).change()).isEqualTo("gone");
    assertThat(DbmAnalysisQueries.change(7L, 42L, null, idle, before).change()).isEqualTo("gone");

    DbmAnalysisViews.Period outside = new DbmAnalysisViews.Period(0, 10, 10.0, 1.0, 10);
    assertThat(DbmAnalysisQueries.change(7L, 42L, null, now, outside).change()).isEqualTo("up");
    assertThat(DbmAnalysisQueries.change(7L, 42L, null, outside, now).change()).isEqualTo("down");

    assertThat(DbmAnalysisQueries.ratio(3.0, 0.0)).isNull();
    assertThat(DbmAnalysisQueries.ratio(3.0, 1.5)).isEqualTo(2.0);
  }

  @Test
  @DisplayName(
      "T-SV-499 the recommendation cleanup deletes resolved rows exactly 90 days before the run"
          + " (one older is deleted, one at the cutoff stays); argos.ops.dbm-recommendation-cleanup"
          + ".cron defaults to 0 20 4 * * * and enabled to true, and an invalid cron refuses the"
          + " start with the key named")
  void cleanupCutoffAndConfig() {
    Instant run = Instant.parse("2026-12-10T04:20:00Z");
    assertThat(DbmRecommendationCleanupJob.cutoff(run))
        .isEqualTo(Instant.parse("2026-09-11T04:20:00Z"));
    assertThat(Duration.between(DbmRecommendationCleanupJob.cutoff(run), run).toDays())
        .isEqualTo(DbmRecommendationStore.RESOLVED_DAYS);

    var defaults = AuthTestProperties.of(Map.of()).ops().dbmRecommendationCleanup();
    assertThat(defaults.cron()).isEqualTo("0 20 4 * * *");
    assertThat(defaults.enabled()).isTrue();

    assertThat(violations(Map.of())).isEmpty();
    assertThat(violations(Map.of("argos.ops.dbm-recommendation-cleanup.cron", "20 4 * * *")))
        .singleElement()
        .asString()
        .startsWith("argos.ops.dbm-recommendation-cleanup.cron: must be a cron expression");
    assertThat(violations(Map.of("argos.ops.dbm-recommendation-cleanup.cron", "0 5 3 * * *")))
        .isEmpty();
  }

  private static List<String> violations(Map<String, Object> settings) {
    return new ConfigValidation(AuthTestProperties.of(settings), null)
        .violations().stream()
            .filter(v -> v.startsWith("argos.ops.dbm-recommendation-cleanup"))
            .toList();
  }
}
