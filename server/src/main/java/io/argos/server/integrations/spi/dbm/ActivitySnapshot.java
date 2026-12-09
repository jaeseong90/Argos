/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.dbm;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * One snapshot of the sessions of a target (docs/21 section 3.1).
 *
 * @param at when it was taken (server clock)
 * @param sessions the non-idle sessions (idle ones may be left out; idle-in-transaction ones never)
 * @param truncated whether the snapshot was cut at the row limit
 */
public record ActivitySnapshot(Instant at, List<SessionSample> sessions, boolean truncated) {

  /** Checks and copies. */
  public ActivitySnapshot {
    Objects.requireNonNull(at, "at");
    sessions = List.copyOf(sessions);
  }
}
