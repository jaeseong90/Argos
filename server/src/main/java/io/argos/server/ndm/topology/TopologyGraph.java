/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.topology;

import io.argos.server.entity.api.EntityIds;
import io.argos.server.ingest.hash.Xxh3;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Builds the topology graph of docs/25 section 2 from the neighbour tables, the interfaces and the
 * dependencies of the devices in scope. A pure function of its input (no I/O, no clock), so the
 * same input gives the same graph:
 *
 * <ul>
 *   <li>A neighbour row of a device in scope is one observation of a physical link. Its remote end
 *       is the matched device (when it is in scope and visible), else an unmanaged node keyed by
 *       the remote chassis id (when unmanaged nodes are on). A matched device the user may not see
 *       drops the observation and is counted as hidden (it never becomes an unmanaged node, which
 *       would name it).
 *   <li>Observations of the same interface pair seen from both devices are one member ({@code
 *       both_sides}); a remote port id that does not name an interface of the remote device is
 *       merged with the remote device's own observation of the same local interface when there is
 *       one, else the member stays {@code one_side}.
 *   <li>Members between the same two nodes form one link (parallel links, LAG members), with the
 *       worst member status, in the order down, high_util, ok, unknown.
 *   <li>At most {@value #MAX_DEVICES} devices, {@value #MAX_UNMANAGED} unmanaged nodes and {@value
 *       #MAX_LINKS} links, cut by name ({@code truncated}).
 * </ul>
 */
public final class TopologyGraph {

  /** Device nodes at most. */
  public static final int MAX_DEVICES = 500;

  /** Unmanaged nodes at most. */
  public static final int MAX_UNMANAGED = 100;

  /** Links at most. */
  public static final int MAX_LINKS = 2000;

  private TopologyGraph() {}

  /** A link or member status, worst first. */
  public enum Status {
    /** A monitored, administratively up end is operationally down. */
    DOWN,
    /** A monitored end's in or out utilisation is at or above the threshold. */
    HIGH_UTIL,
    /** A monitored end without a problem. */
    OK,
    /** No monitored end. */
    UNKNOWN;

    /** The API name. */
    public String key() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  /**
   * A device in scope that the user may see.
   *
   * @param entityId its NETWORK_DEVICE entity
   * @param id its device id
   * @param name its display name
   * @param neighborsStale its neighbour table is older than three topology intervals
   */
  public record Device(long entityId, UUID id, String name, boolean neighborsStale) {

    /** The node id: the unsigned decimal entity id. */
    public String nodeId() {
      return EntityIds.format(entityId);
    }
  }

  /**
   * An interface of a device as the interface tab shows it.
   *
   * @param ifIndex the current ifIndex
   * @param basis the identity basis
   * @param name the display name
   * @param ifName ifName
   * @param ifDescr ifDescr
   * @param entityId the NETWORK_INTERFACE entity when monitored
   * @param monitored whether it is monitored
   * @param status the status key (docs/24 6.4)
   * @param speedBps the speed, bit/s
   * @param utilIn the last in utilisation (percent), null when not fresh
   * @param utilOut the last out utilisation
   */
  public record Iface(
      long ifIndex,
      String basis,
      String name,
      @Nullable String ifName,
      @Nullable String ifDescr,
      @Nullable Long entityId,
      boolean monitored,
      @Nullable String status,
      @Nullable Long speedBps,
      @Nullable Double utilIn,
      @Nullable Double utilOut) {}

  /**
   * One neighbour row.
   *
   * @param deviceId the observing device
   * @param protocol lldp or cdp
   * @param localIfIndex the local interface
   * @param chassisId the remote chassis id
   * @param portId the remote port id
   * @param sysName the remote system name (collected text)
   * @param mgmtAddress the remote management address (text), or null
   * @param matched the Argos device it is, or null
   * @param lastSeen when it was last seen
   */
  public record Neighbor(
      UUID deviceId,
      String protocol,
      long localIfIndex,
      String chassisId,
      String portId,
      @Nullable String sysName,
      @Nullable String mgmtAddress,
      @Nullable UUID matched,
      @Nullable Instant lastSeen) {}

  /**
   * The input.
   *
   * @param devices the visible devices in scope
   * @param hidden the devices the user may not see (any scope)
   * @param hiddenInScope the hidden devices the scope's filters match
   * @param interfaces the interfaces by device
   * @param neighbors the neighbour rows of the devices in scope
   * @param dependencies administrator dependencies: child device, parent device
   * @param includeUnmanaged draw unmanaged neighbours
   * @param includeDependencies draw dependencies
   * @param utilThreshold percent
   */
  public record Input(
      List<Device> devices,
      Set<UUID> hidden,
      Set<UUID> hiddenInScope,
      Map<UUID, List<Iface>> interfaces,
      List<Neighbor> neighbors,
      List<UUID[]> dependencies,
      boolean includeUnmanaged,
      boolean includeDependencies,
      int utilThreshold) {}

  /**
   * An unmanaged node.
   *
   * @param id {@code u:} and 16 hex digits of the chassis id
   * @param name the advertised system name, else the chassis id
   * @param chassisId the chassis id
   * @param address the advertised management address, or null
   */
  public record Unmanaged(String id, String name, String chassisId, @Nullable String address) {}

  /**
   * One end of a member.
   *
   * @param node the node id
   * @param iface the interface name, or the advertised port id
   * @param info the interface of an Argos device, or null (unmanaged or unresolved)
   */
  public record End(String node, @Nullable String iface, @Nullable Iface info) {

    /** Whether the end is a monitored interface of an Argos device. */
    public boolean monitored() {
      return info != null && info.monitored();
    }
  }

  /**
   * One physical link between two interfaces.
   *
   * @param id 16 hex digits of the sorted interface pair
   * @param a the end on the link's first node
   * @param b the end on the link's second node
   * @param status its status
   * @param bothSides both devices report it
   * @param stale every observer's neighbour table is stale
   * @param protocols lldp and/or cdp
   * @param lastSeen the latest neighbour row time
   */
  public record Member(
      String id,
      End a,
      End b,
      Status status,
      boolean bothSides,
      boolean stale,
      List<String> protocols,
      @Nullable Instant lastSeen) {}

  /**
   * A link: the members between two nodes.
   *
   * @param id 16 hex digits of the sorted node pair
   * @param a the first node id (the lower in string order)
   * @param b the second node id
   * @param members the members by the first end's interface
   * @param status the worst member status
   * @param bothSides every member is reported by both devices
   * @param stale every member is stale
   * @param membersDown members whose status is down
   * @param speedBps the highest end speed, or null
   * @param utilizationPercent the highest end utilisation, or null
   * @param protocols lldp and/or cdp
   */
  public record Link(
      String id,
      String a,
      String b,
      List<Member> members,
      Status status,
      boolean bothSides,
      boolean stale,
      int membersDown,
      @Nullable Long speedBps,
      @Nullable Double utilizationPercent,
      List<String> protocols) {}

  /**
   * The graph.
   *
   * @param devices the device nodes by name
   * @param unmanaged the unmanaged nodes by name
   * @param links the links by their node names
   * @param dependencies child node id, parent node id
   * @param hiddenDevices hidden devices of the scope or linked to its devices
   * @param truncated a limit cut nodes or links
   */
  public record Result(
      List<Device> devices,
      List<Unmanaged> unmanaged,
      List<Link> links,
      List<String[]> dependencies,
      int hiddenDevices,
      boolean truncated) {}

  /** The unmanaged node id of a chassis id. */
  public static String unmanagedId(String chassisId) {
    return "u:" + hex(Xxh3.hash64("chassis:" + chassisId));
  }

  /** The id of the link between two nodes. */
  public static String linkId(String nodeA, String nodeB) {
    String lo = nodeA.compareTo(nodeB) <= 0 ? nodeA : nodeB;
    String hi = lo.equals(nodeA) ? nodeB : nodeA;
    return hex(Xxh3.hash64("link:" + lo + "|" + hi));
  }

  static String hex(long v) {
    String h = Long.toHexString(v);
    return "0".repeat(16 - h.length()) + h;
  }

  /** Builds the graph. */
  public static Result build(Input in) {
    boolean truncated = false;
    List<Device> devices = new ArrayList<>(in.devices());
    devices.sort(
        Comparator.comparing((Device d) -> d.name().toLowerCase(Locale.ROOT))
            .thenComparing(Device::nodeId));
    if (devices.size() > MAX_DEVICES) {
      devices = new ArrayList<>(devices.subList(0, MAX_DEVICES));
      truncated = true;
    }
    Map<UUID, Device> byId = new HashMap<>();
    for (Device d : devices) {
      byId.put(d.id(), d);
    }
    Set<UUID> hiddenLinked = new HashSet<>();
    Map<String, Unmanaged> unmanaged = new LinkedHashMap<>();
    // Observations by member key.
    Map<String, Draft> drafts = new LinkedHashMap<>();
    for (Neighbor n : in.neighbors()) {
      Device local = byId.get(n.deviceId());
      if (local == null) {
        continue;
      }
      Iface localIf = byIndex(in.interfaces().get(local.id()), n.localIfIndex());
      End localEnd = end(local.nodeId(), localIf, "ifIndex " + n.localIfIndex());
      String localKey = local.nodeId() + "#" + key(localIf, "idx:" + n.localIfIndex());
      End remoteEnd;
      String remoteKey;
      if (n.matched() != null) {
        if (in.hidden().contains(n.matched())) {
          hiddenLinked.add(n.matched());
          continue;
        }
        Device remote = byId.get(n.matched());
        if (remote == null || remote.id().equals(local.id())) {
          continue;
        }
        Iface remoteIf = byPort(in.interfaces().get(remote.id()), n.portId());
        remoteEnd = end(remote.nodeId(), remoteIf, n.portId());
        remoteKey = remote.nodeId() + "#" + key(remoteIf, "port:" + n.portId());
      } else {
        if (!in.includeUnmanaged()) {
          continue;
        }
        String chassis = n.chassisId() == null ? "" : n.chassisId().strip();
        if (chassis.isEmpty()) {
          chassis = n.sysName() == null ? "" : n.sysName().strip();
        }
        if (chassis.isEmpty()) {
          continue;
        }
        String id = unmanagedId(chassis);
        String name = n.sysName() != null && !n.sysName().isBlank() ? n.sysName().strip() : chassis;
        Unmanaged u = unmanaged.get(id);
        if (u == null || (u.address() == null && n.mgmtAddress() != null)) {
          unmanaged.put(
              id,
              new Unmanaged(
                  id, u == null ? name : u.name(), chassis, firstNonNull(u, n.mgmtAddress())));
        }
        remoteEnd = new End(id, n.portId(), null);
        remoteKey = id + "#port:" + n.portId();
      }
      String memberKey =
          localKey.compareTo(remoteKey) <= 0
              ? localKey + "|" + remoteKey
              : remoteKey + "|" + localKey;
      Draft d = drafts.get(memberKey);
      if (d == null) {
        d = new Draft(memberKey, localKey, localEnd, remoteKey, remoteEnd);
        drafts.put(memberKey, d);
      }
      d.observe(local, n);
    }
    mergeUnresolved(drafts, byId);
    // Unmanaged nodes: cut by name.
    List<Unmanaged> nodesU = new ArrayList<>(unmanaged.values());
    nodesU.sort(
        Comparator.comparing((Unmanaged u) -> u.name().toLowerCase(Locale.ROOT))
            .thenComparing(Unmanaged::id));
    if (nodesU.size() > MAX_UNMANAGED) {
      nodesU = new ArrayList<>(nodesU.subList(0, MAX_UNMANAGED));
      truncated = true;
    }
    Map<String, String> names = new HashMap<>();
    for (Device d : devices) {
      names.put(d.nodeId(), d.name());
    }
    for (Unmanaged u : nodesU) {
      names.put(u.id(), u.name());
    }
    // Members to links.
    Map<String, List<Member>> byPair = new TreeMap<>();
    for (Draft d : drafts.values()) {
      if (!names.containsKey(d.endA.node()) || !names.containsKey(d.endB.node())) {
        continue;
      }
      Member m = d.member(in.utilThreshold());
      String pair = pairKey(m.a().node(), m.b().node());
      byPair.computeIfAbsent(pair, k -> new ArrayList<>()).add(m);
    }
    List<Link> links = new ArrayList<>();
    for (List<Member> members : byPair.values()) {
      links.add(link(members));
    }
    links.sort(
        Comparator.comparing((Link l) -> names.get(l.a()).toLowerCase(Locale.ROOT))
            .thenComparing(l -> names.get(l.b()).toLowerCase(Locale.ROOT))
            .thenComparing(Link::id));
    if (links.size() > MAX_LINKS) {
      links = new ArrayList<>(links.subList(0, MAX_LINKS));
      truncated = true;
    }
    // Dependencies between drawn devices without a link.
    List<String[]> deps = new ArrayList<>();
    if (in.includeDependencies()) {
      Set<String> linked = new HashSet<>();
      for (Link l : links) {
        linked.add(pairKey(l.a(), l.b()));
      }
      Set<String> seen = new HashSet<>();
      for (UUID[] dep : in.dependencies()) {
        UUID child = dep[0];
        UUID parent = dep[1];
        Device c = byId.get(child);
        Device p = byId.get(parent);
        if (c != null && in.hidden().contains(parent)) {
          hiddenLinked.add(parent);
          continue;
        }
        if (p != null && in.hidden().contains(child)) {
          hiddenLinked.add(child);
          continue;
        }
        if (c == null || p == null) {
          continue;
        }
        if (linked.contains(pairKey(c.nodeId(), p.nodeId()))) {
          continue;
        }
        if (seen.add(c.nodeId() + ">" + p.nodeId())) {
          deps.add(new String[] {c.nodeId(), p.nodeId()});
        }
      }
      deps.sort(Comparator.comparing((String[] d) -> d[0]).thenComparing(d -> d[1]));
    }
    Set<UUID> hidden = new HashSet<>(in.hiddenInScope());
    hidden.addAll(hiddenLinked);
    return new Result(devices, nodesU, links, deps, hidden.size(), truncated);
  }

  /**
   * Merges a member whose remote port did not name an interface of the remote Argos device into the
   * remote device's own observation of the same local interface (same two devices, one end the same
   * interface).
   */
  private static void mergeUnresolved(Map<String, Draft> drafts, Map<UUID, Device> byId) {
    Set<String> managedNodes = new HashSet<>();
    for (Device d : byId.values()) {
      managedNodes.add(d.nodeId());
    }
    Map<String, List<Draft>> byEnd = new HashMap<>();
    for (Draft d : drafts.values()) {
      byEnd.computeIfAbsent(d.keyA, k -> new ArrayList<>()).add(d);
      byEnd.computeIfAbsent(d.keyB, k -> new ArrayList<>()).add(d);
    }
    List<String> removed = new ArrayList<>();
    for (Draft d : new ArrayList<>(drafts.values())) {
      // The unresolved end is a port: key on a managed node.
      End resolved;
      String resolvedKey;
      String unresolvedNode;
      if (d.keyB.contains("#port:") && managedNodes.contains(d.endB.node())) {
        resolved = d.endA;
        resolvedKey = d.keyA;
        unresolvedNode = d.endB.node();
      } else if (d.keyA.contains("#port:") && managedNodes.contains(d.endA.node())) {
        resolved = d.endB;
        resolvedKey = d.keyB;
        unresolvedNode = d.endA.node();
      } else {
        continue;
      }
      if (resolvedKey.contains("#port:")) {
        continue;
      }
      Draft target = null;
      for (Draft other : byEnd.getOrDefault(resolvedKey, List.of())) {
        if (other == d || removed.contains(other.key)) {
          continue;
        }
        String otherNode = other.keyA.equals(resolvedKey) ? other.endB.node() : other.endA.node();
        if (otherNode.equals(unresolvedNode)
            && other.observers.containsKey(unresolvedNode)
            && !other.observers.containsKey(resolved.node())) {
          target = other;
          break;
        }
      }
      if (target != null) {
        target.absorb(d);
        removed.add(d.key);
      }
    }
    for (String k : removed) {
      drafts.remove(k);
    }
  }

  private static Link link(List<Member> members) {
    members.sort(
        Comparator.comparingLong(
                (Member m) -> m.a().info() == null ? Long.MAX_VALUE : m.a().info().ifIndex())
            .thenComparing(Member::id));
    Status worst = Status.UNKNOWN;
    boolean both = true;
    boolean stale = true;
    int down = 0;
    Long speed = null;
    Double util = null;
    Set<String> protocols = new TreeSet<>();
    for (Member m : members) {
      if (m.status().compareTo(worst) < 0) {
        worst = m.status();
      }
      both &= m.bothSides();
      stale &= m.stale();
      if (m.status() == Status.DOWN) {
        down++;
      }
      for (End e : List.of(m.a(), m.b())) {
        if (e.info() != null) {
          speed = max(speed, e.info().speedBps());
          if (e.monitored()) {
            util = max(util, e.info().utilIn());
            util = max(util, e.info().utilOut());
          }
        }
      }
      protocols.addAll(m.protocols());
    }
    Member first = members.get(0);
    String a = first.a().node();
    String b = first.b().node();
    return new Link(
        linkId(a, b),
        a,
        b,
        List.copyOf(members),
        worst,
        both,
        stale,
        down,
        speed,
        util,
        List.copyOf(protocols));
  }

  /** The status of a member from its ends (docs/25 2.1, in priority order). */
  static Status status(End a, End b, int threshold) {
    boolean watched = false;
    boolean high = false;
    for (End e : List.of(a, b)) {
      if (!e.monitored()) {
        continue;
      }
      watched = true;
      if ("down".equals(e.info().status())) {
        return Status.DOWN;
      }
      Double in = e.info().utilIn();
      Double out = e.info().utilOut();
      if ((in != null && in >= threshold) || (out != null && out >= threshold)) {
        high = true;
      }
    }
    if (high) {
      return Status.HIGH_UTIL;
    }
    return watched ? Status.OK : Status.UNKNOWN;
  }

  private static String pairKey(String a, String b) {
    return a.compareTo(b) <= 0 ? a + "|" + b : b + "|" + a;
  }

  private static @Nullable Long max(@Nullable Long a, @Nullable Long b) {
    if (a == null) {
      return b;
    }
    return b == null ? a : Long.valueOf(Math.max(a, b));
  }

  private static @Nullable Double max(@Nullable Double a, @Nullable Double b) {
    if (a == null) {
      return b;
    }
    return b == null ? a : Double.valueOf(Math.max(a, b));
  }

  private static @Nullable String firstNonNull(@Nullable Unmanaged u, @Nullable String address) {
    if (u != null && u.address() != null) {
      return u.address();
    }
    return address;
  }

  private static End end(String node, @Nullable Iface iface, String fallbackName) {
    return new End(node, iface == null ? fallbackName : iface.name(), iface);
  }

  private static String key(@Nullable Iface iface, String fallback) {
    return iface == null ? fallback : iface.basis();
  }

  private static @Nullable Iface byIndex(@Nullable Collection<Iface> ifs, long ifIndex) {
    if (ifs == null) {
      return null;
    }
    for (Iface i : ifs) {
      if (i.ifIndex() == ifIndex) {
        return i;
      }
    }
    return null;
  }

  /** The interface a remote port id names: its ifName, else its ifDescr. */
  private static @Nullable Iface byPort(@Nullable Collection<Iface> ifs, String portId) {
    if (ifs == null || portId == null || portId.isEmpty()) {
      return null;
    }
    for (Iface i : ifs) {
      if (portId.equals(i.ifName())) {
        return i;
      }
    }
    for (Iface i : ifs) {
      if (portId.equals(i.ifDescr())) {
        return i;
      }
    }
    return null;
  }

  /** The observations of one member while it is built. */
  private static final class Draft {
    final String key;
    final String keyA;
    final String keyB;
    End endA;
    End endB;
    final Map<String, Boolean> observers = new LinkedHashMap<>();
    final Set<String> protocols = new TreeSet<>();
    @Nullable Instant lastSeen;

    Draft(String key, String localKey, End localEnd, String remoteKey, End remoteEnd) {
      this.key = key;
      if (localKey.compareTo(remoteKey) <= 0) {
        keyA = localKey;
        endA = localEnd;
        keyB = remoteKey;
        endB = remoteEnd;
      } else {
        keyA = remoteKey;
        endA = remoteEnd;
        keyB = localKey;
        endB = localEnd;
      }
    }

    void observe(Device observer, Neighbor n) {
      observers.merge(observer.nodeId(), observer.neighborsStale(), (x, y) -> x && y);
      protocols.add(n.protocol());
      if (n.lastSeen() != null && (lastSeen == null || n.lastSeen().isAfter(lastSeen))) {
        lastSeen = n.lastSeen();
      }
    }

    void absorb(Draft other) {
      other.observers.forEach((k, v) -> observers.merge(k, v, (x, y) -> x && y));
      protocols.addAll(other.protocols);
      if (other.lastSeen != null && (lastSeen == null || other.lastSeen.isAfter(lastSeen))) {
        lastSeen = other.lastSeen;
      }
    }

    Member member(int threshold) {
      // Orient by node id so a link's members share its a and b.
      End a = endA;
      End b = endB;
      if (a.node().compareTo(b.node()) > 0) {
        End t = a;
        a = b;
        b = t;
      }
      boolean stale = !observers.isEmpty();
      for (Boolean s : observers.values()) {
        stale &= s;
      }
      boolean both = observers.containsKey(a.node()) && observers.containsKey(b.node());
      return new Member(
          hex(Xxh3.hash64("member:" + key)),
          a,
          b,
          status(a, b, threshold),
          both,
          stale,
          List.copyOf(protocols),
          lastSeen);
    }
  }
}
