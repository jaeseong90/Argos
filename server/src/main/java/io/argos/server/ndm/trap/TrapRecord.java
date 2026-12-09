/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.trap;

import java.net.InetAddress;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * One row of {@code ndm_trap} (docs/24 section 9.3, CH V009): varbind values are already masked.
 *
 * @param id the row id (UUIDv7: its first 48 bits are {@code ts} in milliseconds)
 * @param ts the receive time (a repeat summary: the last repeat)
 * @param deviceEntityId the device entity, 0 when unmatched
 * @param namespace the device namespace, empty when unmatched
 * @param source the UDP source
 * @param version the SNMP version
 * @param credentialId the trap credential
 * @param trapOid the notification OID
 * @param trapName the definition's name, empty without definition
 * @param trapMib the definition's MIB, empty without definition
 * @param severity the effective severity
 * @param v1 the v1 PDU fields, or null
 * @param engineIdHex the v3 authoritative engine ID of a trap, empty otherwise
 * @param matchMethod the match step
 * @param flags {@code source_rewritten}, {@code dedup_summary}, {@code truncated}, {@code
 *     auth_no_priv}, {@code inform}
 * @param repeatCount 1, or the repeats folded into a summary row
 * @param uptimeTicks sysUpTime.0 or the v1 time-stamp, or null
 * @param varbinds the varbinds (masked)
 */
public record TrapRecord(
    UUID id,
    Instant ts,
    long deviceEntityId,
    String namespace,
    InetAddress source,
    TrapVersion version,
    UUID credentialId,
    String trapOid,
    String trapName,
    String trapMib,
    TrapSeverity severity,
    ReceivedTrap.@Nullable V1Fields v1,
    String engineIdHex,
    MatchMethod matchMethod,
    List<String> flags,
    long repeatCount,
    @Nullable Long uptimeTicks,
    List<StoredVarbind> varbinds) {

  /** Flag: the source was the container gateway. */
  public static final String SOURCE_REWRITTEN = "source_rewritten";

  /** Flag: a repeat summary row. */
  public static final String DEDUP_SUMMARY = "dedup_summary";

  /** Flag: values were cut to the limits. */
  public static final String TRUNCATED = "truncated";

  /** Flag: a v3 notification without privacy. */
  public static final String AUTH_NO_PRIV = "auth_no_priv";

  /** Flag: an InformRequest. */
  public static final String INFORM = "inform";

  /** Checks and copies. */
  public TrapRecord {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(ts, "ts");
    Objects.requireNonNull(namespace, "namespace");
    Objects.requireNonNull(source, "source");
    Objects.requireNonNull(version, "version");
    Objects.requireNonNull(credentialId, "credentialId");
    Objects.requireNonNull(trapOid, "trapOid");
    Objects.requireNonNull(trapName, "trapName");
    Objects.requireNonNull(trapMib, "trapMib");
    Objects.requireNonNull(severity, "severity");
    Objects.requireNonNull(engineIdHex, "engineIdHex");
    Objects.requireNonNull(matchMethod, "matchMethod");
    flags = List.copyOf(flags);
    varbinds = List.copyOf(varbinds);
  }

  /**
   * One stored varbind.
   *
   * @param oid the dotted OID
   * @param name the definition's name, empty when unknown
   * @param type the value type ({@code SnmpValue.Type.key()})
   * @param value the value as text (masked, {@code ****} for sensitive, hex for binary octets)
   */
  public record StoredVarbind(String oid, String name, String type, String value) {

    /** Checks. */
    public StoredVarbind {
      Objects.requireNonNull(oid, "oid");
      Objects.requireNonNull(name, "name");
      Objects.requireNonNull(type, "type");
      Objects.requireNonNull(value, "value");
    }
  }
}
