/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.session.api;

import io.argos.proto.v1.AgentEvent;

/**
 * Receives the {@code AgentEvent} messages of the session stream besides the instance state tracker
 * (11 §4.2; ADR-0010 C-279 (6): {@code PROFILING_ENDED} reaches the profiling sessions). The
 * session handler calls it on the stream's thread with the instance of the session the message
 * arrived on; implementations return quickly and never throw (the handler catches and counts).
 */
public interface AgentEventSink {

  /**
   * One {@code AgentEvent}.
   *
   * @param instanceId the instance of the session the message arrived on
   * @param event the message as received (detail: no collected data, at most 1 KiB)
   */
  void onEvent(int instanceId, AgentEvent event);
}
