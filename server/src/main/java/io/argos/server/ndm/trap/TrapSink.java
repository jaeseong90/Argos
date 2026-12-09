/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.trap;

/** Takes the rows the processor stores: the ClickHouse writer {@link TrapStore}, or tests. */
@FunctionalInterface
public interface TrapSink {

  /**
   * Queues one row.
   *
   * @return false when it was dropped (counted {@code store_failed})
   */
  boolean add(TrapRecord record);
}
