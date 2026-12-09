/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.device;

import io.argos.server.integrations.spi.snmp.DeviceDirectory;
import io.argos.server.storage.postgres.ndm.NdmDeviceRepository;
import io.argos.server.storage.postgres.ndm.NdmInventoryRepository;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The {@link DeviceDirectory} of the polled devices (docs/24 section 8.4): an immutable snapshot of
 * {@code ndm_devices} and {@code ndm_ip_addresses}, replaced by {@link #refresh()} (the runner
 * calls it on every reload and the administration after every change). Lookups never touch
 * PostgreSQL.
 */
@Component
public class NdmDirectory implements DeviceDirectory {

  private static final Logger LOG = LoggerFactory.getLogger(NdmDirectory.class);

  private record Snapshot(
      Map<UUID, DeviceRef> byId,
      Map<Long, DeviceRef> byEntity,
      Map<String, DeviceRef> byEngine,
      Map<InetAddress, List<DeviceRef>> byAddress,
      Map<InetAddress, List<DeviceRef>> byInterface) {

    static final Snapshot EMPTY = new Snapshot(Map.of(), Map.of(), Map.of(), Map.of(), Map.of());
  }

  private final NdmDeviceRepository devices;
  private final NdmInventoryRepository inventory;
  private final AtomicLong generation = new AtomicLong();
  private volatile Snapshot snapshot = Snapshot.EMPTY;

  public NdmDirectory(NdmDeviceRepository devices, NdmInventoryRepository inventory) {
    this.devices = devices;
    this.inventory = inventory;
  }

  /** Reads the devices and interface addresses again. */
  public void refresh() {
    try {
      replace(devices.list(), inventory.allAddresses());
    } catch (RuntimeException e) {
      LOG.warn("Refreshing the network device directory failed: {}", e.getClass().getSimpleName());
    }
  }

  /** Builds the snapshot from rows (tests). */
  void replace(List<NdmDevice> all, List<Map.Entry<InetAddress, UUID>> addresses) {
    Map<UUID, DeviceRef> byId = new HashMap<>();
    Map<Long, DeviceRef> byEntity = new HashMap<>();
    Map<String, DeviceRef> byEngine = new HashMap<>();
    Map<InetAddress, List<DeviceRef>> byAddress = new HashMap<>();
    Map<InetAddress, List<DeviceRef>> byInterface = new HashMap<>();
    for (NdmDevice d : all) {
      DeviceRef ref =
          new DeviceRef(
              d.id(),
              d.entityId(),
              d.identityKey(),
              d.namespace(),
              d.address(),
              d.port(),
              d.displayName(),
              d.engineId(),
              d.enabled());
      byId.put(d.id(), ref);
      byEntity.put(d.entityId(), ref);
      if (d.engineId() != null) {
        byEngine.put(d.engineId().toLowerCase(Locale.ROOT), ref);
      }
      byAddress.computeIfAbsent(d.address(), k -> new ArrayList<>()).add(ref);
    }
    for (Map.Entry<InetAddress, UUID> e : addresses) {
      DeviceRef ref = byId.get(e.getValue());
      if (ref != null) {
        List<DeviceRef> list = byInterface.computeIfAbsent(e.getKey(), k -> new ArrayList<>());
        if (!list.contains(ref)) {
          list.add(ref);
        }
      }
    }
    byAddress.replaceAll((k, v) -> List.copyOf(v));
    byInterface.replaceAll((k, v) -> List.copyOf(v));
    snapshot =
        new Snapshot(
            Map.copyOf(byId),
            Map.copyOf(byEntity),
            Map.copyOf(byEngine),
            Map.copyOf(byAddress),
            Map.copyOf(byInterface));
    generation.incrementAndGet();
  }

  @Override
  public Optional<DeviceRef> byEngineId(String engineIdHex) {
    if (engineIdHex == null) {
      return Optional.empty();
    }
    return Optional.ofNullable(snapshot.byEngine().get(engineIdHex.toLowerCase(Locale.ROOT)));
  }

  @Override
  public List<DeviceRef> byManagementAddress(InetAddress address) {
    return snapshot.byAddress().getOrDefault(address, List.of());
  }

  @Override
  public List<DeviceRef> byInterfaceAddress(InetAddress address) {
    return snapshot.byInterface().getOrDefault(address, List.of());
  }

  @Override
  public Optional<DeviceRef> byDeviceId(UUID deviceId) {
    return Optional.ofNullable(snapshot.byId().get(deviceId));
  }

  @Override
  public Optional<DeviceRef> byEntityId(long entityId) {
    return Optional.ofNullable(snapshot.byEntity().get(entityId));
  }

  @Override
  public long generation() {
    return generation.get();
  }

  /** Every device of the snapshot. */
  public List<DeviceRef> all() {
    return List.copyOf(snapshot.byId().values());
  }
}
