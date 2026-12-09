/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.poll;

import io.argos.server.integrations.spi.snmp.SnmpCredential;
import java.net.InetAddress;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Where a session sends and with which credential.
 *
 * @param deviceId the device (key of the engine's per-device memory)
 * @param address the device address
 * @param port the UDP port
 * @param credential the decrypted credential (the caller destroys it after the run)
 * @param engineIdHex the v3 engine ID known from earlier polls, or null (the engine discovers it)
 */
public record DeviceTarget(
    UUID deviceId,
    InetAddress address,
    int port,
    SnmpCredential credential,
    @Nullable String engineIdHex) {

  /** Checks the parts. */
  public DeviceTarget {
    Objects.requireNonNull(deviceId, "deviceId");
    Objects.requireNonNull(address, "address");
    Objects.requireNonNull(credential, "credential");
  }

  /** The same target with another credential (automatic selection tries several). */
  public DeviceTarget withCredential(SnmpCredential other) {
    return new DeviceTarget(deviceId, address, port, other, engineIdHex);
  }
}
