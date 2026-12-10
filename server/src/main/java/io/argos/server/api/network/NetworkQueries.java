/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.network;

import io.argos.server.api.dashboard.TimeQueries;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.Role;
import io.argos.server.entity.api.EntityAccess;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityView;
import io.argos.server.integrations.spi.ItemStatus;
import io.argos.server.integrations.spi.snmp.NdmEvent;
import io.argos.server.integrations.spi.snmp.NdmTags;
import io.argos.server.metricstore.api.Aggregation;
import io.argos.server.metricstore.api.MetricQuery;
import io.argos.server.metricstore.api.MetricQueryResult;
import io.argos.server.metricstore.api.MetricQueryService;
import io.argos.server.ndm.NdmEventStore;
import io.argos.server.ndm.device.AddressRules;
import io.argos.server.ndm.device.NdmDevice;
import io.argos.server.ndm.inventory.HardwareRecord;
import io.argos.server.ndm.inventory.InterfaceRecord;
import io.argos.server.ndm.inventory.NeighborRecord;
import io.argos.server.ndm.metrics.InterfaceStatus;
import io.argos.server.ndm.profile.ProfileCatalog;
import io.argos.server.ndm.profile.ProfileService;
import io.argos.server.ndm.profile.ResolvedProfile;
import io.argos.server.ndm.runner.DeviceState;
import io.argos.server.ndm.runner.ItemHealth;
import io.argos.server.ndm.runner.SnmpRunner;
import io.argos.server.ndm.trap.TrapService;
import io.argos.server.storage.postgres.ndm.NdmDeviceRepository;
import io.argos.server.storage.postgres.ndm.NdmInventoryRepository;
import io.argos.server.storage.query.QueryParams;
import io.argos.server.storage.query.QueryRow;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * Builds the views of the network device API from the devices, the runner's memory, the inventory
 * and the event store, with the visibility of ADR-0011 C-307 (13) PD-5 ({@link EntityAccess}: an
 * administrator and an {@code all} user see every device, others the devices assigned to one of
 * their teams; interfaces follow their device). Lists are computed in memory (at most {@code
 * argos.ndm.max-devices} devices).
 */
@Service
public class NetworkQueries {

  /** Devices or interfaces per page at most. */
  static final int MAX_LIMIT = 200;

  /** Interface rates older than this are not shown (three 60-second interface polls and slack). */
  static final Duration RATES_FRESH = Duration.ofMinutes(4);

  /** Down devices listed in the summary at most. */
  static final int SUMMARY_DOWN = 50;

  /** The window of the summary's trap count. */
  static final Duration TRAPS_WINDOW = Duration.ofHours(1);

  private static final Logger LOG = LoggerFactory.getLogger(NetworkQueries.class);

  private final NdmDeviceRepository devices;
  private final NdmInventoryRepository inventory;
  private final SnmpRunner runner;
  private final ProfileService profiles;
  private final NdmEventStore events;
  private final ObjectProvider<EntityRegistry> registry;
  private final ObjectProvider<EntityAccess> access;
  private final ObjectProvider<MetricQueryService> metricQueries;
  private final ObjectProvider<TimeQueries> time;
  private final ObjectProvider<TrapService> traps;
  private final Clock clock;

  public NetworkQueries(
      NdmDeviceRepository devices,
      NdmInventoryRepository inventory,
      SnmpRunner runner,
      ProfileService profiles,
      NdmEventStore events,
      ObjectProvider<EntityRegistry> registry,
      ObjectProvider<EntityAccess> access,
      ObjectProvider<MetricQueryService> metricQueries,
      ObjectProvider<TimeQueries> time,
      ObjectProvider<TrapService> traps,
      Clock clock) {
    this.devices = devices;
    this.inventory = inventory;
    this.runner = runner;
    this.profiles = profiles;
    this.events = events;
    this.registry = registry;
    this.access = access;
    this.metricQueries = metricQueries;
    this.time = time;
    this.traps = traps;
    this.clock = clock;
  }

  // --- visibility ---

  /** The devices {@code principal} may see. */
  List<NdmDevice> visibleDevices(ArgosPrincipal principal) {
    List<NdmDevice> all = devices.list();
    Set<Long> ids = visibleIds(principal, all.stream().map(NdmDevice::entityId).toList());
    List<NdmDevice> out = new ArrayList<>();
    for (NdmDevice d : all) {
      if (ids.contains(d.entityId())) {
        out.add(d);
      }
    }
    return out;
  }

  Set<Long> visibleIds(ArgosPrincipal principal, Collection<Long> ids) {
    EntityAccess a = access.getIfAvailable();
    if (a == null) {
      return principal.hasRole(Role.ADMIN) ? Set.copyOf(ids) : Set.of();
    }
    Set<Long> v = a.visible(principal, ids);
    return v == null ? Set.of() : v;
  }

  /** The device of a NETWORK_DEVICE entity, or 404 (unknown or hidden). */
  NdmDevice device(ArgosPrincipal principal, String entityIdText) {
    long id = entityId(entityIdText);
    NdmDevice d = devices.findByEntity(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
    if (!visibleIds(principal, List.of(id)).contains(id)) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    return d;
  }

  /**
   * Every NETWORK_DEVICE entity named as a filter exists and is visible to the caller, or 404 like
   * an unknown id (SEC-135: a hidden device is not told apart from a missing one).
   */
  void requireVisible(ArgosPrincipal principal, List<Long> entityIds) {
    if (entityIds.isEmpty()) {
      return;
    }
    Set<Long> visible = visibleIds(principal, entityIds);
    for (Long id : entityIds) {
      if (!visible.contains(id) || devices.findByEntity(id).isEmpty()) {
        throw new ApiException(ErrorCode.NOT_FOUND);
      }
    }
  }

  static long entityId(String text) {
    try {
      return EntityIds.parse(text);
    } catch (IllegalArgumentException e) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("entityId", "invalid");
    }
  }

  // --- summary and list ---

  NetworkDtos.Summary summary(ArgosPrincipal principal) {
    List<NdmDevice> visible = visibleDevices(principal);
    Map<String, Integer> byState = new LinkedHashMap<>();
    for (String s : List.of("unknown", "up", "unresponsive", "down", "disabled")) {
      byState.put(s, 0);
    }
    List<NetworkDtos.DeviceRef> down = new ArrayList<>();
    int criticalDown = 0;
    int errors = 0;
    for (NdmDevice d : visible) {
      String state = state(d);
      byState.merge(state, 1, Integer::sum);
      if ("down".equals(state) && down.size() < SUMMARY_DOWN) {
        down.add(ref(d));
      }
      if (runner.worst(d.id()).orElse(ItemStatus.OK) == ItemStatus.CRITICAL && d.enabled()) {
        errors++;
      }
      DeviceState mem = runner.memory(d.id());
      if (mem != null) {
        for (DeviceState.Interface i : mem.interfaces()) {
          InterfaceRecord r = i.record;
          if (r.monitored()
              && r.critical()
              && r.everUp()
              && InterfaceStatus.DOWN.key().equals(i.status == null ? r.status() : i.status)) {
            criticalDown++;
          }
        }
      }
    }
    return new NetworkDtos.Summary(
        visible.size(), byState, down, criticalDown, errors, trapsLastHour(principal, visible));
  }

  /**
   * The summary's {@code traps_1h}: the notifications received in the last hour on the devices the
   * principal may see, unmatched ones for administrators only ({@code sql/ndm/traps_count.sql}: the
   * sum of {@code repeat_count}, so a repeat summary row counts its repeats). Null while trap
   * reception is off (off is not zero traps) or when ClickHouse cannot be read.
   */
  @Nullable Long trapsLastHour(ArgosPrincipal principal, List<NdmDevice> visible) {
    TrapService service = traps.getIfAvailable();
    TimeQueries t = time.getIfAvailable();
    if (service == null || t == null || !service.settings().enabled()) {
      return null;
    }
    boolean admin = principal.hasRole(Role.ADMIN);
    if (!admin && visible.isEmpty()) {
      return 0L;
    }
    Instant to = clock.instant();
    QueryParams p =
        QueryParams.create()
            .dateTime64("from", to.minus(TRAPS_WINDOW))
            .dateTime64("to", to)
            .int64("all_devices", admin ? 1 : 0)
            .uint64Array(
                "devices", admin ? List.of() : visible.stream().map(NdmDevice::entityId).toList())
            .int64("with_unmatched", admin ? 1 : 0);
    try {
      long n = 0;
      for (QueryRow r : t.run("ndm/traps_count", p)) {
        n = r.getLong("traps");
      }
      return n;
    } catch (RuntimeException e) {
      LOG.warn("Counting the SNMP traps of the last hour failed: {}", e.getClass().getSimpleName());
      return null;
    }
  }

  /** The list of {@code GET /network/devices}. */
  Page<NetworkDtos.DeviceRow> list(
      ArgosPrincipal principal, Filter f, String sort, int limit, @Nullable String cursor) {
    List<NdmDevice> visible = visibleDevices(principal);
    Map<Long, EntityView> views = views(visible.stream().map(NdmDevice::entityId).toList());
    List<NetworkDtos.DeviceRow> rows = new ArrayList<>();
    for (NdmDevice d : visible) {
      NetworkDtos.DeviceRow row = row(d, views.get(d.entityId()));
      if (f.matches(d, row)) {
        rows.add(row);
      }
    }
    rows.sort(comparator(sort));
    return page(rows, limit, cursor);
  }

  NetworkDtos.DeviceRow row(NdmDevice d, @Nullable EntityView view) {
    DeviceState mem = runner.memory(d.id());
    int up = 0;
    int total = 0;
    int monitored = 0;
    if (mem != null) {
      for (DeviceState.Interface i : mem.interfaces()) {
        total++;
        if (i.record.monitored()) {
          monitored++;
        }
        String s = i.status == null ? i.record.status() : i.status;
        if (InterfaceStatus.UP.key().equals(s)) {
          up++;
        }
      }
    }
    String profile = runner.profiles().getOrDefault(d.id(), d.profileName());
    String type = deviceType(profile);
    List<String> teams = teams(view);
    return new NetworkDtos.DeviceRow(
        EntityIds.format(d.entityId()),
        d.id().toString(),
        d.displayName(),
        AddressRules.text(d.address()),
        d.port(),
        d.namespace(),
        state(d),
        d.inventory().vendor(),
        d.inventory().model(),
        type,
        profile,
        d.inventory().osVersion(),
        d.inventory().sysName(),
        mem == null ? null : finite(mem.cpuPercent),
        mem == null ? null : finite(mem.memoryPercent),
        mem == null ? null : finite(mem.uptimeSeconds),
        mem == null ? null : finite(mem.responseMs),
        up,
        total,
        monitored,
        millis(d.lastPollAt()),
        teams,
        runner.worst(d.id()).orElse(ItemStatus.UNKNOWN).key(),
        0,
        null,
        null);
  }

  NetworkDtos.DeviceDetail detail(ArgosPrincipal principal, NdmDevice d) {
    EntityView view = views(List.of(d.entityId())).get(d.entityId());
    NetworkDtos.DeviceRow row = row(d, view);
    NdmDevice.Inventory inv = d.inventory();
    return new NetworkDtos.DeviceDetail(
        row,
        inv.sysDescr(),
        inv.sysObjectId(),
        inv.sysContact(),
        inv.sysLocation(),
        inv.serial(),
        d.engineId(),
        d.counterBits() == 0 ? null : d.counterBits(),
        d.profileVersion() == 0 ? null : d.profileVersion(),
        d.profilePin() != null,
        millis(d.stateSince()),
        millis(d.lastInventoryAt()),
        d.source(),
        d.enabled(),
        availability(principal, d));
  }

  /**
   * Availability = 1 - the average of {@code snmp_device_down} (docs/24 section 12.2). The metric
   * store selects series by reserved tags only, so the device is named by {@code device_namespace}
   * and {@code device} (its display name): two devices with the same name in one namespace share
   * the figure (the UI shows names; the identity is unique).
   */
  NetworkDtos.Availability availability(ArgosPrincipal principal, NdmDevice d) {
    MetricQueryService q = metricQueries.getIfAvailable();
    if (q == null) {
      return new NetworkDtos.Availability(null, null, null);
    }
    Map<String, List<String>> filters = new LinkedHashMap<>();
    filters.put(NdmTags.DEVICE_NAMESPACE, List.of(d.namespace()));
    filters.put(NdmTags.DEVICE, List.of(d.displayName()));
    Instant now = clock.instant().truncatedTo(ChronoUnit.MINUTES);
    return new NetworkDtos.Availability(
        ratio(q, principal, "snmp_device_down", filters, now.minus(Duration.ofHours(24)), now),
        ratio(q, principal, "snmp_device_down", filters, now.minus(Duration.ofDays(7)), now),
        ratio(q, principal, "snmp_device_down", filters, now.minus(Duration.ofDays(30)), now));
  }

  /** 1 - the average of a 0/1 down metric over a range, or null without data. */
  private static @Nullable Double ratio(
      MetricQueryService q,
      ArgosPrincipal principal,
      String metric,
      Map<String, List<String>> filters,
      Instant from,
      Instant to) {
    try {
      MetricQueryResult r = q.query(availabilityQuery(metric, filters, from, to), principal);
      if (r == null || r.series().isEmpty()) {
        return null;
      }
      double sum = 0;
      int n = 0;
      for (Double v : r.series().get(0).values()) {
        if (v != null && !v.isNaN()) {
          sum += v;
          n++;
        }
      }
      return n == 0 ? null : Math.max(0, Math.min(1, 1 - sum / n));
    } catch (RuntimeException e) {
      warnAvailabilityFailure(metric, e);
      return null;
    }
  }

  /**
   * The metric query of an availability figure. The step is left to the metric store (automatic
   * step, at most {@code MetricStoreLimits.AUTO_MAX_STEPS} buckets): the window itself (7 or 30
   * days) is not a supported step, and such a query failed, so the 7-day and 30-day figures were
   * always empty. The figure is the average of the bucket averages that have data.
   */
  static MetricQuery availabilityQuery(
      String metric, Map<String, List<String>> filters, Instant from, Instant to) {
    return new MetricQuery(
        metric, filters, Aggregation.AVG, Aggregation.AVG, List.of(), from, to, null);
  }

  private static final AtomicLong LAST_AVAILABILITY_WARN = new AtomicLong();

  /** At most one WARN a minute: a failing availability query shows as an empty figure. */
  private static void warnAvailabilityFailure(String metric, RuntimeException e) {
    long now = System.nanoTime();
    long last = LAST_AVAILABILITY_WARN.get();
    if ((last == 0 || now - last >= TimeUnit.MINUTES.toNanos(1))
        && LAST_AVAILABILITY_WARN.compareAndSet(last, now)) {
      LOG.warn(
          "An availability query of {} failed, the figure is shown empty: {}",
          metric,
          e.getClass().getSimpleName());
    }
  }

  // --- interfaces, hardware, neighbours, events, monitoring ---

  Page<NetworkDtos.InterfaceRow> interfaces(
      NdmDevice d,
      String monitored,
      @Nullable String state,
      @Nullable Boolean critical,
      String sort,
      int limit,
      @Nullable String cursor) {
    List<NetworkDtos.InterfaceRow> rows = new ArrayList<>();
    for (InterfaceRecord r : inventory.interfaces(d.id())) {
      if ("true".equals(monitored) && !r.monitored()) {
        continue;
      }
      if ("false".equals(monitored) && r.monitored()) {
        continue;
      }
      NetworkDtos.InterfaceRow row = interfaceRow(d, r);
      if (state != null && !state.equals(row.status())) {
        continue;
      }
      if (critical != null && critical != r.critical()) {
        continue;
      }
      rows.add(row);
    }
    Comparator<NetworkDtos.InterfaceRow> c =
        switch (sort) {
          case "name" ->
              Comparator.comparing(NetworkDtos.InterfaceRow::name, String.CASE_INSENSITIVE_ORDER);
          case "status" ->
              Comparator.comparing(NetworkDtos.InterfaceRow::status)
                  .thenComparingLong(NetworkDtos.InterfaceRow::ifIndex);
          case "utilization" -> byRate(NetworkQueries::utilization);
          case "traffic" -> byRate(NetworkQueries::traffic);
          case "errors" -> byRate(NetworkQueries::errors);
          default -> Comparator.comparingLong(NetworkDtos.InterfaceRow::ifIndex);
        };
    rows.sort(c);
    return page(rows, limit, cursor);
  }

  NetworkDtos.InterfaceRow interfaceRow(NdmDevice d, InterfaceRecord r) {
    DeviceState mem = runner.memory(d.id());
    String status = r.status();
    NetworkDtos.Rates rates = null;
    if (mem != null) {
      DeviceState.Interface i = mem.byIndex(r.ifIndex());
      if (i != null && i.record.basis().equals(r.basis())) {
        if (i.status != null) {
          status = i.status;
        }
        rates = rates(i);
      }
    }
    Long speed = r.customSpeedIn();
    if (speed == null) {
      speed =
          r.highSpeed() > 0
              ? Long.valueOf(r.highSpeed() * 1_000_000L)
              : r.speed() > 0 && r.speed() < 4_294_967_295L ? Long.valueOf(r.speed()) : null;
    }
    return new NetworkDtos.InterfaceRow(
        r.entityId() == null ? null : EntityIds.format(r.entityId()),
        r.ifIndex(),
        r.basis(),
        r.displayName(),
        r.ifName(),
        r.ifDescr(),
        r.ifAlias(),
        r.ifType(),
        r.mac(),
        status,
        r.adminStatus(),
        r.operStatus(),
        r.everUp(),
        speed,
        r.customSpeedIn(),
        r.customSpeedOut(),
        r.expectedSpeed(),
        r.maxSpeed30d(),
        r.counterBits() == 0 ? null : r.counterBits(),
        r.monitored(),
        r.monitorOverride(),
        r.filterReason(),
        r.critical(),
        r.criticalAuto(),
        r.criticalOverride(),
        r.metricGroups(),
        r.lastChange() < 0 ? null : r.lastChange(),
        millis(r.lastSeen()),
        r.monitored() ? rates : null);
  }

  /** The last rates of an interface while they are fresh (three default interface intervals). */
  private NetworkDtos.@Nullable Rates rates(DeviceState.Interface i) {
    DeviceState.LastRates x = i.lastRates;
    if (x == null || x.at.isBefore(clock.instant().minus(RATES_FRESH))) {
      return null;
    }
    return new NetworkDtos.Rates(
        millis(x.at),
        finite(x.bpsIn),
        finite(x.bpsOut),
        finite(x.utilIn),
        finite(x.utilOut),
        finite(x.ppsIn),
        finite(x.ppsOut),
        finite(x.errorPercentIn),
        finite(x.errorPercentOut),
        finite(x.discardPercentIn),
        finite(x.discardPercentOut));
  }

  /** Highest first, interfaces without the value last, then by ifIndex. */
  private static Comparator<NetworkDtos.InterfaceRow> byRate(
      java.util.function.Function<NetworkDtos.InterfaceRow, @Nullable Double> f) {
    return Comparator.comparing(f, Comparator.nullsLast(Comparator.<Double>reverseOrder()))
        .thenComparingLong(NetworkDtos.InterfaceRow::ifIndex);
  }

  private static @Nullable Double utilization(NetworkDtos.InterfaceRow r) {
    return r.rates() == null
        ? null
        : max(r.rates().inUtilizationPercent(), r.rates().outUtilizationPercent());
  }

  private static @Nullable Double traffic(NetworkDtos.InterfaceRow r) {
    return r.rates() == null ? null : max(r.rates().inBps(), r.rates().outBps());
  }

  private static @Nullable Double errors(NetworkDtos.InterfaceRow r) {
    return r.rates() == null ? null : max(r.rates().inErrorPercent(), r.rates().outErrorPercent());
  }

  private static @Nullable Double max(@Nullable Double a, @Nullable Double b) {
    if (a == null) {
      return b;
    }
    return b == null ? a : Double.valueOf(Math.max(a, b));
  }

  /** The interface of a NETWORK_INTERFACE entity with its device, or 404. */
  NetworkDtos.InterfaceDetail interfaceDetail(ArgosPrincipal principal, String entityIdText) {
    long id = entityId(entityIdText);
    InterfaceRecord r =
        inventory.interfaceByEntity(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
    NdmDevice d =
        devices.find(r.deviceId()).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
    if (!visibleIds(principal, List.of(d.entityId())).contains(d.entityId())) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    return new NetworkDtos.InterfaceDetail(
        interfaceRow(d, r), ref(d), interfaceAvailability(principal, d, r));
  }

  /**
   * Interface availability = 1 - the average of {@code snmp_if_link_down} (docs/24 sections 6.5,
   * 12.2): the share of time a critical-capable link that was up once was not down. Unmonitored
   * interfaces have no series (null).
   */
  NetworkDtos.Availability interfaceAvailability(
      ArgosPrincipal principal, NdmDevice d, InterfaceRecord r) {
    MetricQueryService q = metricQueries.getIfAvailable();
    if (q == null || !r.monitored()) {
      return new NetworkDtos.Availability(null, null, null);
    }
    Map<String, List<String>> filters = new LinkedHashMap<>();
    filters.put(NdmTags.DEVICE_NAMESPACE, List.of(d.namespace()));
    filters.put(NdmTags.DEVICE, List.of(d.displayName()));
    filters.put(NdmTags.INTERFACE, List.of(r.displayName()));
    Instant now = clock.instant().truncatedTo(ChronoUnit.MINUTES);
    return new NetworkDtos.Availability(
        ratio(q, principal, "snmp_if_link_down", filters, now.minus(Duration.ofHours(24)), now),
        ratio(q, principal, "snmp_if_link_down", filters, now.minus(Duration.ofDays(7)), now),
        ratio(q, principal, "snmp_if_link_down", filters, now.minus(Duration.ofDays(30)), now));
  }

  /** The interface record of an entity the principal may see (admin override), or 404. */
  InterfaceRecord interfaceRecord(String entityIdText) {
    long id = entityId(entityIdText);
    return inventory.interfaceByEntity(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
  }

  List<NetworkDtos.HardwareNode> hardware(NdmDevice d) {
    List<NetworkDtos.HardwareNode> out = new ArrayList<>();
    for (HardwareRecord h : inventory.hardware(d.id())) {
      out.add(
          new NetworkDtos.HardwareNode(
              h.entIndex(),
              h.parentIndex(),
              entClass(h.entClass()),
              h.name(),
              h.descr(),
              h.model(),
              h.serial(),
              h.firmware(),
              h.software(),
              h.hardwareRev(),
              h.fru()));
    }
    return out;
  }

  List<NetworkDtos.NeighborRow> neighbors(ArgosPrincipal principal, NdmDevice d) {
    Map<Long, String> names = new HashMap<>();
    for (InterfaceRecord r : inventory.interfaces(d.id())) {
      names.put(r.ifIndex(), r.displayName());
    }
    Map<UUID, NdmDevice> byId = new HashMap<>();
    List<NdmDevice> visible = visibleDevices(principal);
    for (NdmDevice v : visible) {
      byId.put(v.id(), v);
    }
    List<NetworkDtos.NeighborRow> out = new ArrayList<>();
    for (NeighborRecord n : inventory.neighbors(d.id())) {
      NdmDevice matched = n.matchedDeviceId() == null ? null : byId.get(n.matchedDeviceId());
      out.add(
          new NetworkDtos.NeighborRow(
              n.protocol(),
              n.localIfIndex(),
              names.get(n.localIfIndex()),
              n.remoteChassisId(),
              n.remotePortId(),
              n.remoteSysName(),
              n.remotePortDesc(),
              n.remoteMgmtAddress() == null ? null : AddressRules.text(n.remoteMgmtAddress()),
              matched == null ? null : ref(matched),
              millis(n.lastSeen())));
    }
    return out;
  }

  /**
   * The device's state events in [from, to), newest first: from ClickHouse {@code ndm_event} (CH
   * V010) when the server stores them there, else from the memory of the event store.
   */
  List<NetworkDtos.EventRow> events(
      NdmDevice d, long interfaceEntityId, Instant from, Instant to, int limit) {
    List<NetworkDtos.EventRow> out = new ArrayList<>();
    TimeQueries t = events.stored() ? time.getIfAvailable() : null;
    if (t != null) {
      QueryParams p =
          QueryParams.create()
              .uint64("device", d.entityId())
              .uint64("iface", interfaceEntityId)
              .dateTime64("from", from)
              .dateTime64("to", to)
              .uint32("limit", limit);
      for (QueryRow r : t.run("ndm/events", p)) {
        long iface = r.getLong("interface_entity_id");
        out.add(
            new NetworkDtos.EventRow(
                millis(r.getInstant("ts")),
                r.getString("type"),
                iface == 0 ? null : EntityIds.format(iface),
                emptyToNull(r.getString("from_state")),
                emptyToNull(r.getString("to_state")),
                emptyToNull(r.getString("detail"))));
      }
      return out;
    }
    for (NdmEvent e : events.query(d.entityId(), interfaceEntityId, from, to, limit)) {
      out.add(
          new NetworkDtos.EventRow(
              millis(e.ts()),
              e.type().key(),
              e.interfaceEntityId() == 0 ? null : EntityIds.format(e.interfaceEntityId()),
              e.from(),
              e.to(),
              e.detail()));
    }
    return out;
  }

  NetworkDtos.Monitoring monitoring(NdmDevice d, boolean runnerEnabled) {
    List<NetworkDtos.ItemView> items = new ArrayList<>();
    for (ItemHealth h : runner.health(d.id())) {
      items.add(
          new NetworkDtos.ItemView(
              h.item(),
              h.enabled(),
              h.intervalSeconds(),
              h.status().key(),
              h.reason(),
              h.hint(),
              millis(h.lastRunAt()),
              millis(h.lastSuccessAt()),
              h.durationMs(),
              h.requests(),
              h.varBinds(),
              h.getBatch(),
              h.maxRepetitions(),
              h.budgetExceededInARow(),
              h.facts()));
    }
    return new NetworkDtos.Monitoring(
        EntityIds.format(d.entityId()),
        state(d),
        runner.worst(d.id()).orElse(ItemStatus.UNKNOWN).key(),
        runnerEnabled,
        items);
  }

  NetworkDtos.Profiles profiles() {
    ProfileCatalog cat = profiles.catalog();
    Map<String, Integer> use = new HashMap<>();
    for (String p : runner.profiles().values()) {
      use.merge(p, 1, Integer::sum);
    }
    List<NetworkDtos.ProfileRow> rows = new ArrayList<>();
    for (ProfileCatalog.Entry e : cat.entries()) {
      ResolvedProfile p = e.profile();
      rows.add(
          new NetworkDtos.ProfileRow(
              p.name(),
              p.version(),
              p.definition().origin().key(),
              e.overridesBuiltin(),
              use.getOrDefault(p.name(), 0),
              p.chain(),
              p.vendor(),
              p.type() == null ? null : p.type().key(),
              p.metrics().size(),
              p.definition().sysObjectIds().stream().map(Object::toString).toList(),
              p.definition().description()));
    }
    List<NetworkDtos.ProfileProblem> problems = new ArrayList<>();
    for (ProfileCatalog.Problem p : cat.problems()) {
      problems.add(
          new NetworkDtos.ProfileProblem(p.origin().key(), p.file(), p.profile(), p.errors()));
    }
    return new NetworkDtos.Profiles(rows, problems, cat.builtinConflicts());
  }

  // --- helpers ---

  NetworkDtos.DeviceRef ref(NdmDevice d) {
    return new NetworkDtos.DeviceRef(
        EntityIds.format(d.entityId()),
        d.id().toString(),
        d.displayName(),
        AddressRules.text(d.address()),
        state(d));
  }

  /** The device type key of a profile, or null. */
  @Nullable String deviceType(@Nullable String profile) {
    if (profile == null) {
      return null;
    }
    return profiles
        .catalog()
        .get(profile)
        .map(ResolvedProfile::type)
        .map(t -> t.key())
        .orElse(null);
  }

  String state(NdmDevice d) {
    if (!d.enabled()) {
      return "disabled";
    }
    return runner.state(d.id()).orElse(d.state());
  }

  Map<Long, EntityView> views(Collection<Long> ids) {
    EntityRegistry r = registry.getIfAvailable();
    if (r == null || ids.isEmpty()) {
      return Map.of();
    }
    Map<Long, EntityView> v = r.findAll(ids);
    return v == null ? Map.of() : v;
  }

  static List<String> teams(@Nullable EntityView view) {
    if (view == null || view.tags() == null) {
      return List.of();
    }
    String joined = view.tags().get("team");
    if (joined == null || joined.isBlank()) {
      return List.of();
    }
    return Arrays.stream(joined.split(", ", -1)).filter(s -> !s.isBlank()).toList();
  }

  static Comparator<NetworkDtos.DeviceRow> comparator(String sort) {
    Comparator<NetworkDtos.DeviceRow> byName =
        Comparator.comparing(NetworkDtos.DeviceRow::name, String.CASE_INSENSITIVE_ORDER)
            .thenComparing(NetworkDtos.DeviceRow::entityId);
    return switch (sort) {
      case "state" ->
          Comparator.comparingInt((NetworkDtos.DeviceRow r) -> stateRank(r.state()))
              .thenComparing(byName);
      case "address" -> Comparator.comparing(NetworkDtos.DeviceRow::address).thenComparing(byName);
      case "cpu" -> descending(NetworkDtos.DeviceRow::cpuPercent, byName);
      case "memory" -> descending(NetworkDtos.DeviceRow::memoryPercent, byName);
      case "response" -> descending(NetworkDtos.DeviceRow::responseMs, byName);
      case "uptime" -> descending(NetworkDtos.DeviceRow::uptimeSeconds, byName);
      case "last_poll" ->
          Comparator.comparing(
                  NetworkDtos.DeviceRow::lastPollAt,
                  Comparator.nullsLast(Comparator.reverseOrder()))
              .thenComparing(byName);
      default -> byName;
    };
  }

  private static Comparator<NetworkDtos.DeviceRow> descending(
      java.util.function.Function<NetworkDtos.DeviceRow, @Nullable Double> f,
      Comparator<NetworkDtos.DeviceRow> then) {
    return Comparator.comparing(f, Comparator.nullsLast(Comparator.<Double>reverseOrder()))
        .thenComparing(then);
  }

  private static int stateRank(String state) {
    return switch (state) {
      case "down" -> 0;
      case "unresponsive" -> 1;
      case "unknown" -> 2;
      case "up" -> 3;
      default -> 4;
    };
  }

  /** An offset page: the cursor is the offset, opaque to clients. */
  static <T> Page<T> page(List<T> all, int limit, @Nullable String cursor) {
    int offset = 0;
    if (cursor != null && !cursor.isBlank()) {
      try {
        String text =
            new String(
                java.util.Base64.getUrlDecoder().decode(cursor),
                java.nio.charset.StandardCharsets.US_ASCII);
        if (!text.startsWith("o:")) {
          throw new IllegalArgumentException("cursor");
        }
        offset = Integer.parseInt(text.substring(2));
      } catch (IllegalArgumentException e) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail("cursor", "invalid");
      }
      if (offset < 0) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail("cursor", "invalid");
      }
    }
    int from = Math.min(offset, all.size());
    int to = Math.min(from + limit, all.size());
    String next =
        to < all.size()
            ? java.util.Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(("o:" + to).getBytes(java.nio.charset.StandardCharsets.US_ASCII))
            : null;
    return new Page<>(List.copyOf(all.subList(from, to)), next, all.size());
  }

  /**
   * A page.
   *
   * @param rows the rows
   * @param nextCursor the cursor of the next page, or null
   * @param total rows in all
   */
  record Page<T>(List<T> rows, @Nullable String nextCursor, int total) {}

  /** Filters of the device list. */
  record Filter(
      @Nullable String q,
      @Nullable String namespace,
      @Nullable String vendor,
      @Nullable String type,
      @Nullable String state,
      @Nullable String team,
      @Nullable String tagKey,
      @Nullable String tagValue) {

    boolean matches(NdmDevice d, NetworkDtos.DeviceRow row) {
      if (q != null) {
        String needle = q.toLowerCase(Locale.ROOT);
        boolean hit =
            contains(row.name(), needle)
                || contains(row.address(), needle)
                || contains(row.sysName(), needle);
        if (!hit) {
          return false;
        }
      }
      if (namespace != null && !namespace.equals(d.namespace())) {
        return false;
      }
      if (vendor != null && !vendor.equalsIgnoreCase(String.valueOf(row.vendor()))) {
        return false;
      }
      if (type != null && !type.equals(row.type())) {
        return false;
      }
      if (state != null && !state.equals(row.state())) {
        return false;
      }
      if (team != null && row.teams().stream().noneMatch(team::equalsIgnoreCase)) {
        return false;
      }
      if (tagKey != null) {
        String v = d.tags().get(tagKey);
        if (v == null || (tagValue != null && !tagValue.equals(v))) {
          return false;
        }
      }
      return true;
    }

    private static boolean contains(@Nullable String s, String needle) {
      return s != null && s.toLowerCase(Locale.ROOT).contains(needle);
    }
  }

  private static String entClass(int c) {
    return switch (c) {
      case 3 -> "chassis";
      case 4 -> "backplane";
      case 5 -> "container";
      case 6 -> "power_supply";
      case 7 -> "fan";
      case 8 -> "sensor";
      case 9 -> "module";
      case 10 -> "port";
      case 11 -> "stack";
      case 12 -> "cpu";
      default -> "other";
    };
  }

  static @Nullable Double finite(double v) {
    return Double.isNaN(v) || Double.isInfinite(v) ? null : v;
  }

  /**
   * A float of the runner's memory as the shortest decimal that reads back to it (37.3, not
   * 37.29999923706055), or null.
   */
  static @Nullable Double finite(float v) {
    return Float.isNaN(v) || Float.isInfinite(v) ? null : Double.valueOf(Float.toString(v));
  }

  private static @Nullable String emptyToNull(@Nullable String s) {
    return s == null || s.isEmpty() ? null : s;
  }

  static @Nullable Instant millis(@Nullable Instant i) {
    return i == null ? null : i.truncatedTo(ChronoUnit.MILLIS);
  }

  /** The device by its id (admin API) with its entity name. */
  Optional<NdmDevice> deviceById(UUID id) {
    return devices.find(id);
  }
}
