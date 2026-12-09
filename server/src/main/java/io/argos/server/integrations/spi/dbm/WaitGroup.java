/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.dbm;

/**
 * The wait groups of docs/21 section 3.4: every engine's wait events map onto these through a fixed
 * table in the engine's collector (Aurora's {@code IO:XactSync} is COMMIT_LOG). An active session
 * that waits for nothing is on CPU.
 */
public enum WaitGroup {
  CPU,
  IO,
  LOCK,
  COMMIT_LOG,
  NETWORK,
  OTHER
}
