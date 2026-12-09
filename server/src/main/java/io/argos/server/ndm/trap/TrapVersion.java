/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.trap;

import java.util.Locale;
import org.jspecify.annotations.Nullable;

/** The SNMP version of a notification ({@code ndm_trap.version} Enum8 values). */
public enum TrapVersion {
  V1(1),
  V2C(2),
  V3(3);

  private final int code;

  TrapVersion(int code) {
    this.code = code;
  }

  /** The Enum8 value. */
  public int code() {
    return code;
  }

  /** The stored and API name ({@code v1}, {@code v2c}, {@code v3}). */
  public String key() {
    return name().toLowerCase(Locale.ROOT);
  }

  /** The version of a stored name, or null. */
  public static @Nullable TrapVersion ofKey(@Nullable String key) {
    for (TrapVersion v : values()) {
      if (v.key().equals(key)) {
        return v;
      }
    }
    return null;
  }
}
