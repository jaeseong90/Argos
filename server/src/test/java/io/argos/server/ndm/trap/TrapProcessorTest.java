/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.trap;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.integrations.spi.snmp.DeviceDirectory.DeviceRef;
import io.argos.server.integrations.spi.snmp.NdmEvent;
import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.SnmpPollTrigger;
import io.argos.server.integrations.spi.snmp.SnmpValue;
import io.argos.server.integrations.spi.snmp.VarBind;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.ndm.NdmPrivacy;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SV-344a~d (the 60 second repeat summary) and T-SV-347a~c (the links: {@code
 * snmp_trap_count{trap,severity}}, coldStart/warmStart, linkDown/linkUp) of docs/24 section 8.6,
 * and T-SV-342a~b (v1 notification OIDs by RFC 3584).
 */
@Tag("req:C-307")
class TrapProcessorTest {

  private static final Instant AT = Instant.parse("2026-12-08T10:00:00Z");
  private static final String LINK_DOWN = "1.3.6.1.6.3.1.1.5.3";
  private static final String LINK_UP = "1.3.6.1.6.3.1.1.5.4";
  private static final String COLD_START = "1.3.6.1.6.3.1.1.5.1";
  private static final String WARM_START = "1.3.6.1.6.3.1.1.5.2";

  private final DeviceRef sw = TrapTestKit.device(21, "192.0.2.21", null);
  private final DeviceRef other = TrapTestKit.device(22, "192.0.2.22", null);
  private final TrapTestKit.Directory directory = new TrapTestKit.Directory().add(sw).add(other);
  private final TrapTestKit.Recorder rec = new TrapTestKit.Recorder();
  private final TrapCounters counters = new TrapCounters(null);
  private final TrapProcessor processor =
      TrapTestKit.processor(
          directory,
          null,
          TrapTestKit.builtin(),
          rec,
          counters,
          NdmPrivacy.Mode.MASKED,
          TrapTestKit.clock(AT));

  private static List<VarBind> ifVarbinds(int ifIndex, long uptime) {
    return List.of(
        new VarBind(Oid.parse("1.3.6.1.2.1.2.2.1.1." + ifIndex), SnmpValue.integer(ifIndex)),
        new VarBind(Oid.parse("1.3.6.1.2.1.2.2.1.8." + ifIndex), SnmpValue.integer(2)),
        // Values that change by themselves are not part of the repeat key.
        new VarBind(Oid.parse("1.3.6.1.2.1.1.3.0"), SnmpValue.timeTicks(uptime)),
        new VarBind(Oid.parse("1.3.6.1.4.1.99999.9.1.0"), SnmpValue.counter32(uptime * 3)));
  }

  @Test
  @DisplayName(
      "T-SV-344a,b repeats of one (device, OID, varbinds) within 60 s: the first is stored at"
          + " once, the rest counted")
  void repeatsWithinWindow() {
    processor.process(TrapTestKit.v2c(AT, "192.0.2.21", LINK_DOWN, ifVarbinds(3, 100)));
    assertThat(rec.rows).as("first stored at once").hasSize(1);
    assertThat(rec.rows.get(0).repeatCount()).isEqualTo(1);
    assertThat(rec.rows.get(0).flags()).doesNotContain(TrapRecord.DEDUP_SUMMARY);
    for (int i = 1; i <= 4; i++) {
      processor.process(
          TrapTestKit.v2c(
              AT.plusSeconds(10L * i), "192.0.2.21", LINK_DOWN, ifVarbinds(3, 100 + i)));
    }
    assertThat(rec.rows).hasSize(1);
    assertThat(counters.total(TrapResult.DEDUPLICATED)).isEqualTo(4);
    // Another interface, another device, another OID: separate windows.
    processor.process(
        TrapTestKit.v2c(AT.plusSeconds(5), "192.0.2.21", LINK_DOWN, ifVarbinds(4, 1)));
    processor.process(
        TrapTestKit.v2c(AT.plusSeconds(5), "192.0.2.22", LINK_DOWN, ifVarbinds(3, 1)));
    processor.process(TrapTestKit.v2c(AT.plusSeconds(5), "192.0.2.21", LINK_UP, ifVarbinds(3, 1)));
    assertThat(rec.rows).hasSize(4);
  }

  @Test
  @DisplayName("T-SV-344c the window's end writes one summary row with repeat_count")
  void summaryRow() {
    processor.process(TrapTestKit.v2c(AT, "192.0.2.21", LINK_DOWN, ifVarbinds(3, 100)));
    processor.process(
        TrapTestKit.v2c(AT.plusSeconds(20), "192.0.2.21", LINK_DOWN, ifVarbinds(3, 120)));
    processor.process(
        TrapTestKit.v2c(AT.plusSeconds(40), "192.0.2.21", LINK_DOWN, ifVarbinds(3, 140)));
    processor.tick(AT.plusSeconds(59));
    assertThat(rec.rows).hasSize(1);
    processor.tick(AT.plusSeconds(60));
    assertThat(rec.rows).hasSize(2);
    TrapRecord summary = rec.rows.get(1);
    assertThat(summary.repeatCount()).isEqualTo(2);
    assertThat(summary.flags()).contains(TrapRecord.DEDUP_SUMMARY);
    assertThat(summary.ts()).isEqualTo(AT.plusSeconds(40));
    assertThat(summary.uptimeTicks()).isEqualTo(1234L);
    assertThat(TrapIds.millis(summary.id())).isEqualTo(summary.ts().toEpochMilli());
    // A window without repeats writes nothing at its end; a new one opens after it.
    processor.process(
        TrapTestKit.v2c(AT.plusSeconds(61), "192.0.2.21", LINK_DOWN, ifVarbinds(3, 160)));
    assertThat(rec.rows).hasSize(3);
    processor.tick(AT.plusSeconds(200));
    assertThat(rec.rows).hasSize(3);
    // Closing stores the summaries of open windows.
    processor.process(
        TrapTestKit.v2c(AT.plusSeconds(300), "192.0.2.22", LINK_DOWN, ifVarbinds(3, 1)));
    processor.process(
        TrapTestKit.v2c(AT.plusSeconds(301), "192.0.2.22", LINK_DOWN, ifVarbinds(3, 2)));
    processor.close();
    assertThat(rec.rows).hasSize(5);
    assertThat(rec.rows.get(4).repeatCount()).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "T-SV-344d the repeat key leaves out sysUpTime.0, TimeTicks and counters, not other values")
  void repeatKey() {
    long a = TrapProcessor.varbindHash(ifVarbinds(3, 100));
    long b = TrapProcessor.varbindHash(ifVarbinds(3, 99_999));
    assertThat(a).isEqualTo(b);
    List<VarBind> otherStatus =
        List.of(
            new VarBind(Oid.parse("1.3.6.1.2.1.2.2.1.1.3"), SnmpValue.integer(3)),
            new VarBind(Oid.parse("1.3.6.1.2.1.2.2.1.8.3"), SnmpValue.integer(1)));
    assertThat(TrapProcessor.varbindHash(otherStatus)).isNotEqualTo(a);
    List<VarBind> sameStatus =
        List.of(
            new VarBind(Oid.parse("1.3.6.1.2.1.2.2.1.1.3"), SnmpValue.integer(3)),
            new VarBind(Oid.parse("1.3.6.1.2.1.2.2.1.8.3"), SnmpValue.integer(2)));
    assertThat(TrapProcessor.varbindHash(sameStatus)).isEqualTo(a);
    assertThat(
            TrapProcessor.varbindHash(
                List.of(new VarBind(Oid.parse("1.3.6.1.4.1.1.0"), SnmpValue.text("a")))))
        .isNotEqualTo(
            TrapProcessor.varbindHash(
                List.of(new VarBind(Oid.parse("1.3.6.1.4.1.1.0"), SnmpValue.text("b")))));
  }

  @Test
  @DisplayName(
      "T-SV-347a snmp_trap_count{trap,severity} on the device entity, 200 trap labels per device")
  void trapCount() {
    processor.process(TrapTestKit.v2c(AT, "192.0.2.21", LINK_DOWN, ifVarbinds(3, 1)));
    processor.process(
        TrapTestKit.v2c(AT.plusSeconds(1), "192.0.2.21", LINK_DOWN, ifVarbinds(3, 2)));
    processor.process(
        TrapTestKit.v2c(AT.plusSeconds(1), "192.0.2.21", "1.3.6.1.4.1.99999.0.1", List.of()));
    // Unmatched notifications have no entity and no point.
    processor.process(TrapTestKit.v2c(AT.plusSeconds(1), "203.0.113.1", LINK_DOWN, List.of()));
    processor.tick(AT.plusSeconds(11));
    assertThat(rec.points)
        .extracting(MetricPoint::entityId, MetricPoint::labels, MetricPoint::value)
        .containsExactlyInAnyOrder(
            org.assertj.core.groups.Tuple.tuple(
                21L, Map.of("trap", "linkDown", "severity", "warning"), 2.0),
            org.assertj.core.groups.Tuple.tuple(
                21L, Map.of("trap", "1.3.6.1.4.1.99999.0.1", "severity", "info"), 1.0));
    assertThat(rec.points)
        .allSatisfy(
            p -> {
              assertThat(p.name()).isEqualTo(TrapProcessor.METRIC);
              assertThat(p.kind()).isEqualTo(MetricKind.COUNTER);
            });
    rec.points.clear();
    for (int i = 0; i < TrapLimits.TRAP_LABELS_PER_DEVICE + 5; i++) {
      processor.process(
          TrapTestKit.v2c(
              AT.plusSeconds(20), "192.0.2.22", "1.3.6.1.4.1.99999.0." + (1000 + i), List.of()));
    }
    processor.tick(AT.plusSeconds(40));
    long labels =
        rec.points.stream()
            .filter(p -> p.entityId() == 22)
            .map(p -> p.labels().get("trap"))
            .distinct()
            .count();
    assertThat(labels).isEqualTo(TrapLimits.TRAP_LABELS_PER_DEVICE + 1);
    assertThat(rec.points)
        .filteredOn(p -> TrapProcessor.OTHER.equals(p.labels().get("trap")))
        .singleElement()
        .extracting(MetricPoint::value)
        .isEqualTo(5.0);
  }

  @Test
  @DisplayName("T-SV-347b coldStart and warmStart: a reboot event and an inventory read")
  void reboot() {
    processor.process(TrapTestKit.v2c(AT, "192.0.2.21", COLD_START, List.of()));
    processor.process(TrapTestKit.v2c(AT, "192.0.2.22", WARM_START, List.of()));
    assertThat(rec.events)
        .extracting(NdmEvent::deviceEntityId, NdmEvent::type)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(21L, NdmEvent.Type.REBOOT),
            org.assertj.core.groups.Tuple.tuple(22L, NdmEvent.Type.REBOOT));
    assertThat(rec.polls)
        .containsExactly(
            "inventory:" + sw.deviceId() + ":" + SnmpPollTrigger.Cause.REBOOT_TRAP,
            "inventory:" + other.deviceId() + ":" + SnmpPollTrigger.Cause.REBOOT_TRAP);
    // A repeat within the window links nothing again.
    processor.process(TrapTestKit.v2c(AT.plusSeconds(1), "192.0.2.21", COLD_START, List.of()));
    assertThat(rec.events).hasSize(2);
    // entConfigChange asks for an inventory read only.
    processor.process(TrapTestKit.v2c(AT, "192.0.2.21", "1.3.6.1.2.1.47.2.0.1", List.of()));
    assertThat(rec.polls)
        .last()
        .isEqualTo("inventory:" + sw.deviceId() + ":" + SnmpPollTrigger.Cause.CONFIG_CHANGE_TRAP);
    assertThat(rec.events).hasSize(2);
  }

  @Test
  @DisplayName("T-SV-347c linkDown and linkUp ask for an interface state read at once")
  void linkState() {
    processor.process(TrapTestKit.v2c(AT, "192.0.2.21", LINK_DOWN, ifVarbinds(3, 1)));
    processor.process(TrapTestKit.v2c(AT, "192.0.2.21", LINK_UP, ifVarbinds(3, 1)));
    assertThat(rec.polls).containsExactly("if_state:" + sw.deviceId(), "if_state:" + sw.deviceId());
    assertThat(rec.events).isEmpty();
    // Unmatched: nothing to ask.
    processor.process(TrapTestKit.v2c(AT, "203.0.113.1", LINK_DOWN, ifVarbinds(3, 1)));
    assertThat(rec.polls).hasSize(2);
  }

  @Test
  @DisplayName("T-SV-342a,b v1 generic traps 0..5 are snmpTraps.1..6, enterprise traps <e>.0.<s>")
  void v1Oids() {
    Oid enterprise = Oid.parse("1.3.6.1.4.1.99999.2");
    for (int g = 0; g <= 5; g++) {
      assertThat(V1Traps.trapOid(enterprise, g, 0)).hasToString("1.3.6.1.6.3.1.1.5." + (g + 1));
    }
    assertThat(V1Traps.trapOid(enterprise, 6, 17)).hasToString("1.3.6.1.4.1.99999.2.0.17");
    assertThat(V1Traps.trapOid(enterprise, 6, 0xFFFF_FFFFL))
        .hasToString("1.3.6.1.4.1.99999.2.0.4294967295");
    org.assertj.core.api.Assertions.assertThatIllegalArgumentException()
        .isThrownBy(() -> V1Traps.trapOid(enterprise, 7, 0));
    org.assertj.core.api.Assertions.assertThatIllegalArgumentException()
        .isThrownBy(() -> V1Traps.trapOid(enterprise, 6, -1));
  }
}
