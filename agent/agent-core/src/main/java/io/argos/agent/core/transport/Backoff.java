/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.transport;

import java.util.concurrent.ThreadLocalRandom;

/**
 * Reconnect delays of the session (10 §10.2 "재접속", 11 §10):
 *
 * <ul>
 *   <li>{@link #next()}: 1 s, 2 s, 4 s, ... up to 30 s, each with ±20 % jitter so that many agents
 *       restarted together do not reconnect in step; {@link #reset()} after an accepted hello;
 *   <li>after {@link #lost()} (an established session ended unexpectedly, 10 §20.3, ADR-0011
 *       C-320): 0.5 s, 1 s, 2 s, 4 s, 8 s, then 8 s (each ±20 %) for {@value #FAST_WINDOW_MILLIS}
 *       ms of waits, then the steps above from 16 s to the 30 s cap; the server judges a closed
 *       stream DOWN after 15 s, so a short cut ends in a few seconds;
 *   <li>{@link #unauthenticatedMillis()}: the fixed 5 minutes of ADR-0010 C-102 (16 §2.4) after
 *       {@code UNAUTHENTICATED} or {@code SessionClose{TOKEN_REVOKED_CLOSE}}, without jitter: a
 *       revoked or invalid token is not fixed by retrying sooner, and a fleet of such agents must
 *       not load the server.
 * </ul>
 *
 * Not thread-safe: the session uses it on its event loop only.
 */
final class Backoff {
  static final long INITIAL_MILLIS = 1_000;
  static final long MAX_MILLIS = 30_000;
  static final long UNAUTHENTICATED_MILLIS = 5 * 60_000;

  /** The steps after an unexpected loss (the last one repeats, 10 §20.3). */
  static final long[] FAST_MILLIS = {500, 1_000, 2_000, 4_000, 8_000};

  /** How long (sum of the fast waits) the fast steps last before the normal ones (10 minutes). */
  static final long FAST_WINDOW_MILLIS = 10 * 60_000;

  /** Jitter as a fraction of the delay (±). */
  static final double JITTER = 0.2;

  /** Random source of the jitter (tests inject a fixed one). */
  interface Jitter {
    /** A value in [0, 1). */
    double next();
  }

  static final Jitter RANDOM =
      new Jitter() {
        @Override
        public double next() {
          return ThreadLocalRandom.current().nextDouble();
        }
      };

  private final Jitter jitter;
  private long current = INITIAL_MILLIS;
  private boolean fast;
  private int fastStep;
  private long fastWaited;

  Backoff() {
    this(RANDOM);
  }

  Backoff(Jitter jitter) {
    this.jitter = jitter;
  }

  /**
   * The next delay: the current step with jitter; the step then doubles up to 30 s. After {@link
   * #lost()} the fast steps first.
   */
  long next() {
    if (fast) {
      if (fastWaited < FAST_WINDOW_MILLIS) {
        long base = FAST_MILLIS[Math.min(fastStep, FAST_MILLIS.length - 1)];
        fastStep++;
        fastWaited += base;
        return withJitter(base);
      }
      fast = false;
      current = Math.min(MAX_MILLIS, FAST_MILLIS[FAST_MILLIS.length - 1] * 2);
    }
    long base = current;
    current = Math.min(MAX_MILLIS, current * 2);
    return withJitter(base);
  }

  /**
   * An established session ended unexpectedly (not {@code REPLACED}, a token rejection or {@code
   * SERVER_SHUTDOWN}): the next delays are the fast steps (10 §20.3, ADR-0011 C-320).
   */
  void lost() {
    fast = true;
    fastStep = 0;
    fastWaited = 0;
  }

  /** Back to the first step (after an accepted hello). */
  void reset() {
    current = INITIAL_MILLIS;
    fast = false;
  }

  /** The fixed delay after an authentication failure (ADR-0010 C-102: 5 minutes, no jitter). */
  long unauthenticatedMillis() {
    return UNAUTHENTICATED_MILLIS;
  }

  private long withJitter(long base) {
    double factor = 1.0 + JITTER * (2.0 * jitter.next() - 1.0);
    return Math.max(1L, (long) (base * factor));
  }
}
