/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.dbm;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * The server settings of a target at one time.
 *
 * @param at when they were read (server clock)
 * @param settings every setting read
 */
public record SettingsSnapshot(Instant at, List<ServerSetting> settings) {

  /** Checks and copies. */
  public SettingsSnapshot {
    Objects.requireNonNull(at, "at");
    settings = List.copyOf(settings);
  }
}
