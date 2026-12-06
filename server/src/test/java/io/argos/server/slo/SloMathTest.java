/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.slo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import io.argos.server.slo.Slo.LatencyThreshold;
import io.argos.server.slo.Slo.SliType;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The SLO arithmetic of ADR-0010 C-285 (9) (12 §5.9). */
@Tag("req:C-285")
class SloMathTest {

  private static final BigDecimal T999 = new BigDecimal("99.90");
  private static final BigDecimal T99 = new BigDecimal("99.00");
  private static final BigDecimal T90 = new BigDecimal("90.00");

  @Test
  @DisplayName(
      "T-SV-100 SLI, allowed bad and remaining budget: 1,000 requests at 99.9% allow 1 bad; 0 bad"
          + " leaves 100%, 1 leaves 0% (exhausted), 3 is -200% (overspent)")
  void budget() {
    assertThat(SloMath.sli(999, 1_000)).isEqualTo(0.999);
    assertThat(SloMath.allowedBad(1_000, T999)).isCloseTo(1.0, within(1e-12));
    assertThat(SloMath.remaining(0, 1_000, T999)).isCloseTo(1.0, within(1e-12));
    assertThat(SloMath.remaining(1, 1_000, T999)).isCloseTo(0.0, within(1e-9));
    assertThat(SloMath.remaining(3, 1_000, T999)).isCloseTo(-2.0, within(1e-9));
    // 99%: 10,000 requests allow 100 bad; 25 bad spends a quarter.
    assertThat(SloMath.remaining(25, 10_000, T99)).isCloseTo(0.75, within(1e-12));
    assertThat(SloMath.budgetFraction(T999)).isEqualTo(0.001);
  }

  @Test
  @DisplayName(
      "T-SV-100 no request is no data: SLI, remaining budget and burn rate are null (never 100%),"
          + " the status is no_data")
  void noData() {
    assertThat(SloMath.sli(0, 0)).isNull();
    assertThat(SloMath.remaining(0, 0, T999)).isNull();
    assertThat(SloMath.burnRate(0, 0, T999)).isNull();
    assertThat(SloMath.state(null, null)).isEqualTo(SloMath.State.NO_DATA);
    assertThat(SloMath.state(null, 50.0)).isEqualTo(SloMath.State.NO_DATA);
    assertThat(SloMath.alertBurnRate(null, 20.0)).as("no request in the long window").isNull();
  }

  @Test
  @DisplayName(
      "T-SV-100 burn rate = error ratio / (1 - target): 1.44% bad at 99.9% is 14.4, the maximum"
          + " burn rate is 1 / (1 - target) (99.9% → 1000, 99% → 100, 90% → 10, 93.5% → 15.38)")
  void burnRate() {
    assertThat(SloMath.burnRate(144, 10_000, T999)).isCloseTo(14.4, within(1e-9));
    assertThat(SloMath.burnRate(60, 10_000, T99)).isCloseTo(0.6, within(1e-9));
    assertThat(SloMath.burnRate(10_000, 10_000, T999)).isCloseTo(1_000.0, within(1e-6));
    assertThat(SloMath.maxBurnRate(T999)).isEqualTo(1_000.0);
    assertThat(SloMath.maxBurnRate(T99)).isEqualTo(100.0);
    assertThat(SloMath.maxBurnRate(T90)).isEqualTo(10.0);
    assertThat(SloMath.maxBurnRate(new BigDecimal("93.50"))).isCloseTo(15.384615, within(1e-6));
    assertThat(SloMath.maxBurnRate(new BigDecimal("99.99"))).isEqualTo(10_000.0);
    assertThat(SloService.FAST_BURN)
        .as("the fast threshold needs a target above 93.06%")
        .isGreaterThan(SloMath.maxBurnRate(T90));
  }

  @Test
  @DisplayName(
      "T-SV-100 status: exhausted at remaining <= 0, at risk below 25% or with a 1-hour burn rate"
          + " above 1, healthy otherwise")
  void status() {
    assertThat(SloMath.state(0.0, 0.0)).isEqualTo(SloMath.State.EXHAUSTED);
    assertThat(SloMath.state(-0.5, null)).isEqualTo(SloMath.State.EXHAUSTED);
    assertThat(SloMath.state(0.2499, 0.0)).isEqualTo(SloMath.State.AT_RISK);
    assertThat(SloMath.state(0.25, 0.0)).isEqualTo(SloMath.State.HEALTHY);
    assertThat(SloMath.state(0.9, 1.0))
        .as("exactly 1 is not above")
        .isEqualTo(SloMath.State.HEALTHY);
    assertThat(SloMath.state(0.9, 1.01)).isEqualTo(SloMath.State.AT_RISK);
    assertThat(SloMath.state(0.9, null))
        .as("no request in the hour")
        .isEqualTo(SloMath.State.HEALTHY);
  }

  @Test
  @DisplayName(
      "T-SV-100 multi-window alert value: the smaller of the long and short burn rates, a quiet"
          + " short window is 0 (not burning now)")
  void alertValue() {
    assertThat(SloMath.alertBurnRate(20.0, 15.0)).isEqualTo(15.0);
    assertThat(SloMath.alertBurnRate(10.0, 30.0)).isEqualTo(10.0);
    assertThat(SloMath.alertBurnRate(20.0, null)).isEqualTo(0.0);
  }

  @Test
  @DisplayName(
      "T-SV-100 targets 90.00 to 99.99 with at most two decimals are valid; 89.99, 100, 99.999"
          + " are not")
  void targets() {
    assertThat(SloMath.validTarget(new BigDecimal("90"))).isTrue();
    assertThat(SloMath.validTarget(new BigDecimal("99.99"))).isTrue();
    assertThat(SloMath.validTarget(new BigDecimal("99.5"))).isTrue();
    assertThat(SloMath.validTarget(new BigDecimal("99.900"))).isTrue();
    assertThat(SloMath.validTarget(new BigDecimal("89.99"))).isFalse();
    assertThat(SloMath.validTarget(new BigDecimal("100"))).isFalse();
    assertThat(SloMath.validTarget(new BigDecimal("99.999"))).isFalse();
    assertThat(SloMath.validTarget(null)).isFalse();
  }

  @Test
  @DisplayName(
      "T-SV-100 window boundaries: windows end at the start of the next minute (the current minute"
          + " included); the SLO window starts on the hour N days before the current hour; burn"
          + " windows count back from the end")
  void windows() {
    Instant now = Instant.parse("2026-12-06T10:37:42.500Z");
    assertThat(SloMath.windowEnd(now)).isEqualTo(Instant.parse("2026-12-06T10:38:00Z"));
    assertThat(SloMath.currentHour(now)).isEqualTo(Instant.parse("2026-12-06T10:00:00Z"));
    assertThat(SloMath.windowStart(now, 7)).isEqualTo(Instant.parse("2026-11-29T10:00:00Z"));
    assertThat(SloMath.windowStart(now, 30)).isEqualTo(Instant.parse("2026-11-06T10:00:00Z"));
    assertThat(SloMath.burnWindowStart(now, Duration.ofMinutes(5)))
        .isEqualTo(Instant.parse("2026-12-06T10:33:00Z"));
    Instant onTheMinute = Instant.parse("2026-12-06T11:00:00Z");
    assertThat(SloMath.windowEnd(onTheMinute)).isEqualTo(Instant.parse("2026-12-06T11:01:00Z"));
    assertThat(SloMath.currentHour(onTheMinute)).isEqualTo(onTheMinute);
  }

  @Test
  @DisplayName(
      "T-SV-100 good requests by SLI: availability = total - errors, latency apdex_t = satisfied,"
          + " apdex_4t = satisfied + tolerating")
  void goodBySli() {
    SloCounts c = new SloCounts(100, 7, 80, 15);
    assertThat(slo(SliType.AVAILABILITY, null).good(c)).isEqualTo(93);
    assertThat(slo(SliType.AVAILABILITY, null).bad(c)).isEqualTo(7);
    assertThat(slo(SliType.LATENCY, LatencyThreshold.APDEX_T).good(c)).isEqualTo(80);
    assertThat(slo(SliType.LATENCY, LatencyThreshold.APDEX_T).bad(c)).isEqualTo(20);
    assertThat(slo(SliType.LATENCY, LatencyThreshold.APDEX_4T).good(c)).isEqualTo(95);
    assertThat(slo(SliType.LATENCY, LatencyThreshold.APDEX_4T).bad(c)).isEqualTo(5);
  }

  @Test
  @DisplayName(
      "T-SV-100 burn windows: API keys 5m/30m/1h/6h/24h (2h hidden), alert pairs 1h/5m, 6h/30m,"
          + " 24h/2h, no other alert window")
  void burnWindows() {
    assertThat(BurnWindow.M5.key()).isEqualTo("5m");
    assertThat(BurnWindow.H24.key()).isEqualTo("24h");
    assertThat(BurnWindow.H2.shown()).isFalse();
    assertThat(BurnWindow.alertLong(Duration.ofHours(1))).isEqualTo(BurnWindow.H1);
    assertThat(BurnWindow.alertLong(Duration.ofHours(1)).alertShort()).isEqualTo(BurnWindow.M5);
    assertThat(BurnWindow.alertLong(Duration.ofHours(6)).alertShort()).isEqualTo(BurnWindow.M30);
    assertThat(BurnWindow.alertLong(Duration.ofHours(24)).alertShort()).isEqualTo(BurnWindow.H2);
    assertThat(BurnWindow.alertLong(Duration.ofMinutes(30))).isNull();
    assertThat(BurnWindow.alertLong(Duration.ofHours(2))).isNull();
  }

  static Slo slo(SliType type, LatencyThreshold threshold) {
    Instant t = Instant.parse("2026-12-01T00:00:00Z");
    return new Slo(
        1,
        "checkout",
        null,
        7,
        null,
        null,
        type,
        threshold,
        T999,
        28,
        (UUID) null,
        null,
        null,
        t,
        t);
  }
}
