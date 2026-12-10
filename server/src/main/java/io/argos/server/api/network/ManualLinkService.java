/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.network;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.audit.AuditResult;
import io.argos.server.audit.AuditService;
import io.argos.server.audit.Target;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.ndm.device.NdmDevice;
import io.argos.server.ndm.inventory.InterfaceRecord;
import io.argos.server.ndm.inventory.NeighborRecord;
import io.argos.server.ndm.topology.TopologyGraph;
import io.argos.server.storage.postgres.ndm.ManualLinkRepository;
import io.argos.server.storage.postgres.ndm.ManualLinkRepository.StoredLink;
import io.argos.server.storage.postgres.ndm.NdmDeviceRepository;
import io.argos.server.storage.postgres.ndm.NdmInventoryRepository;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/**
 * Manual links (docs/26 sections 3.3 and 3.4, ADR-0011 C-327): links an operator draws between two
 * network devices that LLDP and CDP do not report (a device without LLDP, a media converter, a
 * provider circuit), optionally on one interface of each end. At most {@value #MAX_LINKS}; one per
 * pair of devices and interfaces (409 {@code already_exists}); optimistic locking by {@code
 * version}; audit {@code TOPOLOGY_MAP_CHANGED} with the target type {@code manual_link} (SEC-133).
 * A link with an end the reader may not see is not listed (only counted in {@code hidden_links}),
 * cannot be read, changed or deleted (404), and a device the reader may not see cannot be an end
 * (400 {@code entity_not_found}, as for an unknown device: SEC-135).
 */
@Service
public class ManualLinkService {

  /** Manual links at most. */
  static final int MAX_LINKS = 5000;

  /** The utilisation threshold of the status of a manual link (the graph's default). */
  static final int UTIL_THRESHOLD = 80;

  private final ManualLinkRepository repository;
  private final NdmDeviceRepository devices;
  private final NdmInventoryRepository inventory;
  private final NetworkQueries queries;
  private final TopologyService topology;
  private final TopologyImpactService impact;
  private final AuditService audit;
  private final Clock clock;

  public ManualLinkService(
      ManualLinkRepository repository,
      NdmDeviceRepository devices,
      NdmInventoryRepository inventory,
      NetworkQueries queries,
      TopologyService topology,
      TopologyImpactService impact,
      AuditService audit,
      Clock clock) {
    this.repository = repository;
    this.devices = devices;
    this.inventory = inventory;
    this.queries = queries;
    this.topology = topology;
    this.impact = impact;
    this.audit = audit;
    this.clock = clock;
  }

  /** The links the reader may see, of one device when {@code device} is given. */
  TopologyDtos.ManualLinks list(ArgosPrincipal p, @Nullable Long device) {
    Map<UUID, NdmDevice> byId = new HashMap<>();
    for (NdmDevice d : devices.list()) {
      byId.put(d.id(), d);
    }
    UUID only = null;
    if (device != null) {
      NdmDevice d = visibleDevice(p, device);
      if (d == null) {
        throw new ApiException(ErrorCode.NOT_FOUND);
      }
      only = d.id();
    }
    List<StoredLink> all = repository.list();
    Set<Long> ends = new HashSet<>();
    for (StoredLink l : all) {
      NdmDevice a = byId.get(l.aDevice());
      NdmDevice b = byId.get(l.bDevice());
      if (a != null) {
        ends.add(a.entityId());
      }
      if (b != null) {
        ends.add(b.entityId());
      }
    }
    Set<Long> visible = queries.visibleIds(p, ends);
    List<StoredLink> shown = new ArrayList<>();
    int hidden = 0;
    for (StoredLink l : all) {
      if (only != null && !only.equals(l.aDevice()) && !only.equals(l.bDevice())) {
        continue;
      }
      NdmDevice a = byId.get(l.aDevice());
      NdmDevice b = byId.get(l.bDevice());
      if (a == null
          || b == null
          || !visible.contains(a.entityId())
          || !visible.contains(b.entityId())) {
        hidden++;
        continue;
      }
      shown.add(l);
    }
    return new TopologyDtos.ManualLinks(views(shown, byId), hidden);
  }

  /** Draws a link. */
  TopologyDtos.ManualLink create(TopologyRequests.LinkDraft d, ArgosPrincipal p, Actor actor) {
    Resolved r = resolve(d, p);
    UUID id = UUID.randomUUID();
    StoredLink draft =
        new StoredLink(
            id,
            r.a().id(),
            r.aBasis(),
            r.aName(),
            r.b().id(),
            r.bBasis(),
            r.bName(),
            d.description(),
            1,
            clock.instant(),
            null,
            clock.instant(),
            null);
    repository.inTransaction(
        () -> {
          repository.lock();
          if (repository.count() >= MAX_LINKS) {
            throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "At most 5,000 manual links")
                .detail("manual_links", "too_many");
          }
          checkDuplicate(draft, null);
          repository.insert(draft, p.userId(), clock.instant());
          return null;
        });
    changed();
    StoredLink now = stored(id);
    audit.record(
        AuditEvent.TOPOLOGY_MAP_CHANGED,
        actor,
        target(now, r.a(), r.b()),
        AuditResult.success("created"),
        null,
        fields(now, r.a(), r.b()));
    return one(now);
  }

  /** Replaces a link. */
  TopologyDtos.ManualLink update(
      UUID id, TopologyRequests.LinkDraft d, ArgosPrincipal p, Actor actor) {
    StoredLink old = visibleLink(p, id);
    Map<UUID, NdmDevice> before = devicesOf(old);
    Resolved r = resolve(d, p);
    StoredLink next =
        new StoredLink(
            id,
            r.a().id(),
            r.aBasis(),
            r.aName(),
            r.b().id(),
            r.bBasis(),
            r.bName(),
            d.description(),
            old.version(),
            old.createdAt(),
            old.createdBy(),
            clock.instant(),
            null);
    boolean same =
        old.aDevice().equals(next.aDevice())
            && old.bDevice().equals(next.bDevice())
            && Objects.equals(old.aBasis(), next.aBasis())
            && Objects.equals(old.bBasis(), next.bBasis())
            && Objects.equals(old.description(), next.description());
    Integer version = d.version();
    if (version == null || version != old.version()) {
      throw new ApiException(ErrorCode.VERSION_CONFLICT);
    }
    if (same) {
      return one(old);
    }
    boolean changed =
        repository.inTransaction(
            () -> {
              repository.lock();
              checkDuplicate(next, id);
              return repository.update(next, version, p.userId(), clock.instant());
            });
    if (!changed) {
      throw conflictOrGone(id);
    }
    changed();
    StoredLink now = stored(id);
    audit.record(
        AuditEvent.TOPOLOGY_MAP_CHANGED,
        actor,
        target(now, r.a(), r.b()),
        AuditResult.success("updated"),
        fields(old, before.get(old.aDevice()), before.get(old.bDevice())),
        fields(now, r.a(), r.b()));
    return one(now);
  }

  /** Deletes a link. */
  void delete(UUID id, int version, ArgosPrincipal p, Actor actor) {
    StoredLink old = visibleLink(p, id);
    if (old.version() != version) {
      throw new ApiException(ErrorCode.VERSION_CONFLICT);
    }
    Map<UUID, NdmDevice> ends = devicesOf(old);
    if (!repository.delete(id, version)) {
      throw conflictOrGone(id);
    }
    changed();
    audit.record(
        AuditEvent.TOPOLOGY_MAP_CHANGED,
        actor,
        target(old, ends.get(old.aDevice()), ends.get(old.bDevice())),
        AuditResult.success("deleted"),
        fields(old, ends.get(old.aDevice()), ends.get(old.bDevice())),
        null);
  }

  // --- helpers ---

  /**
   * The two ends of a request.
   *
   * @param a the first device
   * @param aBasis the identity basis of its interface, or null
   * @param aName the interface name, or null
   * @param b the second device
   * @param bBasis the identity basis of its interface, or null
   * @param bName the interface name, or null
   */
  private record Resolved(
      NdmDevice a,
      @Nullable String aBasis,
      @Nullable String aName,
      NdmDevice b,
      @Nullable String bBasis,
      @Nullable String bName) {}

  private Resolved resolve(TopologyRequests.LinkDraft d, ArgosPrincipal p) {
    NdmDevice a = visibleDevice(p, d.aDevice());
    NdmDevice b = visibleDevice(p, d.bDevice());
    ApiException e = null;
    if (a == null) {
      e = new ApiException(ErrorCode.INVALID_REQUEST).detail("a_device", "entity_not_found");
    }
    if (b == null) {
      e =
          (e == null ? new ApiException(ErrorCode.INVALID_REQUEST) : e)
              .detail("b_device", "entity_not_found");
    }
    if (e != null) {
      throw e;
    }
    InterfaceRecord ia = null;
    InterfaceRecord ib = null;
    if (d.aIfIndex() != null || d.bIfIndex() != null) {
      Map<UUID, List<InterfaceRecord>> ifs = inventory.interfacesOf(List.of(a.id(), b.id()));
      if (d.aIfIndex() != null) {
        ia = byIndex(ifs.get(a.id()), d.aIfIndex());
        if (ia == null) {
          e =
              new ApiException(ErrorCode.INVALID_REQUEST)
                  .detail("a_if_index", "interface_not_found");
        }
      }
      if (d.bIfIndex() != null) {
        ib = byIndex(ifs.get(b.id()), d.bIfIndex());
        if (ib == null) {
          e =
              (e == null ? new ApiException(ErrorCode.INVALID_REQUEST) : e)
                  .detail("b_if_index", "interface_not_found");
        }
      }
      if (e != null) {
        throw e;
      }
    }
    return new Resolved(
        a,
        ia == null ? null : ia.basis(),
        ia == null ? null : ia.displayName(),
        b,
        ib == null ? null : ib.basis(),
        ib == null ? null : ib.displayName());
  }

  private static @Nullable InterfaceRecord byIndex(@Nullable List<InterfaceRecord> ifs, long idx) {
    if (ifs == null) {
      return null;
    }
    for (InterfaceRecord r : ifs) {
      if (r.ifIndex() == idx) {
        return r;
      }
    }
    return null;
  }

  /** The device of an entity id when the reader may see it. */
  private @Nullable NdmDevice visibleDevice(ArgosPrincipal p, long entityId) {
    NdmDevice d = devices.findByEntity(entityId).orElse(null);
    if (d == null || !queries.visibleIds(p, List.of(entityId)).contains(entityId)) {
      return null;
    }
    return d;
  }

  /** A stored link both of whose ends the reader may see; 404 otherwise. */
  private StoredLink visibleLink(ArgosPrincipal p, UUID id) {
    StoredLink l = repository.find(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
    Map<UUID, NdmDevice> ends = devicesOf(l);
    NdmDevice a = ends.get(l.aDevice());
    NdmDevice b = ends.get(l.bDevice());
    if (a == null || b == null) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    Set<Long> visible = queries.visibleIds(p, List.of(a.entityId(), b.entityId()));
    if (!visible.contains(a.entityId()) || !visible.contains(b.entityId())) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    return l;
  }

  private Map<UUID, NdmDevice> devicesOf(StoredLink l) {
    Map<UUID, NdmDevice> out = new HashMap<>();
    devices.find(l.aDevice()).ifPresent(d -> out.put(d.id(), d));
    devices.find(l.bDevice()).ifPresent(d -> out.put(d.id(), d));
    return out;
  }

  /** 409 already_exists when another link joins the same devices on the same interfaces. */
  private void checkDuplicate(StoredLink l, @Nullable UUID self) {
    for (StoredLink o : repository.list()) {
      if (o.id().equals(self)) {
        continue;
      }
      boolean same =
          (o.aDevice().equals(l.aDevice())
                  && o.bDevice().equals(l.bDevice())
                  && Objects.equals(o.aBasis(), l.aBasis())
                  && Objects.equals(o.bBasis(), l.bBasis()))
              || (o.aDevice().equals(l.bDevice())
                  && o.bDevice().equals(l.aDevice())
                  && Objects.equals(o.aBasis(), l.bBasis())
                  && Objects.equals(o.bBasis(), l.aBasis()));
      if (same) {
        throw new ApiException(ErrorCode.ALREADY_EXISTS).detail("a_device", "duplicate");
      }
    }
  }

  private StoredLink stored(UUID id) {
    return repository.find(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
  }

  private ApiException conflictOrGone(UUID id) {
    if (repository.find(id).isEmpty()) {
      return new ApiException(ErrorCode.NOT_FOUND);
    }
    return new ApiException(ErrorCode.VERSION_CONFLICT);
  }

  /** A write changed the network the graph and the impact read. */
  private void changed() {
    topology.invalidate();
    impact.invalidate();
  }

  private TopologyDtos.ManualLink one(StoredLink l) {
    Map<UUID, NdmDevice> byId = devicesOf(l);
    return views(List.of(l), byId).get(0);
  }

  /** The API view of links whose two devices are known: interface state, status, observed. */
  private List<TopologyDtos.ManualLink> views(List<StoredLink> links, Map<UUID, NdmDevice> byId) {
    if (links.isEmpty()) {
      return List.of();
    }
    Set<UUID> ids = new HashSet<>();
    for (StoredLink l : links) {
      ids.add(l.aDevice());
      ids.add(l.bDevice());
    }
    Map<UUID, List<InterfaceRecord>> ifs = inventory.interfacesOf(ids);
    Map<UUID, List<NeighborRecord>> neighbours = inventory.neighborsOf(ids);
    Map<UUID, List<TopologyGraph.Iface>> interfaces = new HashMap<>();
    Map<String, NetworkDtos.InterfaceRow> rows = new HashMap<>();
    for (UUID id : ids) {
      NdmDevice d = byId.get(id);
      if (d == null) {
        continue;
      }
      List<TopologyGraph.Iface> list = new ArrayList<>();
      for (InterfaceRecord r : ifs.getOrDefault(id, List.of())) {
        NetworkDtos.InterfaceRow row = queries.interfaceRow(d, r);
        rows.put(id + "#" + r.basis(), row);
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
      interfaces.put(id, list);
    }
    Map<UUID, List<TopologyGraph.Neighbor>> rowsN = new HashMap<>();
    for (UUID id : ids) {
      List<TopologyGraph.Neighbor> list = new ArrayList<>();
      for (NeighborRecord n : neighbours.getOrDefault(id, List.of())) {
        list.add(
            new TopologyGraph.Neighbor(
                id,
                n.protocol(),
                n.localIfIndex(),
                n.remoteChassisId(),
                n.remotePortId(),
                n.remoteSysName(),
                null,
                n.matchedDeviceId(),
                n.lastSeen()));
      }
      rowsN.put(id, list);
    }
    List<TopologyDtos.ManualLink> out = new ArrayList<>();
    for (StoredLink l : links) {
      NdmDevice a = byId.get(l.aDevice());
      NdmDevice b = byId.get(l.bDevice());
      if (a == null || b == null) {
        continue;
      }
      TopologyGraph.Iface ia = byBasis(interfaces.get(a.id()), l.aBasis());
      TopologyGraph.Iface ib = byBasis(interfaces.get(b.id()), l.bBasis());
      String nodeA = EntityIds.format(a.entityId());
      String nodeB = EntityIds.format(b.entityId());
      TopologyGraph.Status status =
          TopologyGraph.status(
              new TopologyGraph.End(nodeA, ia == null ? l.aName() : ia.name(), ia),
              new TopologyGraph.End(nodeB, ib == null ? l.bName() : ib.name(), ib),
              UTIL_THRESHOLD);
      boolean observed =
          TopologyGraph.observed(
              new TopologyGraph.ManualLink(
                  l.id(), a.id(), l.aBasis(), l.aName(), b.id(), l.bBasis(), l.bName()),
              rowsN.getOrDefault(a.id(), List.of()),
              rowsN.getOrDefault(b.id(), List.of()),
              interfaces);
      out.add(
          new TopologyDtos.ManualLink(
              l.id().toString(),
              end(a, l.aBasis(), l.aName(), ia, rows),
              end(b, l.bBasis(), l.bName(), ib, rows),
              l.description(),
              status.key(),
              observed,
              TopologyGraph.linkId(nodeA, nodeB),
              l.version(),
              l.createdAt(),
              l.createdBy(),
              l.updatedAt(),
              l.updatedBy()));
    }
    return out;
  }

  private static TopologyDtos.ManualLinkEnd end(
      NdmDevice d,
      @Nullable String basis,
      @Nullable String name,
      TopologyGraph.@Nullable Iface i,
      Map<String, NetworkDtos.InterfaceRow> rows) {
    if (basis == null) {
      return new TopologyDtos.ManualLinkEnd(
          EntityIds.format(d.entityId()), d.displayName(), null, null, null, null);
    }
    NetworkDtos.InterfaceRow row = i == null ? null : rows.get(d.id() + "#" + basis);
    return new TopologyDtos.ManualLinkEnd(
        EntityIds.format(d.entityId()),
        d.displayName(),
        i != null ? i.name() : name,
        i == null ? null : i.ifIndex(),
        i == null || !i.monitored() || i.entityId() == null ? null : EntityIds.format(i.entityId()),
        i == null || !i.monitored() || row == null ? null : row.status());
  }

  private static TopologyGraph.@Nullable Iface byBasis(
      @Nullable List<TopologyGraph.Iface> ifs, @Nullable String basis) {
    if (ifs == null || basis == null) {
      return null;
    }
    for (TopologyGraph.Iface i : ifs) {
      if (basis.equals(i.basis())) {
        return i;
      }
    }
    return null;
  }

  private static Target target(StoredLink l, @Nullable NdmDevice a, @Nullable NdmDevice b) {
    return new Target("manual_link", l.id().toString(), label(l, a, b));
  }

  /** "device-a[:if] - device-b[:if]" (operator-given names, no secret). */
  private static String label(StoredLink l, @Nullable NdmDevice a, @Nullable NdmDevice b) {
    String left = (a == null ? "?" : a.displayName()) + (l.aName() == null ? "" : ":" + l.aName());
    String right = (b == null ? "?" : b.displayName()) + (l.bName() == null ? "" : ":" + l.bName());
    String s = left + " - " + right;
    return s.length() > 200 ? s.substring(0, 200) : s;
  }

  private static Map<String, Object> fields(
      StoredLink l, @Nullable NdmDevice a, @Nullable NdmDevice b) {
    Map<String, Object> f = new LinkedHashMap<>();
    f.put("a_device", a == null ? null : EntityIds.format(a.entityId()));
    f.put("a_interface", l.aName());
    f.put("b_device", b == null ? null : EntityIds.format(b.entityId()));
    f.put("b_interface", l.bName());
    f.put("description", l.description());
    return f;
  }
}
