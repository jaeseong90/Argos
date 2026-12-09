/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.snmp;

import java.net.InetAddress;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * The polled devices, for trap matching (docs/24 section 8.4) and anything else that has an engine
 * ID or an address and needs the device. Candidates are only the devices this server polls; there
 * is no reverse DNS. Implemented by the NDM core from an in-memory snapshot refreshed when devices
 * or inventories change (cheap per call; thread-safe).
 */
public interface DeviceDirectory {

  /** Step 1: the v3 authoritative engine ID learnt by polling (lower-case hex). */
  Optional<DeviceRef> byEngineId(String engineIdHex);

  /**
   * Steps 2 to 4: devices whose management address is {@code address} (several when the operator
   * registered the same address in several namespaces, docs/24 AS-3).
   */
  List<DeviceRef> byManagementAddress(InetAddress address);

  /** Step 4: devices that have {@code address} on an interface (IP-MIB, inventory). */
  List<DeviceRef> byInterfaceAddress(InetAddress address);

  /** A device by id. */
  Optional<DeviceRef> byDeviceId(UUID deviceId);

  /** A device by its NETWORK_DEVICE entity. */
  Optional<DeviceRef> byEntityId(long entityId);

  /** Increases whenever the snapshot changes (callers may cache per generation). */
  long generation();

  /** An empty directory. */
  DeviceDirectory EMPTY =
      new DeviceDirectory() {
        @Override
        public Optional<DeviceRef> byEngineId(String engineIdHex) {
          return Optional.empty();
        }

        @Override
        public List<DeviceRef> byManagementAddress(InetAddress address) {
          return List.of();
        }

        @Override
        public List<DeviceRef> byInterfaceAddress(InetAddress address) {
          return List.of();
        }

        @Override
        public Optional<DeviceRef> byDeviceId(UUID deviceId) {
          return Optional.empty();
        }

        @Override
        public Optional<DeviceRef> byEntityId(long entityId) {
          return Optional.empty();
        }

        @Override
        public long generation() {
          return 0;
        }
      };

  /**
   * A polled device.
   *
   * @param deviceId the device id
   * @param entityId the NETWORK_DEVICE entity
   * @param identity the entity identity key
   * @param namespace the namespace
   * @param address the management address
   * @param port the SNMP port
   * @param displayName the display name
   * @param engineIdHex the engine ID learnt by polling, or null
   * @param enabled whether polling is enabled
   */
  record DeviceRef(
      UUID deviceId,
      long entityId,
      String identity,
      String namespace,
      InetAddress address,
      int port,
      String displayName,
      @Nullable String engineIdHex,
      boolean enabled) {

    /** Checks the required parts. */
    public DeviceRef {
      Objects.requireNonNull(deviceId, "deviceId");
      Objects.requireNonNull(identity, "identity");
      Objects.requireNonNull(namespace, "namespace");
      Objects.requireNonNull(address, "address");
      Objects.requireNonNull(displayName, "displayName");
    }
  }
}
