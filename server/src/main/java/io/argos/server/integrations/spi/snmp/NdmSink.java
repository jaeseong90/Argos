/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.snmp;

/**
 * Where SNMP items and the trap listener put what is not a metric point (docs/24 sections 2.2, 9.3,
 * 9.4): state events (ClickHouse {@code ndm_event}). Inventory records (system group, interfaces,
 * hardware, neighbours) are written by the NDM core's own items. Thread-safe; never blocks on
 * storage (buffered) and never throws for a bad record (dropped and counted).
 */
public interface NdmSink {

  /** A sink that drops everything (tests, or before the store is wired). */
  NdmSink NOOP = event -> {};

  /** Records a state event. */
  void event(NdmEvent event);
}
