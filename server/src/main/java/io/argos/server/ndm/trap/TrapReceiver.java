/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.trap;

import io.argos.server.integrations.spi.snmp.SnmpCredential;
import java.io.IOException;
import java.net.InetAddress;
import java.util.List;
import java.util.Objects;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;

/**
 * The UDP listener of SNMP notifications (docs/24 section 8): it applies the checks before decoding
 * ({@link SourceGate}), authenticates (v1/v2c community and scope, v3 USM), answers informs and
 * hands each accepted notification to the {@link Handler}. The SNMP4J implementation lives in
 * {@code io.argos.server.ndm.snmp4j.trap} (the only place that may use SNMP4J).
 */
public interface TrapReceiver extends AutoCloseable {

  /** The bound UDP port. */
  int port();

  /** Replaces the trap credentials (the receiver copies what it needs; the caller destroys). */
  void credentials(List<SnmpCredential> credentials);

  /** Stops listening. */
  @Override
  void close();

  /** Takes accepted notifications. */
  interface Handler {

    /**
     * Takes one notification (on the listener thread; must not block).
     *
     * @return false when it was not taken (queue full): an inform is then not answered
     */
    boolean accept(ReceivedTrap trap);
  }

  /**
   * What a receiver needs.
   *
   * @param bind the local address
   * @param port the UDP port (0: any free port, tests)
   * @param receiveBufferBytes the socket receive buffer requested
   * @param localEngineIdHex Argos's SNMP engine ID in hex (the authoritative engine of informs)
   * @param engineBoots snmpEngineBoots of that engine (shared with the trap sender, C-317)
   * @param engineTimeSeconds snmpEngineTime of that engine
   * @param gate the checks before decoding
   * @param counters the result counters
   * @param handler the taker of accepted notifications
   */
  record Config(
      InetAddress bind,
      int port,
      int receiveBufferBytes,
      String localEngineIdHex,
      IntSupplier engineBoots,
      LongSupplier engineTimeSeconds,
      SourceGate gate,
      TrapCounters counters,
      Handler handler) {

    /** Checks. */
    public Config {
      Objects.requireNonNull(bind, "bind");
      Objects.requireNonNull(localEngineIdHex, "localEngineIdHex");
    }
  }

  /** Opens receivers. */
  interface Factory {

    /**
     * Binds and starts a receiver.
     *
     * @throws IOException when the port cannot be bound
     */
    TrapReceiver open(Config config, List<SnmpCredential> credentials) throws IOException;
  }
}
