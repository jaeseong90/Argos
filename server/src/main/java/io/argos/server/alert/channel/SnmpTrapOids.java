/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.channel;

import java.util.List;
import java.util.regex.Pattern;

/**
 * The object identifiers of the SNMP trap channel (12 §5.14.2, ADR-0011 C-317), the same as {@code
 * docs/snmp/ARGOS-ALERT-MIB.txt} (T-SV-376 compares both). Under a channel's base OID (default
 * {@link #DEFAULT_BASE_OID}):
 *
 * <ul>
 *   <li>{@code <base>.0.1} firing, {@code .0.2} resolved, {@code .0.3} test: the {@code
 *       snmpTrapOID.0} of a notification;
 *   <li>{@code <base>.1.<n>}: the variables, {@link #OBJECTS} in order (eventId 1 to escalationStep
 *       16).
 * </ul>
 *
 * 32473 is the enterprise number RFC 5612 reserves for documentation, the same temporary choice as
 * the syslog SD-ID {@code argos@32473}; with a project number from IANA the default and the MIB
 * change (12 §15). Values already stored in channels stay.
 */
public final class SnmpTrapOids {

  /** The default base OID: {@code enterprises.32473.1}. */
  public static final String DEFAULT_BASE_OID = "1.3.6.1.4.1.32473.1";

  /** {@code sysUpTime.0} (RFC 3416: the first variable of a v2 notification). */
  public static final String SYS_UP_TIME = "1.3.6.1.2.1.1.3.0";

  /** {@code snmpTrapOID.0} (RFC 3416: the second variable). */
  public static final String SNMP_TRAP_OID = "1.3.6.1.6.3.1.1.4.1.0";

  /** The notification arc under the base. */
  public static final int NOTIFICATIONS = 0;

  /** The object arc under the base. */
  public static final int OBJECTS_ARC = 1;

  /** Notification of a firing alert ({@code argosAlertFiring}). */
  public static final int FIRING = 1;

  /** Notification of a resolved alert ({@code argosAlertResolved}). */
  public static final int RESOLVED = 2;

  /** Notification of a test send ({@code argosAlertTest}). */
  public static final int TEST = 3;

  /** The variables in arc order: {@code <base>.1.1} is the first. */
  public static final List<String> OBJECTS =
      List.of(
          "argosAlertEventId",
          "argosAlertSeverity",
          "argosAlertState",
          "argosAlertApp",
          "argosAlertEnv",
          "argosAlertTarget",
          "argosAlertRule",
          "argosAlertMetric",
          "argosAlertValue",
          "argosAlertThreshold",
          "argosAlertStartedAt",
          "argosAlertTitle",
          "argosAlertLink",
          "argosAlertLabels",
          "argosAlertItemCount",
          "argosAlertEscalationStep");

  /** {@code argosAlertSeverity}: warn(1), critical(2). */
  public static final int SEVERITY_WARN = 1;

  /** {@code argosAlertSeverity} critical. */
  public static final int SEVERITY_CRITICAL = 2;

  /** {@code argosAlertState}: firing(1), resolved(2), renotify(3). */
  public static final int STATE_FIRING = 1;

  /** {@code argosAlertState} resolved. */
  public static final int STATE_RESOLVED = 2;

  /** {@code argosAlertState} renotify. */
  public static final int STATE_RENOTIFY = 3;

  /** Longest base OID, arcs. */
  public static final int MAX_BASE_ARCS = 32;

  private static final Pattern NUMERIC =
      Pattern.compile("(0|[1-9][0-9]{0,9})(\\.(0|[1-9][0-9]{0,9}))*");

  private SnmpTrapOids() {}

  /** The arc of a variable ({@code argosAlertTitle} is 12). */
  public static int arc(String object) {
    int i = OBJECTS.indexOf(object);
    if (i < 0) {
      throw new IllegalArgumentException("unknown object");
    }
    return i + 1;
  }

  /**
   * Whether {@code oid} may be a channel's base OID (12 §5.14.2): numeric, under {@code
   * 1.3.6.1.4.1.} (enterprises) or {@code 1.3.6.1.3.} (experimental), at most {@link
   * #MAX_BASE_ARCS} arcs, every arc an unsigned 32-bit number.
   */
  public static boolean validBase(String oid) {
    if (oid == null || oid.length() > 400 || !NUMERIC.matcher(oid).matches()) {
      return false;
    }
    if (!oid.startsWith("1.3.6.1.4.1.") && !oid.startsWith("1.3.6.1.3.")) {
      return false;
    }
    String[] arcs = oid.split("\\.", -1);
    if (arcs.length > MAX_BASE_ARCS) {
      return false;
    }
    for (String a : arcs) {
      if (Long.parseLong(a) > 0xFFFF_FFFFL) {
        return false;
      }
    }
    return true;
  }

  /** {@code <base>.0.<notification>}. */
  public static String notification(String base, int notification) {
    return base + "." + NOTIFICATIONS + "." + notification;
  }

  /** {@code <base>.1.<arc>}. */
  public static String object(String base, int arc) {
    return base + "." + OBJECTS_ARC + "." + arc;
  }
}
