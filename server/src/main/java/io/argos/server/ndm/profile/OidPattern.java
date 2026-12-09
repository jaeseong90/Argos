/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.profile;

import io.argos.server.integrations.spi.snmp.Oid;

/**
 * A sysObjectID pattern of a profile (docs/24 sections 4.1, 4.2): an exact OID, or a prefix written
 * with a trailing {@code .*} that matches the OIDs below it.
 *
 * @param oid the OID or prefix
 * @param prefix whether it is a prefix
 */
public record OidPattern(Oid oid, boolean prefix) {

  /**
   * Parses {@code 1.3.6.1.4.1.9.1.1208} or {@code 1.3.6.1.4.1.9.*}.
   *
   * @throws IllegalArgumentException for anything else
   */
  public static OidPattern parse(String text) {
    String t = text == null ? "" : text.strip();
    if (t.endsWith(".*")) {
      return new OidPattern(Oid.parse(t.substring(0, t.length() - 2)), true);
    }
    return new OidPattern(Oid.parse(t), false);
  }

  /** Whether {@code sysObjectId} matches. */
  public boolean matches(Oid sysObjectId) {
    if (prefix) {
      return sysObjectId.size() > oid.size() && sysObjectId.startsWith(oid);
    }
    return sysObjectId.equals(oid);
  }

  /**
   * The fixed length that ranks matches (docs/24 section 4.2 rule 2): the OID length, plus one for
   * an exact OID so that an exact match ranks above a prefix of the same parent.
   */
  public int rank() {
    return prefix ? oid.size() : oid.size() + 1;
  }

  @Override
  public String toString() {
    return prefix ? oid + ".*" : oid.toString();
  }
}
