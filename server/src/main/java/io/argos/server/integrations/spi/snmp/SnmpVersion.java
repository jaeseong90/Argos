/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.snmp;

import java.util.Locale;

/** SNMP versions (docs/24 section 3.1): polling uses v2c and v3, traps also arrive as v1. */
public enum SnmpVersion {
  /** Traps only (v1 polling is v1.x). */
  V1("v1"),
  V2C("v2c"),
  V3("v3");

  private final String key;

  SnmpVersion(String key) {
    this.key = key;
  }

  /** The stored and API name. */
  public String key() {
    return key;
  }

  /** Whether polling uses this version. */
  public boolean polls() {
    return this != V1;
  }

  /** The version of a stored or API name; IllegalArgumentException for an unknown one. */
  public static SnmpVersion of(String key) {
    String k = key == null ? "" : key.strip().toLowerCase(Locale.ROOT);
    for (SnmpVersion v : values()) {
      if (v.key.equals(k)) {
        return v;
      }
    }
    throw new IllegalArgumentException("unknown SNMP version");
  }
}
