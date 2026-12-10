/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.network;

import io.argos.server.alert.AlertStatusService;
import io.argos.server.alert.engine.ActiveAlert;
import io.argos.server.api.dashboard.TimeQueries;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.query.SourcePlan;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.Role;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityView;
import io.argos.server.integrations.spi.ItemStatus;
import io.argos.server.integrations.spi.snmp.NdmEvent;
import io.argos.server.integrations.spi.snmp.NdmTags;
import io.argos.server.ndm.NdmEventStore;
import io.argos.server.ndm.device.NdmDevice;
import io.argos.server.ndm.inventory.InterfaceRecord;
import io.argos.server.ndm.metrics.LinkRules;
import io.argos.server.ndm.runner.DeviceState;
import io.argos.server.ndm.runner.SnmpRunner;
import io.argos.server.ndm.trap.TrapService;
import io.argos.server.storage.postgres.facility.FacilityRepository;
import io.argos.server.storage.postgres.ndm.NdmAlertTransitionRepository;
import io.argos.server.storage.query.QueryParams;
import io.argos.server.storage.query.QueryRow;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The network area views that span several devices (docs/26 section 3.1, ADR-0011 C-325): the
 * overview, the interfaces of every device, the merged event stream (state events, traps and
 * network alert transitions), performance rankings, the capacity forecast, the device list with its
 * alert and location columns and the context band of a device. Every view starts from {@link
 * NetworkQueries#visibleDevices} (PD-5): a device the caller may not see is in no row, count,
 * ranking or map (SEC-135). Current values come from the runner's memory (the same source as the
 * device screens); history from ClickHouse ({@code ndm_event}, {@code ndm_trap}, metric rollups)
 * and PostgreSQL ({@code alert_events}).
 */
@Service
public class NetworkFleetQueries {

  /** Rows of the overview's device, link and alert lists at most. */
  static final int OVERVIEW_LIST = 50;

  /** Rows of the overview's over-threshold lists at most. */
  static final int HOT_LIST = 10;

  /** Lines of the overview's event stream at most. */
  static final int RECENT_EVENTS = 20;

  /** Devices of the overview's problem map at most. */
  static final int MAP_NODES = 50;

  /** Utilisation and CPU or memory thresholds, percent. */
  static final double WARN_LOAD = 80;

  static final double CRITICAL_LOAD = 90;

  /** Error or discard thresholds, percent. */
  static final double WARN_ERRORS = 0.1;

  static final double CRITICAL_ERRORS = 5;

  /** Rows of the interface list at most (more needs a filter). */
  static final int MAX_INTERFACES = 2_000;

  /** State changes in 24 hours from which an interface is flapping. */
  static final int FLAPPING_CHANGES = 4;

  /** Lines of one event page at most. */
  static final int MAX_EVENTS = 1_000;

  /** The longest event range (the trap TTL). */
  static final Duration MAX_EVENT_RANGE = Duration.ofDays(30);

  /** Devices of the event stats' per-device list at most. */
  static final int STATS_DEVICES = 50;

  /** Rows of a ranking at most. */
  static final int MAX_TOP = 50;

  /** The longest ranking period. */
  static final Duration MAX_TOP_RANGE = Duration.ofDays(31);

  /** Interfaces of the capacity forecast at most. */
  static final int MAX_CAPACITY_INTERFACES = 5_000;

  /** Rows of the capacity forecast at most. */
  static final int MAX_CAPACITY_ROWS = 500;

  /** The window of the hardware status of the overview. */
  static final Duration HARDWARE_WINDOW = Duration.ofMinutes(15);

  /** Time bucket steps of the event stats, seconds. */
  private static final int[] STEPS = {60, 300, 900, 1_800, 3_600, 10_800, 21_600, 43_200, 86_400};

  /** Buckets of the event stats at most. */
  static final int MAX_BUCKETS = 360;

  private static final Pattern CURSOR = Pattern.compile("^e1:([0-9]{1,15}):([0-9]{1,6})$");

  private static final Logger LOG = LoggerFactory.getLogger(NetworkFleetQueries.class);

  private static final JsonMapper JSON = JsonMapper.builder().build();

  /** One ranking of {@code GET /network/performance/top}. */
  record TopSpec(String metric, boolean iface, String order, String unit, boolean availability) {}

  /** The rankings (docs/26 3.1.7). */
  static final Map<String, TopSpec> RANKINGS = rankings();

  private static Map<String, TopSpec> rankings() {
    Map<String, TopSpec> m = new LinkedHashMap<>();
    m.put("if_util_max", new TopSpec("snmp_if_utilization_percent", true, "max", "percent", false));
    m.put("if_util_avg", new TopSpec("snmp_if_utilization_percent", true, "avg", "percent", false));
    m.put("if_errors", new TopSpec("snmp_if_error_percent", true, "avg", "percent", false));
    m.put("if_discards", new TopSpec("snmp_if_discard_percent", true, "avg", "percent", false));
    m.put(
        "if_traffic",
        new TopSpec("snmp_if_bits_per_second", true, "avg", "bits_per_second", false));
    m.put("dev_cpu", new TopSpec("snmp_cpu_utilization_percent", false, "avg", "percent", false));
    m.put(
        "dev_memory",
        new TopSpec("snmp_memory_utilization_percent", false, "avg", "percent", false));
    m.put(
        "dev_temperature", new TopSpec("snmp_temperature_celsius", false, "max", "celsius", false));
    m.put("dev_response", new TopSpec("snmp_device_response_ms", false, "avg", "ms", false));
    m.put("dev_availability", new TopSpec("snmp_device_down", false, "avg", "ratio", true));
    m.put("dev_traps", new TopSpec("snmp_trap_count", false, "sum", "count", false));
    return Map.copyOf(m);
  }

  private final NetworkQueries network;
  private final SnmpRunner runner;
  private final NdmEventStore events;
  private final ObjectProvider<TimeQueries> time;
  private final ObjectProvider<AlertStatusService> alerts;
  private final ObjectProvider<FacilityRepository> facility;
  private final ObjectProvider<TrapService> traps;
  private final ObjectProvider<NdmAlertTransitionRepository> alertTransitions;
  private final Clock clock;

  public NetworkFleetQueries(
      NetworkQueries network,
      SnmpRunner runner,
      NdmEventStore events,
      ObjectProvider<TimeQueries> time,
      ObjectProvider<AlertStatusService> alerts,
      ObjectProvider<FacilityRepository> facility,
      ObjectProvider<TrapService> traps,
      ObjectProvider<NdmAlertTransitionRepository> alertTransitions,
      Clock clock) {
    this.network = network;
    this.runner = runner;
    this.events = events;
    this.time = time;
    this.alerts = alerts;
    this.facility = facility;
    this.traps = traps;
    this.alertTransitions = alertTransitions;
    this.clock = clock;
  }

  // --- scope ---

  /**
   * The devices of a view: the visible ones (PD-5), narrowed to the teams named (any of them) when
   * {@code teams} is not empty.
   */
  List<NdmDevice> scope(ArgosPrincipal principal, List<String> teams) {
    List<NdmDevice> visible = network.visibleDevices(principal);
    if (teams.isEmpty() || visible.isEmpty()) {
      return visible;
    }
    Map<Long, EntityView> views = network.views(visible.stream().map(NdmDevice::entityId).toList());
    List<NdmDevice> out = new ArrayList<>();
    for (NdmDevice d : visible) {
      List<String> own = NetworkQueries.teams(views.get(d.entityId()));
      if (own.stream().anyMatch(t -> teams.stream().anyMatch(t::equalsIgnoreCase))) {
        out.add(d);
      }
    }
    return out;
  }

  // --- alerts ---

  /** The active alerts that name a device, by namespace and name. */
  static final class AlertIndex {

    private final Map<String, List<ActiveAlert>> byKey = new HashMap<>();
    private final Map<String, List<ActiveAlert>> byName = new HashMap<>();

    void add(ActiveAlert a) {
      Map<String, String> g = a.group();
      String name = g == null ? null : g.get(NdmTags.DEVICE);
      if (name == null) {
        return;
      }
      String ns = g.get(NdmTags.DEVICE_NAMESPACE);
      if (ns == null) {
        byName.computeIfAbsent(name, k -> new ArrayList<>()).add(a);
      } else {
        byKey.computeIfAbsent(key(ns, name), k -> new ArrayList<>()).add(a);
      }
    }

    /** The alerts of a device, critical first, newest first. */
    List<ActiveAlert> of(NdmDevice d) {
      List<ActiveAlert> out = new ArrayList<>();
      out.addAll(byKey.getOrDefault(key(d.namespace(), d.displayName()), List.of()));
      out.addAll(byName.getOrDefault(d.displayName(), List.of()));
      out.sort(ALERT_ORDER);
      return out;
    }

    private static String key(String namespace, String name) {
      return namespace + "\u0000" + name;
    }
  }

  static final Comparator<ActiveAlert> ALERT_ORDER =
      Comparator.comparingInt((ActiveAlert a) -> "critical".equals(a.severity()) ? 0 : 1)
          .thenComparing(ActiveAlert::ts, Comparator.nullsLast(Comparator.reverseOrder()))
          .thenComparing(a -> a.eventId().toString());

  AlertIndex alertIndex() {
    AlertIndex index = new AlertIndex();
    AlertStatusService a = alerts.getIfAvailable();
    if (a == null) {
      return index;
    }
    try {
      for (ActiveAlert alert : a.active()) {
        index.add(alert);
      }
    } catch (RuntimeException e) {
      warn("active alerts", e);
    }
    return index;
  }

  NetworkFleetDtos.OpenAlert openAlert(ActiveAlert a, @Nullable NdmDevice d) {
    Map<String, String> g = a.group() == null ? Map.of() : a.group();
    return new NetworkFleetDtos.OpenAlert(
        a.eventId().toString(),
        a.severity(),
        a.state(),
        a.ruleName(),
        a.ts(),
        d == null ? null : network.ref(d),
        g.get(NdmTags.INTERFACE),
        finiteOrNull(a.value()),
        finiteOrNull(a.threshold()));
  }

  // --- locations ---

  Map<Long, NetworkFleetDtos.Location> locations(Collection<Long> entityIds) {
    FacilityRepository f = facility.getIfAvailable();
    Map<Long, NetworkFleetDtos.Location> out = new HashMap<>();
    if (f == null || entityIds.isEmpty()) {
      return out;
    }
    try {
      for (Map.Entry<Long, FacilityRepository.Placement> e :
          f.firstPlacements(entityIds).entrySet()) {
        out.put(e.getKey(), location(e.getValue()));
      }
    } catch (RuntimeException e) {
      warn("device placements", e);
    }
    return out;
  }

  private static NetworkFleetDtos.Location location(FacilityRepository.Placement p) {
    return new NetworkFleetDtos.Location(
        p.siteId().toString(),
        p.siteName(),
        p.roomId().toString(),
        p.roomName(),
        p.rackId().toString(),
        p.rackName(),
        p.uStart(),
        p.uSize());
  }

  // --- device list (docs/26 3.1.2) ---

  /** {@code GET /network/devices}: the list with its open alert and location columns. */
  NetworkQueries.Page<NetworkDtos.DeviceRow> devices(
      ArgosPrincipal principal,
      NetworkQueries.Filter filter,
      String sort,
      int limit,
      @Nullable String cursor) {
    List<NdmDevice> visible = network.visibleDevices(principal);
    Map<Long, EntityView> views = network.views(visible.stream().map(NdmDevice::entityId).toList());
    List<NdmDevice> kept = new ArrayList<>();
    List<NetworkDtos.DeviceRow> rows = new ArrayList<>();
    for (NdmDevice d : visible) {
      NetworkDtos.DeviceRow row = network.row(d, views.get(d.entityId()));
      if (filter.matches(d, row)) {
        kept.add(d);
        rows.add(row);
      }
    }
    AlertIndex index = alertIndex();
    Map<Long, NetworkFleetDtos.Location> where =
        locations(kept.stream().map(NdmDevice::entityId).toList());
    for (int i = 0; i < kept.size(); i++) {
      NdmDevice d = kept.get(i);
      List<ActiveAlert> open = index.of(d);
      String severity = open.isEmpty() ? null : open.get(0).severity();
      rows.set(i, rows.get(i).with(open.size(), severity, where.get(d.entityId())));
    }
    rows.sort(deviceOrder(sort));
    return NetworkQueries.page(rows, limit, cursor);
  }

  private static Comparator<NetworkDtos.DeviceRow> deviceOrder(String sort) {
    Comparator<NetworkDtos.DeviceRow> byName = NetworkQueries.comparator("name");
    return switch (sort) {
      case "alerts" ->
          Comparator.comparingInt(
                  (NetworkDtos.DeviceRow r) -> "critical".equals(r.alertSeverity()) ? 0 : 1)
              .thenComparing(Comparator.comparingInt(NetworkDtos.DeviceRow::openAlerts).reversed())
              .thenComparing(byName);
      case "location" ->
          Comparator.comparing(
                  (NetworkDtos.DeviceRow r) -> r.location() == null ? null : locationKey(r),
                  Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER))
              .thenComparing(byName);
      default -> NetworkQueries.comparator(sort);
    };
  }

  private static String locationKey(NetworkDtos.DeviceRow r) {
    NetworkFleetDtos.Location l = r.location();
    return l.site() + "\u0000" + l.room() + "\u0000" + l.rack() + "\u0000" + (1000 + l.uStart());
  }

  // --- overview (docs/26 3.1.1) ---

  NetworkFleetDtos.Overview overview(ArgosPrincipal principal, List<String> teams) {
    Instant now = clock.instant();
    List<NdmDevice> devices = scope(principal, teams);
    AlertIndex index = alertIndex();
    Map<Long, List<NetworkFleetDtos.HardwareIssue>> hardware =
        hardware(devices.stream().map(NdmDevice::entityId).toList(), now);
    int down = 0;
    int unresponsive = 0;
    int warning = 0;
    int errors = 0;
    int criticalDown = 0;
    int openTotal = 0;
    Instant lastCheck = null;
    List<NdmDevice> problem = new ArrayList<>();
    List<Object[]> links = new ArrayList<>();
    List<NetworkFleetDtos.HotInterface> hotInterfaces = new ArrayList<>();
    List<NetworkFleetDtos.HotDevice> hotDevices = new ArrayList<>();
    List<NetworkFleetDtos.OpenAlert> open = new ArrayList<>();
    Map<NdmDevice, Integer> alertCount = new HashMap<>();
    Set<NdmDevice> alerted = new LinkedHashSet<>();
    for (NdmDevice d : devices) {
      String state = network.state(d);
      if ("down".equals(state)) {
        down++;
        problem.add(d);
      } else if ("unresponsive".equals(state)) {
        unresponsive++;
        problem.add(d);
      }
      if (d.enabled() && runner.worst(d.id()).orElse(ItemStatus.OK) == ItemStatus.CRITICAL) {
        errors++;
      }
      if (d.lastPollAt() != null && (lastCheck == null || d.lastPollAt().isAfter(lastCheck))) {
        lastCheck = d.lastPollAt();
      }
      List<ActiveAlert> own = index.of(d);
      openTotal += own.size();
      alertCount.put(d, own.size());
      if (!own.isEmpty()) {
        alerted.add(d);
      }
      for (ActiveAlert a : own) {
        open.add(openAlert(a, d));
      }
      DeviceState mem = runner.memory(d.id());
      boolean over = false;
      boolean up = "up".equals(state);
      if (up) {
        NetworkFleetDtos.HotDevice hot =
            hotDevice(d, mem, hardware.getOrDefault(d.entityId(), List.of()));
        if (hot != null) {
          hotDevices.add(hot);
          over = true;
        }
      }
      if (mem != null) {
        for (DeviceState.Interface i : mem.interfaces()) {
          InterfaceRecord r = i.record;
          if (!r.monitored()) {
            continue;
          }
          String status = i.status == null ? r.status() : i.status;
          if (r.critical() && r.everUp() && "down".equals(status)) {
            criticalDown++;
            links.add(new Object[] {d, r});
          }
          if (up) {
            NetworkFleetDtos.HotInterface hot = hotInterface(d, i);
            if (hot != null) {
              hotInterfaces.add(hot);
              over = true;
            }
          }
        }
      }
      if (up && over) {
        warning++;
      }
    }
    problem.sort(
        Comparator.comparingInt((NdmDevice d) -> "down".equals(network.state(d)) ? 0 : 1)
            .thenComparing(this::since, Comparator.nullsLast(Comparator.reverseOrder()))
            .thenComparing(NdmDevice::displayName, String.CASE_INSENSITIVE_ORDER));
    List<NdmDevice> problemShown = problem.subList(0, Math.min(OVERVIEW_LIST, problem.size()));
    Map<Long, NetworkFleetDtos.Location> where =
        locations(problemShown.stream().map(NdmDevice::entityId).toList());
    List<NetworkFleetDtos.ProblemDevice> problemRows = new ArrayList<>();
    for (NdmDevice d : problemShown) {
      problemRows.add(
          new NetworkFleetDtos.ProblemDevice(
              network.ref(d), since(d), where.get(d.entityId()), alertCount.getOrDefault(d, 0)));
    }
    List<NetworkFleetDtos.LinkDown> linkRows = linkRows(links, now);
    open.sort(
        Comparator.comparingInt(
                (NetworkFleetDtos.OpenAlert a) -> "critical".equals(a.severity()) ? 0 : 1)
            .thenComparing(NetworkFleetDtos.OpenAlert::since, Comparator.reverseOrder()));
    hotInterfaces.sort(
        Comparator.comparingInt(
                (NetworkFleetDtos.HotInterface h) -> "critical".equals(h.level()) ? 0 : 1)
            .thenComparingInt(
                h ->
                    Math.max(nz(h.errorPercent()), nz(h.discardPercent())) >= CRITICAL_ERRORS
                        ? 0
                        : 1)
            .thenComparing(
                NetworkFleetDtos.HotInterface::utilization,
                Comparator.nullsLast(Comparator.reverseOrder())));
    hotDevices.sort(
        Comparator.comparingInt(
                (NetworkFleetDtos.HotDevice h) -> "critical".equals(h.level()) ? 0 : 1)
            .thenComparingDouble(h -> -Math.max(nz(h.cpuPercent()), nz(h.memoryPercent()))));
    List<NetworkFleetDtos.FleetEvent> recent = List.of();
    try {
      recent =
          events(
                  principal,
                  new EventQuery(
                      now.minus(Duration.ofHours(1)),
                      now,
                      Set.of(),
                      Set.of(),
                      List.of(),
                      null,
                      null,
                      false,
                      teams),
                  RECENT_EVENTS,
                  null)
              .rows();
    } catch (RuntimeException e) {
      warn("recent network events", e);
    }
    LinkedHashSet<Long> map = new LinkedHashSet<>();
    problem.forEach(d -> map.add(d.entityId()));
    for (Object[] l : links) {
      map.add(((NdmDevice) l[0]).entityId());
    }
    for (NetworkFleetDtos.HotDevice h : hotDevices) {
      map.add(EntityIds.parse(h.device().entityId()));
    }
    for (NetworkFleetDtos.HotInterface h : hotInterfaces) {
      map.add(EntityIds.parse(h.device().entityId()));
    }
    alerted.forEach(d -> map.add(d.entityId()));
    List<String> mapIds = map.stream().limit(MAP_NODES).map(EntityIds::format).toList();
    return new NetworkFleetDtos.Overview(
        now,
        lastCheck,
        new NetworkFleetDtos.Tiles(
            devices.size(),
            down,
            unresponsive,
            warning,
            criticalDown,
            network.trapsLastHour(principal, devices),
            errors,
            openTotal),
        problemRows,
        linkRows,
        head(open, OVERVIEW_LIST),
        head(hotInterfaces, HOT_LIST),
        head(hotDevices, HOT_LIST),
        recent,
        mapIds,
        map.size());
  }

  /** Since when the device is in its current state, when the stored state is the current one. */
  @Nullable Instant since(NdmDevice d) {
    return network.state(d).equals(d.state()) ? d.stateSince() : null;
  }

  private List<NetworkFleetDtos.LinkDown> linkRows(List<Object[]> links, Instant now) {
    List<Object[]> shown = links.subList(0, Math.min(OVERVIEW_LIST, links.size()));
    Map<Long, IfChanges> changes =
        ifChanges(shown.stream().map(l -> ((NdmDevice) l[0]).entityId()).distinct().toList(), now);
    List<NetworkFleetDtos.LinkDown> out = new ArrayList<>();
    for (Object[] l : shown) {
      NdmDevice d = (NdmDevice) l[0];
      InterfaceRecord r = (InterfaceRecord) l[1];
      IfChanges c = r.entityId() == null ? null : changes.get(r.entityId());
      out.add(
          new NetworkFleetDtos.LinkDown(
              network.ref(d),
              r.entityId() == null ? null : EntityIds.format(r.entityId()),
              r.displayName(),
              r.ifAlias(),
              c == null ? null : c.lastDown()));
    }
    out.sort(
        Comparator.comparing(
            NetworkFleetDtos.LinkDown::since, Comparator.nullsLast(Comparator.reverseOrder())));
    return out;
  }

  private NetworkFleetDtos.@Nullable HotDevice hotDevice(
      NdmDevice d, @Nullable DeviceState mem, List<NetworkFleetDtos.HardwareIssue> hw) {
    Double cpu = mem == null ? null : NetworkQueries.finite(mem.cpuPercent);
    Double memory = mem == null ? null : NetworkQueries.finite(mem.memoryPercent);
    boolean load = nz(cpu) >= WARN_LOAD || nz(memory) >= WARN_LOAD;
    if (!load && hw.isEmpty()) {
      return null;
    }
    boolean critical =
        nz(cpu) >= CRITICAL_LOAD
            || nz(memory) >= CRITICAL_LOAD
            || hw.stream().anyMatch(h -> "critical".equals(h.status()));
    return new NetworkFleetDtos.HotDevice(
        network.ref(d), cpu, memory, hw, critical ? "critical" : "warning");
  }

  private NetworkFleetDtos.@Nullable HotInterface hotInterface(
      NdmDevice d, DeviceState.Interface i) {
    DeviceState.LastRates x = fresh(i);
    if (x == null) {
      return null;
    }
    Double util = maxOf(x.utilIn, x.utilOut);
    Double err = maxOf(x.errorPercentIn, x.errorPercentOut);
    Double disc = maxOf(x.discardPercentIn, x.discardPercentOut);
    double worstErr = Math.max(nz(err), nz(disc));
    if (nz(util) < WARN_LOAD && worstErr < WARN_ERRORS) {
      return null;
    }
    boolean critical = nz(util) >= CRITICAL_LOAD || worstErr >= CRITICAL_ERRORS;
    InterfaceRecord r = i.record;
    return new NetworkFleetDtos.HotInterface(
        network.ref(d),
        r.entityId() == null ? null : EntityIds.format(r.entityId()),
        r.displayName(),
        r.ifAlias(),
        r.critical(),
        util,
        err,
        disc,
        critical ? "critical" : "warning");
  }

  private DeviceState.@Nullable LastRates fresh(DeviceState.Interface i) {
    DeviceState.LastRates x = i.lastRates;
    if (x == null || x.at.isBefore(clock.instant().minus(NetworkQueries.RATES_FRESH))) {
      return null;
    }
    return x;
  }

  /** The hardware status issues of devices (warning or critical last values, 15 minutes). */
  Map<Long, List<NetworkFleetDtos.HardwareIssue>> hardware(List<Long> entityIds, Instant now) {
    Map<Long, List<NetworkFleetDtos.HardwareIssue>> out = new HashMap<>();
    TimeQueries t = time.getIfAvailable();
    if (t == null || entityIds.isEmpty()) {
      return out;
    }
    QueryParams p =
        QueryParams.create()
            .uint64Array("entities", entityIds)
            .dateTime("from", now.minus(HARDWARE_WINDOW))
            .dateTime("to", now.plusSeconds(60))
            .uint32("limit", 4L * entityIds.size() + 4);
    try {
      for (QueryRow r : t.run("ndm/hw_status", p)) {
        long status = r.getLong("status");
        if (status != 1 && status != 2) {
          continue;
        }
        String kind =
            switch (r.getString("m")) {
              case "snmp_temperature_status" -> "temperature";
              case "snmp_fan_status" -> "fan";
              case "snmp_psu_status" -> "psu";
              default -> "module";
            };
        out.computeIfAbsent(r.getLong("e"), k -> new ArrayList<>())
            .add(new NetworkFleetDtos.HardwareIssue(kind, status == 2 ? "critical" : "warning"));
      }
    } catch (RuntimeException e) {
      warn("hardware status", e);
    }
    out.values().forEach(l -> l.sort(Comparator.comparing(NetworkFleetDtos.HardwareIssue::kind)));
    return out;
  }

  // --- interfaces (docs/26 3.1.3) ---

  /** State changes of an interface: in 24 hours, the last one, the last down transition. */
  record IfChanges(int changes24h, @Nullable Instant lastChange, @Nullable Instant lastDown) {}

  /** The state changes of the interfaces of devices (30 days); empty without ClickHouse. */
  Map<Long, IfChanges> ifChanges(List<Long> deviceEntityIds, Instant now) {
    Map<Long, IfChanges> out = new HashMap<>();
    TimeQueries t = events.stored() ? time.getIfAvailable() : null;
    if (deviceEntityIds.isEmpty()) {
      return out;
    }
    if (t == null) {
      for (long device : deviceEntityIds) {
        for (NdmEvent e :
            events.query(
                device, 0, now.minus(Duration.ofDays(30)), now, NdmEventStore.PER_DEVICE)) {
          if (e.type() != NdmEvent.Type.IF_STATE || e.interfaceEntityId() == 0) {
            continue;
          }
          IfChanges c = out.get(e.interfaceEntityId());
          int n =
              (c == null ? 0 : c.changes24h())
                  + (e.ts().isAfter(now.minus(Duration.ofHours(24))) ? 1 : 0);
          Instant last =
              c == null || c.lastChange() == null || e.ts().isAfter(c.lastChange())
                  ? e.ts()
                  : c.lastChange();
          Instant lastDown = c == null ? null : c.lastDown();
          if ("down".equals(e.to()) && (lastDown == null || e.ts().isAfter(lastDown))) {
            lastDown = e.ts();
          }
          out.put(e.interfaceEntityId(), new IfChanges(n, last, lastDown));
        }
      }
      return out;
    }
    QueryParams p =
        QueryParams.create()
            .uint64Array("devices", deviceEntityIds)
            .dateTime64("from", now.minus(Duration.ofDays(30)))
            .dateTime64("to", now.plusSeconds(1))
            .dateTime64("recent", now.minus(Duration.ofHours(24)))
            .uint32("limit", 200_000);
    try {
      for (QueryRow r : t.run("ndm/if_changes", p)) {
        Instant lastDown = r.getInstant("last_down");
        out.put(
            r.getLong("i"),
            new IfChanges(
                (int) r.getLong("changes"),
                NetworkQueries.millis(r.getInstant("last_change")),
                lastDown == null || lastDown.toEpochMilli() <= 0
                    ? null
                    : NetworkQueries.millis(lastDown)));
      }
    } catch (RuntimeException e) {
      warn("interface state changes", e);
      return Map.of();
    }
    return out;
  }

  /** The filters of the interface list. */
  record InterfaceQuery(
      @Nullable String q,
      Set<String> quick,
      @Nullable Long device,
      List<String> teams,
      String sort) {}

  /** The interface list: the rows (at most {@link #MAX_INTERFACES}) and how many matched. */
  record InterfaceList(List<NetworkFleetDtos.FleetInterface> rows, int total) {}

  InterfaceList interfaces(ArgosPrincipal principal, InterfaceQuery f) {
    Instant now = clock.instant();
    List<NdmDevice> devices = scope(principal, f.teams());
    if (f.device() != null) {
      devices = devices.stream().filter(d -> d.entityId() == f.device()).toList();
    }
    Map<Long, IfChanges> changes =
        ifChanges(devices.stream().map(NdmDevice::entityId).toList(), now);
    boolean changesKnown = time.getIfAvailable() != null || !events.stored();
    String needle = f.q() == null ? null : f.q().toLowerCase(Locale.ROOT);
    List<NetworkFleetDtos.FleetInterface> rows = new ArrayList<>();
    for (NdmDevice d : devices) {
      DeviceState mem = runner.memory(d.id());
      if (mem == null) {
        continue;
      }
      NetworkDtos.DeviceRef ref = null;
      for (DeviceState.Interface i : mem.interfaces()) {
        InterfaceRecord r = i.record;
        if (!r.monitored()) {
          continue;
        }
        if (needle != null
            && !contains(r.displayName(), needle)
            && !contains(r.ifAlias(), needle)
            && !contains(r.ifDescr(), needle)
            && !contains(d.displayName(), needle)) {
          continue;
        }
        if (ref == null) {
          ref = network.ref(d);
        }
        NetworkFleetDtos.FleetInterface row = fleetInterface(ref, i, changes, changesKnown);
        if (quickMatches(f.quick(), row)) {
          rows.add(row);
        }
      }
    }
    rows.sort(interfaceOrder(f.sort()));
    int total = rows.size();
    if (rows.size() > MAX_INTERFACES) {
      rows = new ArrayList<>(rows.subList(0, MAX_INTERFACES));
    }
    return new InterfaceList(rows, total);
  }

  private NetworkFleetDtos.FleetInterface fleetInterface(
      NetworkDtos.DeviceRef ref,
      DeviceState.Interface i,
      Map<Long, IfChanges> changes,
      boolean changesKnown) {
    InterfaceRecord r = i.record;
    String status = i.status == null ? r.status() : i.status;
    DeviceState.LastRates x = fresh(i);
    Long speed = r.customSpeedIn();
    if (speed == null) {
      speed =
          r.highSpeed() > 0
              ? Long.valueOf(r.highSpeed() * 1_000_000L)
              : r.speed() > 0 && r.speed() < 4_294_967_295L ? Long.valueOf(r.speed()) : null;
    }
    boolean operUp = i.operStatus == 1 || (i.operStatus == 0 && "up".equals(status));
    boolean degraded =
        LinkRules.speedDegraded(
            r.ifType(),
            operUp,
            speed == null ? -1 : speed,
            r.expectedSpeed() == null ? -1 : r.expectedSpeed(),
            r.maxSpeed30d() == null ? -1 : r.maxSpeed30d());
    Double inUtil = x == null ? null : NetworkQueries.finite(x.utilIn);
    Double outUtil = x == null ? null : NetworkQueries.finite(x.utilOut);
    Double err = x == null ? null : maxOf(x.errorPercentIn, x.errorPercentOut);
    Double disc = x == null ? null : maxOf(x.discardPercentIn, x.discardPercentOut);
    IfChanges c = r.entityId() == null ? null : changes.get(r.entityId());
    Integer changes24h = c != null ? Integer.valueOf(c.changes24h()) : changesKnown ? 0 : null;
    return new NetworkFleetDtos.FleetInterface(
        r.entityId() == null ? null : EntityIds.format(r.entityId()),
        ref,
        r.ifIndex(),
        r.displayName(),
        r.ifAlias(),
        status,
        r.critical(),
        speed,
        r.expectedSpeed(),
        degraded,
        inUtil,
        outUtil,
        x == null ? null : NetworkQueries.finite(x.bpsIn),
        x == null ? null : NetworkQueries.finite(x.bpsOut),
        err,
        disc,
        changes24h,
        c == null ? null : c.lastChange(),
        rank(status, max(inUtil, outUtil), Math.max(nz(err), nz(disc))));
  }

  /** The problem rank of the default interface order (docs/26 3.1.3). */
  static int rank(String status, @Nullable Double util, double errors) {
    if ("down".equals(status)) {
      return 0;
    }
    if (nz(util) >= CRITICAL_LOAD) {
      return 1;
    }
    if (errors >= CRITICAL_ERRORS) {
      return 2;
    }
    if (nz(util) >= WARN_LOAD) {
      return 3;
    }
    if (errors >= WARN_ERRORS) {
      return 4;
    }
    return 5;
  }

  /** The quick filters: every one named must hold. */
  static boolean quickMatches(Set<String> quick, NetworkFleetDtos.FleetInterface r) {
    for (String q : quick) {
      boolean ok =
          switch (q) {
            case "down" -> "down".equals(r.status());
            case "critical" -> r.critical();
            case "util" -> nz(max(r.inUtilization(), r.outUtilization())) >= WARN_LOAD;
            case "errors" -> Math.max(nz(r.errorPercent()), nz(r.discardPercent())) >= WARN_ERRORS;
            case "speed" -> r.speedDegraded();
            case "flapping" -> r.changes24h() != null && r.changes24h() >= FLAPPING_CHANGES;
            default -> true;
          };
      if (!ok) {
        return false;
      }
    }
    return true;
  }

  static final Set<String> QUICK_FILTERS =
      Set.of("down", "critical", "util", "errors", "speed", "flapping");

  static final Set<String> INTERFACE_SORTS =
      Set.of("problem", "utilization", "errors", "traffic", "changes", "name", "device");

  private static Comparator<NetworkFleetDtos.FleetInterface> interfaceOrder(String sort) {
    Comparator<NetworkFleetDtos.FleetInterface> byDevice =
        Comparator.comparing(
                (NetworkFleetDtos.FleetInterface r) -> r.device().name(),
                String.CASE_INSENSITIVE_ORDER)
            .thenComparing(r -> r.device().entityId())
            .thenComparingLong(NetworkFleetDtos.FleetInterface::ifIndex);
    Comparator<@Nullable Double> desc = Comparator.nullsLast(Comparator.reverseOrder());
    return switch (sort) {
      case "utilization" ->
          Comparator.comparing(
                  (NetworkFleetDtos.FleetInterface r) -> max(r.inUtilization(), r.outUtilization()),
                  desc)
              .thenComparing(byDevice);
      case "errors" ->
          Comparator.comparing(
                  (NetworkFleetDtos.FleetInterface r) ->
                      r.errorPercent() == null && r.discardPercent() == null
                          ? null
                          : Math.max(nz(r.errorPercent()), nz(r.discardPercent())),
                  desc)
              .thenComparing(byDevice);
      case "traffic" ->
          Comparator.comparing(
                  (NetworkFleetDtos.FleetInterface r) ->
                      r.inBps() == null && r.outBps() == null
                          ? null
                          : nz(r.inBps()) + nz(r.outBps()),
                  desc)
              .thenComparing(byDevice);
      case "changes" ->
          Comparator.comparing(
                  (NetworkFleetDtos.FleetInterface r) ->
                      r.changes24h() == null ? null : r.changes24h().doubleValue(),
                  desc)
              .thenComparing(byDevice);
      case "name" ->
          Comparator.comparing(NetworkFleetDtos.FleetInterface::name, String.CASE_INSENSITIVE_ORDER)
              .thenComparing(byDevice);
      case "device" -> byDevice;
      default ->
          Comparator.comparingInt(NetworkFleetDtos.FleetInterface::rank)
              .thenComparing(
                  (NetworkFleetDtos.FleetInterface r) -> max(r.inUtilization(), r.outUtilization()),
                  desc)
              .thenComparing(byDevice);
    };
  }

  // --- events (docs/26 3.1.5) ---

  /** The filters of the event stream. Empty sets and lists are no filter. */
  record EventQuery(
      Instant from,
      Instant to,
      Set<String> kinds,
      Set<String> severities,
      List<Long> devices,
      @Nullable UUID site,
      @Nullable UUID room,
      boolean critical,
      List<String> teams) {}

  /** One page of the event stream. */
  record EventPage(List<NetworkFleetDtos.FleetEvent> rows, @Nullable String nextCursor) {}

  /** The devices an event request covers. */
  private record EventScope(
      Map<Long, NdmDevice> devices,
      List<Long> criticalInterfaces,
      Map<Long, String> interfaceNames,
      boolean withUnmatched,
      boolean admin) {}

  private EventScope eventScope(ArgosPrincipal principal, EventQuery q) {
    List<NdmDevice> list = scope(principal, q.teams());
    boolean narrowed = !q.teams().isEmpty();
    if (!q.devices().isEmpty()) {
      Set<Long> wanted = Set.copyOf(q.devices());
      list = list.stream().filter(d -> wanted.contains(d.entityId())).toList();
      narrowed = true;
    }
    if (q.site() != null || q.room() != null) {
      FacilityRepository f = facility.getIfAvailable();
      Map<Long, FacilityRepository.Placement> placed =
          f == null ? Map.of() : f.firstPlacements(list.stream().map(NdmDevice::entityId).toList());
      list =
          list.stream()
              .filter(
                  d -> {
                    FacilityRepository.Placement p = placed.get(d.entityId());
                    return p != null
                        && (q.site() == null || q.site().equals(p.siteId()))
                        && (q.room() == null || q.room().equals(p.roomId()));
                  })
              .toList();
      narrowed = true;
    }
    Map<Long, NdmDevice> byEntity = new LinkedHashMap<>();
    List<Long> critical = new ArrayList<>();
    Map<Long, String> names = new HashMap<>();
    for (NdmDevice d : list) {
      byEntity.put(d.entityId(), d);
      DeviceState mem = runner.memory(d.id());
      if (mem == null) {
        continue;
      }
      for (DeviceState.Interface i : mem.interfaces()) {
        Long e = i.record.entityId();
        if (e == null) {
          continue;
        }
        names.put(e, i.record.displayName());
        if (i.record.critical()) {
          critical.add(e);
        }
      }
    }
    boolean admin = principal.hasRole(Role.ADMIN);
    return new EventScope(byEntity, critical, names, admin && !narrowed, admin);
  }

  /** One merged line with the keys of the merge order. */
  private record Line(NetworkFleetDtos.FleetEvent event, int kindRank, int seq) {}

  private static final Comparator<Line> LINE_ORDER =
      Comparator.comparing((Line l) -> l.event().ts(), Comparator.reverseOrder())
          .thenComparingInt(Line::kindRank)
          .thenComparingInt(Line::seq);

  /**
   * One page of the merged stream, newest first. The cursor is the time of the last line and the
   * number of lines of that millisecond already returned: every source is read up to that
   * millisecond in its own fixed order, so a page never skips nor repeats a line.
   */
  EventPage events(ArgosPrincipal principal, EventQuery q, int limit, @Nullable String cursor) {
    long cursorMs = -1;
    int skip = 0;
    if (cursor != null && !cursor.isBlank()) {
      String text;
      try {
        text = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.US_ASCII);
      } catch (IllegalArgumentException e) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail("cursor", "invalid");
      }
      Matcher m = CURSOR.matcher(text);
      if (!m.matches()) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail("cursor", "invalid");
      }
      cursorMs = Long.parseLong(m.group(1));
      skip = Integer.parseInt(m.group(2));
    }
    Instant to = q.to();
    if (cursorMs >= 0) {
      Instant upper = Instant.ofEpochMilli(cursorMs + 1);
      if (upper.isBefore(to)) {
        to = upper;
      }
    }
    if (!q.from().isBefore(to)) {
      return new EventPage(List.of(), null);
    }
    EventScope s = eventScope(principal, q);
    int fetch = limit + skip + 1;
    List<Line> lines = new ArrayList<>();
    if (wants(q, "alert")) {
      lines.addAll(alertLines(s, q, to, fetch));
    }
    if (wants(q, "trap")) {
      lines.addAll(trapLines(s, q, to, fetch));
    }
    if (wants(q, "state")) {
      lines.addAll(stateLines(s, q, to, fetch));
    }
    lines.sort(LINE_ORDER);
    int start = 0;
    if (cursorMs >= 0) {
      int dropped = 0;
      while (start < lines.size()
          && dropped < skip
          && lines.get(start).event().ts().toEpochMilli() == cursorMs) {
        start++;
        dropped++;
      }
    }
    int end = Math.min(lines.size(), start + limit);
    List<NetworkFleetDtos.FleetEvent> rows = new ArrayList<>();
    Set<String> keys = new HashSet<>();
    for (int i = start; i < end; i++) {
      NetworkFleetDtos.FleetEvent e = lines.get(i).event();
      if (!keys.add(e.key())) {
        e = withKey(e, e.key() + "#" + i);
        keys.add(e.key());
      }
      rows.add(e);
    }
    String next = null;
    if (lines.size() > end && !rows.isEmpty()) {
      long lastMs = rows.get(rows.size() - 1).ts().toEpochMilli();
      int same = 0;
      for (NetworkFleetDtos.FleetEvent e : rows) {
        if (e.ts().toEpochMilli() == lastMs) {
          same++;
        }
      }
      if (lastMs == cursorMs) {
        same += skip;
      }
      next =
          Base64.getUrlEncoder()
              .withoutPadding()
              .encodeToString(("e1:" + lastMs + ":" + same).getBytes(StandardCharsets.US_ASCII));
    }
    return new EventPage(rows, next);
  }

  private static boolean wants(EventQuery q, String kind) {
    return q.kinds().isEmpty() || q.kinds().contains(kind);
  }

  private static NetworkFleetDtos.FleetEvent withKey(NetworkFleetDtos.FleetEvent e, String key) {
    return new NetworkFleetDtos.FleetEvent(
        key,
        e.ts(),
        e.kind(),
        e.severity(),
        e.device(),
        e.type(),
        e.interfaceEntityId(),
        e.iface(),
        e.from(),
        e.to(),
        e.detail(),
        e.trapId(),
        e.trapName(),
        e.trapOid(),
        e.repeatCount(),
        e.source(),
        e.alertEventId(),
        e.ruleName());
  }

  /** The severity of a state event (docs/26 3.1.5; the same rule as sql/ndm/fleet_events.sql). */
  static String stateSeverity(String type, @Nullable String to, boolean criticalInterface) {
    if ("device_down".equals(type)) {
      return "critical";
    }
    boolean downTransition = "if_state".equals(type) && "down".equals(to);
    if (downTransition && criticalInterface) {
      return "critical";
    }
    if (downTransition
        || Set.of("snmp_unresponsive", "reboot", "speed_change", "engine_id_changed", "missing")
            .contains(type)) {
      return "warning";
    }
    return "info";
  }

  private List<Line> stateLines(EventScope s, EventQuery q, Instant to, int fetch) {
    List<Line> out = new ArrayList<>();
    if (s.devices().isEmpty()) {
      return out;
    }
    TimeQueries t = events.stored() ? time.getIfAvailable() : null;
    if (t != null) {
      QueryParams p = eventParams(s, q, to).uint32("limit", fetch);
      int seq = 0;
      for (QueryRow r : t.run("ndm/fleet_events", p)) {
        out.add(
            new Line(
                stateEvent(
                    s,
                    NetworkQueries.millis(r.getInstant("ts")),
                    r.getLong("device_entity_id"),
                    r.getLong("interface_entity_id"),
                    r.getString("type"),
                    emptyToNull(r.getString("from_state")),
                    emptyToNull(r.getString("to_state")),
                    emptyToNull(r.getString("detail")),
                    r.getString("severity")),
                2,
                seq++));
      }
      return out;
    }
    Set<Long> critical = Set.copyOf(s.criticalInterfaces());
    List<NetworkFleetDtos.FleetEvent> found = new ArrayList<>();
    for (long device : s.devices().keySet()) {
      for (NdmEvent e : events.query(device, 0, q.from(), to, fetch)) {
        String type = e.type().key();
        String sev = stateSeverity(type, e.to(), critical.contains(e.interfaceEntityId()));
        if (!q.severities().isEmpty() && !q.severities().contains(sev)) {
          continue;
        }
        if (q.critical() && !"critical".equals(sev) && !critical.contains(e.interfaceEntityId())) {
          continue;
        }
        found.add(
            stateEvent(
                s,
                e.ts(),
                e.deviceEntityId(),
                e.interfaceEntityId(),
                type,
                e.from(),
                e.to(),
                e.detail(),
                sev));
      }
    }
    found.sort(
        Comparator.comparing(NetworkFleetDtos.FleetEvent::ts, Comparator.reverseOrder())
            .thenComparing(NetworkFleetDtos.FleetEvent::key));
    int seq = 0;
    for (NetworkFleetDtos.FleetEvent e : found.subList(0, Math.min(fetch, found.size()))) {
      out.add(new Line(e, 2, seq++));
    }
    return out;
  }

  private QueryParams eventParams(EventScope s, EventQuery q, Instant to) {
    return QueryParams.create()
        .dateTime64("from", q.from())
        .dateTime64("to", to)
        .uint64Array("devices", List.copyOf(s.devices().keySet()))
        .stringArray("types", List.of())
        .stringArray("sev", List.copyOf(q.severities()))
        .int64("crit", q.critical() ? 1 : 0)
        .uint64Array("crit_ifaces", s.criticalInterfaces());
  }

  private NetworkFleetDtos.FleetEvent stateEvent(
      EventScope s,
      Instant ts,
      long device,
      long iface,
      String type,
      @Nullable String from,
      @Nullable String to,
      @Nullable String detail,
      String severity) {
    NdmDevice d = s.devices().get(device);
    return new NetworkFleetDtos.FleetEvent(
        "s:" + ts.toEpochMilli() + ":" + device + ":" + iface + ":" + type + ":" + to,
        ts,
        "state",
        severity,
        d == null ? null : network.ref(d),
        type,
        iface == 0 ? null : EntityIds.format(iface),
        iface == 0 ? null : s.interfaceNames().get(iface),
        from,
        to,
        detail,
        null,
        null,
        null,
        null,
        null,
        null,
        null);
  }

  private QueryParams trapParams(EventScope s, EventQuery q, Instant to) {
    return QueryParams.create()
        .dateTime64("from", q.from())
        .dateTime64("to", to)
        .uint64Array("devices", List.copyOf(s.devices().keySet()))
        .int64("with_unmatched", s.withUnmatched() ? 1 : 0)
        .stringArray("sev", List.copyOf(q.severities()))
        .int64("crit", q.critical() ? 1 : 0);
  }

  private List<Line> trapLines(EventScope s, EventQuery q, Instant to, int fetch) {
    List<Line> out = new ArrayList<>();
    TimeQueries t = time.getIfAvailable();
    if (t == null || (s.devices().isEmpty() && !s.withUnmatched())) {
      return out;
    }
    int seq = 0;
    for (QueryRow r : t.run("ndm/fleet_traps", trapParams(s, q, to).uint32("limit", fetch))) {
      long device = r.getLong("device_entity_id");
      NdmDevice d = s.devices().get(device);
      String id = r.getString("id");
      out.add(
          new Line(
              new NetworkFleetDtos.FleetEvent(
                  "t:" + id,
                  NetworkQueries.millis(r.getInstant("ts")),
                  "trap",
                  r.getString("severity"),
                  d == null ? null : network.ref(d),
                  "trap",
                  null,
                  null,
                  null,
                  null,
                  null,
                  id,
                  emptyToNull(r.getString("trap_name")),
                  r.getString("trap_oid"),
                  (int) r.getLong("repeat_count"),
                  device == 0 ? r.getString("source") : null,
                  null,
                  null),
              1,
              seq++));
    }
    return out;
  }

  // --- alert transitions (PostgreSQL alert_events, group_values V031) ---

  /** The alert transitions of the devices in scope, from the PG repository. */
  private static NdmAlertTransitionRepository.Query alertQuery(
      EventScope s, EventQuery q, Instant to) {
    List<NdmAlertTransitionRepository.DeviceKey> keys = new ArrayList<>();
    for (NdmDevice d : s.devices().values()) {
      keys.add(new NdmAlertTransitionRepository.DeviceKey(d.namespace(), d.displayName()));
    }
    return new NdmAlertTransitionRepository.Query(
        q.from(), to, keys, List.copyOf(q.severities()), q.critical());
  }

  private List<Line> alertLines(EventScope s, EventQuery q, Instant to, int fetch) {
    List<Line> out = new ArrayList<>();
    NdmAlertTransitionRepository repository = alertTransitions.getIfAvailable();
    if (s.devices().isEmpty() || repository == null) {
      return out;
    }
    Map<String, NdmDevice> byKey = deviceKeys(s);
    List<NdmAlertTransitionRepository.Transition> found;
    try {
      found = repository.newest(alertQuery(s, q, to), fetch);
    } catch (RuntimeException e) {
      warn("network alert transitions", e);
      return out;
    }
    int seq = 0;
    for (NdmAlertTransitionRepository.Transition t : found) {
      NdmDevice d = device(byKey, t.namespace(), t.device());
      String id = t.id().toString();
      NetworkFleetDtos.FleetEvent e =
          new NetworkFleetDtos.FleetEvent(
              "a:" + id,
              NetworkQueries.millis(t.ts()),
              "alert",
              t.severity(),
              d == null ? null : network.ref(d),
              "RESOLVED".equals(t.toState()) ? "resolved" : "firing",
              null,
              groupValue(t.groupValues(), NdmTags.INTERFACE),
              null,
              null,
              null,
              null,
              null,
              null,
              null,
              null,
              id,
              t.ruleName());
      out.add(new Line(e, 0, seq++));
    }
    return out;
  }

  private static Map<String, NdmDevice> deviceKeys(EventScope s) {
    Map<String, NdmDevice> out = new HashMap<>();
    for (NdmDevice d : s.devices().values()) {
      out.put(d.namespace() + "\u0000" + d.displayName(), d);
      out.putIfAbsent("\u0000\u0000" + d.displayName(), d);
    }
    return out;
  }

  private static @Nullable NdmDevice device(
      Map<String, NdmDevice> byKey, @Nullable String ns, @Nullable String name) {
    if (name == null) {
      return null;
    }
    return ns == null ? byKey.get("\u0000\u0000" + name) : byKey.get(ns + "\u0000" + name);
  }

  private static @Nullable String groupValue(@Nullable String json, String key) {
    if (json == null) {
      return null;
    }
    try {
      JsonNode n = JSON.readTree(json);
      JsonNode v = n == null ? null : n.get(key);
      return v == null || !v.isString() ? null : v.asString();
    } catch (JacksonException e) {
      return null;
    }
  }

  // --- event stats ---

  /** The bucket step of a range: the smallest of the steps with at most 360 buckets. */
  static int step(Duration range) {
    long s = Math.max(1, range.toSeconds());
    for (int c : STEPS) {
      if ((s + c - 1) / c <= MAX_BUCKETS) {
        return c;
      }
    }
    return STEPS[STEPS.length - 1];
  }

  NetworkFleetDtos.EventStats stats(ArgosPrincipal principal, EventQuery q) {
    EventScope s = eventScope(principal, q);
    int step = step(Duration.between(q.from(), q.to()));
    long first = Math.floorDiv(q.from().getEpochSecond(), step) * step;
    int n = (int) Math.max(1, (q.to().getEpochSecond() - first + step - 1) / step);
    int[][] counts = new int[n][4];
    Map<Long, int[]> byDevice = new HashMap<>();
    TimeQueries t = time.getIfAvailable();
    if (wants(q, "state") && !s.devices().isEmpty()) {
      TimeQueries st = events.stored() ? t : null;
      if (st != null) {
        QueryParams p = eventParams(s, q, q.to()).uint32("step", step).uint32("limit", n + 1L);
        for (QueryRow r : st.run("ndm/fleet_events_hist", p)) {
          add(
              counts,
              first,
              step,
              r.getInstant("b"),
              0,
              (int) r.getLong("n"),
              (int) r.getLong("critical"));
        }
        QueryParams d = eventParams(s, q, q.to()).uint32("limit", STATS_DEVICES * 4L);
        for (QueryRow r : st.run("ndm/fleet_events_by_device", d)) {
          byDevice.computeIfAbsent(r.getLong("d"), k -> new int[3])[0] += (int) r.getLong("n");
        }
      } else {
        for (Line l : stateLines(s, q, q.to(), NdmEventStore.TOTAL)) {
          NetworkFleetDtos.FleetEvent e = l.event();
          add(counts, first, step, e.ts(), 0, 1, "critical".equals(e.severity()) ? 1 : 0);
          if (e.device() != null) {
            byDevice.computeIfAbsent(EntityIds.parse(e.device().entityId()), k -> new int[3])[0]++;
          }
        }
      }
    }
    if (wants(q, "trap") && t != null && (!s.devices().isEmpty() || s.withUnmatched())) {
      QueryParams p = trapParams(s, q, q.to()).uint32("step", step).uint32("limit", n + 1L);
      for (QueryRow r : t.run("ndm/fleet_traps_hist", p)) {
        add(
            counts,
            first,
            step,
            r.getInstant("b"),
            1,
            (int) r.getLong("n"),
            (int) r.getLong("critical"));
      }
      QueryParams d = trapParams(s, q, q.to()).uint32("limit", STATS_DEVICES * 4L);
      for (QueryRow r : t.run("ndm/fleet_traps_by_device", d)) {
        byDevice.computeIfAbsent(r.getLong("d"), k -> new int[3])[1] += (int) r.getLong("n");
      }
    }
    if (wants(q, "alert") && !s.devices().isEmpty()) {
      alertStats(s, q, step, first, counts, byDevice);
    }
    List<NetworkFleetDtos.Bucket> buckets = new ArrayList<>(n);
    int state = 0;
    int trap = 0;
    int alert = 0;
    for (int i = 0; i < n; i++) {
      int[] c = counts[i];
      buckets.add(
          new NetworkFleetDtos.Bucket(
              Instant.ofEpochSecond(first + (long) i * step), c[0], c[1], c[2], c[3]));
      state += c[0];
      trap += c[1];
      alert += c[2];
    }
    List<NetworkFleetDtos.DeviceCount> devices = new ArrayList<>();
    for (Map.Entry<Long, int[]> e : byDevice.entrySet()) {
      int[] c = e.getValue();
      NdmDevice d = s.devices().get(e.getKey());
      if (d == null && e.getKey() != 0) {
        continue;
      }
      devices.add(
          new NetworkFleetDtos.DeviceCount(
              d == null ? null : network.ref(d), c[0], c[1], c[2], c[0] + c[1] + c[2]));
    }
    devices.sort(
        Comparator.comparingInt(NetworkFleetDtos.DeviceCount::total)
            .reversed()
            .thenComparing(c -> c.device() == null ? "" : c.device().name()));
    TrapService ts = traps.getIfAvailable();
    return new NetworkFleetDtos.EventStats(
        step,
        buckets,
        head(devices, STATS_DEVICES),
        state,
        trap,
        alert,
        ts != null && ts.settings().enabled());
  }

  private static void add(
      int[][] counts, long first, int step, Instant bucket, int kind, int n, int critical) {
    int i = (int) ((bucket.getEpochSecond() - first) / step);
    if (i < 0 || i >= counts.length) {
      return;
    }
    counts[i][kind] += n;
    counts[i][3] += critical;
  }

  private void alertStats(
      EventScope s, EventQuery q, int step, long first, int[][] counts, Map<Long, int[]> byDevice) {
    NdmAlertTransitionRepository repository = alertTransitions.getIfAvailable();
    if (s.devices().isEmpty() || repository == null) {
      return;
    }
    Map<String, NdmDevice> byKey = deviceKeys(s);
    try {
      repository.each(
          alertQuery(s, q, q.to()),
          100_000,
          t -> {
            long b = Math.floorDiv(t.ts().getEpochSecond() - first, step) * step + first;
            add(
                counts,
                first,
                step,
                Instant.ofEpochSecond(b),
                2,
                1,
                "critical".equals(t.severity()) ? 1 : 0);
            NdmDevice d = device(byKey, t.namespace(), t.device());
            if (d != null) {
              byDevice.computeIfAbsent(d.entityId(), k -> new int[3])[2]++;
            }
          });
    } catch (RuntimeException e) {
      warn("network alert counts", e);
    }
  }

  // --- performance (docs/26 3.1.7) ---

  NetworkFleetDtos.Top top(
      ArgosPrincipal principal,
      String key,
      Instant from,
      Instant to,
      int limit,
      List<String> teams,
      @Nullable HttpServletRequest request) {
    TopSpec spec = RANKINGS.get(key);
    List<NdmDevice> devices = scope(principal, teams);
    Map<Long, NdmDevice> deviceOf = new HashMap<>();
    Map<Long, String> ifName = new HashMap<>();
    List<Long> entities = new ArrayList<>();
    for (NdmDevice d : devices) {
      if (!spec.iface()) {
        deviceOf.put(d.entityId(), d);
        entities.add(d.entityId());
        continue;
      }
      DeviceState mem = runner.memory(d.id());
      if (mem == null) {
        continue;
      }
      for (DeviceState.Interface i : mem.interfaces()) {
        Long e = i.record.entityId();
        if (i.record.monitored() && e != null) {
          deviceOf.put(e, d);
          ifName.put(e, i.record.displayName());
          entities.add(e);
        }
      }
    }
    TimeQueries t = time.getIfAvailable();
    if (t == null) {
      return new NetworkFleetDtos.Top(key, spec.unit(), "raw", List.of());
    }
    SourcePlan plan =
        t.sources().plan(from, to, null, MAX_TOP_RANGE, t.sources().metrics(), request);
    if (entities.isEmpty()) {
      return new NetworkFleetDtos.Top(key, spec.unit(), plan.source().value(), List.of());
    }
    QueryParams p =
        QueryParams.create()
            .uint64Array("entities", entities)
            .string("name", spec.metric())
            .string("order", spec.order())
            .uint32("limit", limit);
    List<NetworkFleetDtos.TopRow> rows = new ArrayList<>();
    for (QueryRow r : t.run("ndm/top.outer", "ndm/top", plan, p)) {
      long e = r.getLong("e");
      NdmDevice d = deviceOf.get(e);
      if (d == null) {
        continue;
      }
      Double avg = r.getDoubleOrNull("avg_v");
      Double max = r.getDoubleOrNull("max_v");
      Double sum = r.getDoubleOrNull("sum_v");
      Double value =
          switch (spec.order()) {
            case "max" -> max;
            case "sum" -> sum;
            default -> avg;
          };
      if (spec.availability()) {
        value = avg == null ? null : round(Math.max(0, Math.min(1, 1 - avg)), 6);
        max = null;
      }
      rows.add(
          new NetworkFleetDtos.TopRow(
              rows.size() + 1,
              network.ref(d),
              spec.iface() ? EntityIds.format(e) : null,
              spec.iface() ? ifName.get(e) : null,
              value,
              avg,
              max));
    }
    return new NetworkFleetDtos.Top(key, spec.unit(), plan.source().value(), rows);
  }

  // --- capacity (docs/26 3.1.7) ---

  NetworkFleetDtos.Capacity capacity(ArgosPrincipal principal, List<String> teams, int limit) {
    Instant now = clock.instant();
    LocalDate today = LocalDate.ofInstant(now, ZoneOffset.UTC);
    LocalDate firstDay = today.minusDays(NetworkCapacityForecast.WINDOW_DAYS);
    Instant from = firstDay.atStartOfDay(ZoneOffset.UTC).toInstant();
    Instant to = today.atStartOfDay(ZoneOffset.UTC).toInstant();
    List<NdmDevice> devices = scope(principal, teams);
    Map<Long, NdmDevice> deviceOf = new HashMap<>();
    Map<Long, InterfaceRecord> records = new HashMap<>();
    List<Long> entities = new ArrayList<>();
    for (NdmDevice d : devices) {
      DeviceState mem = runner.memory(d.id());
      if (mem == null) {
        continue;
      }
      for (DeviceState.Interface i : mem.interfaces()) {
        Long e = i.record.entityId();
        if (i.record.monitored() && e != null && entities.size() < MAX_CAPACITY_INTERFACES) {
          deviceOf.put(e, d);
          records.put(e, i.record);
          entities.add(e);
        }
      }
    }
    Map<Long, List<@Nullable Double>> daily = new HashMap<>();
    TimeQueries t = time.getIfAvailable();
    if (t != null && !entities.isEmpty()) {
      QueryParams p =
          QueryParams.create()
              .uint64Array("entities", entities)
              .dateTime("from", from)
              .dateTime("to", to)
              .uint32("limit", (long) entities.size() * (NetworkCapacityForecast.WINDOW_DAYS + 1));
      for (QueryRow r : t.run("ndm/capacity", p)) {
        LocalDate d;
        try {
          d = LocalDate.parse(r.getString("d"));
        } catch (RuntimeException e) {
          continue;
        }
        int i = (int) ChronoUnit.DAYS.between(firstDay, d);
        if (i < 0 || i >= NetworkCapacityForecast.WINDOW_DAYS) {
          continue;
        }
        List<@Nullable Double> series =
            daily.computeIfAbsent(
                r.getLong("e"),
                k -> {
                  List<@Nullable Double> l = new ArrayList<>();
                  for (int j = 0; j < NetworkCapacityForecast.WINDOW_DAYS; j++) {
                    l.add(null);
                  }
                  return l;
                });
        Double v = r.getDoubleOrNull("p95");
        series.set(i, v == null ? null : round(v, 2));
      }
    }
    List<NetworkFleetDtos.CapacityRow> rows = new ArrayList<>();
    int withForecast = 0;
    for (Long e : entities) {
      List<@Nullable Double> series = daily.get(e);
      if (series == null) {
        continue;
      }
      NetworkCapacityForecast.Result f = NetworkCapacityForecast.forecast(series, firstDay, today);
      if ("forecast".equals(f.status())) {
        withForecast++;
      }
      InterfaceRecord r = records.get(e);
      rows.add(
          new NetworkFleetDtos.CapacityRow(
              network.ref(deviceOf.get(e)),
              EntityIds.format(e),
              r.displayName(),
              r.ifAlias(),
              f.days(),
              f.lastP95(),
              f.slope(),
              f.rSquared(),
              f.date80() == null ? null : f.date80().toString(),
              f.date90() == null ? null : f.date90().toString(),
              f.status(),
              series));
    }
    rows.sort(
        Comparator.comparing(
                NetworkFleetDtos.CapacityRow::date80,
                Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(
                NetworkFleetDtos.CapacityRow::date90,
                Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(
                NetworkFleetDtos.CapacityRow::slope,
                Comparator.nullsLast(Comparator.reverseOrder()))
            .thenComparing(NetworkFleetDtos.CapacityRow::interfaceEntityId));
    return new NetworkFleetDtos.Capacity(
        from, to, head(rows, Math.min(limit, MAX_CAPACITY_ROWS)), entities.size(), withForecast);
  }

  // --- device context (docs/26 3.2) ---

  NetworkFleetDtos.DeviceContext context(ArgosPrincipal principal, NdmDevice d) {
    Instant now = clock.instant();
    List<NetworkFleetDtos.OpenAlert> open = new ArrayList<>();
    for (ActiveAlert a : alertIndex().of(d)) {
      if (open.size() >= OVERVIEW_LIST) {
        break;
      }
      open.add(openAlert(a, d));
    }
    NetworkFleetDtos.Location location = locations(List.of(d.entityId())).get(d.entityId());
    List<NetworkDtos.EventRow> recent = List.of();
    try {
      recent = network.events(d, 0, now.minus(Duration.ofDays(7)), now, 10);
    } catch (RuntimeException e) {
      warn("recent device events", e);
    }
    Map<String, Integer> byState = new LinkedHashMap<>();
    for (String s : List.of("down", "unresponsive", "unknown", "up", "disabled")) {
      byState.put(s, 0);
    }
    int total = 0;
    int unmanaged = 0;
    for (NetworkDtos.NeighborRow n : network.neighbors(principal, d)) {
      total++;
      if (n.matchedDevice() == null) {
        unmanaged++;
      } else {
        byState.merge(n.matchedDevice().state(), 1, Integer::sum);
      }
    }
    return new NetworkFleetDtos.DeviceContext(
        since(d),
        open,
        location,
        recent,
        new NetworkFleetDtos.NeighborSummary(total, byState, unmanaged));
  }

  // --- helpers ---

  private static <T> List<T> head(List<T> list, int n) {
    return List.copyOf(list.subList(0, Math.min(n, list.size())));
  }

  private static double nz(@Nullable Double v) {
    return v == null ? 0 : v;
  }

  private static @Nullable Double max(@Nullable Double a, @Nullable Double b) {
    if (a == null) {
      return b;
    }
    return b == null ? a : Math.max(a, b);
  }

  private static @Nullable Double maxOf(float a, float b) {
    return max(NetworkQueries.finite(a), NetworkQueries.finite(b));
  }

  private static @Nullable Double finiteOrNull(@Nullable Double v) {
    return v == null || !Double.isFinite(v) ? null : v;
  }

  private static double round(double v, int digits) {
    double f = Math.pow(10, digits);
    return Math.round(v * f) / f;
  }

  private static boolean contains(@Nullable String s, String needle) {
    return s != null && s.toLowerCase(Locale.ROOT).contains(needle);
  }

  private static @Nullable String emptyToNull(@Nullable String s) {
    return s == null || s.isEmpty() ? null : s;
  }

  private static final AtomicLong LAST_WARN = new AtomicLong();

  /** At most one WARN a minute: a failing part shows as empty. */
  private static void warn(String what, RuntimeException e) {
    long now = System.nanoTime();
    long last = LAST_WARN.get();
    if ((last == 0 || now - last >= TimeUnit.MINUTES.toNanos(1))
        && LAST_WARN.compareAndSet(last, now)) {
      LOG.warn("Reading the {} failed, shown empty: {}", what, e.getClass().getSimpleName());
    }
  }
}
