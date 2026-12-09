/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.metricstore;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.entity.api.EntityKind;
import io.argos.server.metricstore.api.MetricKind;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Memory reference of the raised series cap (ADR-0011 C-307 (13) PD-3: {@link
 * MetricStoreLimits#MAX_SERIES_TOTAL} 600,000 for 1,000 network devices with 24 monitored
 * interfaces). It fills the series registry, the per-series structure of the metric store, to the
 * cap in the network shape and prints the heap it took in this JVM as {@code [pd3-series-memory]}.
 * Only a reference (INVALID: the test JVM shares its heap with the other tests of the fork, no
 * dedicated machine); the server RSS under load is the load test's (18 section 8).
 */
@Tag("req:C-307")
class SeriesCapMemoryTest {

  private static final int DEVICES = 1_000;
  private static final int INTERFACES = 24;

  /** Interface series: 12 names in both directions (24 series per interface). */
  private static final String[] INTERFACE_NAMES = {
    "snmp_if_traffic_bps",
    "snmp_if_utilization_percent",
    "snmp_if_packets_per_second",
    "snmp_if_errors_per_second",
    "snmp_if_discards_per_second",
    "snmp_if_error_percent",
    "snmp_if_discard_percent",
    "snmp_if_unicast_pps",
    "snmp_if_multicast_pps",
    "snmp_if_broadcast_pps",
    "snmp_if_speed_bps",
    "snmp_if_queue_drops"
  };

  /** Device series: 24 names per device. */
  private static final int DEVICE_SERIES = 24;

  @Test
  @DisplayName(
      "PD-3 memory reference (no catalogued ID): the series registry holds the 600,000 series of"
          + " 1,000 network devices with 24 interfaces each within 256 MiB of heap and refuses the"
          + " next series with CAP_TOTAL; the bytes per series are printed as [pd3-series-memory]"
          + " (INVALID reference)")
  void registryAtTheCap() {
    Runtime rt = Runtime.getRuntime();
    long before = settledUsed(rt);
    SeriesRegistry registry = SeriesRegistry.withDefaultLimits();
    long now = System.currentTimeMillis();
    Map<String, String> in = Map.of("direction", "in");
    Map<String, String> out = Map.of("direction", "out");
    long seriesId = 1;
    long entity = 1_000_000;
    for (int d = 0; d < DEVICES; d++) {
      long device = entity++;
      for (int n = 0; n < DEVICE_SERIES; n++) {
        assertThat(
                registry.admit(
                    seriesId++,
                    device,
                    EntityKind.NETWORK_DEVICE,
                    "snmp_device_" + n,
                    Map.of(),
                    MetricKind.GAUGE,
                    null,
                    now))
            .isNull();
      }
      for (int i = 0; i < INTERFACES; i++) {
        long iface = entity++;
        for (String name : INTERFACE_NAMES) {
          for (Map<String, String> direction : List.of(in, out)) {
            assertThat(
                    registry.admit(
                        seriesId++,
                        iface,
                        EntityKind.NETWORK_INTERFACE,
                        name,
                        direction,
                        MetricKind.GAUGE,
                        null,
                        now))
                .isNull();
          }
        }
      }
      if (d % 100 == 99) {
        registry.drainPending(); // the store writes the dictionary rows every flush
      }
    }
    registry.drainPending();
    long after = settledUsed(rt);
    assertThat(registry.activeCount()).isEqualTo(MetricStoreLimits.MAX_SERIES_TOTAL);
    assertThat(
            registry.admit(
                seriesId,
                entity,
                EntityKind.NETWORK_INTERFACE,
                INTERFACE_NAMES[0],
                in,
                MetricKind.GAUGE,
                null,
                now))
        .isEqualTo(PointValidation.DropReason.CAP_TOTAL);
    long bytes = Math.max(0, after - before);
    System.out.printf(
        Locale.ROOT,
        "[pd3-series-memory] %d series, %.1f MiB, %d bytes per series (INVALID reference)%n",
        registry.activeCount(),
        bytes / 1024.0 / 1024.0,
        bytes / registry.activeCount());
    assertThat(bytes).isLessThan(256L * 1024 * 1024);
  }

  private static long settledUsed(Runtime rt) {
    long used = Long.MAX_VALUE;
    for (int i = 0; i < 4; i++) {
      System.gc();
      used = Math.min(used, rt.totalMemory() - rt.freeMemory());
    }
    return used;
  }
}
