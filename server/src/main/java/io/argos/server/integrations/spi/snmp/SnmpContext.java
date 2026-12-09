/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.snmp;

import io.argos.server.metricstore.api.MetricSink;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * One run of an SNMP item on one device (docs/24 section 2.2). Points go to {@link #metrics()} with
 * {@code ts} = {@link #slot()} (the receive time floored to the item's interval grid, docs/24
 * section 5.2); rates use the monotonic receive times the item measures itself ({@link
 * System#nanoTime()}), never device time.
 */
public interface SnmpContext {

  /** The device. */
  DeviceInfo device();

  /** The device's SNMP session for this run. */
  SnmpSession session();

  /** The generic metric store. */
  MetricSink metrics();

  /** Inventory and state events. */
  NdmSink ndm();

  /** The server clock. */
  Clock clock();

  /** The grid slot of this run: the start time floored to the item's interval. */
  Instant slot();

  /** The item's interval for this device. */
  Duration interval();

  /** The whole budget of this run (half the interval, at most 30 seconds; docs/24 section 5.4). */
  Duration budget();

  /** When the budget ends. */
  Instant deadline();

  /** Time left of the budget (zero when it is spent). */
  default Duration remaining() {
    Duration left = Duration.between(clock().instant(), deadline());
    return left.isNegative() ? Duration.ZERO : left;
  }
}
