/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.metrics;

import org.jspecify.annotations.Nullable;

/**
 * The bandwidth computation of one interface (docs/24 section 6.3 rules 1 to 8): the baseline of
 * the previous sample and the rates of the current one. Not thread-safe (one interface is polled by
 * one worker at a time). The runner's interface memory extends it, so that one object per interface
 * holds the baseline (docs/24 section 5.7).
 */
public class InterfaceRates {

  /** Rule 7: utilisation above 100 and up to this is cut to 100 (counted). */
  public static final double CLAMP_LIMIT = 110.0;

  /** A counter the device did not return. */
  public static final long MISSING = Long.MIN_VALUE;

  /** Smallest Ethernet frame, for the packet-counter wrap bound. */
  private static final double MIN_FRAME_BYTES = 64.0;

  /**
   * One poll of the interface's counters (unsigned values in {@code long}; {@link #MISSING} for a
   * counter the device did not return).
   *
   * @param nanos the monotonic receive time of the PDU ({@link System#nanoTime()}, rule 8)
   * @param counterBits 64 when the ifHC* octet counters exist, else 32 (rule 1)
   * @param inOctets octets in
   * @param outOctets octets out
   * @param inPackets unicast + non-unicast packets in
   * @param outPackets packets out
   * @param inErrors ifInErrors (Counter32)
   * @param outErrors ifOutErrors
   * @param inDiscards ifInDiscards
   * @param outDiscards ifOutDiscards
   * @param speedIn the speed in bit/s by rule 6, or -1 when unknown
   * @param speedOut the speed out
   * @param discontinuity ifCounterDiscontinuityTime, or -1
   * @param identityChanged the ifIndex of the identity basis changed (rule 4)
   * @param deviceRestarted the device restarted since the previous sample (rule 4)
   */
  public record Sample(
      long nanos,
      int counterBits,
      long inOctets,
      long outOctets,
      long inPackets,
      long outPackets,
      long inErrors,
      long outErrors,
      long inDiscards,
      long outDiscards,
      long speedIn,
      long speedOut,
      long discontinuity,
      boolean identityChanged,
      boolean deviceRestarted) {}

  /**
   * The rates of one interval; NaN where not computable.
   *
   * @param bpsIn bits per second in
   * @param bpsOut bits per second out
   * @param utilIn utilisation in, percent (NaN when the speed is unknown or rule 7 dropped it)
   * @param utilOut utilisation out
   * @param ppsIn packets per second in
   * @param ppsOut packets per second out
   * @param errorsIn errors in (increase)
   * @param errorsOut errors out
   * @param discardsIn discards in
   * @param discardsOut discards out
   * @param errorPercentIn errors / (packets + errors) x 100 in
   * @param errorPercentOut out
   * @param discardPercentIn discards / (packets + discards) x 100 in
   * @param discardPercentOut out
   * @param clamped how many utilisation values rule 7 cut to 100
   * @param speedMismatch rule 7 dropped a utilisation above 110 %
   */
  public record Rates(
      double bpsIn,
      double bpsOut,
      double utilIn,
      double utilOut,
      double ppsIn,
      double ppsOut,
      double errorsIn,
      double errorsOut,
      double discardsIn,
      double discardsOut,
      double errorPercentIn,
      double errorPercentOut,
      double discardPercentIn,
      double discardPercentOut,
      int clamped,
      boolean speedMismatch) {}

  /** Why an interval produced no rates. */
  public enum Skip {
    /** Rule 5: the first sample sets the baseline. */
    FIRST,
    /** Rule 4: restart, discontinuity, speed change or renumbering. */
    RESET,
    /** Rules 2 and 3: a counter went down and could not be a single wrap. */
    COUNTER_RESET,
    /** The interval is not positive (two PDUs at the same instant). */
    NO_TIME
  }

  /**
   * The outcome of {@link #update}.
   *
   * @param rates the rates, or null
   * @param skip why there are none, or null
   */
  public record Result(@Nullable Rates rates, @Nullable Skip skip) {}

  private @Nullable Sample baseline;

  /** Takes a sample and returns the rates since the previous one. */
  public Result update(Sample s) {
    Sample prev = baseline;
    baseline = s;
    if (prev == null) {
      return new Result(null, Skip.FIRST);
    }
    boolean reset =
        s.deviceRestarted()
            || s.identityChanged()
            || prev.counterBits() != s.counterBits()
            || (s.discontinuity() >= 0
                && prev.discontinuity() >= 0
                && s.discontinuity() != prev.discontinuity())
            || s.speedIn() != prev.speedIn()
            || s.speedOut() != prev.speedOut();
    if (reset) {
      return new Result(null, Skip.RESET);
    }
    double seconds = (s.nanos() - prev.nanos()) / 1e9;
    if (!(seconds > 0)) {
      return new Result(null, Skip.NO_TIME);
    }
    long inOct =
        delta(
            prev.inOctets(), s.inOctets(), s.counterBits(), octetsPerSecond(s.speedIn()), seconds);
    long outOct =
        delta(
            prev.outOctets(),
            s.outOctets(),
            s.counterBits(),
            octetsPerSecond(s.speedOut()),
            seconds);
    if (inOct == -1 || outOct == -1) {
      return new Result(null, Skip.COUNTER_RESET);
    }
    double bpsIn = inOct < 0 ? Double.NaN : inOct * 8.0 / seconds;
    double bpsOut = outOct < 0 ? Double.NaN : outOct * 8.0 / seconds;
    int clamped = 0;
    boolean mismatch = false;
    double utilIn = Double.NaN;
    double utilOut = Double.NaN;
    if (s.speedIn() > 0 && !Double.isNaN(bpsIn)) {
      double u = bpsIn / s.speedIn() * 100.0;
      if (u > CLAMP_LIMIT) {
        mismatch = true;
      } else if (u > 100.0) {
        utilIn = 100.0;
        clamped++;
      } else {
        utilIn = u;
      }
    }
    if (s.speedOut() > 0 && !Double.isNaN(bpsOut)) {
      double u = bpsOut / s.speedOut() * 100.0;
      if (u > CLAMP_LIMIT) {
        mismatch = true;
      } else if (u > 100.0) {
        utilOut = 100.0;
        clamped++;
      } else {
        utilOut = u;
      }
    }
    double pktIn =
        counter(
            prev.inPackets(),
            s.inPackets(),
            s.counterBits(),
            packetsPerSecond(s.speedIn()),
            seconds);
    double pktOut =
        counter(
            prev.outPackets(),
            s.outPackets(),
            s.counterBits(),
            packetsPerSecond(s.speedOut()),
            seconds);
    double errIn =
        counter(prev.inErrors(), s.inErrors(), 32, packetsPerSecond(s.speedIn()), seconds);
    double errOut =
        counter(prev.outErrors(), s.outErrors(), 32, packetsPerSecond(s.speedOut()), seconds);
    double disIn =
        counter(prev.inDiscards(), s.inDiscards(), 32, packetsPerSecond(s.speedIn()), seconds);
    double disOut =
        counter(prev.outDiscards(), s.outDiscards(), 32, packetsPerSecond(s.speedOut()), seconds);
    return new Result(
        new Rates(
            bpsIn,
            bpsOut,
            utilIn,
            utilOut,
            Double.isNaN(pktIn) ? Double.NaN : pktIn / seconds,
            Double.isNaN(pktOut) ? Double.NaN : pktOut / seconds,
            errIn,
            errOut,
            disIn,
            disOut,
            percent(errIn, pktIn),
            percent(errOut, pktOut),
            percent(disIn, pktIn),
            percent(disOut, pktOut),
            clamped,
            mismatch),
        null);
  }

  /** Forgets the baseline (the next sample is a first sample). */
  public void reset() {
    baseline = null;
  }

  /** Whether a baseline exists. */
  public boolean hasBaseline() {
    return baseline != null;
  }

  private static double octetsPerSecond(long speedBits) {
    return speedBits > 0 ? speedBits / 8.0 : -1;
  }

  private static double packetsPerSecond(long speedBits) {
    return speedBits > 0 ? speedBits / 8.0 / MIN_FRAME_BYTES : -1;
  }

  /** -1: the interval is invalid; -2: a counter the device did not return. */
  private static long delta(long prev, long cur, int bits, double maxPerSecond, double seconds) {
    if (prev == MISSING || cur == MISSING) {
      return -2;
    }
    if (bits == 64) {
      return CounterMath.delta64(prev, cur);
    }
    return CounterMath.delta32(prev, cur, maxPerSecond, seconds);
  }

  private static double counter(
      long prev, long cur, int bits, double maxPerSecond, double seconds) {
    if (prev == MISSING || cur == MISSING) {
      return Double.NaN;
    }
    long d =
        bits == 64
            ? CounterMath.delta64(prev, cur)
            : CounterMath.delta32(prev, cur, maxPerSecond, seconds);
    return d < 0 ? Double.NaN : d;
  }

  private static double percent(double part, double packets) {
    if (Double.isNaN(part) || Double.isNaN(packets) || part + packets <= 0) {
      return Double.NaN;
    }
    return part / (packets + part) * 100.0;
  }
}
