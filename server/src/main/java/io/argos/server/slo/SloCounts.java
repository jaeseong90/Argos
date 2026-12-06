/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.slo;

/**
 * The request counters of the minute and hour rollups (13 §4.2, §4.3) that an SLI is computed from,
 * for one application or service and one time range.
 *
 * @param total requests ({@code count})
 * @param errors error requests ({@code error_count}, the error of the error rate)
 * @param satisfied requests at or under the Apdex T stamped at receipt ({@code apdex_satisfied})
 * @param tolerating requests over T and at or under 4 T ({@code apdex_tolerating})
 */
public record SloCounts(long total, long errors, long satisfied, long tolerating) {

  /** No request. */
  public static final SloCounts ZERO = new SloCounts(0, 0, 0, 0);

  /** The sum of this and {@code other}. */
  public SloCounts plus(SloCounts other) {
    return new SloCounts(
        total + other.total,
        errors + other.errors,
        satisfied + other.satisfied,
        tolerating + other.tolerating);
  }
}
