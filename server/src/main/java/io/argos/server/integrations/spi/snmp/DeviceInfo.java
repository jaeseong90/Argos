/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.snmp;

import java.net.InetAddress;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * What an SNMP item knows about its device (docs/24 section 2.2; never a secret).
 *
 * @param deviceId the device id ({@code ndm_devices.id})
 * @param entityId the NETWORK_DEVICE entity
 * @param identity the entity identity key ({@code <namespace>/<address>[:port]}, docs/24 section
 *     5.6; the entity's display form is {@code snmp://} + this)
 * @param namespace the namespace ({@code default} unless the operator set one)
 * @param address the management address
 * @param port the UDP port (161 by default)
 * @param displayName the operator's name, or the address
 * @param version v2c or v3
 * @param sysObjectId sysObjectID from the last inventory, or null before the first
 * @param profile the selected profile name, or null before the first inventory
 * @param engineIdHex the v3 authoritative engine ID (lower-case hex), or null
 */
public record DeviceInfo(
    UUID deviceId,
    long entityId,
    String identity,
    String namespace,
    InetAddress address,
    int port,
    String displayName,
    SnmpVersion version,
    @Nullable Oid sysObjectId,
    @Nullable String profile,
    @Nullable String engineIdHex) {

  /** The default SNMP port. */
  public static final int DEFAULT_PORT = 161;

  /** Checks the required parts. */
  public DeviceInfo {
    Objects.requireNonNull(deviceId, "deviceId");
    Objects.requireNonNull(identity, "identity");
    Objects.requireNonNull(namespace, "namespace");
    Objects.requireNonNull(address, "address");
    Objects.requireNonNull(displayName, "displayName");
    Objects.requireNonNull(version, "version");
    if (port < 1 || port > 65_535) {
      throw new IllegalArgumentException("invalid port");
    }
  }
}
