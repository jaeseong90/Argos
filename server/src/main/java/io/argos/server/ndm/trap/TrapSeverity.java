/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.trap;

import java.util.Locale;
import org.jspecify.annotations.Nullable;

/** The severity of a trap definition (docs/24 section 8.5). */
public enum TrapSeverity {
  INFO,
  WARNING,
  CRITICAL;

  /** The stored, YAML and API name. */
  public String key() {
    return name().toLowerCase(Locale.ROOT);
  }

  /** The severity of a name, or null. */
  public static @Nullable TrapSeverity ofKey(@Nullable String key) {
    for (TrapSeverity s : values()) {
      if (s.key().equals(key)) {
        return s;
      }
    }
    return null;
  }
}
