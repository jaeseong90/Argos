/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.slo;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.jspecify.annotations.Nullable;

/**
 * The arithmetic of an SLO (ADR-0010 C-285 (9), 12 §5.10), free of storage and time sources so that
 * the unit tests pin every rule:
 *
 * <ul>
 *   <li>SLI = good / total; no request in a window is <em>no data</em> (null), never 100%;
 *   <li>allowed bad = (1 − target) × total; remaining budget = 1 − bad / allowed bad (1 untouched,
 *       0 spent, negative overspent);
 *   <li>burn rate = (bad / total) / (1 − target): 1 spends the budget exactly over the window, the
 *       largest possible is {@link #maxBurnRate 1 / (1 − target)} (every request bad);
 *   <li>status: exhausted when the remaining budget is ≤ 0, at risk when it is below 25% or the
 *       one-hour burn rate is above 1, healthy otherwise, no data without a request in the window;
 *   <li>a burn-rate alert value is the smaller of the burn rates of a long window and its short
 *       window (one twelfth: 1 h with 5 min, 6 h with 30 min, 24 h with 2 h), so both must exceed a
 *       threshold for the condition to hold; a short window without requests is not burning (0).
 * </ul>
 */
public final class SloMath {

  /** The remaining budget below which an SLO is at risk. */
  public static final double AT_RISK_REMAINING = 0.25;

  /** The one-hour burn rate above which an SLO is at risk. */
  public static final double AT_RISK_BURN_RATE = 1.0;

  /** The lowest target in percent. */
  public static final BigDecimal MIN_TARGET = new BigDecimal("90.00");

  /** The highest target in percent. */
  public static final BigDecimal MAX_TARGET = new BigDecimal("99.99");

  private SloMath() {}

  /** The status of an SLO. */
  public enum State {
    /** Within budget. */
    HEALTHY,
    /** Less than 25% of the budget left, or burning faster than the budget allows (1 h). */
    AT_RISK,
    /** The budget is spent (remaining ≤ 0). */
    EXHAUSTED,
    /** No request in the window. */
    NO_DATA;

    /** The API value ({@code healthy}, {@code at_risk}, ...). */
    public String wire() {
      return name().toLowerCase(java.util.Locale.ROOT);
    }
  }

  /** The target as a fraction (99.9 → 0.999). */
  public static double fraction(BigDecimal targetPercent) {
    return targetPercent.movePointLeft(2).doubleValue();
  }

  /** The error budget as a fraction of the requests (99.9 → 0.001), computed exactly. */
  public static double budgetFraction(BigDecimal targetPercent) {
    return BigDecimal.valueOf(100).subtract(targetPercent).movePointLeft(2).doubleValue();
  }

  /**
   * The largest burn rate of a target: every request bad, 1 / (1 − target) (99.9% → 1,000, 90% →
   * 10). A burn-rate threshold above it can never be met.
   */
  public static double maxBurnRate(BigDecimal targetPercent) {
    return BigDecimal.ONE
        .divide(
            BigDecimal.valueOf(100).subtract(targetPercent).movePointLeft(2), 6, RoundingMode.DOWN)
        .doubleValue();
  }

  /** Whether {@code targetPercent} is between 90.00 and 99.99 with at most two decimals. */
  public static boolean validTarget(BigDecimal targetPercent) {
    return targetPercent != null
        && targetPercent.compareTo(MIN_TARGET) >= 0
        && targetPercent.compareTo(MAX_TARGET) <= 0
        && targetPercent.stripTrailingZeros().scale() <= 2;
  }

  /** The SLI, or null without a request. */
  public static @Nullable Double sli(long good, long total) {
    if (total <= 0) {
      return null;
    }
    return (double) Math.max(0, Math.min(good, total)) / total;
  }

  /** The bad requests the budget allows for {@code total} requests. */
  public static double allowedBad(long total, BigDecimal targetPercent) {
    return total <= 0 ? 0 : budgetFraction(targetPercent) * total;
  }

  /**
   * The remaining budget, 1 − bad / allowed bad, or null without a request. May be negative
   * (overspent).
   */
  public static @Nullable Double remaining(long bad, long total, BigDecimal targetPercent) {
    if (total <= 0) {
      return null;
    }
    return 1.0 - Math.max(0, bad) / allowedBad(total, targetPercent);
  }

  /** The burn rate of a window, (bad / total) / (1 − target), or null without a request. */
  public static @Nullable Double burnRate(long bad, long total, BigDecimal targetPercent) {
    if (total <= 0) {
      return null;
    }
    return ((double) Math.max(0, bad) / total) / budgetFraction(targetPercent);
  }

  /**
   * The status.
   *
   * @param remaining the remaining budget of the window, null without a request
   * @param burnRate1h the one-hour burn rate, null without a request in the hour
   */
  public static State state(@Nullable Double remaining, @Nullable Double burnRate1h) {
    if (remaining == null) {
      return State.NO_DATA;
    }
    if (remaining <= 0) {
      return State.EXHAUSTED;
    }
    if (remaining < AT_RISK_REMAINING || (burnRate1h != null && burnRate1h > AT_RISK_BURN_RATE)) {
      return State.AT_RISK;
    }
    return State.HEALTHY;
  }

  /**
   * The value of a multi-window burn-rate alert: the smaller burn rate of the long and the short
   * window, so a threshold must be exceeded by both. Null (no data) without a request in the long
   * window; a short window without a request counts as 0 (traffic stopped: not burning now).
   */
  public static @Nullable Double alertBurnRate(
      @Nullable Double longWindow, @Nullable Double shortWindow) {
    if (longWindow == null) {
      return null;
    }
    return Math.min(longWindow, shortWindow == null ? 0.0 : shortWindow);
  }

  /**
   * The end of every window: the start of the minute after {@code now}, so the current (partial)
   * minute of the minute rollups is included.
   */
  public static Instant windowEnd(Instant now) {
    return now.truncatedTo(ChronoUnit.MINUTES).plus(1, ChronoUnit.MINUTES);
  }

  /** The start of a burn-rate window of {@code length} ending at {@link #windowEnd}. */
  public static Instant burnWindowStart(Instant now, Duration length) {
    return windowEnd(now).minus(length);
  }

  /**
   * The start of the SLO window of {@code days}: the hour boundary {@code days} days before the
   * current hour. The window reads whole hours of the hour rollup up to the current hour and the
   * current hour from the minute rollup, so it covers {@code days} days plus the elapsed part of
   * the current hour (at most one hour more).
   */
  public static Instant windowStart(Instant now, int days) {
    return currentHour(now).minus(Duration.ofDays(days));
  }

  /** The start of the current hour (the hour rollup is read before it, the minute rollup after). */
  public static Instant currentHour(Instant now) {
    return now.truncatedTo(ChronoUnit.HOURS);
  }
}
