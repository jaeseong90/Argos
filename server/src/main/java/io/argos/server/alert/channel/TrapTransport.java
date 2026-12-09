/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.channel;

import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.VarBind;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * The SNMP side of the trap channel (12 §5.14.2, ADR-0011 C-317), without any SNMP4J type: {@link
 * SnmpTrapChannel} builds the variables, the implementation in {@code io.argos.server.ndm.snmp4j}
 * (the only package that imports {@code org.snmp4j}, 24 §2.4) encodes and sends them.
 *
 * <p>The implementation sends from its own {@code Snmp} instance and USM (not the polling or trap
 * listening ones), over UDP only, from an ephemeral port on {@code argos.alert.snmp.bind-address};
 * it never listens on a well-known port (an inform's response comes back to the sending socket).
 * For SNMPv3 traps this server is the authoritative engine: its engine ID is the setting {@code
 * ndm.engine_id} shared with network device monitoring, and its boot counter {@code
 * snmp.engine_boots} is increased and stored once per start before the first send. For informs the
 * receiver is authoritative: its engine ID is discovered and kept in memory per channel.
 * Credentials are used only for the send; localized keys stay in memory.
 */
public interface TrapTransport {

  /**
   * This server's SNMP engine ID (lower-case hex), shown on the channel screen for the receiver's
   * user table; null when it is not known yet.
   */
  String localEngineIdHex();

  /**
   * Sends one SNMPv2-Trap or InformRequest. The variables start after {@code sysUpTime.0} and
   * {@code snmpTrapOID.0}, which the implementation adds.
   *
   * @return the outcome: for a trap the datagram was sent, for an inform the receiver answered
   * @throws DeliveryException {@code inform_timeout} (no answer in 3 s, retryable), {@code
   *     connect_failed} (the datagram could not be sent, retryable), {@code snmp_unavailable}
   */
  Result send(Request request) throws DeliveryException;

  /**
   * One notification to send.
   *
   * @param channelId the channel (the cache key of an inform receiver's engine)
   * @param destination the validated receiver address
   * @param settings the channel's version, PDU and credentials (secrets: never logged)
   * @param trapOid {@code snmpTrapOID.0}
   * @param variables the notification's variables
   */
  record Request(
      UUID channelId,
      UdpDestination destination,
      ChannelConfig.Snmp settings,
      Oid trapOid,
      List<VarBind> variables) {

    public Request {
      Objects.requireNonNull(channelId, "channelId");
      Objects.requireNonNull(destination, "destination");
      Objects.requireNonNull(settings, "settings");
      Objects.requireNonNull(trapOid, "trapOid");
      variables = List.copyOf(variables);
    }

    @Override
    public String toString() {
      return "Request[" + destination + ", " + variables.size() + " variables]";
    }
  }

  /**
   * A sent notification.
   *
   * @param errorStatus the inform response's error-status (0 for a trap)
   * @param durationMs the duration of the send (and the wait for the inform's answer)
   */
  record Result(int errorStatus, long durationMs) {}
}
