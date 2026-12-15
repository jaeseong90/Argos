/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.metricstore;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.entity.api.EntityKind;
import io.argos.server.metricstore.PointValidation.DropReason;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.storage.postgres.metricstore.MetricSeriesRepository.NameRow;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The caps of the host agent's local custom metrics ({@code custom_*}, docs/27 section 3.3.12,
 * ADR-0011 C-343 (3)) in the metric store's series registry.
 */
@Tag("req:C-343")
@Tag("req:SEC-142")
class CustomSeriesCapTest {

  private static final long NOW = Instant.parse("2026-12-14T08:00:00Z").toEpochMilli();

  private static DropReason admit(SeriesRegistry r, long series, long entity, String name) {
    return r.admit(
        series,
        entity,
        EntityKind.HOST,
        name,
        Map.of("k", "v" + series),
        MetricKind.GAUGE,
        "1",
        NOW);
  }

  @Test
  @DisplayName(
      "T-SV-814: custom_ series are the host agent's (they count in its share of the total) but"
          + " have their own cap per host (cap_custom_entity, argos.host-agent."
          + "max-custom-series-per-host) apart from the 500 host_ series; distinct custom names"
          + " are bounded (custom_name_limit); expiry frees a host's custom count")
  void customCaps() {
    // total 100, host agent share 8, 3 host_ per host, 2 custom_ per host, 3 custom names
    SeriesRegistry r = new SeriesRegistry(100, 100, 100, 100, 8, 3, 2, 3);
    assertThat(admit(r, 1, 1, "host_cpu_utilization")).isNull();
    assertThat(admit(r, 2, 1, "host_load_1m")).isNull();
    assertThat(admit(r, 3, 1, "host_memory_utilization")).isNull();
    assertThat(admit(r, 4, 1, "host_disk_io")).isEqualTo(DropReason.CAP_ORIGIN_ENTITY);
    // the host's custom cap is its own: three host_ series do not use it up
    assertThat(admit(r, 5, 1, "custom_jobs")).isNull();
    assertThat(admit(r, 6, 1, "custom_jobs")).isNull();
    assertThat(admit(r, 7, 1, "custom_jobs")).isEqualTo(DropReason.CAP_CUSTOM_ENTITY);
    assertThat(r.activeCustomOfEntity(1)).isEqualTo(2);
    // nor do custom series use up the host_ cap of another host
    assertThat(admit(r, 8, 2, "custom_orders")).isNull();
    assertThat(admit(r, 9, 2, "host_cpu_utilization")).isNull();
    // a third custom name is fine, a fourth is refused (names are never forgotten)
    assertThat(admit(r, 10, 3, "custom_temp")).isNull();
    assertThat(admit(r, 11, 3, "custom_fourth")).isEqualTo(DropReason.CUSTOM_NAME_LIMIT);
    assertThat(r.customNameCount()).isEqualTo(3);
    // the host agent share counts host_ (4) and custom_ (4) series
    assertThat(r.activeOfOrigin(MetricOrigins.HOST_AGENT)).isEqualTo(8);
    assertThat(admit(r, 12, 4, "custom_temp")).isEqualTo(DropReason.CAP_ORIGIN);
    assertThat(admit(r, 13, 4, "host_cpu_utilization")).isEqualTo(DropReason.CAP_ORIGIN);
    // other origins keep their room
    assertThat(admit(r, 14, 5, "kafka_consumer_lag")).isNull();
    assertThat(MetricOrigins.of("custom_jobs")).isEqualTo(MetricOrigins.HOST_AGENT);
    assertThat(MetricOrigins.isCustom("custom_jobs")).isTrue();
    assertThat(MetricOrigins.isCustom("host_custom")).isFalse();
    assertThat(DropReason.CAP_CUSTOM_ENTITY.label()).isEqualTo("cap_custom_entity");
    assertThat(DropReason.CUSTOM_NAME_LIMIT.label()).isEqualTo("custom_name_limit");

    // expiry frees the host's custom count and the share
    assertThat(r.expire(NOW + 1)).isEqualTo(9);
    assertThat(r.activeCustomOfEntity(1)).isZero();
    assertThat(admit(r, 15, 1, "custom_jobs")).isNull();

    // custom names loaded from PostgreSQL count against the name cap
    SeriesRegistry loaded = new SeriesRegistry(100, 100, 100, 100, 50, 10, 10, 2);
    loaded.loadNames(
        List.of(new NameRow("custom_a", "gauge", "1"), new NameRow("custom_b", "gauge", "1")));
    assertThat(loaded.customNameCount()).isEqualTo(2);
    assertThat(admit(loaded, 1, 1, "custom_a")).isNull();
    assertThat(admit(loaded, 2, 1, "custom_c")).isEqualTo(DropReason.CUSTOM_NAME_LIMIT);

    // the defaults: 1,000 custom series per host, 2,000 custom names
    assertThat(MetricStoreLimits.MAX_CUSTOM_SERIES_PER_ENTITY).isEqualTo(1_000);
    assertThat(MetricStoreLimits.MAX_CUSTOM_NAMES).isEqualTo(2_000);
    SeriesRegistry defaults = SeriesRegistry.withLimits(10_000, 500, 1_000);
    for (long s = 1; s <= 1_000; s++) {
      assertThat(admit(defaults, s, 1, "custom_m" + (s % 10))).isNull();
    }
    assertThat(admit(defaults, 1_001, 1, "custom_m1")).isEqualTo(DropReason.CAP_CUSTOM_ENTITY);
    assertThat(admit(defaults, 1_002, 1, "host_cpu_utilization")).isNull();
  }
}
