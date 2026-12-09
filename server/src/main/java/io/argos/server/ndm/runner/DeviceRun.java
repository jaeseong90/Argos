/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.runner;

import io.argos.server.integrations.spi.snmp.SnmpContext;
import io.argos.server.ndm.device.NdmDevice;
import io.argos.server.ndm.poll.DeviceSession;
import io.argos.server.ndm.profile.ResolvedProfile;

/**
 * The context the runner gives the built-in items (docs/24 section 5): the SPI context plus the
 * device row, the runner's memory of the device and the selected profile.
 */
public interface DeviceRun extends SnmpContext {

  /** The device row of the last reload. */
  NdmDevice record();

  /** The runner's memory of the device. */
  DeviceState state();

  /** The selected profile (the fall-back {@code generic} before the first inventory). */
  ResolvedProfile profile();

  @Override
  DeviceSession session();

  /** Asks the runner to run the inventory next (docs/24 section 5.8). */
  void requestInventory(String cause);

  /** Records the profile the inventory selected (the runner keeps it for the next runs). */
  void selectProfile(ResolvedProfile profile);

  /** Monotonic time of this run's start ({@link System#nanoTime()}). */
  long startNanos();
}
