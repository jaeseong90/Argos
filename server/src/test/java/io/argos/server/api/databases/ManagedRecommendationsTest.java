/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.databases;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** T-SV-467 (docs/21 section 5.4): the managed database recommendations from CloudWatch. */
class ManagedRecommendationsTest {

  private static final long GIB = 1L << 30;

  private static List<DbmViews.Recommendation> of(Map<String, ManagedRecommendations.Figure> f) {
    List<DbmViews.Recommendation> out = new ArrayList<>();
    ManagedRecommendations.add(f, out);
    return out;
  }

  private static ManagedRecommendations.Figure last(double v) {
    return new ManagedRecommendations.Figure(v, v, v, 60);
  }

  @Test
  @DisplayName(
      "T-SV-467a disk queue depth: the hourly average from 5 is a warning, from 20 critical,"
          + " below 5 or with fewer than 10 minutes of data nothing")
  void diskQueue() {
    assertThat(
            of(
                Map.of(
                    ManagedRecommendations.DISK_QUEUE_DEPTH,
                    new ManagedRecommendations.Figure(4.99, 40, 3, 60))))
        .isEmpty();
    assertThat(
            of(
                Map.of(
                    ManagedRecommendations.DISK_QUEUE_DEPTH,
                    new ManagedRecommendations.Figure(30, 40, 3, 9))))
        .isEmpty();
    List<DbmViews.Recommendation> warning =
        of(
            Map.of(
                ManagedRecommendations.DISK_QUEUE_DEPTH,
                new ManagedRecommendations.Figure(6.123, 12, 3, 60)));
    assertThat(warning).hasSize(1);
    DbmViews.Recommendation r = warning.get(0);
    assertThat(r.kind()).isEqualTo("disk_queue_depth");
    assertThat(r.severity()).isEqualTo("warning");
    assertThat(r.database()).isNull();
    assertThat(r.detail())
        .containsEntry("source", "cloudwatch")
        .containsEntry("avg_disk_queue_depth", 6.12)
        .containsEntry("max_disk_queue_depth", 12.0)
        .containsEntry("minutes", 60L);
    assertThat(
            of(Map.of(
                    ManagedRecommendations.DISK_QUEUE_DEPTH,
                    new ManagedRecommendations.Figure(20, 25, 21, 60)))
                .get(0)
                .severity())
        .isEqualTo("critical");
  }

  @Test
  @DisplayName(
      "T-SV-467b low storage: the last free storage below 20 % is a warning, below 10 %"
          + " critical; storage autoscaling with room below the maximum lowers it one level")
  void lowStorage() {
    assertThat(of(Map.of(ManagedRecommendations.FREE_PERCENT, last(20)))).isEmpty();
    List<DbmViews.Recommendation> warning =
        of(
            Map.of(
                ManagedRecommendations.FREE_PERCENT,
                last(15),
                ManagedRecommendations.FREE_BYTES,
                last(15 * GIB),
                ManagedRecommendations.ALLOCATED,
                last(100 * GIB)));
    assertThat(warning).hasSize(1);
    DbmViews.Recommendation r = warning.get(0);
    assertThat(r.kind()).isEqualTo("low_storage");
    assertThat(r.severity()).isEqualTo("warning");
    assertThat(r.detail())
        .containsEntry("source", "cloudwatch")
        .containsEntry("free_storage_percent", 15.0)
        .containsEntry("free_storage_bytes", 15 * GIB)
        .containsEntry("allocated_storage_bytes", 100 * GIB)
        .containsEntry("storage_autoscaling", false)
        .doesNotContainKey("max_allocated_storage_bytes");
    assertThat(of(Map.of(ManagedRecommendations.FREE_PERCENT, last(9.5))).get(0).severity())
        .isEqualTo("critical");
    // Autoscaling up to 1 TiB from 100 GiB: RDS grows the volume, one level lower.
    Map<String, ManagedRecommendations.Figure> scaling =
        Map.of(
            ManagedRecommendations.FREE_PERCENT,
            last(9.5),
            ManagedRecommendations.ALLOCATED,
            last(100 * GIB),
            ManagedRecommendations.MAX_ALLOCATED,
            last(1024 * GIB));
    DbmViews.Recommendation lowered = of(scaling).get(0);
    assertThat(lowered.severity()).isEqualTo("warning");
    assertThat(lowered.detail()).containsEntry("storage_autoscaling", true);
    assertThat(
            of(Map.of(
                    ManagedRecommendations.FREE_PERCENT,
                    last(15),
                    ManagedRecommendations.ALLOCATED,
                    last(100 * GIB),
                    ManagedRecommendations.MAX_ALLOCATED,
                    last(1024 * GIB)))
                .get(0)
                .severity())
        .isEqualTo("info");
    // At the maximum (within 10 %): no room left, no lowering.
    assertThat(
            of(Map.of(
                    ManagedRecommendations.FREE_PERCENT,
                    last(15),
                    ManagedRecommendations.ALLOCATED,
                    last(950 * GIB),
                    ManagedRecommendations.MAX_ALLOCATED,
                    last(1000 * GIB)))
                .get(0)
                .severity())
        .isEqualTo("warning");
  }

  @Test
  @DisplayName(
      "T-SV-467c a database without CloudWatch figures (self-hosted, collection off) gets no"
          + " managed recommendation; null query values are absent figures")
  void none() {
    assertThat(of(Map.of())).isEmpty();
    assertThat(ManagedRecommendations.figure(null, 1.0, 1.0, 3)).isNull();
    assertThat(ManagedRecommendations.figure(1.0, 2.0, 3.0, 3))
        .isEqualTo(new ManagedRecommendations.Figure(1, 2, 3, 3));
  }
}
