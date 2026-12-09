/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.snmp4j.trap;

import io.argos.server.ndm.trap.TrapLimits;
import java.io.IOException;
import java.net.DatagramPacket;
import java.nio.ByteBuffer;
import org.snmp4j.TransportStateReference;
import org.snmp4j.smi.UdpAddress;
import org.snmp4j.transport.DefaultUdpTransportMapping;

/**
 * The UDP transport of the trap listener (docs/24 section 8.3, SEC-123): every datagram is first
 * shown to the {@link Guard} with only its source and length, before SNMP4J decodes a byte; a
 * refused datagram is never decoded. Every outgoing datagram (an inform response, an authenticated
 * time window report) is shown to the guard too and sent only when it allows it: SNMP4J's own
 * reports to unauthenticated senders (engine discovery, unknown user) are never sent.
 */
final class GuardedUdpTransport extends DefaultUdpTransportMapping {

  /** The decisions of the receiver. */
  interface Guard {

    /** Whether to decode a datagram (counts a refused one). */
    boolean admit(DatagramPacket packet, byte[] data, int length);

    /** Called around the decoding of an admitted datagram. */
    void begin(DatagramPacket packet, int length);

    /** Called after the decoding of an admitted datagram (counts its result). */
    void end();

    /** Whether to send {@code length} bytes to {@code address}. */
    boolean maySend(UdpAddress address, int length);
  }

  private final Guard guard;

  GuardedUdpTransport(UdpAddress address, Guard guard) throws IOException {
    super(address, false);
    this.guard = guard;
    // One byte more than the limit: a longer datagram is seen as longer, not cut.
    setMaxInboundMessageSize(TrapLimits.PACKET_MAX_BYTES + 1);
  }

  @Override
  protected ByteBuffer prepareInPacket(
      DatagramPacket packet, byte[] buf, TransportStateReference tmStateReference)
      throws IOException {
    if (!guard.admit(packet, packet.getData(), packet.getLength())) {
      return null;
    }
    return super.prepareInPacket(packet, buf, tmStateReference);
  }

  @Override
  protected void fireProcessMessage(
      DatagramPacket packet, ByteBuffer bis, TransportStateReference stateReference) {
    guard.begin(packet, packet.getLength());
    try {
      super.fireProcessMessage(packet, bis, stateReference);
    } catch (RuntimeException e) {
      // a malformed message must not end the listen thread; end() counts it
    } finally {
      guard.end();
    }
  }

  @Override
  public void sendMessage(
      UdpAddress targetAddress,
      byte[] message,
      TransportStateReference tmStateReference,
      long timeoutMillis,
      int maxRetries)
      throws IOException {
    if (guard.maySend(targetAddress, message.length)) {
      super.sendMessage(targetAddress, message, tmStateReference, timeoutMillis, maxRetries);
    }
  }
}
