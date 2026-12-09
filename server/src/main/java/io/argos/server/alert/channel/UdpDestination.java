/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.channel;

import java.net.InetAddress;
import java.util.List;
import java.util.Objects;

/**
 * A validated UDP notification destination (16 §8.7, C-316): the SNMP trap receiver of a channel
 * with every address its host resolved to (all passed the checks) and the one the datagram is sent
 * to, the first. Validated again before every send, so a name that later resolves to a blocked
 * address is caught (DNS rebinding).
 *
 * @param host the host as configured (lower case, without brackets)
 * @param port the UDP port
 * @param addresses every address of the host
 * @param pinned the address to send to
 */
public record UdpDestination(
    String host, int port, List<InetAddress> addresses, InetAddress pinned) {

  public UdpDestination {
    Objects.requireNonNull(host, "host");
    addresses = List.copyOf(addresses);
    Objects.requireNonNull(pinned, "pinned");
  }

  @Override
  public String toString() {
    return "UdpDestination[pinned=" + pinned.getHostAddress() + ":" + port + "]";
  }
}
