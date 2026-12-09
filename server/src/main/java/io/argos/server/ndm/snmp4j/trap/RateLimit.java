/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.snmp4j.trap;

import java.util.function.LongSupplier;

/** A token bucket on a nanosecond clock (one thread at a time). */
final class RateLimit {

  private final LongSupplier nanos;
  private final double perSecond;
  private final int burst;
  private double tokens;
  private long at;

  RateLimit(LongSupplier nanos, double perSecond, int burst) {
    this.nanos = nanos;
    this.perSecond = perSecond;
    this.burst = burst;
    this.tokens = burst;
    this.at = nanos.getAsLong();
  }

  synchronized boolean tryTake() {
    long now = nanos.getAsLong();
    if (now > at) {
      tokens = Math.min(burst, tokens + (now - at) / 1e9 * perSecond);
      at = now;
    }
    if (tokens >= 1) {
      tokens -= 1;
      return true;
    }
    return false;
  }
}
