/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.maintenance;

import java.time.Instant;
import java.util.List;

/**
 * What the alert engine needs of the maintenance windows (ADR-0010 C-285 (2)), called on the
 * engine's thread: the windows of every evaluation, the {@code maintenance} events of an
 * occurrence's start and end (written once per occurrence, also across a restart) and the daily
 * clean-up.
 */
public interface MaintenanceFeed {

  /** Every window (active or not). */
  List<MaintenanceWindow> windows();

  /** Writes the start events of an occurrence and records that they were written. */
  void started(MaintenanceWindow window, Instant occurrenceStart);

  /**
   * Writes the end events of an occurrence and records that they were written.
   *
   * @param endedAt the real end (an early end, else the scheduled end, at most now)
   */
  void ended(MaintenanceWindow window, Instant occurrenceStart, Instant endedAt);

  /** Deletes the windows finished long ago (the engine's minute job). */
  void housekeeping();
}
