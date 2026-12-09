/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.trap;

import java.util.Locale;
import org.jspecify.annotations.Nullable;

/**
 * How a notification was matched to a device (docs/24 section 8.4, {@code ndm_trap.match_method}
 * Enum8 values in step order).
 */
public enum MatchMethod {
  /** Step 1: the v3 authoritative engine ID = the device's polled snmpEngineID. */
  ENGINE_ID(1),
  /** Step 2: the agent-addr of a v1 trap PDU. */
  AGENT_ADDR(2),
  /** Step 3: the varbind snmpTrapAddress.0. */
  TRAP_ADDRESS(3),
  /** Step 4: the UDP source = management or IP-MIB interface address. */
  SOURCE(4),
  /** Step 5: no device ({@code device_entity_id = 0}). */
  UNMATCHED(5);

  private final int code;

  MatchMethod(int code) {
    this.code = code;
  }

  /** The Enum8 value. */
  public int code() {
    return code;
  }

  /** The stored and API name. */
  public String key() {
    return name().toLowerCase(Locale.ROOT);
  }

  /** The method of a stored name, or null. */
  public static @Nullable MatchMethod ofKey(@Nullable String key) {
    for (MatchMethod m : values()) {
      if (m.key().equals(key)) {
        return m;
      }
    }
    return null;
  }
}
