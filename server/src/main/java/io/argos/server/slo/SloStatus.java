/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.slo;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The computed state of one SLO at {@link #evaluatedAt} (ADR-0010 C-285 (9)): the SLI and the
 * remaining budget over the window, and the burn rate of every {@link BurnWindow}.
 *
 * @param sloId the SLO
 * @param targetPercent the target the values were computed with
 * @param window the counters of the whole window
 * @param good the good requests of the window
 * @param bad the bad requests of the window
 * @param burn the good and bad requests of every burn-rate window ({@code [total, bad]})
 * @param windowFrom the start of the window
 * @param windowTo the end of the window (the start of the minute after the evaluation)
 * @param evaluatedAt when it was computed
 */
public record SloStatus(
    long sloId,
    BigDecimal targetPercent,
    SloCounts window,
    long good,
    long bad,
    Map<BurnWindow, long[]> burn,
    Instant windowFrom,
    Instant windowTo,
    Instant evaluatedAt) {

  /** Copies the burn windows. */
  public SloStatus {
    EnumMap<BurnWindow, long[]> copy = new EnumMap<>(BurnWindow.class);
    burn.forEach((k, v) -> copy.put(k, new long[] {v[0], v[1]}));
    burn = Collections.unmodifiableMap(copy);
  }

  /** Requests of the window. */
  public long total() {
    return window.total();
  }

  /** The SLI, or null without a request. */
  public @Nullable Double sli() {
    return SloMath.sli(good, window.total());
  }

  /** The bad requests the budget allows over the window. */
  public double allowedBad() {
    return SloMath.allowedBad(window.total(), targetPercent);
  }

  /** The remaining budget (negative when overspent), or null without a request. */
  public @Nullable Double remaining() {
    return SloMath.remaining(bad, window.total(), targetPercent);
  }

  /** Requests of a burn-rate window. */
  public long burnTotal(BurnWindow w) {
    long[] v = burn.get(w);
    return v == null ? 0 : v[0];
  }

  /** The burn rate of a window, or null without a request in it. */
  public @Nullable Double burnRate(BurnWindow w) {
    long[] v = burn.get(w);
    return v == null ? null : SloMath.burnRate(v[1], v[0], targetPercent);
  }

  /** The status. */
  public SloMath.State state() {
    return SloMath.state(remaining(), burnRate(BurnWindow.H1));
  }
}
