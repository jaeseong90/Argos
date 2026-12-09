/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.dbm;

/** The state of a session in a snapshot, common to every engine. */
public enum SessionState {
  /** Running a statement (on CPU or waiting). */
  ACTIVE,
  /** Holding an open transaction between statements (keeps locks, blocks vacuum and purge). */
  IDLE_IN_TRANSACTION,
  /** Connected, nothing open. Collectors may leave these out of the snapshot. */
  IDLE,
  /** Anything else the engine reports (fastpath, disabled, background work). */
  OTHER
}
