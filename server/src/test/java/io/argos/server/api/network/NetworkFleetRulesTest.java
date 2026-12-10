/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.network;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The pure rules of the network area reads (docs/26 section 3, ADR-0011 C-327): the problem order
 * of the interfaces, the quick filters, the severity of a state event, the bucket step of the event
 * counts and the capacity forecast of a daily p95 series.
 */
@Tag("req:C-327")
class NetworkFleetRulesTest {

  private static final LocalDate FIRST = LocalDate.of(2026, 11, 10);

  @Test
  @DisplayName(
      "T-SV-500 interface problem order: down, utilization >= 90 %, errors >= 5 %, utilization >="
          + " 80 %, errors >= 0.1 %, the rest")
  void rank() {
    assertThat(NetworkFleetQueries.rank("down", 99.0, 50)).isZero();
    assertThat(NetworkFleetQueries.rank("up", 90.0, 0)).isEqualTo(1);
    assertThat(NetworkFleetQueries.rank("up", 10.0, 5)).isEqualTo(2);
    assertThat(NetworkFleetQueries.rank("up", 80.0, 0)).isEqualTo(3);
    assertThat(NetworkFleetQueries.rank("degraded", null, 0.1)).isEqualTo(4);
    assertThat(NetworkFleetQueries.rank("up", 79.9, 0.09)).isEqualTo(5);
    assertThat(NetworkFleetQueries.rank("unknown", null, 0)).isEqualTo(5);
  }

  private static NetworkFleetDtos.FleetInterface iface(
      String status,
      boolean critical,
      @Nullable Double in,
      @Nullable Double errors,
      boolean slow,
      @Nullable Integer changes) {
    return new NetworkFleetDtos.FleetInterface(
        "1",
        new NetworkDtos.DeviceRef("2", "d-2", "sw", "192.0.2.1", "up"),
        1L,
        "Gi1/0/1",
        null,
        status,
        critical,
        1_000_000_000L,
        null,
        slow,
        in,
        null,
        null,
        null,
        errors,
        null,
        changes,
        null,
        5);
  }

  @Test
  @DisplayName(
      "T-SV-501 quick filters of the interfaces: every filter named must hold (down, critical,"
          + " util >= 80 %, errors or discards >= 0.1 %, below expected speed, >= 4 changes in"
          + " 24 hours)")
  void quickFilters() {
    NetworkFleetDtos.FleetInterface busyCriticalDown = iface("down", true, 85.0, 0.0, false, 5);
    NetworkFleetDtos.FleetInterface quiet = iface("up", false, 10.0, 0.0, false, 0);
    NetworkFleetDtos.FleetInterface slowErrors = iface("up", false, null, 0.5, true, null);
    assertThat(NetworkFleetQueries.quickMatches(Set.of(), quiet)).isTrue();
    assertThat(
            NetworkFleetQueries.quickMatches(
                Set.of("down", "critical", "util", "flapping"), busyCriticalDown))
        .isTrue();
    assertThat(NetworkFleetQueries.quickMatches(Set.of("down"), quiet)).isFalse();
    assertThat(NetworkFleetQueries.quickMatches(Set.of("util"), quiet)).isFalse();
    assertThat(NetworkFleetQueries.quickMatches(Set.of("errors", "speed"), slowErrors)).isTrue();
    assertThat(NetworkFleetQueries.quickMatches(Set.of("errors", "critical"), slowErrors))
        .isFalse();
    assertThat(NetworkFleetQueries.quickMatches(Set.of("flapping"), slowErrors)).isFalse();
    assertThat(NetworkFleetQueries.QUICK_FILTERS)
        .containsExactlyInAnyOrder("down", "critical", "util", "errors", "speed", "flapping");
  }

  @Test
  @DisplayName(
      "T-SV-502 severity of a state event: device down critical; a critical interface going down"
          + " critical; another interface down, unresponsive, reboot, speed change, engine id"
          + " change and missing warning; the rest info")
  void stateSeverity() {
    assertThat(NetworkFleetQueries.stateSeverity("device_down", null, false)).isEqualTo("critical");
    assertThat(NetworkFleetQueries.stateSeverity("if_state", "down", true)).isEqualTo("critical");
    assertThat(NetworkFleetQueries.stateSeverity("if_state", "down", false)).isEqualTo("warning");
    assertThat(NetworkFleetQueries.stateSeverity("if_state", "up", true)).isEqualTo("info");
    for (String type :
        List.of("snmp_unresponsive", "reboot", "speed_change", "engine_id_changed", "missing")) {
      assertThat(NetworkFleetQueries.stateSeverity(type, null, false))
          .as(type)
          .isEqualTo("warning");
    }
    for (String type : List.of("device_up", "snmp_recovered", "sysinfo_change", "added")) {
      assertThat(NetworkFleetQueries.stateSeverity(type, null, true)).as(type).isEqualTo("info");
    }
  }

  @Test
  @DisplayName(
      "T-SV-503 event count buckets: the smallest step with at most 360 buckets, one day at most")
  void step() {
    assertThat(NetworkFleetQueries.step(Duration.ofMinutes(5))).isEqualTo(60);
    assertThat(NetworkFleetQueries.step(Duration.ofHours(6))).isEqualTo(60);
    assertThat(NetworkFleetQueries.step(Duration.ofHours(6).plusMinutes(1))).isEqualTo(300);
    assertThat(NetworkFleetQueries.step(Duration.ofDays(1))).isEqualTo(300);
    assertThat(NetworkFleetQueries.step(Duration.ofDays(7))).isEqualTo(1_800);
    assertThat(NetworkFleetQueries.step(Duration.ofDays(30))).isEqualTo(10_800);
    assertThat(NetworkFleetQueries.step(Duration.ofDays(3_650))).isEqualTo(86_400);
    for (Duration d : List.of(Duration.ofHours(1), Duration.ofDays(2), Duration.ofDays(30))) {
      long buckets =
          (d.toSeconds() + NetworkFleetQueries.step(d) - 1) / NetworkFleetQueries.step(d);
      assertThat(buckets).as(d.toString()).isLessThanOrEqualTo(NetworkFleetQueries.MAX_BUCKETS);
    }
  }

  private static List<@Nullable Double> line(int days, double start, double perDay) {
    List<@Nullable Double> out = new ArrayList<>();
    for (int i = 0; i < days; i++) {
      out.add(start + perDay * i);
    }
    return out;
  }

  @Test
  @DisplayName(
      "T-SV-504 capacity forecast: fewer than 14 days is insufficient_data, a flat or falling"
          + " line not_rising, a rising line the days it reaches 80 % and 90 %, beyond a year"
          + " beyond_horizon, already above today")
  void capacityForecast() {
    LocalDate today = FIRST.plusDays(29);

    NetworkCapacityForecast.Result few =
        NetworkCapacityForecast.forecast(line(13, 40, 1), FIRST, today);
    assertThat(few.status()).isEqualTo("insufficient_data");
    assertThat(few.days()).isEqualTo(13);
    assertThat(few.lastP95()).isEqualTo(52.0);
    // Days without data are skipped, not counted as zero.
    List<@Nullable Double> gaps = new ArrayList<>(Collections.nCopies(30, null));
    for (int i = 0; i < 30; i += 2) {
      gaps.set(i, 40.0 + i);
    }
    NetworkCapacityForecast.Result gappy = NetworkCapacityForecast.forecast(gaps, FIRST, today);
    assertThat(gappy.days()).isEqualTo(15);
    assertThat(gappy.slope()).isCloseTo(1.0, within(1e-9));

    NetworkCapacityForecast.Result flat =
        NetworkCapacityForecast.forecast(line(30, 50, 0), FIRST, today);
    assertThat(flat.status()).isEqualTo("not_rising");
    assertThat(flat.date80()).isNull();
    NetworkCapacityForecast.Result falling =
        NetworkCapacityForecast.forecast(line(30, 70, -0.5), FIRST, today);
    assertThat(falling.status()).isEqualTo("not_rising");
    assertThat(falling.rSquared()).isCloseTo(1.0, within(1e-9));

    // 50 % on day 0, +1 point a day: 80 % on day 30, 90 % on day 40.
    NetworkCapacityForecast.Result rising =
        NetworkCapacityForecast.forecast(line(30, 50, 1), FIRST, today);
    assertThat(rising.status()).isEqualTo("forecast");
    assertThat(rising.slope()).isCloseTo(1.0, within(1e-9));
    assertThat(rising.date80()).isEqualTo(FIRST.plusDays(30));
    assertThat(rising.date90()).isEqualTo(FIRST.plusDays(40));
    assertThat(rising.lastP95()).isEqualTo(79.0);

    // Already above 80 %: today; 90 % ahead.
    NetworkCapacityForecast.Result above =
        NetworkCapacityForecast.forecast(line(30, 70, 0.5), FIRST, today);
    assertThat(above.date80()).isEqualTo(today);
    assertThat(above.date90()).isEqualTo(FIRST.plusDays(40));

    // 10 % rising 0.01 points a day: neither threshold within 365 days.
    NetworkCapacityForecast.Result slow =
        NetworkCapacityForecast.forecast(line(30, 10, 0.01), FIRST, today);
    assertThat(slow.status()).isEqualTo("beyond_horizon");
    assertThat(slow.date80()).isNull();
    assertThat(slow.date90()).isNull();
  }
}
