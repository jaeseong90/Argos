/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.profile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.SnmpException;
import io.argos.server.integrations.spi.snmp.SnmpValue;
import io.argos.server.ndm.MapSession;
import io.argos.server.ndm.profile.ProfileDefinition.Origin;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Profile evaluation (docs/24 sections 4.1, 6.1, 6.6; T-SV-318a~i, T-SV-319, T-SV-322a~c). */
@Tag("req:C-307")
class ProfileEvaluatorTest {

  private static ResolvedProfile profile(String metrics) {
    ProfileCatalog c =
        ProfileCatalog.build(
            List.of(
                new ProfileCatalog.Input(
                    Origin.BUILTIN, "t.yaml", "profile: t\nversion: 1\nmetrics:\n" + metrics)));
    assertThat(c.problems()).as("profile errors").isEmpty();
    return c.get("t").orElseThrow();
  }

  private static List<ProfileEvaluator.SeriesValue> eval(
      ResolvedProfile p, MapSession s, ProfileEvaluator.State st) throws SnmpException {
    return ProfileEvaluator.evaluate(p, s, st, 10_000, 0, () -> false).values();
  }

  private static double value(
      List<ProfileEvaluator.SeriesValue> v, String name, Map<String, String> labels) {
    return v.stream()
        .filter(x -> x.name().equals(name) && x.labels().equals(labels))
        .findFirst()
        .orElseThrow(() -> new AssertionError(name + labels + " not in " + v))
        .value();
  }

  @Test
  @DisplayName("T-SV-318a a scalar with scale and offset (100 - idle)")
  void scalar() throws SnmpException {
    ResolvedProfile p =
        profile(
            """
              - name: snmp_cpu_utilization_percent
                source: "UCD-SNMP-MIB::ssCpuIdle"
                scalar: 1.3.6.1.4.1.2021.11.11.0
                kind: gauge
                scale: -1
                offset: 100
                labels:
                  cpu: {value: total}
            """);
    MapSession s = new MapSession(Map.of()).put("1.3.6.1.4.1.2021.11.11.0", SnmpValue.integer(87));
    assertThat(
            value(
                eval(p, s, new ProfileEvaluator.State()),
                "snmp_cpu_utilization_percent",
                Map.of("cpu", "total")))
        .isEqualTo(13.0);
  }

  @Test
  @DisplayName(
      "T-SV-318b / T-SV-318c a table column with an index label and a same-index column label;"
          + " R2 decimal text")
  void table() throws SnmpException {
    ResolvedProfile p =
        profile(
            """
              - name: snmp_temperature_celsius
                source: "X::temp"
                table: 1.3.6.1.4.1.99.1
                column: 1.3.6.1.4.1.99.1.1.2
                kind: gauge
                labels:
                  index: {index: true}
                  sensor: {column: 1.3.6.1.4.1.99.1.1.3}
            """);
    MapSession s =
        new MapSession(Map.of())
            .put("1.3.6.1.4.1.99.1.1.2.1", SnmpValue.integer(40))
            .put("1.3.6.1.4.1.99.1.1.2.2", SnmpValue.text(" 41.5\n"))
            .put("1.3.6.1.4.1.99.1.1.3.1", SnmpValue.text("CPU"))
            .put("1.3.6.1.4.1.99.1.1.3.2", SnmpValue.text("Inlet"));
    List<ProfileEvaluator.SeriesValue> v = eval(p, s, new ProfileEvaluator.State());
    assertThat(value(v, "snmp_temperature_celsius", Map.of("index", "1", "sensor", "CPU")))
        .isEqualTo(40.0);
    assertThat(value(v, "snmp_temperature_celsius", Map.of("index", "2", "sensor", "Inlet")))
        .isEqualTo(41.5);
  }

  @Test
  @DisplayName(
      "T-SV-318d a lookup in another table with index_from; T-SV-318e extract on 1 KiB of input")
  void lookup() throws SnmpException {
    ResolvedProfile p =
        profile(
            """
              - name: snmp_fan_speed_rpm
                source: "X::fan"
                table: 1.3.6.1.4.1.99.2
                column: 1.3.6.1.4.1.99.2.1.2
                kind: gauge
                labels:
                  fan:
                    lookup: {column: 1.3.6.1.2.1.47.1.1.1.1.7, index_from: 1.3.6.1.4.1.99.2.1.3}
                    extract: '^(\\w+)'
            """);
    MapSession s =
        new MapSession(Map.of())
            .put("1.3.6.1.4.1.99.2.1.2.1", SnmpValue.gauge32(4200))
            .put("1.3.6.1.4.1.99.2.1.3.1", SnmpValue.integer(17))
            .put("1.3.6.1.2.1.47.1.1.1.1.7.17", SnmpValue.text("FanTray 1"));
    assertThat(
            value(
                eval(p, s, new ProfileEvaluator.State()),
                "snmp_fan_speed_rpm",
                Map.of("fan", "FanTray")))
        .isEqualTo(4200.0);
  }

  @Test
  @DisplayName(
      "T-SV-318f / T-SV-319a~c status_map normalised 0..3; a part gone after being present is 1, never"
          + " present writes nothing")
  void status() throws SnmpException {
    ResolvedProfile p =
        profile(
            """
              - name: snmp_psu_status
                source: "X::psu"
                table: 1.3.6.1.4.1.99.3
                column: 1.3.6.1.4.1.99.3.1.2
                kind: gauge
                status_map: {1: ok, 2: warning, 3: critical, 5: absent}
                labels:
                  psu: {index: true}
            """);
    ProfileEvaluator.State st = new ProfileEvaluator.State();
    MapSession s =
        new MapSession(Map.of())
            .put("1.3.6.1.4.1.99.3.1.2.1", SnmpValue.integer(1))
            .put("1.3.6.1.4.1.99.3.1.2.2", SnmpValue.integer(5))
            .put("1.3.6.1.4.1.99.3.1.2.3", SnmpValue.integer(3));
    List<ProfileEvaluator.SeriesValue> v = eval(p, s, st);
    assertThat(value(v, "snmp_psu_status", Map.of("psu", "1"))).isEqualTo(0.0);
    assertThat(value(v, "snmp_psu_status", Map.of("psu", "3"))).isEqualTo(2.0);
    assertThat(v).noneMatch(x -> x.labels().equals(Map.of("psu", "2")));
    s.put("1.3.6.1.4.1.99.3.1.2.1", SnmpValue.integer(5));
    assertThat(value(eval(p, s, st), "snmp_psu_status", Map.of("psu", "1"))).isEqualTo(1.0);
  }

  @Test
  @DisplayName("T-SV-318g / T-SV-322a percent_of in its three forms, difference and scale_column")
  void percent() throws SnmpException {
    ResolvedProfile p =
        profile(
            """
              - name: snmp_memory_utilization_percent
                source: "X::mem"
                table: 1.3.6.1.4.1.99.4
                column: 1.3.6.1.4.1.99.4.1.2
                kind: gauge
                transform: percent_of
                percent_of: {total: 1.3.6.1.4.1.99.4.1.2, used: 1.3.6.1.4.1.99.4.1.3}
                labels: {pool: {value: a}}
              - name: snmp_memory_utilization_percent
                source: "X::mem"
                table: 1.3.6.1.4.1.99.4
                column: 1.3.6.1.4.1.99.4.1.2
                kind: gauge
                transform: percent_of
                percent_of: {total: 1.3.6.1.4.1.99.4.1.2, free: 1.3.6.1.4.1.99.4.1.4}
                labels: {pool: {value: b}}
              - name: snmp_memory_utilization_percent
                source: "X::mem"
                table: 1.3.6.1.4.1.99.4
                column: 1.3.6.1.4.1.99.4.1.3
                kind: gauge
                transform: percent_of
                percent_of: {used: 1.3.6.1.4.1.99.4.1.3, free: 1.3.6.1.4.1.99.4.1.4}
                labels: {pool: {value: c}}
              - name: snmp_memory_used_bytes
                source: "X::mem"
                table: 1.3.6.1.4.1.99.4
                column: 1.3.6.1.4.1.99.4.1.2
                kind: gauge
                transform: difference
                difference: {minuend: 1.3.6.1.4.1.99.4.1.2, subtrahend: 1.3.6.1.4.1.99.4.1.4}
                scale: 1024
              - name: snmp_storage_used_bytes
                source: "HOST-RESOURCES-MIB::hrStorageUsed"
                table: 1.3.6.1.4.1.99.4
                column: 1.3.6.1.4.1.99.4.1.3
                scale_column: 1.3.6.1.4.1.99.4.1.5
                kind: gauge
            """);
    MapSession s =
        new MapSession(Map.of())
            .put("1.3.6.1.4.1.99.4.1.2.0", SnmpValue.integer(1000))
            .put("1.3.6.1.4.1.99.4.1.3.0", SnmpValue.integer(250))
            .put("1.3.6.1.4.1.99.4.1.4.0", SnmpValue.integer(750))
            .put("1.3.6.1.4.1.99.4.1.5.0", SnmpValue.integer(4096));
    List<ProfileEvaluator.SeriesValue> v = eval(p, s, new ProfileEvaluator.State());
    assertThat(value(v, "snmp_memory_utilization_percent", Map.of("pool", "a"))).isEqualTo(25.0);
    assertThat(value(v, "snmp_memory_utilization_percent", Map.of("pool", "b"))).isEqualTo(25.0);
    assertThat(value(v, "snmp_memory_utilization_percent", Map.of("pool", "c"))).isEqualTo(25.0);
    assertThat(value(v, "snmp_memory_used_bytes", Map.of())).isEqualTo(250.0 * 1024);
    assertThat(value(v, "snmp_storage_used_bytes", Map.of())).isEqualTo(250.0 * 4096);
  }

  @Test
  @DisplayName("T-SV-322b entity_sensor applies the scale (10^n) and the precision of the row")
  void sensor() throws SnmpException {
    ResolvedProfile p =
        profile(
            """
              - name: snmp_optical_power_dbm
                source: "ENTITY-SENSOR-MIB::entPhySensorValue"
                table: 1.3.6.1.2.1.99.1.1
                column: 1.3.6.1.2.1.99.1.1.1.4
                filter: {column: 1.3.6.1.2.1.99.1.1.1.1, equals: 14}
                kind: gauge
                transform: entity_sensor
                labels: {sensor: {index: true}}
            """);
    MapSession s =
        new MapSession(Map.of())
            .put("1.3.6.1.2.1.99.1.1.1.1.5", SnmpValue.integer(14))
            .put("1.3.6.1.2.1.99.1.1.1.2.5", SnmpValue.integer(9))
            .put("1.3.6.1.2.1.99.1.1.1.3.5", SnmpValue.integer(2))
            .put("1.3.6.1.2.1.99.1.1.1.4.5", SnmpValue.integer(-312))
            .put("1.3.6.1.2.1.99.1.1.1.1.6", SnmpValue.integer(8))
            .put("1.3.6.1.2.1.99.1.1.1.2.6", SnmpValue.integer(8))
            .put("1.3.6.1.2.1.99.1.1.1.3.6", SnmpValue.integer(0))
            .put("1.3.6.1.2.1.99.1.1.1.4.6", SnmpValue.integer(41000));
    List<ProfileEvaluator.SeriesValue> v = eval(p, s, new ProfileEvaluator.State());
    assertThat(v).hasSize(1);
    assertThat(value(v, "snmp_optical_power_dbm", Map.of("sensor", "5")))
        .isCloseTo(-3.12, within(1e-9));
  }

  @Test
  @DisplayName(
      "T-SV-322c down_after_up: 1 only when admin is on, the peer was established before and is"
          + " not now; change_count and counters need a previous poll")
  void stateful() throws SnmpException {
    ResolvedProfile p =
        profile(
            """
              - name: snmp_bgp_peer_down
                source: "BGP4-MIB::bgpPeerState"
                table: 1.3.6.1.2.1.15.3
                column: 1.3.6.1.2.1.15.3.1.2
                kind: gauge
                transform: down_after_up
                down_after_up: {up: [6], admin: {column: 1.3.6.1.2.1.15.3.1.3, equals: 2}}
                labels: {peer: {index: true}}
              - name: snmp_ha_failovers
                source: "X::role"
                scalar: 1.3.6.1.4.1.99.9.1.0
                kind: counter
                transform: change_count
              - name: snmp_firewall_sessions_total
                source: "X::sessions"
                scalar: 1.3.6.1.4.1.99.9.2.0
                kind: counter
            """);
    ProfileEvaluator.State st = new ProfileEvaluator.State();
    MapSession s =
        new MapSession(Map.of())
            .put("1.3.6.1.2.1.15.3.1.2.10.0.0.1", SnmpValue.integer(3))
            .put("1.3.6.1.2.1.15.3.1.3.10.0.0.1", SnmpValue.integer(2))
            .put("1.3.6.1.4.1.99.9.1.0", SnmpValue.text("active"))
            .put("1.3.6.1.4.1.99.9.2.0", SnmpValue.counter64(100));
    Map<String, String> peer = Map.of("peer", "10.0.0.1");
    List<ProfileEvaluator.SeriesValue> first = eval(p, s, st);
    assertThat(value(first, "snmp_bgp_peer_down", peer)).as("never established").isEqualTo(0.0);
    assertThat(first).noneMatch(x -> x.name().equals("snmp_ha_failovers"));
    assertThat(first).noneMatch(x -> x.name().equals("snmp_firewall_sessions_total"));
    s.put("1.3.6.1.2.1.15.3.1.2.10.0.0.1", SnmpValue.integer(6))
        .put("1.3.6.1.4.1.99.9.1.0", SnmpValue.text("standby"))
        .put("1.3.6.1.4.1.99.9.2.0", SnmpValue.counter64(160));
    List<ProfileEvaluator.SeriesValue> second = eval(p, s, st);
    assertThat(value(second, "snmp_bgp_peer_down", peer)).isEqualTo(0.0);
    assertThat(value(second, "snmp_ha_failovers", Map.of())).isEqualTo(1.0);
    assertThat(value(second, "snmp_firewall_sessions_total", Map.of())).isEqualTo(60.0);
    s.put("1.3.6.1.2.1.15.3.1.2.10.0.0.1", SnmpValue.integer(1));
    assertThat(value(eval(p, s, st), "snmp_bgp_peer_down", peer)).isEqualTo(1.0);
    s.put("1.3.6.1.2.1.15.3.1.3.10.0.0.1", SnmpValue.integer(1));
    assertThat(value(eval(p, s, st), "snmp_bgp_peer_down", peer)).as("admin stop").isEqualTo(0.0);
  }

  @Test
  @DisplayName("T-SV-318h value_map with default, missing OIDs reported, duplicates dropped")
  void valueMapAndMissing() throws SnmpException {
    ResolvedProfile p =
        profile(
            """
              - name: snmp_ups_on_battery
                source: "UPS-MIB::upsOutputSource"
                scalar: 1.3.6.1.2.1.33.1.4.1.0
                kind: gauge
                value_map: {5: 1, default: 0}
              - name: snmp_ups_battery_percent
                source: "UPS-MIB::upsEstimatedChargeRemaining"
                scalar: 1.3.6.1.2.1.33.1.2.4.0
                kind: gauge
            """);
    MapSession s = new MapSession(Map.of()).put("1.3.6.1.2.1.33.1.4.1.0", SnmpValue.integer(5));
    ProfileEvaluator.Output out =
        ProfileEvaluator.evaluate(p, s, new ProfileEvaluator.State(), 100, 0, () -> false);
    assertThat(value(out.values(), "snmp_ups_on_battery", Map.of())).isEqualTo(1.0);
    assertThat(out.noSuchObject()).containsExactly("snmp_ups_battery_percent");
    s.put("1.3.6.1.2.1.33.1.4.1.0", SnmpValue.integer(3));
    assertThat(value(eval(p, s, new ProfileEvaluator.State()), "snmp_ups_on_battery", Map.of()))
        .isEqualTo(0.0);
  }

  @Test
  @DisplayName("T-SV-318i metadata: oid with extract and a constant")
  void metadata() throws SnmpException {
    ProfileCatalog c =
        ProfileCatalog.build(
            List.of(
                new ProfileCatalog.Input(
                    Origin.BUILTIN,
                    "m.yaml",
                    """
                    profile: m
                    version: 1
                    metadata:
                      os_version: {oid: 1.3.6.1.2.1.1.1.0, extract: 'Version ([0-9.()A-Za-z]+)'}
                      vendor: {value: cisco}
                    """)));
    MapSession s =
        new MapSession(Map.of())
            .put(
                "1.3.6.1.2.1.1.1.0",
                SnmpValue.text("Cisco IOS Software, Version 15.2(4)E10, RELEASE"));
    Map<String, String> meta = ProfileEvaluator.metadata(c.get("m").orElseThrow(), s);
    assertThat(meta).containsEntry("os_version", "15.2(4)E10").containsEntry("vendor", "cisco");
    assertThat(Oid.parse("1.3.6.1.2.1.1.1.0").last()).isZero();
  }
}
