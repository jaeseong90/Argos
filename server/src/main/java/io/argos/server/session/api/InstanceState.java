/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.session.api;

/**
 * The state of an instance (12 §4.2, F-S28, ADR-0009 C-8, liveness of ADR-0011 C-320 and C-321):
 * {@code UP} with a fresh heartbeat and no WARN condition, {@code STALE} (UI "Suspected down") at
 * once when the session stream ends without {@code AgentBye} or after 12 s without a heartbeat,
 * {@code BUSY} (UI "Busy") after 12 s without a heartbeat while GC or stall evidence holds, {@code
 * DOWN} 15 s after a stream end, 20 s without a heartbeat (60 s while busy), 5 minutes after an
 * {@code AgentBye} without a reconnect or 60 s after a server start without one, {@code WARN} while
 * up with at least one WARN condition. The name is the stored and the API value ({@code
 * instances.status}, 14 §4.3).
 */
public enum InstanceState {
  /** Connected, heartbeats on time, no WARN condition. */
  UP,
  /** Connection lost, suspected down: stream ended without Bye, or 12 s without a heartbeat. */
  STALE,
  /** DOWN after the liveness rules, 5 minutes after an {@code AgentBye}, or never connected. */
  DOWN,
  /** Up with at least one WARN condition (clock skew, drops, old agent, disabled module, ...). */
  WARN,
  /** No heartbeat while recent GC or stall evidence says the JVM is paused (C-320, additive). */
  BUSY;

  /** Whether the instance is receiving data ({@code UP} or {@code WARN}). */
  public boolean up() {
    return this == UP || this == WARN;
  }
}
