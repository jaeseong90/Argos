/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.snmp;

import io.argos.server.integrations.spi.Capability;
import io.argos.server.integrations.spi.ItemResult;
import java.time.Duration;
import java.util.List;
import java.util.regex.Pattern;

/**
 * One thing the SNMP runner collects from a device (docs/24 section 5.1).
 *
 * <p>Rules for implementations: only {@link SnmpSession} reads (no SET exists); OIDs come from
 * profiles or fixed constants, never from a request (SEC-121); the run stays within {@link
 * SnmpContext#remaining()}; nothing collected is logged.
 */
public interface SnmpItem {

  /** An item id: the label {@code item} of {@code argos_integration_status}. */
  Pattern ID = Pattern.compile("[a-z][a-z0-9_]{0,31}");

  /**
   * Intervals an operator may set, in seconds (docs/24 section 5.1): divisors and multiples of 60,
   * so every slot is on the 1-minute rollup grid; 10 s only for reachability and ping.
   */
  List<Integer> ALLOWED_INTERVAL_SECONDS = List.of(10, 15, 20, 30, 60, 120, 300, 900, 3600);

  /** The id ({@link #ID}). */
  String id();

  /** The interval when the device does not set one. */
  Duration defaultInterval();

  /** The shortest interval an operator may set. */
  Duration minimumInterval();

  /** Whether a new device collects it unless the operator turns it off. */
  default boolean enabledByDefault() {
    return true;
  }

  /** Whether the operator may turn it off (reachability and inventory may not). */
  default boolean optional() {
    return true;
  }

  /**
   * Varbinds one run may read (docs/24 section 5.3): {@link SnmpSession#DEFAULT_VARBIND_CAP}, at
   * most {@link SnmpSession#HARD_VARBIND_CAP}. Tables cut at the cap make the run WARNING {@code
   * poll_varbind_cap}. The interface items raise it so that the monitored-interface cap (1,024 with
   * 15 counter columns) fits in one run.
   */
  default int varBindCap() {
    return SnmpSession.DEFAULT_VARBIND_CAP;
  }

  /**
   * The capability check (docs/24 section 2.3): every hour and when the profile changes. The
   * default: available.
   */
  default Capability check(SnmpSession session, DeviceInfo device) throws SnmpException {
    return Capability.available();
  }

  /** One collection run. */
  ItemResult collect(SnmpContext context) throws SnmpException;
}
