/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.slo;

import java.time.Duration;
import java.util.Locale;
import org.jspecify.annotations.Nullable;

/**
 * The burn-rate windows of an SLO (ADR-0010 C-285 (9)): the five the API shows (5 min, 30 min, 1 h,
 * 6 h, 24 h) and 2 h, the short window of a 24-hour burn-rate alert. All are read from the minute
 * rollup and end with the current minute ({@link SloMath#windowEnd}).
 */
public enum BurnWindow {
  /** 5 minutes: the short window of the 1-hour alert. */
  M5(Duration.ofMinutes(5), true),
  /** 30 minutes: the short window of the 6-hour alert. */
  M30(Duration.ofMinutes(30), true),
  /** 1 hour: the fast alert, and the at-risk rule. */
  H1(Duration.ofHours(1), true),
  /** 2 hours: the short window of the 24-hour alert (not shown by the API). */
  H2(Duration.ofHours(2), false),
  /** 6 hours: the slow alert. */
  H6(Duration.ofHours(6), true),
  /** 24 hours. */
  H24(Duration.ofHours(24), true);

  private final Duration length;
  private final boolean shown;

  BurnWindow(Duration length, boolean shown) {
    this.length = length;
    this.shown = shown;
  }

  /** The window length. */
  public Duration length() {
    return length;
  }

  /** Whether the API lists it ({@code burn_rates}). */
  public boolean shown() {
    return shown;
  }

  /** The API key ({@code 5m}, {@code 30m}, {@code 1h}, {@code 2h}, {@code 6h}, {@code 24h}). */
  public String key() {
    String n = name().toLowerCase(Locale.ROOT);
    return n.substring(1) + n.charAt(0);
  }

  /**
   * The long window of a burn-rate alert rule whose window is {@code ruleWindow}: 1 h, 6 h or 24 h;
   * null for any other window (not supported for {@code slo_burn_rate}).
   */
  public static @Nullable BurnWindow alertLong(Duration ruleWindow) {
    if (ruleWindow == null) {
      return null;
    }
    for (BurnWindow w : new BurnWindow[] {H1, H6, H24}) {
      if (w.length.equals(ruleWindow)) {
        return w;
      }
    }
    return null;
  }

  /**
   * The short window (one twelfth) of a long alert window: 1 h → 5 min, 6 h → 30 min, 24 h → 2 h.
   */
  public BurnWindow alertShort() {
    return switch (this) {
      case H1 -> M5;
      case H6 -> M30;
      case H24 -> H2;
      default -> throw new IllegalStateException("not a long alert window: " + this);
    };
  }
}
