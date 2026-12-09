/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.poll;

import io.argos.server.integrations.spi.snmp.SnmpSession;
import java.time.Duration;
import java.util.Objects;

/**
 * Timeout, retries and varbind cap of one run (docs/24 section 5.1: timeout 2 s; retries 2 for data
 * items, 1 for reachability, 0 for an unresponsive device).
 *
 * @param timeout the wait for one request
 * @param retries resends after a timeout
 * @param varBindCap varbinds the run may read (at most {@link SnmpSession#HARD_VARBIND_CAP})
 * @param tunesGetBatch whether a timed-out batched GET runs the batch shrinking of docs/24 section
 *     5.3 (the same batch again, then a single GET); false for reachability, whose GET of sysUpTime
 *     and sysObjectID is one request with the retries of section 5.1 and must end within its budget
 *     as a timeout when the device does not answer (section 5.5 counts it)
 */
public record RequestPolicy(Duration timeout, int retries, int varBindCap, boolean tunesGetBatch) {

  /** The default timeout. */
  public static final Duration TIMEOUT = Duration.ofSeconds(2);

  /** Data items. */
  public static final RequestPolicy DATA =
      new RequestPolicy(TIMEOUT, 2, SnmpSession.DEFAULT_VARBIND_CAP);

  /** Reachability. */
  public static final RequestPolicy REACHABILITY = new RequestPolicy(TIMEOUT, 1, 100, false);

  /** Reachability of a device already unresponsive. */
  public static final RequestPolicy UNRESPONSIVE = new RequestPolicy(TIMEOUT, 0, 100, false);

  /** Discovery probes (docs/24 section 7: timeout 1 s, one retry). */
  public static final RequestPolicy DISCOVERY = new RequestPolicy(Duration.ofSeconds(1), 1, 100);

  /**
   * A data item's policy with its varbind cap (docs/24 section 5.3), clamped to 1 to {@link
   * SnmpSession#HARD_VARBIND_CAP}.
   */
  public static RequestPolicy data(int varBindCap) {
    int cap = Math.max(1, Math.min(SnmpSession.HARD_VARBIND_CAP, varBindCap));
    return cap == DATA.varBindCap() ? DATA : new RequestPolicy(TIMEOUT, DATA.retries(), cap);
  }

  /** A policy that shrinks timed-out GET batches (data items, discovery, tests). */
  public RequestPolicy(Duration timeout, int retries, int varBindCap) {
    this(timeout, retries, varBindCap, true);
  }

  /** Checks the ranges. */
  public RequestPolicy {
    Objects.requireNonNull(timeout, "timeout");
    if (timeout.isNegative() || timeout.isZero() || retries < 0 || retries > 5) {
      throw new IllegalArgumentException("invalid request policy");
    }
    if (varBindCap < 1 || varBindCap > SnmpSession.HARD_VARBIND_CAP) {
      throw new IllegalArgumentException("invalid varbind cap");
    }
  }
}
