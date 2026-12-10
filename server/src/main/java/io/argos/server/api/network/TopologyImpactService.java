/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.network;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityView;
import io.argos.server.ndm.device.NdmDevice;
import io.argos.server.ndm.runner.SnmpRunner;
import io.argos.server.ndm.topology.TopologyGraph;
import io.argos.server.ndm.topology.TopologyImpact;
import io.argos.server.ndm.topology.TopologyScope;
import io.argos.server.storage.postgres.ndm.ManualLinkRepository;
import io.argos.server.storage.postgres.ndm.NdmDeviceRepository;
import io.argos.server.storage.postgres.ndm.NdmInventoryRepository;
import io.argos.server.storage.postgres.ndm.TopologyMapRepository.StoredMap;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/**
 * The impact of a device (docs/26 section 3.3, ADR-0011 C-327): what goes when it goes down, for
 * the topology map, the device's connections tab and the network overview. The network is read
 * whole (every device up to {@value #MAX_DEVICES}, every neighbour row, manual link and
 * administrator dependency) and kept for {@value #CACHE_SECONDS} seconds for every user; {@link
 * TopologyImpact} computes on it, hidden devices included as nodes that carry traffic. What a user
 * gets leaves out the devices they may not see: counted in {@code hidden_affected} only, never a
 * root, never an end of a listed link, and an unmanaged neighbour only some visible device reports
 * (SEC-135).
 */
@Service
public class TopologyImpactService {

  /** Devices of the network at most (the first by name). */
  static final int MAX_DEVICES = 5000;

  /** Affected nodes listed at most. */
  static final int MAX_AFFECTED = 2000;

  /** How long the network read is reused. */
  static final int CACHE_SECONDS = 15;

  private final NdmDeviceRepository devices;
  private final NdmInventoryRepository inventory;
  private final ManualLinkRepository links;
  private final NetworkQueries queries;
  private final SnmpRunner runner;
  private final TopologyMapService maps;
  private final Clock clock;
  private volatile @Nullable Network cached;

  public TopologyImpactService(
      NdmDeviceRepository devices,
      NdmInventoryRepository inventory,
      ManualLinkRepository links,
      NetworkQueries queries,
      SnmpRunner runner,
      TopologyMapService maps,
      Clock clock) {
    this.devices = devices;
    this.inventory = inventory;
    this.links = links;
    this.queries = queries;
    this.runner = runner;
    this.maps = maps;
    this.clock = clock;
  }

  /**
   * The network as read.
   *
   * @param at when
   * @param byEntity devices by entity id (at most {@value #MAX_DEVICES})
   * @param unmanaged unmanaged node id to its name
   * @param unmanagedSeenBy unmanaged node id to the entity ids of the devices that report it
   * @param links physical links (node ids)
   * @param dependencies dependent node id, upstream node id
   * @param truncated more devices than the limit
   */
  private record Network(
      Instant at,
      Map<Long, NdmDevice> byEntity,
      Map<String, String> unmanaged,
      Map<String, Set<Long>> unmanagedSeenBy,
      List<String[]> links,
      List<String[]> dependencies,
      boolean truncated) {}

  /** Drops the network read (a manual link or a dependency changed). */
  public void invalidate() {
    cached = null;
  }

  TopologyDtos.Impact impact(ArgosPrincipal p, long entityId, @Nullable UUID mapId) {
    Network net = network();
    NdmDevice failed = net.byEntity().get(entityId);
    if (failed == null) {
      failed = devices.findByEntity(entityId).orElse(null);
      if (failed == null) {
        throw new ApiException(ErrorCode.NOT_FOUND);
      }
    }
    Set<Long> visible = queries.visibleIds(p, net.byEntity().keySet());
    if (!visible.contains(entityId)
        && !queries.visibleIds(p, List.of(entityId)).contains(entityId)) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    Set<Long> inScope = null;
    if (mapId != null) {
      StoredMap m = maps.stored(mapId);
      inScope = scoped(net, TopologyMapService.scope(m));
    }
    List<TopologyImpact.Node> nodes = new ArrayList<>();
    for (NdmDevice d : net.byEntity().values()) {
      nodes.add(
          new TopologyImpact.Node(
              EntityIds.format(d.entityId()),
              d.displayName(),
              true,
              inScope == null || inScope.contains(d.entityId())));
    }
    net.unmanaged()
        .forEach((id, name) -> nodes.add(new TopologyImpact.Node(id, name, false, true)));
    TopologyImpact.Result r =
        TopologyImpact.compute(
            new TopologyImpact.Input(
                nodes, net.links(), net.dependencies(), EntityIds.format(entityId)));
    // What the user may see.
    List<TopologyDtos.ImpactNode> affected = new ArrayList<>();
    Set<String> shown = new HashSet<>();
    shown.add(EntityIds.format(entityId));
    int affectedDevices = 0;
    int affectedUnmanaged = 0;
    int hidden = 0;
    for (Map.Entry<String, TopologyImpact.Reason> e : r.affected().entrySet()) {
      String id = e.getKey();
      if (id.startsWith("u:")) {
        Set<Long> by = net.unmanagedSeenBy().getOrDefault(id, Set.of());
        if (by.stream().noneMatch(visible::contains)) {
          // Seen only by devices the user may not see: a hidden node, counted only.
          hidden++;
          continue;
        }
        affectedUnmanaged++;
        shown.add(id);
        affected.add(
            new TopologyDtos.ImpactNode(
                id, "unmanaged", net.unmanaged().get(id), "unknown", e.getValue().key()));
        continue;
      }
      long ent = EntityIds.parse(id);
      if (!visible.contains(ent)) {
        hidden++;
        continue;
      }
      NdmDevice d = net.byEntity().get(ent);
      affectedDevices++;
      shown.add(id);
      affected.add(
          new TopologyDtos.ImpactNode(
              id, "device", d.displayName(), queries.state(d), e.getValue().key()));
    }
    affected.sort(
        Comparator.comparingInt((TopologyDtos.ImpactNode n) -> stateRank(n.state()))
            .thenComparing(n -> n.name().toLowerCase(Locale.ROOT))
            .thenComparing(TopologyDtos.ImpactNode::id));
    boolean truncated = net.truncated();
    if (affected.size() > MAX_AFFECTED) {
      affected = new ArrayList<>(affected.subList(0, MAX_AFFECTED));
      truncated = true;
    }
    List<String> linkIds = new ArrayList<>();
    for (String[] l : r.links()) {
      if (shown.contains(l[0]) && shown.contains(l[1])) {
        linkIds.add(TopologyGraph.linkId(l[0], l[1]));
      }
    }
    TopologyDtos.ImpactRoot root = null;
    for (String id : r.roots()) {
      if (id.startsWith("u:")) {
        continue;
      }
      long ent = EntityIds.parse(id);
      if (visible.contains(ent)) {
        root = new TopologyDtos.ImpactRoot(id, net.byEntity().get(ent).displayName());
        break;
      }
    }
    return new TopologyDtos.Impact(
        EntityIds.format(entityId),
        queries.state(failed),
        root,
        r.basis().key(),
        affected,
        affectedDevices,
        affectedUnmanaged,
        hidden,
        linkIds,
        truncated,
        NetworkQueries.millis(net.at()));
  }

  private static int stateRank(String state) {
    return switch (state) {
      case "down" -> 0;
      case "unresponsive" -> 1;
      case "unknown" -> 2;
      case "disabled" -> 3;
      default -> 4;
    };
  }

  /** The devices a map's scope matches. */
  private Set<Long> scoped(Network net, TopologyScope scope) {
    List<Long> ids = new ArrayList<>(net.byEntity().keySet());
    Map<Long, EntityView> views = queries.views(ids);
    Map<UUID, String> profileNames = runner.profiles();
    Set<Long> out = new HashSet<>();
    for (NdmDevice d : net.byEntity().values()) {
      EntityView v = views.get(d.entityId());
      String type = queries.deviceType(profileNames.getOrDefault(d.id(), d.profileName()));
      Map<String, String> tags = new HashMap<>();
      if (v != null && v.tags() != null) {
        tags.putAll(v.tags());
      }
      tags.putAll(d.tags());
      if (scope.matches(d.entityId(), d.namespace(), type, NetworkQueries.teams(v), tags)) {
        out.add(d.entityId());
      }
    }
    return out;
  }

  private Network network() {
    Instant now = clock.instant();
    Network n = cached;
    if (n != null && n.at().plusSeconds(CACHE_SECONDS).isAfter(now)) {
      return n;
    }
    n = read(now);
    cached = n;
    return n;
  }

  private Network read(Instant now) {
    List<NdmDevice> all = new ArrayList<>(devices.list());
    all.sort(
        Comparator.comparing((NdmDevice d) -> d.displayName().toLowerCase(Locale.ROOT))
            .thenComparingLong(NdmDevice::entityId));
    boolean truncated = all.size() > MAX_DEVICES;
    if (truncated) {
      all = new ArrayList<>(all.subList(0, MAX_DEVICES));
    }
    Map<Long, NdmDevice> byEntity = new LinkedHashMap<>();
    Map<UUID, String> nodeOf = new HashMap<>();
    for (NdmDevice d : all) {
      byEntity.put(d.entityId(), d);
      nodeOf.put(d.id(), EntityIds.format(d.entityId()));
    }
    Map<String, String> unmanaged = new LinkedHashMap<>();
    Map<String, Set<Long>> seenBy = new HashMap<>();
    List<String[]> edges = new ArrayList<>();
    for (ManualLinkRepository.NeighbourPair pair : links.neighbourPairs()) {
      String local = nodeOf.get(pair.deviceId());
      if (local == null) {
        continue;
      }
      if (pair.matched() != null) {
        String remote = nodeOf.get(pair.matched());
        if (remote != null && !remote.equals(local)) {
          edges.add(new String[] {local, remote});
        }
        continue;
      }
      String chassis = pair.chassisId() == null ? "" : pair.chassisId().strip();
      if (chassis.isEmpty()) {
        chassis = pair.sysName() == null ? "" : pair.sysName().strip();
      }
      if (chassis.isEmpty()) {
        continue;
      }
      String id = TopologyGraph.unmanagedId(chassis);
      String name =
          pair.sysName() != null && !pair.sysName().isBlank() ? pair.sysName().strip() : chassis;
      unmanaged.putIfAbsent(id, name);
      seenBy.computeIfAbsent(id, k -> new HashSet<>()).add(EntityIds.parse(local));
      edges.add(new String[] {local, id});
    }
    for (ManualLinkRepository.StoredLink l : links.list()) {
      String a = nodeOf.get(l.aDevice());
      String b = nodeOf.get(l.bDevice());
      if (a != null && b != null) {
        edges.add(new String[] {a, b});
      }
    }
    List<String[]> deps = new ArrayList<>();
    for (NdmInventoryRepository.Dependency d : inventory.adminDependencies()) {
      String child = nodeOf.get(d.childDeviceId());
      String parent = nodeOf.get(d.parentDeviceId());
      if (child != null && parent != null) {
        deps.add(new String[] {child, parent});
      }
    }
    return new Network(now, byEntity, unmanaged, seenBy, edges, deps, truncated);
  }
}
