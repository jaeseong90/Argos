/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.metricstore;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.entity.api.EntityKind;
import io.argos.server.metricstore.PointValidation.DropReason;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.storage.postgres.metricstore.MetricSeriesRepository.ActiveRow;
import io.argos.server.storage.postgres.metricstore.MetricSeriesRepository.NameRow;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** T-SV-120 (ADR-0011 C-295 (2)): the cardinality caps and name kinds of the metric store. */
@Tag("req:C-290")
class SeriesRegistryTest {

  private static final long NOW = Instant.parse("2026-12-07T10:00:00Z").toEpochMilli();

  private static DropReason admit(
      SeriesRegistry r, long series, long entity, String name, MetricKind kind) {
    return r.admit(
        series, entity, EntityKind.DATABASE, name, Map.of("k", "v" + series), kind, "1", NOW);
  }

  @Test
  @DisplayName(
      "T-SV-120a a new series beyond the per-entity, per-name or total cap is refused with its"
          + " reason; the counts are of active series")
  void caps() {
    SeriesRegistry r = new SeriesRegistry(3, 5, 7, 100);
    for (long s = 1; s <= 3; s++) {
      assertThat(admit(r, s, 100, "a", MetricKind.GAUGE)).isNull();
    }
    assertThat(admit(r, 4, 100, "a", MetricKind.GAUGE)).isEqualTo(DropReason.CAP_ENTITY);
    assertThat(r.activeOfEntity(100)).isEqualTo(3);
    // A known series is never refused, even at the cap.
    assertThat(r.known(1, NOW + 1)).isTrue();
    assertThat(admit(r, 1, 100, "a", MetricKind.GAUGE)).isNull();
    // Name cap: 5 series of "a" over several entities.
    assertThat(admit(r, 5, 200, "a", MetricKind.GAUGE)).isNull();
    assertThat(admit(r, 6, 200, "a", MetricKind.GAUGE)).isNull();
    assertThat(admit(r, 7, 300, "a", MetricKind.GAUGE)).isEqualTo(DropReason.CAP_NAME);
    assertThat(r.activeOfName("a")).isEqualTo(5);
    // Total cap: 7 series in all.
    assertThat(admit(r, 8, 300, "b", MetricKind.GAUGE)).isNull();
    assertThat(admit(r, 9, 300, "b", MetricKind.GAUGE)).isNull();
    assertThat(admit(r, 10, 300, "b", MetricKind.GAUGE)).isEqualTo(DropReason.CAP_TOTAL);
    assertThat(r.activeCount()).isEqualTo(7);
  }

  @Test
  @DisplayName(
      "T-SV-120b the first point of a name decides its kind; the other kind is a kind_conflict;"
          + " an unknown entity and the name limit are refused")
  void kindsAndNames() {
    SeriesRegistry r = new SeriesRegistry(10, 10, 10, 2);
    assertThat(admit(r, 1, 1, "c", MetricKind.COUNTER)).isNull();
    assertThat(admit(r, 2, 1, "c", MetricKind.GAUGE)).isEqualTo(DropReason.KIND_CONFLICT);
    assertThat(r.admit(3, 1, null, "d", Map.of(), MetricKind.GAUGE, null, NOW))
        .isEqualTo(DropReason.UNKNOWN_ENTITY);
    assertThat(admit(r, 4, 1, "e", MetricKind.GAUGE)).isNull();
    assertThat(admit(r, 5, 1, "f", MetricKind.GAUGE)).isEqualTo(DropReason.NAME_LIMIT);
    assertThat(r.name("c").kind()).isEqualTo(MetricKind.COUNTER);
    SeriesRegistry.Pending p = r.drainPending();
    assertThat(p.names()).extracting(NameRow::name).containsExactly("c", "e");
    assertThat(p.series()).hasSize(2);
    assertThat(r.drainPending().isEmpty()).isTrue();
    // A failed write gives the rows back, first in line.
    r.requeue(p);
    assertThat(r.drainPending().series()).hasSize(2);
  }

  @Test
  @DisplayName(
      "T-SV-120c a series not seen for 24 hours leaves the caps, its next point counts it again;"
          + " the stored active series are counted at start")
  void expiryAndLoad() {
    SeriesRegistry r = new SeriesRegistry(2, 10, 10, 10);
    r.loadNames(List.of(new NameRow("g", "gauge", null)));
    r.loadActive(
        List.of(
            new ActiveRow(1, 100, "database", "g", Instant.ofEpochMilli(NOW - 3_600_000)),
            new ActiveRow(2, 100, "database", "g", Instant.ofEpochMilli(NOW - 90_000_000))));
    assertThat(r.activeOfEntity(100)).isEqualTo(2);
    assertThat(admit(r, 3, 100, "g", MetricKind.GAUGE)).isEqualTo(DropReason.CAP_ENTITY);
    assertThat(r.expire(NOW - 86_400_000)).isEqualTo(1);
    assertThat(r.activeOfEntity(100)).isEqualTo(1);
    assertThat(admit(r, 3, 100, "g", MetricKind.GAUGE)).isNull();
    // The stored kind of "g" holds.
    assertThat(admit(r, 4, 200, "g", MetricKind.COUNTER)).isEqualTo(DropReason.KIND_CONFLICT);
  }

  @Test
  @DisplayName("T-SV-120d last_seen is persisted once per interval of new activity")
  void persistence() {
    SeriesRegistry r = new SeriesRegistry(10, 10, 10, 10);
    assertThat(admit(r, 1, 1, "h", MetricKind.GAUGE)).isNull();
    assertThat(r.toPersist(3_600_000)).isEmpty();
    r.known(1, NOW + 3_600_000);
    assertThat(r.toPersist(3_600_000)).containsExactly(1L);
    assertThat(r.toPersist(3_600_000)).isEmpty();
  }
}
