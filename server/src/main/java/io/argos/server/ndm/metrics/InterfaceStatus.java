/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.metrics;

import java.util.Locale;

/**
 * The derived interface status (docs/24 section 6.4): the admin x oper table, written as {@code
 * snmp_if_status} 0 up, 1 degraded, 2 down, 3 off, 4 absent, 5 unknown.
 */
public enum InterfaceStatus {
  UP(0),
  DEGRADED(1),
  DOWN(2),
  OFF(3),
  ABSENT(4),
  UNKNOWN(5);

  /** IF-MIB ifAdminStatus up. */
  public static final int ADMIN_UP = 1;

  /** IF-MIB ifAdminStatus down. */
  public static final int ADMIN_DOWN = 2;

  /** IF-MIB ifAdminStatus testing. */
  public static final int ADMIN_TESTING = 3;

  /** IF-MIB ifOperStatus up. */
  public static final int OPER_UP = 1;

  /** IF-MIB ifOperStatus down. */
  public static final int OPER_DOWN = 2;

  private final int value;

  private final String key;

  InterfaceStatus(int value) {
    this.value = value;
    this.key = name().toLowerCase(Locale.ROOT);
  }

  /** The {@code snmp_if_status} value. */
  public int value() {
    return value;
  }

  /** The stored and API name (one instance per status: every interface of the runner shares it). */
  public String key() {
    return key;
  }

  /**
   * The status of an interface (docs/24 section 6.4 table; admin down with oper up is degraded: the
   * configuration and the state disagree, a person should look).
   *
   * @param admin ifAdminStatus (1 up, 2 down, 3 testing)
   * @param oper ifOperStatus (1 up, 2 down, 3 testing, 4 unknown, 5 dormant, 6 notPresent, 7
   *     lowerLayerDown)
   */
  public static InterfaceStatus of(int admin, int oper) {
    return switch (admin) {
      case ADMIN_UP ->
          switch (oper) {
            case 1 -> UP;
            case 2, 7 -> DOWN;
            case 3, 5 -> DEGRADED;
            case 6 -> ABSENT;
            default -> UNKNOWN;
          };
      case ADMIN_DOWN -> oper == OPER_UP ? DEGRADED : OFF;
      case ADMIN_TESTING ->
          switch (oper) {
            case 2 -> DOWN;
            default -> DEGRADED;
          };
      default -> UNKNOWN;
    };
  }

  /** The status of a stored name, or {@link #UNKNOWN}. */
  public static InterfaceStatus ofKey(String key) {
    for (InterfaceStatus s : values()) {
      if (s.key().equals(key)) {
        return s;
      }
    }
    return UNKNOWN;
  }
}
