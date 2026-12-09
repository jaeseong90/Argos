/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.items;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.argos.server.integrations.spi.ItemResult;
import io.argos.server.integrations.spi.ItemStatus;
import io.argos.server.integrations.spi.snmp.DeviceInfo;
import io.argos.server.integrations.spi.snmp.SnmpVersion;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.metricstore.api.MetricSink;
import io.argos.server.ndm.device.NdmDevice;
import io.argos.server.ndm.runner.DeviceRun;
import io.argos.server.ndm.runner.DeviceState;
import java.net.InetAddress;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Reachability and ping (docs/24 section 5.5, ADR-0011 C-307 (13) PD-7). */
@Tag("req:C-307")
class ReachabilityTest {

  private static final Instant T0 = Instant.parse("2026-12-08T10:00:00Z");

  @Test
  @DisplayName(
      "T-SV-331a snmp_device_down: down only when SNMP does not answer and no fresh ping answered")
  void downTable() {
    // unresponsive, pingOk, pingFresh -> down
    assertThat(ReachabilityItem.down(false, null, false)).isFalse();
    assertThat(ReachabilityItem.down(false, false, true)).isFalse();
    assertThat(ReachabilityItem.down(true, null, false)).as("no ping item").isTrue();
    assertThat(ReachabilityItem.down(true, false, true)).as("ping lost too").isTrue();
    assertThat(ReachabilityItem.down(true, true, true)).as("ping answers").isFalse();
    assertThat(ReachabilityItem.down(true, true, false)).as("stale ping").isTrue();
  }

  @Test
  @DisplayName("T-SV-331b snmp_device_snmp_unresponsive after two timeouts in a row, not after one")
  void twoInARow() {
    assertThat(ReachabilityItem.unresponsive(0)).isFalse();
    assertThat(ReachabilityItem.unresponsive(1)).isFalse();
    assertThat(ReachabilityItem.unresponsive(2)).isTrue();
    assertThat(ReachabilityItem.unresponsive(5)).isTrue();
    assertThat(ReachabilityItem.PING_FRESH).isEqualTo(Duration.ofSeconds(90));
  }

  private record Run(DeviceRun run, DeviceState state, List<MetricPoint> points) {}

  private static Run run(NdmDevice.PingSettings ping) throws Exception {
    DeviceRun run = mock(DeviceRun.class);
    NdmDevice record = mock(NdmDevice.class);
    when(record.ping()).thenReturn(ping);
    DeviceState state = new DeviceState();
    InetAddress a = InetAddress.getByAddress(new byte[] {(byte) 192, 0, 2, 10});
    DeviceInfo info =
        new DeviceInfo(
            UUID.randomUUID(),
            42L,
            "default/192.0.2.10:161",
            "default",
            a,
            161,
            "sw-1",
            SnmpVersion.V2C,
            null,
            null,
            null);
    List<MetricPoint> points = new ArrayList<>();
    MetricSink sink =
        batch -> {
          points.addAll(batch);
          return new MetricSink.WriteResult(batch.size(), 0, 0);
        };
    when(run.record()).thenReturn(record);
    when(run.state()).thenReturn(state);
    when(run.device()).thenReturn(info);
    when(run.metrics()).thenReturn(sink);
    when(run.slot()).thenReturn(T0);
    when(run.clock()).thenReturn(Clock.fixed(T0, ZoneOffset.UTC));
    when(run.remaining()).thenReturn(Duration.ofSeconds(30));
    return new Run(run, state, points);
  }

  @Test
  @DisplayName(
      "T-SV-331c ping method auto: ICMP is not available, UNKNOWN icmp_unavailable with the TCP"
          + " hint and no points; off: UNKNOWN ping_off")
  void auto() throws Exception {
    List<Integer> called = new ArrayList<>();
    PingItem item =
        new PingItem(
            (address, port, timeout) -> {
              called.add(port);
              return 1;
            });
    Run r = run(NdmDevice.PingSettings.DEFAULT);
    ItemResult res = item.collect(r.run());
    assertThat(res.status()).isEqualTo(ItemStatus.UNKNOWN);
    assertThat(res.reason()).isEqualTo("icmp_unavailable");
    assertThat(res.hint()).contains("TCP");
    assertThat(r.points()).isEmpty();
    assertThat(r.state().pingOk).isNull();
    Run off = run(new NdmDevice.PingSettings("off", List.of()));
    assertThat(item.collect(off.run()).reason()).isEqualTo("ping_off");
    assertThat(called).as("no packet for auto or off").isEmpty();
  }

  @Test
  @DisplayName(
      "T-SV-331d ping method tcp: a refusal (RST) counts as reachable, only the operator's ports"
          + " are tried, three attempts per run, loss and round-trip time are written")
  void tcp() throws Exception {
    List<Integer> called = new ArrayList<>();
    PingItem item =
        new PingItem(
            (address, port, timeout) -> {
              called.add(port);
              // 22 answers (or RST), 443 is silent.
              return port == 22 ? 2.0 : -1;
            });
    Run r = run(new NdmDevice.PingSettings("tcp", List.of(22, 443)));
    ItemResult res = item.collect(r.run());
    assertThat(res.status()).isEqualTo(ItemStatus.OK);
    assertThat(called).containsExactly(22, 443, 22);
    assertThat(r.state().pingOk).isTrue();
    assertThat(r.points())
        .filteredOn(p -> p.name().equals("snmp_device_ping_loss_percent"))
        .extracting(MetricPoint::value)
        .containsExactly(100.0 / 3);
    assertThat(r.points())
        .filteredOn(p -> p.name().equals("snmp_device_ping_rtt_ms"))
        .extracting(MetricPoint::value)
        .containsExactly(2.0);

    called.clear();
    PingItem silent = new PingItem((address, port, timeout) -> -1);
    Run s = run(new NdmDevice.PingSettings("tcp", List.of(443)));
    ItemResult none = silent.collect(s.run());
    assertThat(none.status()).isEqualTo(ItemStatus.CRITICAL);
    assertThat(s.state().pingOk).isFalse();
    assertThat(s.points())
        .filteredOn(p -> p.name().equals("snmp_device_ping_reachable"))
        .extracting(MetricPoint::value)
        .containsExactly(0.0);
  }
}
