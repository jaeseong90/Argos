/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.dbm;

import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * One server setting (docs/21 section 3.1, "설정").
 *
 * @param name the setting's name
 * @param value its current value as text, or null
 * @param unit the unit the engine gives, or null
 * @param defaultValue the built-in default, or null when the engine does not say
 * @param source where the value comes from (PostgreSQL {@code source}), or null
 * @param pendingRestart whether a changed value waits for a restart
 */
public record ServerSetting(
    String name,
    @Nullable String value,
    @Nullable String unit,
    @Nullable String defaultValue,
    @Nullable String source,
    boolean pendingRestart) {

  /** Checks the name. */
  public ServerSetting {
    Objects.requireNonNull(name, "name");
  }
}
