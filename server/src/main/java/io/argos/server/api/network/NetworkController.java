/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.network;

import io.argos.server.api.Envelope;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.api.query.ResponseEnvelope;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.config.ArgosProperties;
import io.argos.server.ndm.device.NdmDevice;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Network device monitoring for viewers: {@code /api/v1/network/*} (docs/24 section 11, ADR-0011
 * C-307). Visibility (PD-5): administrators and {@code all} users see every device, others the
 * devices assigned to one of their teams; interfaces, hardware, neighbours and events follow their
 * device; a hidden or unknown entity is 404.
 */
@RestController
@RequestMapping("/api/v1/network")
@RequiresRole(Role.VIEWER)
public class NetworkController {

  /** Events per request at most. */
  static final int MAX_EVENTS = 500;

  /** Event range at most. */
  static final Duration MAX_EVENT_RANGE = Duration.ofDays(90);

  private static final Set<String> DEVICE_SORTS =
      Set.of(
          "name",
          "state",
          "address",
          "cpu",
          "memory",
          "response",
          "uptime",
          "last_poll",
          "alerts",
          "location");
  private static final Set<String> INTERFACE_SORTS =
      Set.of("index", "name", "status", "utilization", "traffic", "errors");

  private final NetworkQueries queries;
  private final NetworkFleetQueries fleet;
  private final ArgosProperties properties;
  private final Clock clock;

  public NetworkController(
      NetworkQueries queries, NetworkFleetQueries fleet, ArgosProperties properties, Clock clock) {
    this.queries = queries;
    this.fleet = fleet;
    this.properties = properties;
    this.clock = clock;
  }

  /** The network summary of the devices the user may see. */
  @GetMapping("/summary")
  @Operation(
      operationId = "network_summary",
      summary = "Network summary",
      description =
          "Visible devices by state, the down devices (at most 50), critical links down and devices"
              + " with a critical collection item.")
  public Envelope<NetworkDtos.Summary> summary() {
    return Envelope.of(queries.summary(principal()));
  }

  /** The devices the user may see. */
  @GetMapping("/devices")
  @ArgosLimits(rowsMax = NetworkQueries.MAX_LIMIT)
  @Operation(
      operationId = "network_devices_list",
      summary = "List network devices",
      description =
          "Filters: q (name, address or sysName substring), namespace, vendor, type, state,"
              + " team, tag (key or key:value). sort: name (default), state, address, cpu,"
              + " memory, response, uptime, last_poll, alerts (critical open alerts first, then"
              + " the most), location (site, room, rack, U). limit 1 to 200 (default 50), cursor"
              + " from meta.next_cursor. Each row carries its open network alerts (count and"
              + " highest severity) and where it is mounted (docs/26 3.1.2).")
  public ResponseEnvelope<List<NetworkDtos.DeviceRow>> devices(
      @RequestParam(value = "q", required = false) @Nullable String q,
      @RequestParam(value = "namespace", required = false) @Nullable String namespace,
      @RequestParam(value = "vendor", required = false) @Nullable String vendor,
      @RequestParam(value = "type", required = false) @Nullable String type,
      @Parameter(
              schema =
                  @Schema(allowableValues = {"unknown", "up", "unresponsive", "down", "disabled"}))
          @RequestParam(value = "state", required = false)
          @Nullable String state,
      @RequestParam(value = "team", required = false) @Nullable String team,
      @RequestParam(value = "tag", required = false) @Nullable String tag,
      @RequestParam(value = "sort", required = false, defaultValue = "name") String sort,
      @RequestParam(value = "limit", required = false, defaultValue = "50") int limit,
      @RequestParam(value = "cursor", required = false) @Nullable String cursor) {
    if (!DEVICE_SORTS.contains(sort)) {
      throw new ApiException(ErrorCode.UNSUPPORTED_SORT)
          .detail("sort", sort.length() > 32 ? "invalid" : sort);
    }
    checkLimit(limit);
    String tagKey = null;
    String tagValue = null;
    if (tag != null && !tag.isBlank()) {
      int colon = tag.indexOf(':');
      tagKey = colon < 0 ? tag.strip() : tag.substring(0, colon).strip();
      tagValue = colon < 0 ? null : tag.substring(colon + 1).strip();
    }
    NetworkQueries.Page<NetworkDtos.DeviceRow> page =
        fleet.devices(
            principal(),
            new NetworkQueries.Filter(
                blank(q),
                blank(namespace),
                blank(vendor),
                blank(type),
                blank(state),
                blank(team),
                tagKey,
                tagValue),
            sort,
            limit,
            cursor);
    return envelope(page);
  }

  /** One device. */
  @GetMapping("/devices/{entityId}")
  @Operation(
      operationId = "network_devices_get",
      summary = "One network device",
      description =
          "Basic information, state, profile, the last values of the list and the availability"
              + " (1 - average of snmp_device_down) over 24 hours, 7 and 30 days.")
  public Envelope<NetworkDtos.DeviceDetail> device(@PathVariable("entityId") String entityId) {
    ArgosPrincipal p = principal();
    NdmDevice d = queries.device(p, entityId);
    return Envelope.of(queries.detail(p, d));
  }

  /** The interfaces of a device. */
  @GetMapping("/devices/{entityId}/interfaces")
  @ArgosLimits(rowsMax = NetworkQueries.MAX_LIMIT)
  @Operation(
      operationId = "network_interfaces_list",
      summary = "Interfaces of a network device",
      description =
          "monitored true (default), false or all; state (up, degraded, down, off, absent,"
              + " unknown); critical true or false; sort index (default), name, status,"
              + " utilization, traffic or errors (the higher of in and out of the last poll,"
              + " highest first; the device overview's top 5 is sort=utilization&limit=5); limit 1"
              + " to 200, cursor. Monitored interfaces carry the rates of their last poll.")
  public ResponseEnvelope<List<NetworkDtos.InterfaceRow>> interfaces(
      @PathVariable("entityId") String entityId,
      @Parameter(schema = @Schema(allowableValues = {"true", "false", "all"}))
          @RequestParam(value = "monitored", required = false, defaultValue = "true")
          String monitored,
      @RequestParam(value = "state", required = false) @Nullable String state,
      @RequestParam(value = "critical", required = false) @Nullable Boolean critical,
      @RequestParam(value = "sort", required = false, defaultValue = "index") String sort,
      @RequestParam(value = "limit", required = false, defaultValue = "50") int limit,
      @RequestParam(value = "cursor", required = false) @Nullable String cursor) {
    if (!Set.of("true", "false", "all").contains(monitored)) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("monitored", "true_false_all");
    }
    if (!INTERFACE_SORTS.contains(sort)) {
      throw new ApiException(ErrorCode.UNSUPPORTED_SORT).detail("sort", "invalid");
    }
    checkLimit(limit);
    NdmDevice d = queries.device(principal(), entityId);
    return envelope(queries.interfaces(d, monitored, blank(state), critical, sort, limit, cursor));
  }

  /** The physical entities of a device. */
  @GetMapping("/devices/{entityId}/hardware")
  @ArgosLimits(rowsMax = 2000)
  @Operation(
      operationId = "network_hardware_list",
      summary = "Hardware of a network device",
      description = "ENTITY-MIB nodes; build the tree with parent_index (0 = root).")
  public Envelope<List<NetworkDtos.HardwareNode>> hardware(
      @PathVariable("entityId") String entityId) {
    return Envelope.of(queries.hardware(queries.device(principal(), entityId)));
  }

  /** The LLDP and CDP neighbours of a device. */
  @GetMapping("/devices/{entityId}/neighbors")
  @ArgosLimits(rowsMax = 2048)
  @Operation(
      operationId = "network_neighbors_list",
      summary = "Neighbours of a network device",
      description =
          "LLDP and CDP neighbours; matched_device when the neighbour is a polled device the user"
              + " may see.")
  public Envelope<List<NetworkDtos.NeighborRow>> neighbors(
      @PathVariable("entityId") String entityId) {
    ArgosPrincipal p = principal();
    return Envelope.of(queries.neighbors(p, queries.device(p, entityId)));
  }

  /** The state events of a device. */
  @GetMapping("/devices/{entityId}/events")
  @ArgosLimits(rangeMax = "90d", rowsMax = MAX_EVENTS)
  @Operation(
      operationId = "network_events_list",
      summary = "State events of a network device",
      description =
          "from and to (ISO-8601, default the last 24 hours, at most 90 days), newest first,"
              + " limit 1 to 500 (default 200); interface (a NETWORK_INTERFACE entity of the"
              + " device) for that interface's events only (its status timeline).")
  public ResponseEnvelope<List<NetworkDtos.EventRow>> events(
      @PathVariable("entityId") String entityId,
      @RequestParam(value = "from", required = false) @Nullable String from,
      @RequestParam(value = "to", required = false) @Nullable String to,
      @Parameter(schema = @Schema(pattern = NetworkDtos.ID_PATTERN))
          @RequestParam(value = "interface", required = false)
          @Nullable String iface,
      @RequestParam(value = "limit", required = false, defaultValue = "200") int limit) {
    if (limit < 1 || limit > MAX_EVENTS) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED).detail("limit", "max_" + MAX_EVENTS);
    }
    Instant t = to == null ? clock.instant() : instant("to", to);
    Instant f = from == null ? t.minus(Duration.ofHours(24)) : instant("from", from);
    if (!f.isBefore(t)) {
      throw new ApiException(ErrorCode.RANGE_INVALID).detail("from", "after_to");
    }
    if (Duration.between(f, t).compareTo(MAX_EVENT_RANGE) > 0) {
      throw new ApiException(ErrorCode.RANGE_INVALID).detail("from", "max_90d");
    }
    NdmDevice d = queries.device(principal(), entityId);
    long ifEntity = iface == null || iface.isBlank() ? 0 : NetworkQueries.entityId(iface.strip());
    List<NetworkDtos.EventRow> rows = queries.events(d, ifEntity, f, t, limit);
    return ResponseEnvelope.builder(rows).range(f, t).truncated(rows.size() >= limit).build();
  }

  /** The collection status of a device. */
  @GetMapping("/devices/{entityId}/monitoring")
  @Operation(
      operationId = "network_monitoring_get",
      summary = "Collection status of a network device",
      description =
          "Per item: status, reason code (docs/24 3.6), hint, last run and success, duration,"
              + " requests, varbinds, the device's GET batch and GETBULK max-repetitions.")
  public Envelope<NetworkDtos.Monitoring> monitoring(@PathVariable("entityId") String entityId) {
    NdmDevice d = queries.device(principal(), entityId);
    return Envelope.of(queries.monitoring(d, properties.ndm().enabled()));
  }

  /** One interface. */
  @GetMapping("/interfaces/{entityId}")
  @Operation(
      operationId = "network_interfaces_get",
      summary = "One network interface",
      description =
          "The interface (monitored ones have an entity), its device and its availability (1 -"
              + " the average of snmp_if_link_down over 24 hours, 7 and 30 days).")
  public Envelope<NetworkDtos.InterfaceDetail> iface(@PathVariable("entityId") String entityId) {
    return Envelope.of(queries.interfaceDetail(principal(), entityId));
  }

  /** The profiles. */
  @GetMapping("/profiles")
  @Operation(
      operationId = "network_profiles_list",
      summary = "Network device profiles",
      description =
          "Built-in and user profiles with the devices that use them, files that could not be"
              + " used and their errors, and built-in conflicts.")
  public Envelope<NetworkDtos.Profiles> profiles() {
    return Envelope.of(queries.profiles());
  }

  // --- helpers ---

  static void checkLimit(int limit) {
    if (limit < 1 || limit > NetworkQueries.MAX_LIMIT) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED)
          .detail("limit", "max_" + NetworkQueries.MAX_LIMIT);
    }
  }

  static <T> ResponseEnvelope<List<T>> envelope(NetworkQueries.Page<T> page) {
    ResponseEnvelope.Builder<List<T>> b =
        ResponseEnvelope.builder(page.rows())
            .truncated(page.nextCursor() != null)
            .counts(page.rows().size(), page.total());
    if (page.nextCursor() != null) {
      b.nextCursor(page.nextCursor());
    }
    return b.build();
  }

  private static Instant instant(String field, String text) {
    try {
      return Instant.parse(text);
    } catch (DateTimeParseException e) {
      throw new ApiException(ErrorCode.RANGE_INVALID).detail(field, "iso8601");
    }
  }

  static @Nullable String blank(@Nullable String s) {
    return s == null || s.isBlank() ? null : s.strip();
  }

  static ArgosPrincipal principal() {
    return ArgosPrincipal.current().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
  }
}
