/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.snmp;

import java.util.UUID;

/**
 * Asks the SNMP runner for an early run (docs/24 sections 5.8, 6.5, 8.6). Never blocks; requests
 * for unknown or disabled devices are ignored; the runner rate-limits them per device.
 */
public interface SnmpPollTrigger {

  /** Why an inventory runs early. */
  enum Cause {
    /** A coldStart or warmStart trap. */
    REBOOT_TRAP,
    /** An entConfigChange trap. */
    CONFIG_CHANGE_TRAP,
    /** Reachability saw sysUpTime go back, engineBoots go up or sysObjectID change. */
    POLL_CHANGE
  }

  /** Runs {@code snmp_inventory} of the device soon. */
  void requestInventory(UUID deviceId, Cause cause);

  /**
   * Runs {@code snmp_if_state} of the device soon (a linkDown or linkUp trap), at most once per 10
   * seconds per device.
   */
  void requestInterfaceState(UUID deviceId);

  /** A trigger that does nothing. */
  SnmpPollTrigger NOOP =
      new SnmpPollTrigger() {
        @Override
        public void requestInventory(UUID deviceId, Cause cause) {}

        @Override
        public void requestInterfaceState(UUID deviceId) {}
      };
}
