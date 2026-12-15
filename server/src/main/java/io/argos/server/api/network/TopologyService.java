/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.network;

import io.argos.server.alert.AlertStatusService;
import io.argos.server.alert.engine.ActiveAlert;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityView;
import io.argos.server.ingest.hash.Xxh3;
import io.argos.server.ndm.device.AddressRules;
import io.argos.server.ndm.device.NdmDevice;
import io.argos.server.ndm.inventory.InterfaceRecord;
import io.argos.server.ndm.inventory.NeighborRecord;
import io.argos.server.ndm.items.TopologyItem;
import io.argos.server.ndm.runner.ItemHealth;
import io.argos.server.ndm.runner.SnmpRunner;
import io.argos.server.ndm.topology.TopologyGraph;
import io.argos.server.ndm.topology.TopologyScope;
import io.argos.server.storage.postgres.facility.FacilityRepository;
import io.argos.server.storage.postgres.ndm.ManualLinkRepository;
import io.argos.server.storage.postgres.ndm.NdmDeviceRepository;
import io.argos.server.storage.postgres.ndm.NdmInventoryRepository;
import io.argos.server.storage.postgres.ndm.TopologyMapRepository.StoredMap;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * The topology graph of docs/25 section 2: reads the devices, interfaces, neighbour rows and
 * administrator dependencies, keeps what the user may see (SEC-132), and builds the graph with
 * {@link TopologyGraph}. Manual links (docs/26 section 3.3) join the graph as members of their pair
 * unless an observation wins. A computed graph is kept for {@value #CACHE_SECONDS} seconds per
 * visibility set and scope (two users who see the same devices share it; a team change makes a new
 * key); a manual link write drops the cache.
 */
@Service
public class TopologyService {

  /** Links of a graph at most. */
  static final int MAX_LINKS = TopologyGraph.MAX_LINKS;

  /** Members of a link detail at most. */
  static final int MAX_MEMBERS = 64;

  /** How long a computed graph is reused. */
  static final int CACHE_SECONDS = 15;

  /** Cached graphs at most (an expired or surplus entry goes on the next put). */
  static final int CACHE_MAX = 256;

  /** A neighbour table older than this many topology intervals is stale. */
  static final int STALE_INTERVALS = 3;

  /** The interval of {@code snmp_topology} when the runner does not report one (15 minutes). */
  static final int DEFAULT_TOPOLOGY_INTERVAL_SECONDS = 900;

  private static final Logger LOG = LoggerFactory.getLogger(TopologyService.class);

  private final NdmDeviceRepository devices;
  private final NdmInventoryRepository inventory;
  private final NetworkQueries queries;
  private final SnmpRunner runner;
  private final TopologyMapService maps;
  private final ObjectProvider<AlertStatusService> alerts;
  private final ObjectProvider<FacilityRepository> facility;
  private final ManualLinkRepository manualLinks;
  private final Clock clock;
  private final Map<String, Computed> cache = new ConcurrentHashMap<>();

  public TopologyService(
      NdmDeviceRepository devices,
      NdmInventoryRepository inventory,
      NetworkQueries queries,
      SnmpRunner runner,
      TopologyMapService maps,
      ObjectProvider<AlertStatusService> alerts,
      ObjectProvider<FacilityRepository> facility,
      ManualLinkRepository manualLinks,
      Clock clock) {
    this.devices = devices;
    this.inventory = inventory;
    this.queries = queries;
    this.runner = runner;
    this.maps = maps;
    this.alerts = alerts;
    this.facility = facility;
    this.manualLinks = manualLinks;
    this.clock = clock;
  }

  /** A computed graph with what the link detail needs. */
  private record Computed(
      Instant at,
      TopologyDtos.Graph graph,
      TopologyGraph.Result result,
      Map<String, TopologyDtos.Node> nodes,
      Map<String, NetworkDtos.InterfaceRow> rows) {}

  // --- graph ---

  TopologyDtos.Graph graph(ArgosPrincipal principal, TopologyScope scope) {
    return computed(principal, scope).graph();
  }

  TopologyDtos.Graph graphOfMap(ArgosPrincipal principal, UUID mapId) {
    StoredMap m = maps.stored(mapId);
    TopologyDtos.Graph g = graph(principal, TopologyMapService.scope(m));
    return new TopologyDtos.Graph(
        g.nodes(),
        g.links(),
        g.dependencies(),
        g.hiddenDevices(),
        g.truncated(),
        g.asOf(),
        g.utilThreshold(),
        maps.ref(m, principal, submaps(principal, TopologyMapService.annotations(m))));
  }

  /**
   * The state of the maps the sub-map nodes open: per map, its devices the reader may see by state
   * (docs/26 section 3.3): down when one is down, warning when one is unresponsive or has an open
   * alert, ok when every one is up, unknown otherwise; deleted for a map that is gone.
   */
  List<TopologyDtos.SubmapStatus> submaps(ArgosPrincipal p, TopologyDtos.Annotations a) {
    if (a.submaps().isEmpty()) {
      return List.of();
    }
    List<NdmDevice> all = devices.list();
    Set<Long> visible = queries.visibleIds(p, all.stream().map(NdmDevice::entityId).toList());
    Map<Long, EntityView> views = queries.views(all.stream().map(NdmDevice::entityId).toList());
    Map<UUID, String> profileNames = runner.profiles();
    Map<String, Integer> open = openAlertsByDevice();
    List<TopologyDtos.SubmapStatus> out = new ArrayList<>();
    for (TopologyDtos.SubmapNode node : a.submaps()) {
      StoredMap target = maps.submap(node.mapId());
      if (target == null) {
        out.add(new TopologyDtos.SubmapStatus(node.id(), node.mapId(), null, "deleted", 0, 0, 0));
        continue;
      }
      TopologyScope scope = TopologyMapService.scope(target);
      int count = 0;
      int down = 0;
      int warning = 0;
      int up = 0;
      for (NdmDevice d : all) {
        if (!visible.contains(d.entityId())) {
          continue;
        }
        EntityView v = views.get(d.entityId());
        String type = queries.deviceType(profileNames.getOrDefault(d.id(), d.profileName()));
        Map<String, String> tags = new HashMap<>();
        if (v != null && v.tags() != null) {
          tags.putAll(v.tags());
        }
        tags.putAll(d.tags());
        if (!scope.matches(d.entityId(), d.namespace(), type, NetworkQueries.teams(v), tags)) {
          continue;
        }
        count++;
        String state = queries.state(d);
        if ("down".equals(state)) {
          down++;
        } else if ("unresponsive".equals(state) || openAlerts(open, d) > 0) {
          warning++;
        } else if ("up".equals(state)) {
          up++;
        }
      }
      String status =
          down > 0 ? "down" : warning > 0 ? "warning" : count > 0 && up == count ? "ok" : "unknown";
      out.add(
          new TopologyDtos.SubmapStatus(
              node.id(), node.mapId(), target.name(), status, count, down, warning));
    }
    return out;
  }

  TopologyDtos.LinkDetail link(
      ArgosPrincipal principal, String linkId, @Nullable UUID mapId, @Nullable Integer threshold) {
    TopologyScope scope;
    if (mapId != null) {
      scope = TopologyMapService.scope(maps.stored(mapId));
    } else {
      TopologyScope all = TopologyScope.ALL;
      scope =
          new TopologyScope(
              all.teams(),
              all.namespaces(),
              all.deviceTypes(),
              all.tags(),
              all.devices(),
              true,
              false,
              threshold == null ? TopologyScope.DEFAULT_UTIL_THRESHOLD : threshold);
    }
    Computed c = computed(principal, scope);
    TopologyGraph.Link link = null;
    for (TopologyGraph.Link l : c.result().links()) {
      if (l.id().equals(linkId)) {
        link = l;
        break;
      }
    }
    if (link == null) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    List<TopologyDtos.Member> members = new ArrayList<>();
    for (TopologyGraph.Member m : link.members()) {
      if (members.size() >= MAX_MEMBERS) {
        break;
      }
      members.add(
          new TopologyDtos.Member(
              m.id(),
              endDetail(c, m.a()),
              endDetail(c, m.b()),
              m.status().key(),
              m.manual() ? "manual" : m.bothSides() ? "both_sides" : "one_side",
              m.stale(),
              m.protocols(),
              NetworkQueries.millis(m.lastSeen()),
              m.manualLinkId() == null ? null : m.manualLinkId().toString()));
    }
    return new TopologyDtos.LinkDetail(
        link.id(),
        c.nodes().get(link.a()),
        c.nodes().get(link.b()),
        link.status().key(),
        scope.utilThreshold(),
        members);
  }

  private static TopologyDtos.EndDetail endDetail(Computed c, TopologyGraph.End e) {
    TopologyDtos.Node node = c.nodes().get(e.node());
    String nodeName = node == null ? e.node() : node.name();
    TopologyGraph.Iface i = e.info();
    if (i == null) {
      return new TopologyDtos.EndDetail(
          e.node(), nodeName, e.iface(), null, null, false, null, null, null, null, null, null,
          null, null, null, null, null);
    }
    NetworkDtos.InterfaceRow r = c.rows().get(e.node() + "#" + i.ifIndex());
    NetworkDtos.Rates rates = r == null ? null : r.rates();
    return new TopologyDtos.EndDetail(
        e.node(),
        nodeName,
        i.name(),
        i.ifIndex(),
        i.entityId() == null ? null : EntityIds.format(i.entityId()),
        i.monitored(),
        i.status(),
        r == null ? null : r.adminStatus(),
        r == null ? null : r.operStatus(),
        i.speedBps(),
        rates == null ? null : rates.inBps(),
        rates == null ? null : rates.outBps(),
        rates == null ? null : rates.inUtilizationPercent(),
        rates == null ? null : rates.outUtilizationPercent(),
        rates == null ? null : rates.inErrorPercent(),
        rates == null ? null : rates.outErrorPercent(),
        rates == null ? null : rates.at());
  }

  // --- computation and cache ---

  private Computed computed(ArgosPrincipal principal, TopologyScope scope) {
    List<NdmDevice> all = devices.list();
    Set<Long> visible =
        queries.visibleIds(principal, all.stream().map(NdmDevice::entityId).toList());
    String key = key(visible, scope);
    Instant now = clock.instant();
    Computed hit = cache.get(key);
    if (hit != null && hit.at().plusSeconds(CACHE_SECONDS).isAfter(now)) {
      return hit;
    }
    Computed c = compute(all, visible, scope, now);
    put(key, c, now);
    return c;
  }

  private void put(String key, Computed c, Instant now) {
    if (cache.size() >= CACHE_MAX) {
      cache.values().removeIf(v -> !v.at().plusSeconds(CACHE_SECONDS).isAfter(now));
      if (cache.size() >= CACHE_MAX) {
        cache.clear();
      }
    }
    cache.put(key, c);
  }

  /** Drops every cached graph (a saved map or a device changed: tests and writes). */
  public void invalidate() {
    cache.clear();
  }

  static String key(Set<Long> visible, TopologyScope scope) {
    StringBuilder ids = new StringBuilder();
    for (Long id : new TreeSet<>(visible)) {
      ids.append(id).append(',');
    }
    return Long.toHexString(Xxh3.hash64(ids.toString())) + ":" + visible.size() + "|" + scope.key();
  }

  private Computed compute(
      List<NdmDevice> all, Set<Long> visible, TopologyScope scope, Instant now) {
    Map<Long, EntityView> views = queries.views(all.stream().map(NdmDevice::entityId).toList());
    Map<UUID, String> profileNames = runner.profiles();
    Map<UUID, NdmDevice> inScope = new HashMap<>();
    Map<UUID, String> types = new HashMap<>();
    Map<UUID, List<String>> teams = new HashMap<>();
    Set<UUID> hidden = new HashSet<>();
    Set<UUID> hiddenInScope = new HashSet<>();
    for (NdmDevice d : all) {
      EntityView v = views.get(d.entityId());
      String type = queries.deviceType(profileNames.getOrDefault(d.id(), d.profileName()));
      List<String> t = NetworkQueries.teams(v);
      Map<String, String> tags = new HashMap<>();
      if (v != null && v.tags() != null) {
        tags.putAll(v.tags());
      }
      tags.putAll(d.tags());
      boolean matches = scope.matches(d.entityId(), d.namespace(), type, t, tags);
      if (!visible.contains(d.entityId())) {
        hidden.add(d.id());
        if (matches) {
          hiddenInScope.add(d.id());
        }
      } else if (matches) {
        inScope.put(d.id(), d);
        types.put(d.id(), type);
        teams.put(d.id(), t);
      }
    }
    Map<UUID, List<InterfaceRecord>> ifs = inventory.interfacesOf(inScope.keySet());
    Map<UUID, List<NeighborRecord>> neighbors = inventory.neighborsOf(inScope.keySet());
    Map<UUID, List<TopologyGraph.Iface>> interfaces = new HashMap<>();
    Map<String, NetworkDtos.InterfaceRow> rows = new HashMap<>();
    for (NdmDevice d : inScope.values()) {
      List<TopologyGraph.Iface> list = new ArrayList<>();
      String nodeId = EntityIds.format(d.entityId());
      for (InterfaceRecord r : ifs.getOrDefault(d.id(), List.of())) {
        NetworkDtos.InterfaceRow row = queries.interfaceRow(d, r);
        rows.put(nodeId + "#" + r.ifIndex(), row);
        NetworkDtos.Rates rates = row.rates();
        list.add(
            new TopologyGraph.Iface(
                r.ifIndex(),
                r.basis(),
                r.displayName(),
                r.ifName(),
                r.ifDescr(),
                r.entityId(),
                r.monitored(),
                row.status(),
                row.speedBps(),
                rates == null ? null : rates.inUtilizationPercent(),
                rates == null ? null : rates.outUtilizationPercent()));
      }
      interfaces.put(d.id(), list);
    }
    // Freshness of each device's neighbour table.
    Map<UUID, Instant> collected = new HashMap<>();
    Map<UUID, Boolean> stale = new HashMap<>();
    List<TopologyGraph.Neighbor> rowsN = new ArrayList<>();
    for (NdmDevice d : inScope.values()) {
      if (!d.enabled()) {
        // ADR-0011 C-345 (5): a disabled device is not polled; the neighbour rows it reported
        // before stay in the inventory but draw no links or unmanaged nodes. Its node stays, and
        // what enabled devices see of it is drawn.
        stale.put(d.id(), false);
        continue;
      }
      Instant latest = null;
      for (NeighborRecord n : neighbors.getOrDefault(d.id(), List.of())) {
        if (n.lastSeen() != null && (latest == null || n.lastSeen().isAfter(latest))) {
          latest = n.lastSeen();
        }
        rowsN.add(
            new TopologyGraph.Neighbor(
                d.id(),
                n.protocol(),
                n.localIfIndex(),
                n.remoteChassisId(),
                n.remotePortId(),
                n.remoteSysName(),
                n.remoteMgmtAddress() == null ? null : AddressRules.text(n.remoteMgmtAddress()),
                n.matchedDeviceId(),
                n.lastSeen()));
      }
      int interval = DEFAULT_TOPOLOGY_INTERVAL_SECONDS;
      Instant success = null;
      for (ItemHealth h : runner.health(d.id())) {
        if (TopologyItem.ID.equals(h.item())) {
          if (h.intervalSeconds() > 0) {
            interval = h.intervalSeconds();
          }
          success = h.lastSuccessAt();
        }
      }
      Instant at = success != null ? success : latest;
      if (at != null) {
        collected.put(d.id(), at);
      }
      stale.put(
          d.id(),
          at != null
              && at.isBefore(now.minus(Duration.ofSeconds((long) STALE_INTERVALS * interval))));
    }
    List<TopologyGraph.Device> graphDevices = new ArrayList<>();
    for (NdmDevice d : inScope.values()) {
      graphDevices.add(
          new TopologyGraph.Device(
              d.entityId(), d.id(), d.displayName(), stale.getOrDefault(d.id(), false)));
    }
    List<UUID[]> deps = new ArrayList<>();
    if (scope.includeDependencies()) {
      for (NdmInventoryRepository.Dependency dep : inventory.adminDependencies()) {
        deps.add(new UUID[] {dep.childDeviceId(), dep.parentDeviceId()});
      }
    }
    List<TopologyGraph.ManualLink> manual = new ArrayList<>();
    for (ManualLinkRepository.StoredLink l : manualLinks.list()) {
      manual.add(
          new TopologyGraph.ManualLink(
              l.id(), l.aDevice(), l.aBasis(), l.aName(), l.bDevice(), l.bBasis(), l.bName()));
    }
    TopologyGraph.Result result =
        TopologyGraph.build(
            new TopologyGraph.Input(
                graphDevices,
                hidden,
                hiddenInScope,
                interfaces,
                rowsN,
                deps,
                scope.includeUnmanaged(),
                scope.includeDependencies(),
                scope.utilThreshold(),
                manual));
    // Nodes.
    Map<String, Integer> openAlerts = openAlertsByDevice();
    Map<Long, TopologyDtos.Location> locations =
        locations(result.devices().stream().map(TopologyGraph.Device::entityId).toList());
    Map<String, TopologyDtos.Node> nodes = new java.util.LinkedHashMap<>();
    for (TopologyGraph.Device gd : result.devices()) {
      NdmDevice d = inScope.get(gd.id());
      String nodeId = gd.nodeId();
      nodes.put(
          nodeId,
          new TopologyDtos.Node(
              nodeId,
              "device",
              nodeId,
              d.displayName(),
              AddressRules.text(d.address()),
              d.namespace(),
              types.get(d.id()),
              d.inventory().vendor(),
              queries.state(d),
              openAlerts(openAlerts, d),
              teams.getOrDefault(d.id(), List.of()),
              locations.get(d.entityId()),
              NetworkQueries.millis(collected.get(d.id())),
              gd.neighborsStale(),
              null));
    }
    for (TopologyGraph.Unmanaged u : result.unmanaged()) {
      nodes.put(
          u.id(),
          new TopologyDtos.Node(
              u.id(),
              "unmanaged",
              null,
              u.name(),
              u.address(),
              null,
              null,
              null,
              "unknown",
              0,
              List.of(),
              null,
              null,
              false,
              u.chassisId()));
    }
    List<TopologyDtos.Link> links = new ArrayList<>();
    for (TopologyGraph.Link l : result.links()) {
      TopologyGraph.Member first = l.members().get(0);
      links.add(
          new TopologyDtos.Link(
              l.id(),
              end(first.a()),
              end(first.b()),
              l.status().key(),
              l.manual() ? "manual" : l.bothSides() ? "both_sides" : "one_side",
              l.stale(),
              l.members().size(),
              l.membersDown(),
              l.speedBps(),
              l.utilizationPercent(),
              l.protocols(),
              l.manualLinks()));
    }
    List<TopologyDtos.Dependency> dependencies = new ArrayList<>();
    for (String[] d : result.dependencies()) {
      dependencies.add(new TopologyDtos.Dependency(d[0], d[1]));
    }
    TopologyDtos.Graph graph =
        new TopologyDtos.Graph(
            List.copyOf(nodes.values()),
            links,
            dependencies,
            result.hiddenDevices(),
            result.truncated(),
            NetworkQueries.millis(now),
            scope.utilThreshold(),
            null);
    return new Computed(now, graph, result, nodes, rows);
  }

  /** The first end of a link: the interface of a bundle's first member. */
  private static TopologyDtos.End end(TopologyGraph.End e) {
    TopologyGraph.Iface i = e.info();
    return new TopologyDtos.End(
        e.node(),
        e.iface(),
        i == null ? null : i.ifIndex(),
        i == null || i.entityId() == null ? null : EntityIds.format(i.entityId()));
  }

  private Map<String, Integer> openAlertsByDevice() {
    AlertStatusService a = alerts.getIfAvailable();
    Map<String, Integer> out = new HashMap<>();
    if (a == null) {
      return out;
    }
    try {
      for (ActiveAlert alert : a.active()) {
        Map<String, String> g = alert.group();
        String device = g == null ? null : g.get("device");
        if (device == null) {
          continue;
        }
        out.merge(alertKey(g.get("device_namespace"), device), 1, Integer::sum);
      }
    } catch (RuntimeException e) {
      LOG.warn(
          "Reading the active alerts for the topology failed: {}", e.getClass().getSimpleName());
    }
    return out;
  }

  /** The alerts naming the device: with its namespace, or without a namespace label. */
  private static int openAlerts(Map<String, Integer> byKey, NdmDevice d) {
    int n = byKey.getOrDefault(alertKey(d.namespace(), d.displayName()), 0);
    if (d.namespace() != null && !d.namespace().isEmpty()) {
      n += byKey.getOrDefault(alertKey(null, d.displayName()), 0);
    }
    return n;
  }

  private static String alertKey(@Nullable String namespace, String device) {
    return (namespace == null ? "" : namespace) + "\u0000" + device;
  }

  private Map<Long, TopologyDtos.Location> locations(List<Long> entityIds) {
    FacilityRepository f = facility.getIfAvailable();
    Map<Long, TopologyDtos.Location> out = new HashMap<>();
    if (f == null || entityIds.isEmpty()) {
      return out;
    }
    for (Map.Entry<Long, FacilityRepository.Placement> e :
        f.firstPlacements(entityIds).entrySet()) {
      FacilityRepository.Placement p = e.getValue();
      out.put(
          e.getKey(),
          new TopologyDtos.Location(
              p.siteId().toString(),
              p.siteName(),
              p.roomId().toString(),
              p.roomName(),
              p.rackId().toString(),
              p.rackName(),
              p.uStart()));
    }
    return out;
  }
}
