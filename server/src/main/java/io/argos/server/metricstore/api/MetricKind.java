/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.metricstore.api;

/** How a series' values add up over time (ADR-0011 C-290). */
public enum MetricKind {
  /** A value at a point in time (connections in use, replication lag). */
  GAUGE,
  /**
   * An increase over the collection interval, already corrected for counter resets by the producer
   * (statements executed, rows read). Summing over a range gives the total.
   */
  COUNTER
}
