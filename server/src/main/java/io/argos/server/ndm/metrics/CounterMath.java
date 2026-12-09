/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.metrics;

/**
 * Counter increase rules of network device monitoring (docs/24 section 6.3 rules 2, 3 and 4): a
 * 32-bit counter that went down wrapped once only if the interface could not have counted 2^32 in
 * the interval; a 64-bit counter that went down was reset; sysUpTime going back is a restart unless
 * it is the 497-day TimeTicks wrap with unchanged engineBoots.
 */
public final class CounterMath {

  /** 2^32. */
  public static final double TWO_32 = 4_294_967_296.0;

  /** A Counter32 or TimeTicks maximum + 1. */
  public static final long U32_RANGE = 1L << 32;

  private CounterMath() {}

  /**
   * The increase of a 32-bit counter, or -1 when the interval cannot be trusted.
   *
   * @param previous the previous value (0 to 2^32-1)
   * @param current the current value
   * @param maxPerSecond the most the counter can grow per second (octets: speed/8), or a negative
   *     value when unknown (then a decrease cannot be proven to be a single wrap)
   * @param seconds the interval
   */
  public static long delta32(long previous, long current, double maxPerSecond, double seconds) {
    if (current >= previous) {
      return current - previous;
    }
    if (maxPerSecond < 0 || maxPerSecond * seconds >= TWO_32) {
      return -1;
    }
    return current + U32_RANGE - previous;
  }

  /**
   * The increase of a 64-bit counter ({@code long} bits read unsigned), or -1 when it went down (a
   * reset, rule 3).
   */
  public static long delta64(long previous, long current) {
    if (Long.compareUnsigned(current, previous) < 0) {
      return -1;
    }
    long d = current - previous;
    // An increase beyond 2^63 in one interval is not a real counter: treat as a reset.
    return d < 0 ? -1 : d;
  }

  /**
   * Whether the device restarted between two samples (rule 4): engineBoots went up, or sysUpTime
   * went back other than by the 32-bit TimeTicks wrap.
   *
   * @param previousTicks the previous sysUpTime (hundredths of a second)
   * @param currentTicks the current sysUpTime
   * @param previousBoots the previous engineBoots, or -1 when unknown (v2c)
   * @param currentBoots the current engineBoots, or -1
   * @param elapsedSeconds the monotonic receive-time difference
   */
  public static boolean restarted(
      long previousTicks,
      long currentTicks,
      long previousBoots,
      long currentBoots,
      double elapsedSeconds) {
    if (previousBoots >= 0 && currentBoots >= 0 && currentBoots > previousBoots) {
      return true;
    }
    if (currentTicks >= previousTicks) {
      return false;
    }
    if (previousBoots >= 0 && currentBoots >= 0 && currentBoots == previousBoots) {
      // Same engine boot: sysUpTime can only have wrapped (497 days).
      return false;
    }
    // Without engineBoots (v2c): a wrap only when the elapsed time explains it.
    double expected = previousTicks + elapsedSeconds * 100.0;
    if (expected < U32_RANGE) {
      return true;
    }
    double wrapped = expected - U32_RANGE;
    double tolerance = Math.max(500.0, elapsedSeconds * 100.0 * 0.1);
    return Math.abs(wrapped - currentTicks) > tolerance;
  }

  /** Uptime in seconds of a sysUpTime sample, with the number of 32-bit wraps seen so far. */
  public static double uptimeSeconds(long ticks, long wraps) {
    return (ticks + wraps * (double) U32_RANGE) / 100.0;
  }
}
