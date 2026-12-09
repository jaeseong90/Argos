/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.facility;

import io.argos.server.api.apps.InstanceStates;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.network.NetworkStatusSource;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.Role;
import io.argos.server.entity.api.EntityAccess;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityView;
import io.argos.server.entity.api.RelationKind;
import io.argos.server.facility.FacilityRules;
import io.argos.server.facility.FacilityRules.Status;
import io.argos.server.integrations.IntegrationTarget;
import io.argos.server.integrations.embedded.IntegrationTargetService;
import io.argos.server.integrations.runner.TargetHealth;
import io.argos.server.integrations.spi.ItemStatus;
import io.argos.server.metricstore.api.Aggregation;
import io.argos.server.metricstore.api.MetricQuery;
import io.argos.server.metricstore.api.MetricQueryResult;
import io.argos.server.metricstore.api.MetricQueryService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * The status and key figures of the entities a rack holds and the status grid shows (docs/25
 * sections 3.2 and 4.1), one rule for both:
 *
 * <ul>
 *   <li>network_device: down when down; warning when unresponsive or up with an active alert; ok
 *       when up; unknown otherwise (disabled, not polled yet, the device is gone).
 *   <li>host: from the agent instances running on it: down when all are DOWN; warning when one is
 *       DOWN, STALE, BUSY or WARN; ok when all are UP; unknown without an instance.
 *   <li>database: from its collection targets: down when a target cannot connect (backoff) or is
 *       critical; warning when a target warns; ok when every target is connected and ok; unknown
 *       otherwise (no target: not monitored).
 * </ul>
 *
 * Key figures come from the runner (devices), the metric store (host CPU, memory and disk,
 * temperature sensors, database sessions; the last {@value #METRICS_MINUTES} minutes) and the
 * instance and target states. A figure without a source is null.
 */
@Service
public class EntityStatusService {

  /** Tiles of the status grid at most. */
  static final int MAX_TILES = 500;

  /** The entity kinds of the facility views and the status grid. */
  static final Set<String> KINDS = Set.of("network_device", "host", "database");

  /** The window of the metric store figures. */
  static final int METRICS_MINUTES = 10;

  private static final Logger LOG = LoggerFactory.getLogger(EntityStatusService.class);

  private final ObjectProvider<EntityRegistry> registry;
  private final ObjectProvider<EntityAccess> access;
  private final NetworkStatusSource network;
  private final ObjectProvider<InstanceStates> instances;
  private final ObjectProvider<IntegrationTargetService> targets;
  private final ObjectProvider<MetricQueryService> metricQueries;
  private final Clock clock;

  public EntityStatusService(
      ObjectProvider<EntityRegistry> registry,
      ObjectProvider<EntityAccess> access,
      NetworkStatusSource network,
      ObjectProvider<InstanceStates> instances,
      ObjectProvider<IntegrationTargetService> targets,
      ObjectProvider<MetricQueryService> metricQueries,
      Clock clock) {
    this.registry = registry;
    this.access = access;
    this.network = network;
    this.instances = instances;
    this.targets = targets;
    this.metricQueries = metricQueries;
    this.clock = clock;
  }

  /**
   * What one entity shows.
   *
   * @param id the entity
   * @param kind network_device, host or database
   * @param name its name
   * @param address the management address of a device, or null
   * @param deviceType the device type of a device, or null
   * @param deviceState the state of a device, or null
   * @param status its status
   * @param namespace the namespace of a device, or null
   * @param teams team names
   * @param tags its tags
   * @param openAlerts active alerts naming a device, or null
   * @param cpuPercent the CPU of a device, or null
   * @param memoryPercent the memory of a device, or null
   * @param interfacesUp interfaces up of a device, or null
   * @param interfacesTotal interfaces of a device, or null
   * @param instances agent instances on a host, or null
   * @param collectionStatus the collection status of a database, or null
   * @param dbInstance the {@code db_instance} tag of a database, or null
   * @param hostTag the {@code host} tag of a host, or null
   */
  record Info(
      long id,
      String kind,
      String name,
      @Nullable String address,
      @Nullable String deviceType,
      @Nullable String deviceState,
      Status status,
      @Nullable String namespace,
      List<String> teams,
      Map<String, String> tags,
      @Nullable Integer openAlerts,
      @Nullable Double cpuPercent,
      @Nullable Double memoryPercent,
      @Nullable Integer interfacesUp,
      @Nullable Integer interfacesTotal,
      @Nullable Integer instances,
      @Nullable String collectionStatus,
      @Nullable String dbInstance,
      @Nullable String hostTag) {

    FacilityDtos.EntityRef ref() {
      return new FacilityDtos.EntityRef(
          EntityIds.format(id), kind, name, address, deviceType, deviceState);
    }
  }

  /** The status grid filter. */
  record GridFilter(
      String kind,
      List<String> teams,
      List<String> namespaces,
      List<String> types,
      List<String> tags) {

    static GridFilter of(
        String kind,
        @Nullable List<String> teams,
        @Nullable List<String> namespaces,
        @Nullable List<String> types,
        @Nullable List<String> tags) {
      return new GridFilter(kind, clean(teams), clean(namespaces), clean(types), clean(tags));
    }

    private static List<String> clean(@Nullable List<String> values) {
      if (values == null) {
        return List.of();
      }
      List<String> out = new ArrayList<>();
      for (String v : values) {
        if (v != null && !v.isBlank()) {
          String s = v.strip();
          if (s.length() > 160 || FacilityRules.control(s, false)) {
            throw new ApiException(ErrorCode.INVALID_REQUEST).detail("filter", "invalid_value");
          }
          out.add(s);
        }
      }
      if (out.size() > 50) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail("filter", "too_many");
      }
      return out;
    }
  }

  // --- visibility ---

  /** The entities of {@code ids} the principal may see. */
  Set<Long> visible(ArgosPrincipal principal, Collection<Long> ids) {
    if (ids.isEmpty()) {
      return Set.of();
    }
    EntityAccess a = access.getIfAvailable();
    if (a == null) {
      return principal.hasRole(Role.ADMIN) ? Set.copyOf(ids) : Set.of();
    }
    Set<Long> v = a.visible(principal, ids);
    return v == null ? Set.of() : v;
  }

  /** The kind of an entity, or null (unknown entity). */
  @Nullable EntityView view(long entityId) {
    EntityRegistry r = registry.getIfAvailable();
    return r == null ? null : r.find(entityId).orElse(null);
  }

  /** The network devices, hosts and databases the principal may see (the CSV import). */
  Map<Long, Info> mountable(ArgosPrincipal principal) {
    EntityRegistry r = registry.getIfAvailable();
    if (r == null) {
      return Map.of();
    }
    Set<Long> ids = new java.util.HashSet<>();
    for (EntityKind k : List.of(EntityKind.NETWORK_DEVICE, EntityKind.HOST, EntityKind.DATABASE)) {
      Set<Long> m = r.matching(k, Map.of());
      if (m != null) {
        ids.addAll(m);
      }
    }
    return describe(visible(principal, ids));
  }

  // --- statuses ---

  /**
   * What the entities show (no visibility check: pass visible ids). Entities of another kind or
   * unknown to the catalogue are absent.
   */
  Map<Long, Info> describe(Collection<Long> ids) {
    Map<Long, Info> out = new HashMap<>();
    EntityRegistry r = registry.getIfAvailable();
    if (r == null || ids.isEmpty()) {
      return out;
    }
    Map<Long, EntityView> views = r.findAll(ids);
    if (views == null) {
      return out;
    }
    List<Long> deviceIds = new ArrayList<>();
    List<EntityView> hosts = new ArrayList<>();
    List<EntityView> databases = new ArrayList<>();
    for (EntityView v : views.values()) {
      switch (v.kind()) {
        case NETWORK_DEVICE -> deviceIds.add(v.id());
        case HOST -> hosts.add(v);
        case DATABASE -> databases.add(v);
        default -> {}
      }
    }
    Map<Long, NetworkStatusSource.Device> devices = network.devices(deviceIds);
    for (long id : deviceIds) {
      EntityView v = views.get(id);
      NetworkStatusSource.Device d = devices.get(id);
      if (d == null) {
        out.put(
            id,
            new Info(
                id,
                "network_device",
                v.name(),
                null,
                null,
                null,
                Status.UNKNOWN,
                null,
                teams(v),
                tags(v),
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null));
        continue;
      }
      out.put(
          id,
          new Info(
              id,
              "network_device",
              d.name(),
              d.address(),
              d.deviceType(),
              d.state(),
              deviceStatus(d.state(), d.openAlerts()),
              d.namespace(),
              d.teams(),
              d.tags(),
              d.openAlerts(),
              d.cpuPercent(),
              d.memoryPercent(),
              d.interfacesUp(),
              d.interfacesTotal(),
              null,
              null,
              null,
              null));
    }
    if (!hosts.isEmpty()) {
      describeHosts(r, hosts, out);
    }
    if (!databases.isEmpty()) {
      describeDatabases(databases, out);
    }
    return out;
  }

  /** The status of a network device (class comment). */
  static Status deviceStatus(String state, int openAlerts) {
    return switch (state) {
      case "down" -> Status.DOWN;
      case "unresponsive" -> Status.WARNING;
      case "up" -> openAlerts > 0 ? Status.WARNING : Status.OK;
      default -> Status.UNKNOWN;
    };
  }

  /** The status of a host from its instance states (class comment). */
  static Status hostStatus(List<String> states) {
    if (states.isEmpty()) {
      return Status.UNKNOWN;
    }
    int down = 0;
    int up = 0;
    for (String s : states) {
      if (InstanceStates.DOWN.equals(s)) {
        down++;
      } else if (InstanceStates.UP.equals(s)) {
        up++;
      }
    }
    if (down == states.size()) {
      return Status.DOWN;
    }
    return up == states.size() ? Status.OK : Status.WARNING;
  }

  /** The status of a database from its targets' health (class comment). */
  static Status databaseStatus(List<TargetHealth> health) {
    if (health.isEmpty()) {
      return Status.UNKNOWN;
    }
    boolean warning = false;
    boolean allOk = true;
    for (TargetHealth h : health) {
      if (h == null) {
        allOk = false;
        continue;
      }
      if (h.state() == TargetHealth.State.BACKOFF || h.overall() == ItemStatus.CRITICAL) {
        return Status.DOWN;
      }
      if (h.overall() == ItemStatus.WARNING) {
        warning = true;
      }
      if (h.state() != TargetHealth.State.CONNECTED || h.overall() != ItemStatus.OK) {
        allOk = false;
      }
    }
    if (warning) {
      return Status.WARNING;
    }
    return allOk ? Status.OK : Status.UNKNOWN;
  }

  private void describeHosts(EntityRegistry r, List<EntityView> hosts, Map<Long, Info> out) {
    Map<Long, List<Long>> instancesOf = new HashMap<>();
    List<Long> all = new ArrayList<>();
    for (EntityView h : hosts) {
      List<Long> ids = new ArrayList<>();
      for (EntityRegistry.Relation rel : r.relations(h.id())) {
        if (rel.relation() == RelationKind.RUNS_ON && rel.toId() == h.id()) {
          ids.add(rel.fromId());
        }
      }
      instancesOf.put(h.id(), ids);
      all.addAll(ids);
    }
    Map<Long, EntityView> instanceViews = all.isEmpty() ? Map.of() : r.findAll(all);
    InstanceStates states = instances.getIfAvailable();
    for (EntityView h : hosts) {
      List<String> s = new ArrayList<>();
      for (long id : instancesOf.getOrDefault(h.id(), List.of())) {
        EntityView iv = instanceViews == null ? null : instanceViews.get(id);
        if (iv != null && iv.kind() == EntityKind.INSTANCE && iv.instanceId() != null) {
          s.add(states == null ? InstanceStates.DOWN : states.state(iv.instanceId()));
        }
      }
      Map<String, String> tags = tags(h);
      out.put(
          h.id(),
          new Info(
              h.id(),
              "host",
              h.name(),
              null,
              null,
              null,
              hostStatus(s),
              null,
              teams(h),
              tags,
              null,
              null,
              null,
              null,
              null,
              s.size(),
              null,
              null,
              tags.getOrDefault("host", h.identityKey())));
    }
  }

  private void describeDatabases(List<EntityView> databases, Map<Long, Info> out) {
    Map<Long, List<TargetHealth>> byEntity = new HashMap<>();
    IntegrationTargetService t = targets.getIfAvailable();
    if (t != null) {
      try {
        for (IntegrationTargetService.View v : t.list()) {
          IntegrationTarget target = v.target();
          byEntity
              .computeIfAbsent(target.spec().entityId(), k -> new ArrayList<>())
              .add(v.health());
          Long cluster = target.placement().clusterEntityId(target.spec().vendor());
          if (cluster != null) {
            byEntity.computeIfAbsent(cluster, k -> new ArrayList<>()).add(v.health());
          }
        }
      } catch (RuntimeException e) {
        LOG.warn("Reading the database targets failed: {}", e.getClass().getSimpleName());
      }
    }
    for (EntityView d : databases) {
      List<TargetHealth> health = byEntity.getOrDefault(d.id(), List.of());
      Map<String, String> tags = tags(d);
      out.put(
          d.id(),
          new Info(
              d.id(),
              "database",
              d.name(),
              null,
              null,
              null,
              databaseStatus(health),
              null,
              teams(d),
              tags,
              null,
              null,
              null,
              null,
              null,
              null,
              collectionStatus(health),
              tags.get("db_instance"),
              null));
    }
  }

  /** ok, warning, critical or unknown (the worst target), not_monitored without a target. */
  static String collectionStatus(List<TargetHealth> health) {
    if (health.isEmpty()) {
      return "not_monitored";
    }
    ItemStatus worst = ItemStatus.OK;
    for (TargetHealth h : health) {
      ItemStatus s = h == null ? ItemStatus.UNKNOWN : h.overall();
      if (rank(s) > rank(worst)) {
        worst = s;
      }
    }
    return worst.name().toLowerCase(Locale.ROOT);
  }

  private static int rank(ItemStatus s) {
    return switch (s) {
      case OK -> 0;
      case UNKNOWN -> 1;
      case WARNING -> 2;
      case CRITICAL -> 3;
    };
  }

  private static List<String> teams(EntityView v) {
    String joined = v.tags() == null ? null : v.tags().get("team");
    if (joined == null || joined.isBlank()) {
      return List.of();
    }
    return Arrays.stream(joined.split(", ", -1)).filter(s -> !s.isBlank()).toList();
  }

  private static Map<String, String> tags(EntityView v) {
    return v.tags() == null ? Map.of() : v.tags();
  }

  // --- key figures ---

  /** The key figures of the described entities (one metric store query per figure). */
  Map<Long, FacilityDtos.Metrics> metrics(ArgosPrincipal principal, Collection<Info> infos) {
    Map<Long, FacilityDtos.Metrics> out = new HashMap<>();
    List<Info> devices = new ArrayList<>();
    List<Info> hosts = new ArrayList<>();
    List<Info> dbs = new ArrayList<>();
    for (Info i : infos) {
      switch (i.kind()) {
        case "network_device" -> devices.add(i);
        case "host" -> hosts.add(i);
        default -> dbs.add(i);
      }
    }
    Instant to = clock.instant().truncatedTo(ChronoUnit.MINUTES).plus(Duration.ofMinutes(1));
    Instant from = to.minus(Duration.ofMinutes(METRICS_MINUTES));
    MetricQueryService q = metricQueries.getIfAvailable();
    // Devices: the highest temperature sensor.
    Map<String, Double> temperature = new HashMap<>();
    if (q != null && !devices.isEmpty()) {
      List<String> names = devices.stream().map(Info::name).distinct().toList();
      List<String> namespaces =
          devices.stream().map(Info::namespace).filter(n -> n != null).distinct().toList();
      Map<String, List<String>> f = new LinkedHashMap<>();
      f.put("device", names);
      if (!namespaces.isEmpty()) {
        f.put("device_namespace", namespaces);
      }
      for (MetricQueryResult.Series s :
          series(
              q,
              principal,
              "snmp_temperature_celsius",
              f,
              Aggregation.MAX,
              Aggregation.MAX,
              List.of("device_namespace", "device"),
              from,
              to)) {
        Double v = last(s.values());
        if (v != null) {
          temperature.merge(
              s.group().getOrDefault("device_namespace", "")
                  + "\u0000"
                  + s.group().getOrDefault("device", ""),
              v,
              Math::max);
        }
      }
    }
    for (Info d : devices) {
      out.put(
          d.id(),
          new FacilityDtos.Metrics(
              d.cpuPercent(),
              d.memoryPercent(),
              temperature.get((d.namespace() == null ? "" : d.namespace()) + "\u0000" + d.name()),
              d.interfacesUp(),
              d.interfacesTotal(),
              d.openAlerts(),
              null,
              null,
              null,
              null,
              null));
    }
    // Hosts: CPU, memory and the fullest disk.
    Map<String, Double> cpu = new HashMap<>();
    Map<String, Double> memUsed = new HashMap<>();
    Map<String, Double> memTotal = new HashMap<>();
    Map<String, Double> disk = new HashMap<>();
    if (q != null && !hosts.isEmpty()) {
      List<String> names = hosts.stream().map(Info::hostTag).filter(h -> h != null).toList();
      if (!names.isEmpty()) {
        Map<String, List<String>> f = Map.of("host", names);
        List<String> byHost = List.of("host");
        byLast(q, principal, "system_cpu_usage_ratio", f, Aggregation.AVG, byHost, from, to, cpu);
        if (cpu.isEmpty()) {
          byLast(q, principal, "system_cpu_usage", f, Aggregation.AVG, byHost, from, to, cpu);
        }
        byLast(
            q,
            principal,
            "system_memory_used_bytes",
            f,
            Aggregation.AVG,
            byHost,
            from,
            to,
            memUsed);
        byLast(
            q,
            principal,
            "system_memory_total_bytes",
            f,
            Aggregation.AVG,
            byHost,
            from,
            to,
            memTotal);
        Map<String, Double> used = new HashMap<>();
        Map<String, Double> total = new HashMap<>();
        List<String> byMount = List.of("host", "mount");
        byLastKey(
            q, principal, "system_disk_used_bytes", f, Aggregation.AVG, byMount, from, to, used);
        byLastKey(
            q, principal, "system_disk_total_bytes", f, Aggregation.AVG, byMount, from, to, total);
        for (Map.Entry<String, Double> e : used.entrySet()) {
          Double t = total.get(e.getKey());
          if (t != null && t > 0) {
            String host = e.getKey().substring(0, e.getKey().indexOf('\u0000'));
            disk.merge(host, 100.0 * e.getValue() / t, Math::max);
          }
        }
      }
    }
    for (Info h : hosts) {
      String key = h.hostTag();
      Double c = key == null ? null : cpu.get(key);
      Double mu = key == null ? null : memUsed.get(key);
      Double mt = key == null ? null : memTotal.get(key);
      out.put(
          h.id(),
          new FacilityDtos.Metrics(
              c == null ? null : round(c * 100.0),
              mu != null && mt != null && mt > 0 ? round(100.0 * mu / mt) : null,
              null,
              null,
              null,
              null,
              key == null || disk.get(key) == null ? null : round(disk.get(key)),
              h.instances(),
              null,
              null,
              null));
    }
    // Databases: collection status, active and blocked sessions.
    Map<String, Double> active = new HashMap<>();
    Map<String, Double> blocked = new HashMap<>();
    if (q != null && !dbs.isEmpty()) {
      List<String> names = dbs.stream().map(Info::dbInstance).filter(h -> h != null).toList();
      if (!names.isEmpty()) {
        Map<String, List<String>> f = Map.of("db_instance", names);
        List<String> by = List.of("db_instance");
        byLast(q, principal, "db_active_sessions", f, Aggregation.SUM, by, from, to, active);
        byLast(q, principal, "db_blocked_sessions", f, Aggregation.MAX, by, from, to, blocked);
      }
    }
    for (Info d : dbs) {
      String key = d.dbInstance();
      out.put(
          d.id(),
          new FacilityDtos.Metrics(
              null,
              null,
              null,
              null,
              null,
              null,
              null,
              null,
              d.collectionStatus(),
              key == null ? null : active.get(key),
              key == null ? null : blocked.get(key)));
    }
    return out;
  }

  private static void byLast(
      MetricQueryService q,
      ArgosPrincipal principal,
      String metric,
      Map<String, List<String>> filters,
      Aggregation space,
      List<String> groupBy,
      Instant from,
      Instant to,
      Map<String, Double> out) {
    for (MetricQueryResult.Series s :
        series(q, principal, metric, filters, Aggregation.LAST, space, groupBy, from, to)) {
      Double v = last(s.values());
      String key = s.group().get(groupBy.get(0));
      if (v != null && key != null) {
        out.put(key, v);
      }
    }
  }

  private static void byLastKey(
      MetricQueryService q,
      ArgosPrincipal principal,
      String metric,
      Map<String, List<String>> filters,
      Aggregation space,
      List<String> groupBy,
      Instant from,
      Instant to,
      Map<String, Double> out) {
    for (MetricQueryResult.Series s :
        series(q, principal, metric, filters, Aggregation.LAST, space, groupBy, from, to)) {
      Double v = last(s.values());
      StringBuilder key = new StringBuilder();
      for (String g : groupBy) {
        if (key.length() > 0) {
          key.append('\u0000');
        }
        key.append(s.group().getOrDefault(g, ""));
      }
      if (v != null) {
        out.put(key.toString(), v);
      }
    }
  }

  private static List<MetricQueryResult.Series> series(
      MetricQueryService q,
      ArgosPrincipal principal,
      String metric,
      Map<String, List<String>> filters,
      Aggregation time,
      Aggregation space,
      List<String> groupBy,
      Instant from,
      Instant to) {
    try {
      MetricQueryResult r =
          q.query(
              // Automatic step (the window is not one of the supported steps); the last value
              // of each series is taken.
              new MetricQuery(metric, filters, time, space, groupBy, from, to, null), principal);
      return r == null ? List.of() : r.series();
    } catch (RuntimeException e) {
      LOG.debug("Facility figure {} unavailable: {}", metric, e.getClass().getSimpleName());
      return List.of();
    }
  }

  private static @Nullable Double last(List<Double> values) {
    for (int i = values.size() - 1; i >= 0; i--) {
      Double v = values.get(i);
      if (v != null && Double.isFinite(v)) {
        return v;
      }
    }
    return null;
  }

  private static double round(double v) {
    return Math.round(v * 10.0) / 10.0;
  }

  // --- status grid ---

  FacilityDtos.StatusGrid grid(ArgosPrincipal principal, GridFilter filter, String sort) {
    if (!filter.kind().equals("network_device")) {
      if (!filter.types().isEmpty()) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail("type", "not_applicable");
      }
      if (!filter.namespaces().isEmpty()) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail("namespace", "not_applicable");
      }
    }
    EntityRegistry r = registry.getIfAvailable();
    Set<Long> ids = r == null ? Set.of() : r.matching(EntityKind.of(filter.kind()), Map.of());
    Set<Long> visible = visible(principal, ids == null ? Set.of() : ids);
    List<Info> rows = new ArrayList<>();
    for (Info i : describe(visible).values()) {
      if (matches(i, filter)) {
        rows.add(i);
      }
    }
    Comparator<Info> byName =
        Comparator.comparing((Info i) -> i.name().toLowerCase(Locale.ROOT))
            .thenComparingLong(Info::id);
    rows.sort(
        sort.equals("name") ? byName : Comparator.comparing(Info::status).thenComparing(byName));
    Map<Status, Integer> counts = new EnumMap<>(Status.class);
    for (Info i : rows) {
      counts.merge(i.status(), 1, Integer::sum);
    }
    List<FacilityDtos.Tile> tiles = new ArrayList<>();
    for (Info i : rows) {
      if (tiles.size() >= MAX_TILES) {
        break;
      }
      tiles.add(
          new FacilityDtos.Tile(
              EntityIds.format(i.id()), i.kind(), i.name(), i.status().key(), i.openAlerts()));
    }
    return new FacilityDtos.StatusGrid(
        filter.kind(),
        rows.size(),
        new FacilityDtos.Counts(
            counts.getOrDefault(Status.DOWN, 0),
            counts.getOrDefault(Status.WARNING, 0),
            counts.getOrDefault(Status.UNKNOWN, 0),
            counts.getOrDefault(Status.OK, 0),
            0,
            0),
        tiles,
        rows.size() - tiles.size(),
        clock.instant().truncatedTo(ChronoUnit.MILLIS));
  }

  static boolean matches(Info i, GridFilter f) {
    if (!f.teams().isEmpty()) {
      boolean any = false;
      for (String t : i.teams()) {
        for (String want : f.teams()) {
          any |= want.equalsIgnoreCase(t);
        }
      }
      if (!any) {
        return false;
      }
    }
    if (!f.namespaces().isEmpty() && !f.namespaces().contains(i.namespace())) {
      return false;
    }
    if (!f.types().isEmpty() && (i.deviceType() == null || !f.types().contains(i.deviceType()))) {
      return false;
    }
    if (!f.tags().isEmpty()) {
      boolean any = false;
      for (String tag : f.tags()) {
        int colon = tag.indexOf(':');
        String key = colon < 0 ? tag : tag.substring(0, colon);
        String value = colon < 0 ? null : tag.substring(colon + 1);
        String v = i.tags().get(key);
        if (v != null && (value == null || value.equals(v))) {
          any = true;
          break;
        }
      }
      return any;
    }
    return true;
  }
}
