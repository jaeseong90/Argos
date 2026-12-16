/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.enrollment;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.argos.server.collector.limits.SlidingWindowCounter;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The failed exchanges of {@code POST /api/v1/enroll} per client address (docs/27 section 3.3.14,
 * ADR-0011 C-346, SEC-147): {@value #FAILURES_PER_MINUTE} refusals within a minute block the
 * address for {@link #BLOCK}; a blocked address is refused with 429 even with a valid code. The
 * counter is separate from the login and collector counters, so a misconfigured installer does not
 * lock out users or agents behind the same address.
 */
public final class EnrollmentFailureLimiter {

  private static final Logger LOG = LoggerFactory.getLogger(EnrollmentFailureLimiter.class);

  /** Refusals within a minute that block an address. */
  public static final int FAILURES_PER_MINUTE = 10;

  /** How long an address stays blocked. */
  public static final Duration BLOCK = Duration.ofMinutes(10);

  /** Upper bound of addresses tracked. */
  static final long MAX_ADDRESSES = 100_000;

  private final Clock clock;
  private final SlidingWindowCounter<String> failures =
      new SlidingWindowCounter<>(
          FAILURES_PER_MINUTE, Duration.ofMinutes(1), MAX_ADDRESSES, Duration.ofMinutes(2));
  private final Cache<String, Long> blockedUntil =
      Caffeine.newBuilder().maximumSize(MAX_ADDRESSES).build();

  public EnrollmentFailureLimiter(Clock clock) {
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  /** Milliseconds {@code address} stays blocked, 0 when it is not blocked. */
  public long blockedForMs(String address) {
    Long until = blockedUntil.getIfPresent(address);
    if (until == null) {
      return 0;
    }
    long remaining = until - clock.millis();
    if (remaining <= 0) {
      blockedUntil.invalidate(address);
      return 0;
    }
    return remaining;
  }

  /**
   * Records a refusal of {@code address}.
   *
   * @return whether the address is blocked from now on
   */
  public boolean recordFailure(String address) {
    long now = clock.millis();
    if (failures.record(address, now)) {
      blockedUntil.put(address, now + BLOCK.toMillis());
      failures.reset(address);
      LOG.warn(
          "Blocking enrollment requests from {} for {} min after repeated refusals",
          address,
          BLOCK.toMinutes());
      return true;
    }
    return false;
  }
}
