/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.trap;

import io.argos.server.integrations.spi.snmp.Oid;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * One trap definition of a {@code ndm/traps/*.yaml} file (docs/24 section 8.5).
 *
 * @param oid the notification OID (v1 enterprise traps in the RFC 3584 form)
 * @param name the MIB object name (attribution)
 * @param mib the MIB module name (attribution)
 * @param ref a public https reference
 * @param severity the default severity
 * @param description an English description, or null
 * @param varbinds the named varbinds
 * @param group the file's group ({@code standard}, {@code cisco} ...)
 */
public record TrapDefinition(
    Oid oid,
    String name,
    String mib,
    String ref,
    TrapSeverity severity,
    @Nullable String description,
    List<VarbindDefinition> varbinds,
    String group) {

  /** Checks and copies. */
  public TrapDefinition {
    Objects.requireNonNull(oid, "oid");
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(mib, "mib");
    Objects.requireNonNull(ref, "ref");
    Objects.requireNonNull(severity, "severity");
    Objects.requireNonNull(group, "group");
    varbinds = List.copyOf(varbinds);
  }

  /**
   * The definition of a received varbind OID: the one whose OID equals it or is a prefix of it
   * (instance suffix), the longest first; null when none.
   */
  public @Nullable VarbindDefinition varbind(Oid received) {
    VarbindDefinition best = null;
    for (VarbindDefinition v : varbinds) {
      if (received.startsWith(v.oid()) && (best == null || v.oid().size() > best.oid().size())) {
        best = v;
      }
    }
    return best;
  }

  /**
   * One named varbind.
   *
   * @param oid the object OID (without instance)
   * @param name the object name
   * @param sensitive whether the value is stored as {@code ****}
   */
  public record VarbindDefinition(Oid oid, String name, boolean sensitive) {

    /** Checks. */
    public VarbindDefinition {
      Objects.requireNonNull(oid, "oid");
      Objects.requireNonNull(name, "name");
    }
  }
}
