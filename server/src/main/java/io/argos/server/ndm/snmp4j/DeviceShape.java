/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.snmp4j;

import io.argos.server.integrations.collectors.TokenBucket;
import io.argos.server.integrations.spi.snmp.SnmpSession;
import java.time.Duration;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * What the engine remembers per device (docs/24 section 5.3): the request shape after {@code
 * tooBig} or batch timeouts, one step back up after 24 hours, the token bucket of {@link
 * SnmpSession#MAX_REQUESTS_PER_SECOND}, the last answer and the last v3 engine. Thread-safe.
 */
final class DeviceShape {

  /** A reduced shape grows back one step after this long without a new reduction. */
  static final Duration RECOVERY = Duration.ofDays(1);

  /** Batch timeouts count only when the device answered within this long (else it is down). */
  static final Duration ANSWERED_RECENTLY = Duration.ofMinutes(10);

  private final TokenBucket bucket;
  private int getBatch = SnmpSession.DEFAULT_GET_BATCH;
  private int maxRepetitions = SnmpSession.DEFAULT_MAX_REPETITIONS;
  private @Nullable Instant getReducedAt;
  private @Nullable Instant bulkReducedAt;
  private int batchTimeouts;
  private @Nullable Instant lastAnswerAt;
  private @Nullable String engineIdHex;

  DeviceShape(double requestsPerSecond, Instant now) {
    this.bucket = new TokenBucket(requestsPerSecond, 1, now);
  }

  TokenBucket bucket() {
    return bucket;
  }

  /** Applies the 24-hour recovery, then returns the GET batch. */
  synchronized int getBatch(Instant now) {
    if (getReducedAt != null
        && getBatch < SnmpSession.DEFAULT_GET_BATCH
        && !now.isBefore(getReducedAt.plus(RECOVERY))) {
      getBatch = Math.min(SnmpSession.DEFAULT_GET_BATCH, getBatch * 2);
      getReducedAt = getBatch < SnmpSession.DEFAULT_GET_BATCH ? now : null;
    }
    return getBatch;
  }

  /** Applies the 24-hour recovery, then returns the GETBULK max-repetitions. */
  synchronized int maxRepetitions(Instant now) {
    if (bulkReducedAt != null
        && maxRepetitions < SnmpSession.DEFAULT_MAX_REPETITIONS
        && !now.isBefore(bulkReducedAt.plus(RECOVERY))) {
      maxRepetitions = Math.min(SnmpSession.DEFAULT_MAX_REPETITIONS, maxRepetitions * 2);
      bulkReducedAt = maxRepetitions < SnmpSession.DEFAULT_MAX_REPETITIONS ? now : null;
    }
    return maxRepetitions;
  }

  /** Current values without recovery (session getters). */
  synchronized int currentGetBatch() {
    return getBatch;
  }

  synchronized int currentMaxRepetitions() {
    return maxRepetitions;
  }

  /** Halves the GET batch below {@code used} (at least 1) and remembers when. */
  synchronized void halveGet(int used, Instant now) {
    getBatch = Math.max(1, Math.min(getBatch, used) / 2);
    getReducedAt = now;
    batchTimeouts = 0;
  }

  /** Halves the max-repetitions below {@code used} (at least 1) and remembers when. */
  synchronized void halveBulk(int used, Instant now) {
    maxRepetitions = Math.max(1, Math.min(maxRepetitions, used) / 2);
    bulkReducedAt = now;
  }

  /** A batched GET timed out; returns the consecutive count. */
  synchronized int batchTimedOut() {
    return ++batchTimeouts;
  }

  /** A batched GET was answered. */
  synchronized void batchAnswered() {
    batchTimeouts = 0;
  }

  synchronized void answered(Instant now) {
    lastAnswerAt = now;
  }

  /** Whether the device answered within {@link #ANSWERED_RECENTLY}. */
  synchronized boolean answeredRecently(Instant now) {
    return lastAnswerAt != null && !now.isAfter(lastAnswerAt.plus(ANSWERED_RECENTLY));
  }

  synchronized @Nullable String engineIdHex() {
    return engineIdHex;
  }

  synchronized void engineIdHex(@Nullable String hex) {
    this.engineIdHex = hex;
  }
}
