/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The bandwidth rules 1 to 8 of docs/24 section 6.3 (T-SV-308a~h) and the uptime wrap (T-SV-309).
 */
@Tag("req:C-307")
class InterfaceRatesTest {

  private static final long SEC = 1_000_000_000L;
  private static final long GIG = 1_000_000_000L;
  private static final long M = InterfaceRates.MISSING;

  private static InterfaceRates.Sample s64(long t, long in, long out, long speed) {
    return new InterfaceRates.Sample(
        t, 64, in, out, 1000, 1000, 0, 0, 0, 0, speed, speed, -1, false, false);
  }

  private static InterfaceRates.Sample s32(long t, long in, long out, long speed) {
    return new InterfaceRates.Sample(
        t, 32, in, out, 1000, 1000, 0, 0, 0, 0, speed, speed, -1, false, false);
  }

  @Test
  @DisplayName(
      "T-SV-308a 64-bit counters give bits per second; a change of counter width re-baselines")
  void sixtyFourBit() {
    InterfaceRates r = new InterfaceRates();
    r.update(s64(0, 0, 0, GIG));
    InterfaceRates.Rates x = r.update(s64(60 * SEC, 750_000_000L, 0, GIG)).rates();
    assertThat(x).isNotNull();
    assertThat(x.bpsIn()).isCloseTo(100_000_000.0, within(1.0));
    assertThat(x.utilIn()).isCloseTo(10.0, within(1e-9));
    assertThat(r.update(s32(120 * SEC, 10, 0, GIG)).skip()).isEqualTo(InterfaceRates.Skip.RESET);
  }

  @Test
  @DisplayName(
      "T-SV-308b a 32-bit decrease is one wrap only when speed/8 x elapsed < 2^32, else the interval"
          + " is dropped")
  void thirtyTwoBitWrap() {
    InterfaceRates r = new InterfaceRates();
    long nearTop = 4_294_967_000L;
    r.update(s32(0, nearTop, 0, 100_000_000L)); // 100 Mbit/s: 12.5 MB/s x 60 s < 2^32
    InterfaceRates.Rates x = r.update(s32(60 * SEC, 704, 0, 100_000_000L)).rates();
    assertThat(x).isNotNull();
    assertThat(x.bpsIn()).isCloseTo((296 + 704) * 8.0 / 60, within(1e-6));
    InterfaceRates fast = new InterfaceRates();
    fast.update(s32(0, nearTop, 0, 10 * GIG)); // 10 Gbit/s: could wrap more than once in 60 s
    assertThat(fast.update(s32(60 * SEC, 704, 0, 10 * GIG)).skip())
        .isEqualTo(InterfaceRates.Skip.COUNTER_RESET);
    InterfaceRates unknown = new InterfaceRates();
    unknown.update(s32(0, nearTop, 0, -1));
    assertThat(unknown.update(s32(60 * SEC, 704, 0, -1)).skip())
        .isEqualTo(InterfaceRates.Skip.COUNTER_RESET);
  }

  @Test
  @DisplayName("T-SV-308c a 64-bit decrease is a reset: the interval is dropped")
  void sixtyFourBitDecrease() {
    InterfaceRates r = new InterfaceRates();
    r.update(s64(0, 1_000_000L, 0, GIG));
    assertThat(r.update(s64(60 * SEC, 10, 0, GIG)).skip())
        .isEqualTo(InterfaceRates.Skip.COUNTER_RESET);
    // The next interval uses the new baseline.
    assertThat(r.update(s64(120 * SEC, 7_500_010L, 0, GIG)).rates().bpsIn())
        .isCloseTo(1_000_000.0, within(1e-6));
  }

  @Test
  @DisplayName(
      "T-SV-308d restart, discontinuity time, speed change and renumbering drop the interval")
  void resets() {
    InterfaceRates r = new InterfaceRates();
    r.update(s64(0, 0, 0, GIG));
    InterfaceRates.Sample restart =
        new InterfaceRates.Sample(
            60 * SEC, 64, 10, 10, 1, 1, 0, 0, 0, 0, GIG, GIG, -1, false, true);
    assertThat(r.update(restart).skip()).isEqualTo(InterfaceRates.Skip.RESET);
    InterfaceRates.Sample disc1 =
        new InterfaceRates.Sample(
            120 * SEC, 64, 20, 20, 1, 1, 0, 0, 0, 0, GIG, GIG, 5, false, false);
    InterfaceRates.Sample disc2 =
        new InterfaceRates.Sample(
            180 * SEC, 64, 30, 30, 1, 1, 0, 0, 0, 0, GIG, GIG, 6, false, false);
    r.update(disc1);
    assertThat(r.update(disc2).skip()).isEqualTo(InterfaceRates.Skip.RESET);
    assertThat(r.update(s64(240 * SEC, 40, 40, 100_000_000L)).skip())
        .isEqualTo(InterfaceRates.Skip.RESET);
    InterfaceRates.Sample renumbered =
        new InterfaceRates.Sample(
            300 * SEC, 64, 50, 50, 1, 1, 0, 0, 0, 0, 100_000_000L, 100_000_000L, -1, true, false);
    assertThat(r.update(renumbered).skip()).isEqualTo(InterfaceRates.Skip.RESET);
  }

  @Test
  @DisplayName("T-SV-308e the first sample only sets the baseline")
  void first() {
    InterfaceRates r = new InterfaceRates();
    InterfaceRates.Result first = r.update(s64(0, 5, 5, GIG));
    assertThat(first.rates()).isNull();
    assertThat(first.skip()).isEqualTo(InterfaceRates.Skip.FIRST);
  }

  @Test
  @DisplayName("T-SV-308f without a speed there is no utilisation (bits per second still)")
  void unknownSpeed() {
    InterfaceRates r = new InterfaceRates();
    r.update(s64(0, 0, 0, -1));
    InterfaceRates.Rates x = r.update(s64(10 * SEC, 1250, 0, -1)).rates();
    assertThat(x.bpsIn()).isCloseTo(1000.0, within(1e-9));
    assertThat(x.utilIn()).isNaN();
  }

  @Test
  @DisplayName(
      "T-SV-308g utilisation up to 110 % is cut to 100 and counted, above 110 % it is dropped with"
          + " speed_mismatch")
  void clamp() {
    InterfaceRates r = new InterfaceRates();
    r.update(s64(0, 0, 0, 1_000_000L));
    // 105 % of 1 Mbit/s for 8 s: 1.05e6 * 8 / 8 bytes
    InterfaceRates.Rates x = r.update(s64(8 * SEC, 1_050_000L, 1_200_000L, 1_000_000L)).rates();
    assertThat(x.utilIn()).isEqualTo(100.0);
    assertThat(x.clamped()).isEqualTo(1);
    assertThat(x.utilOut()).isNaN();
    assertThat(x.speedMismatch()).isTrue();
  }

  @Test
  @DisplayName("T-SV-308h the denominator is the monotonic receive-time difference of the PDUs")
  void monotonic() {
    InterfaceRates r = new InterfaceRates();
    r.update(s64(1_000_000L, 0, 0, GIG));
    // 45.5 s between the two PDUs, not the 60 s interval.
    InterfaceRates.Rates x = r.update(s64(1_000_000L + 45_500_000_000L, 455_000L, 0, GIG)).rates();
    assertThat(x.bpsIn()).isCloseTo(80_000.0, within(1e-6));
    InterfaceRates same = new InterfaceRates();
    same.update(s64(5, 0, 0, GIG));
    assertThat(same.update(s64(5, 10, 0, GIG)).skip()).isEqualTo(InterfaceRates.Skip.NO_TIME);
  }

  @Test
  @DisplayName("T-SV-308i error and discard percentages per direction, missing counters give NaN")
  void errors() {
    InterfaceRates r = new InterfaceRates();
    r.update(new InterfaceRates.Sample(0, 64, 0, 0, 0, 0, 0, 0, 0, M, GIG, GIG, -1, false, false));
    InterfaceRates.Rates x =
        r.update(
                new InterfaceRates.Sample(
                    10 * SEC, 64, 0, 0, 990, 0, 10, 0, 5, M, GIG, GIG, -1, false, false))
            .rates();
    assertThat(x.errorPercentIn()).isCloseTo(10.0 / 1000 * 100, within(1e-9));
    assertThat(x.discardPercentIn()).isCloseTo(5.0 / 995 * 100, within(1e-9));
    assertThat(x.discardsOut()).isNaN();
    assertThat(x.ppsIn()).isCloseTo(99.0, within(1e-9));
  }

  @Test
  @DisplayName(
      "T-SV-309a sysUpTime going back with the same engineBoots is the 497-day wrap; engineBoots"
          + " up is a restart")
  void uptimeWrapWithBoots() {
    long top = CounterMath.U32_RANGE - 100;
    assertThat(CounterMath.restarted(top, 400, 3, 3, 5)).isFalse();
    assertThat(CounterMath.restarted(1000, 2000, 3, 4, 10)).isTrue();
    assertThat(CounterMath.restarted(500_000, 100, 3, 3, 10)).isFalse();
  }

  @Test
  @DisplayName(
      "T-SV-309b without engineBoots a decrease is a wrap only when the elapsed time explains it")
  void uptimeWrapV2c() {
    long top = CounterMath.U32_RANGE - 100;
    assertThat(CounterMath.restarted(top, 400, -1, -1, 5)).isFalse();
    assertThat(CounterMath.restarted(500_000, 100, -1, -1, 15)).isTrue();
    assertThat(CounterMath.restarted(1000, 2500, -1, -1, 15)).isFalse();
    assertThat(CounterMath.uptimeSeconds(100, 1))
        .isCloseTo((100 + CounterMath.U32_RANGE) / 100.0, within(1e-6));
  }
}
