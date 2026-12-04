/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.transport;

/**
 * An item of an {@link AgentQueue}: a transaction record, a profile, a statistics window, a metric
 * snapshot or an active snapshot (10 §10.1). Both values are fixed once the item is offered, so a
 * queue adds and subtracts the same estimate.
 */
public interface QueueItem {
  /** Rough heap size in bytes ({@code buffer.max-bytes}, N-02 heap budget). */
  long estimatedBytes();

  /** {@code System.nanoTime()} when the item was created ({@code buffer.max-age-seconds}). */
  long createdNanos();

  /**
   * The items a drop of this queue item loses ({@code argos_agent_dropped_total}): one, or the
   * lines of a log batch (ADR-0010 C-280).
   */
  default long items() {
    return 1L;
  }
}
