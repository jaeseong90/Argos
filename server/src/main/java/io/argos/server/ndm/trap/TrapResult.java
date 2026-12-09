/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.trap;

import java.util.Locale;

/**
 * What happened to one received datagram or notification: the {@code result} label of {@code
 * argos_ndm_traps_total} (docs/24 section 8.3). Every datagram counts exactly once under the
 * listener results; {@link #STORE_FAILED} and {@link #DEDUPLICATED} count accepted notifications a
 * second time when their row is lost or folded into a repeat summary.
 */
public enum TrapResult {
  /** Authenticated, decoded and queued. */
  ACCEPTED,
  /** Over the per-source or global rate (not decoded). */
  RATE_LIMITED,
  /** Longer than 16 KiB or more than 128 varbinds. */
  TOO_BIG,
  /** v3 authentication failed (unknown user, wrong digest, unknown engine, time window, level). */
  AUTH_FAILED,
  /** v1/v2c community unknown or the source outside the credential's scope. */
  UNKNOWN_COMMUNITY,
  /** Not a notification or not decodable. */
  MALFORMED,
  /** The processing queue was full. */
  QUEUE_FULL,
  /** The row was not stored (ClickHouse unavailable for longer than the memory buffer). */
  STORE_FAILED,
  /** Folded into a repeat summary row (docs/24 section 8.6). */
  DEDUPLICATED;

  /** The label value. */
  public String label() {
    return name().toLowerCase(Locale.ROOT);
  }
}
