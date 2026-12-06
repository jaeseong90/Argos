/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.capture;

/**
 * Receives the evidence capture requests of the alert engine (ADR-0010 C-285 (6)); called on the
 * engine's thread, so an implementation queues and returns at once.
 */
public interface FireCaptureSink {

  /** Queues one capture; never blocks, never throws for a full queue. */
  void capture(FireCapture request);
}
