/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.api;

/**
 * Receives every stored alert state transition (ADR-0010 C-285). The engine calls each Spring bean
 * implementing this interface after the transition row is stored, off the evaluation thread; a
 * failure is caught and logged and never affects evaluation or notification.
 */
public interface AlertTransitionListener {

  /** Handles one stored transition; may block briefly, never on the evaluation thread. */
  void onTransition(AlertTransition transition);
}
