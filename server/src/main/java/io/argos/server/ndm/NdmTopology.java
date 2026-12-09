/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm;

import io.argos.server.alert.routing.RoutingConfig;
import io.argos.server.ndm.device.NdmDevice;
import io.argos.server.storage.postgres.ndm.NdmDeviceRepository;
import io.argos.server.storage.postgres.ndm.NdmInventoryRepository;
import io.argos.server.storage.postgres.ndm.NdmInventoryRepository.Dependency;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The administrator dependencies between network devices, in memory, for the topology inhibition
 * (docs/24 section 10, PD-4, ADR-0011 C-307): per device display name (the {@code device} label of
 * the network alerts) the display names of its upstream devices up to {@value #MAX_DEPTH} levels.
 * Refreshed at start and every {@value #REFRESH_SECONDS} seconds (both tables are small); the alert
 * engine asks it on its own thread and it answers without I/O. Devices that share a display name
 * share their upstream sets.
 */
public final class NdmTopology implements RoutingConfig.DeviceRelation {

  private static final Logger LOG = LoggerFactory.getLogger(NdmTopology.class);

  /** The deepest chain followed, as the PG trigger allows (V035). */
  public static final int MAX_DEPTH = 8;

  /** The refresh period. */
  public static final int REFRESH_SECONDS = 15;

  private final Supplier<List<NdmDevice>> devices;
  private final Supplier<List<Dependency>> dependencies;
  private volatile Map<String, Set<String>> upstream = Map.of();

  /** Reads the devices and administrator dependencies from PostgreSQL. */
  public NdmTopology(NdmDeviceRepository devices, NdmInventoryRepository inventory) {
    this(devices::list, inventory::adminDependencies);
  }

  NdmTopology(Supplier<List<NdmDevice>> devices, Supplier<List<Dependency>> dependencies) {
    this.devices = devices;
    this.dependencies = dependencies;
  }

  @Override
  public boolean dependsOn(String device, String upstreamDevice) {
    Set<String> s = upstream.get(device);
    return s != null && s.contains(upstreamDevice);
  }

  /** Reads both tables again. */
  public void refresh() {
    Map<UUID, String> names = new HashMap<>();
    for (NdmDevice d : devices.get()) {
      names.put(d.id(), d.displayName());
    }
    upstream = compute(names, dependencies.get());
  }

  /** {@link #refresh()}; a failure keeps the previous relation and logs one line. */
  public void refreshQuietly() {
    try {
      refresh();
    } catch (RuntimeException e) {
      LOG.warn("Reading the network device dependencies failed: {}", e.getClass().getSimpleName());
    }
  }

  /**
   * Per display name, the display names of the upstream devices within {@value #MAX_DEPTH} levels
   * (the device's own name excluded).
   */
  static Map<String, Set<String>> compute(Map<UUID, String> names, List<Dependency> dependencies) {
    Map<UUID, List<UUID>> parents = new HashMap<>();
    for (Dependency d : dependencies) {
      parents.computeIfAbsent(d.childDeviceId(), k -> new ArrayList<>()).add(d.parentDeviceId());
    }
    Map<String, Set<String>> out = new HashMap<>();
    for (Map.Entry<UUID, List<UUID>> e : parents.entrySet()) {
      String name = names.get(e.getKey());
      if (name == null) {
        continue;
      }
      Set<String> up = out.computeIfAbsent(name, k -> new HashSet<>());
      Set<UUID> seen = new HashSet<>();
      seen.add(e.getKey());
      ArrayDeque<UUID> level = new ArrayDeque<>(e.getValue());
      for (int depth = 1; depth <= MAX_DEPTH && !level.isEmpty(); depth++) {
        ArrayDeque<UUID> next = new ArrayDeque<>();
        for (UUID p : level) {
          if (!seen.add(p)) {
            continue;
          }
          String parentName = names.get(p);
          if (parentName != null && !parentName.equals(name)) {
            up.add(parentName);
          }
          next.addAll(parents.getOrDefault(p, List.of()));
        }
        level = next;
      }
    }
    Map<String, Set<String>> frozen = new HashMap<>();
    out.forEach((k, v) -> frozen.put(k, Set.copyOf(v)));
    return Map.copyOf(frozen);
  }
}
