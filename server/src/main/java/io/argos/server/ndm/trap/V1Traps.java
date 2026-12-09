/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.trap;

import io.argos.server.integrations.spi.snmp.Oid;

/**
 * RFC 3584 section 3.1 (docs/24 section 8.5): the notification OID of a v1 trap. A generic trap 0
 * to 5 becomes {@code snmpTraps.1} to {@code snmpTraps.6} ({@code 1.3.6.1.6.3.1.1.5.<generic+1>});
 * an enterprise-specific trap (generic 6) becomes {@code <enterprise>.0.<specific>}.
 */
public final class V1Traps {

  /** {@code snmpTraps} (SNMPv2-MIB). */
  public static final Oid SNMP_TRAPS = Oid.parse("1.3.6.1.6.3.1.1.5");

  /** The enterprise-specific generic-trap value. */
  public static final int ENTERPRISE_SPECIFIC = 6;

  private V1Traps() {}

  /**
   * The notification OID.
   *
   * @throws IllegalArgumentException for a generic-trap outside 0 to 6, a negative specific-trap or
   *     an enterprise OID that leaves no room for the two suffix parts
   */
  public static Oid trapOid(Oid enterprise, int generic, long specific) {
    if (generic >= 0 && generic < ENTERPRISE_SPECIFIC) {
      return SNMP_TRAPS.append(generic + 1);
    }
    if (generic != ENTERPRISE_SPECIFIC) {
      throw new IllegalArgumentException("generic-trap out of range");
    }
    if (specific < 0 || specific > 0xFFFF_FFFFL) {
      throw new IllegalArgumentException("specific-trap out of range");
    }
    if (enterprise.size() + 2 > Oid.MAX_LENGTH) {
      throw new IllegalArgumentException("enterprise OID too long");
    }
    return Oid.parse(enterprise + ".0." + specific);
  }
}
