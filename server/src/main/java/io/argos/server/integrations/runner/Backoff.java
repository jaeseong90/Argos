/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.runner;

import java.time.Duration;
import java.util.random.RandomGenerator;

/**
 * The wait after failed connection attempts (ADR-0011 C-295 (4)): 5 seconds after the first,
 * doubling, at most 5 minutes, with up to 10% random spread so that many targets that failed
 * together do not retry together.
 */
public final class Backoff {
  private Backoff() {}

  /** The first wait. */
  public static final Duration FIRST = Duration.ofSeconds(5);

  /** The longest wait. */
  public static final Duration MAX = Duration.ofMinutes(5);

  /** The wait before attempt {@code failures + 1} (at least one failure). */
  public static Duration after(int failures, RandomGenerator random) {
    long base = FIRST.toMillis();
    int shift = Math.min(Math.max(failures, 1) - 1, 20);
    long millis = Math.min(MAX.toMillis(), base << shift);
    long spread = millis / 10;
    long jitter = spread == 0 ? 0 : random.nextLong(-spread, spread + 1);
    return Duration.ofMillis(Math.min(MAX.toMillis(), Math.max(base, millis + jitter)));
  }
}
