/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.poll;

import io.argos.server.integrations.spi.snmp.SnmpException;
import java.net.InetAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/**
 * The SNMP engine the polling side uses (docs/24 section 2.4). Implemented in {@code
 * io.argos.server.ndm.snmp4j} (the only package that imports {@code org.snmp4j}); the runner, the
 * items and discovery see only this interface. Thread-safe: many workers open sessions at once.
 *
 * <p>The engine keeps per-device memory keyed by the device id: the request shape (GET batch,
 * GETBULK max-repetitions, halved on {@code tooBig}, one step back after 24 hours), the token
 * bucket of {@link io.argos.server.integrations.spi.snmp.SnmpSession#MAX_REQUESTS_PER_SECOND}, the
 * single outstanding PDU and, for v3, the localized keys per engine ID (the passphrase-derived key
 * Ku is computed once per credential).
 */
public interface SnmpTransport extends AutoCloseable {

  /**
   * Opens a session for one item run on one device. Sends nothing yet. The caller has already
   * checked the address rules (SEC-122) and the credential scope.
   *
   * @param target the device and its credential
   * @param deadline the run's deadline: no request starts after it, waits end at it
   * @param policy timeout, retries and varbind cap of this run
   */
  DeviceSession open(DeviceTarget target, Instant deadline, RequestPolicy policy);

  /**
   * v3 engine discovery (RFC 3414 section 4): a request without credentials whose report carries
   * the authoritative engine ID, boots and time. Used by the connection test and discovery.
   *
   * @throws SnmpException {@code timeout} when nothing answers
   */
  EngineInfo discoverEngine(UUID deviceId, InetAddress address, int port, Duration timeout)
      throws SnmpException;

  /** Drops the memory of a device (deleted, or its address or credential changed). */
  void forget(UUID deviceId);

  /** Engine-wide counters for self-metrics. */
  TransportStats stats();

  @Override
  void close();
}
