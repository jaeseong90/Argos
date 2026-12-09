/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.trap;

import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.VarBind;
import java.net.InetAddress;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * One authenticated and decoded notification, as the listener hands it to the processor. The
 * varbinds are already cut to the limits of docs/24 section 8.3 ({@code truncated} says so) and
 * exclude sysUpTime.0 and snmpTrapOID.0 of a v2c/v3 notification (kept in {@code uptimeTicks} and
 * {@code trapOid}).
 *
 * @param received the time the datagram was received
 * @param source the UDP source address
 * @param sourcePort the UDP source port
 * @param version the SNMP version
 * @param credentialId the trap credential that authenticated it
 * @param engineIdHex the v3 authoritative engine ID (lower-case hex) of a v3 trap, null otherwise
 *     (an inform's authoritative engine is Argos itself)
 * @param inform whether it was an InformRequest (answered by the listener)
 * @param authNoPriv whether a v3 notification came without privacy (accepted with a warning)
 * @param trapOid the notification OID (v1: converted by RFC 3584)
 * @param uptimeTicks sysUpTime.0 (v1: the time-stamp), or null
 * @param v1 the fields of a v1 trap PDU, or null
 * @param varbinds the other varbinds in received order
 * @param truncated whether values were cut
 */
public record ReceivedTrap(
    Instant received,
    InetAddress source,
    int sourcePort,
    TrapVersion version,
    UUID credentialId,
    @Nullable String engineIdHex,
    boolean inform,
    boolean authNoPriv,
    Oid trapOid,
    @Nullable Long uptimeTicks,
    @Nullable V1Fields v1,
    List<VarBind> varbinds,
    boolean truncated) {

  /** Checks and copies. */
  public ReceivedTrap {
    Objects.requireNonNull(received, "received");
    Objects.requireNonNull(source, "source");
    Objects.requireNonNull(version, "version");
    Objects.requireNonNull(credentialId, "credentialId");
    Objects.requireNonNull(trapOid, "trapOid");
    varbinds = List.copyOf(varbinds);
  }

  /**
   * The fields of a v1 trap PDU (RFC 1157 4.1.6).
   *
   * @param enterprise the enterprise OID
   * @param generic the generic-trap (0 to 6)
   * @param specific the specific-trap
   * @param agentAddr the agent-addr, or null when it was 0.0.0.0
   */
  public record V1Fields(
      Oid enterprise, int generic, long specific, @Nullable InetAddress agentAddr) {

    /** Checks. */
    public V1Fields {
      Objects.requireNonNull(enterprise, "enterprise");
    }
  }
}
