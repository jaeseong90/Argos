/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.network;

import io.argos.server.api.Envelope;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.api.openapi.ArgosSource;
import io.argos.server.api.query.ResponseEnvelope;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.ndm.device.NdmDevice;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The network area screens that span several devices: {@code /api/v1/network/{overview, interfaces,
 * events, events/stats, performance/top, performance/capacity}} and the context band of a device
 * (docs/26 section 3, ADR-0011 C-325). Viewers; every view holds only the devices the caller may
 * see (PD-5, SEC-135). {@code team} (repeatable, team names) narrows a view to the devices of those
 * teams, like the device list.
 */
@RestController
@RequestMapping("/api/v1/network")
@RequiresRole(Role.VIEWER)
public class NetworkFleetController {

  /** Team names of one request at most. */
  static final int MAX_TEAMS = 20;

  /** Device filters of one event request at most. */
  static final int MAX_DEVICE_FILTERS = 50;

  private final NetworkFleetQueries fleet;
  private final NetworkQueries network;
  private final Clock clock;

  public NetworkFleetController(NetworkFleetQueries fleet, NetworkQueries network, Clock clock) {
    this.fleet = fleet;
    this.network = network;
    this.clock = clock;
  }

  /** The network overview. */
  @GetMapping("/overview")
  @ArgosLimits(rowsMax = NetworkFleetQueries.OVERVIEW_LIST)
  @ArgosSource({
    "memory:ndm_runner",
    "ndm_event",
    "ndm_trap",
    "metric_point",
    "postgres:alert_events"
  })
  @Operation(
      operationId = "network_overview",
      summary = "Network overview",
      description =
          "What is wrong now on the devices the caller may see (docs/26 3.1.1): tiles (devices,"
              + " down, SNMP not responding, warning, critical links down, traps in the last hour,"
              + " collection errors, open alerts), the devices down or not responding with their"
              + " location (at most 50), critical links down (at most 50), open network alerts"
              + " (at most 50), interfaces over a threshold (utilisation at least 80 %, errors or"
              + " discards at least 0.1 %; at most 10) and devices over a threshold (CPU or"
              + " memory at least 80 %, a hardware warning; at most 10), the event stream of the"
              + " last hour (at most 20 lines) and the devices of the problem map (at most 50)."
              + " Polled every 15 seconds by the screen.")
  public Envelope<NetworkFleetDtos.Overview> overview(
      @RequestParam(value = "team", required = false) @Nullable List<String> team) {
    return Envelope.of(fleet.overview(principal(), teams(team)));
  }

  /** Every monitored interface of the visible devices. */
  @GetMapping("/interfaces")
  @ArgosLimits(rowsMax = NetworkFleetQueries.MAX_INTERFACES)
  @ArgosSource({"memory:ndm_runner", "ndm_event"})
  @Operation(
      operationId = "network_fleet_interfaces_list",
      summary = "Monitored interfaces of every device",
      description =
          "The monitored interfaces of the devices the caller may see (docs/26 3.1.3), with the"
              + " last computed rates (the device screens' source), the state changes of 24 hours"
              + " and the last change. Filters: q (interface name, alias, description or device"
              + " name substring), device (a NETWORK_DEVICE entity), filter (repeatable, all must"
              + " hold: down, critical, util (at least 80 %), errors (errors or discards at least"
              + " 0.1 %), speed (below the expected speed), flapping (at least 4 changes in 24"
              + " hours)), team. sort: problem (default: down, utilisation 90 %, errors 5 %,"
              + " utilisation 80 %, errors 0.1 %, normal), utilization, errors, traffic, changes,"
              + " name, device. At most 2,000 rows: above that meta.truncated is true and"
              + " meta.total_rows tells how many matched (narrow the filter).")
  public ResponseEnvelope<List<NetworkFleetDtos.FleetInterface>> interfaces(
      @RequestParam(value = "q", required = false) @Nullable String q,
      @Parameter(schema = @Schema(pattern = NetworkDtos.ID_PATTERN))
          @RequestParam(value = "device", required = false)
          @Nullable String device,
      @Parameter(
              array =
                  @ArraySchema(
                      schema =
                          @Schema(
                              allowableValues = {
                                "down",
                                "critical",
                                "util",
                                "errors",
                                "speed",
                                "flapping"
                              })))
          @RequestParam(value = "filter", required = false)
          @Nullable List<String> filter,
      @RequestParam(value = "team", required = false) @Nullable List<String> team,
      @RequestParam(value = "sort", required = false, defaultValue = "problem") String sort) {
    if (!NetworkFleetQueries.INTERFACE_SORTS.contains(sort)) {
      throw new ApiException(ErrorCode.UNSUPPORTED_SORT)
          .detail("sort", sort.length() > 32 ? "invalid" : sort);
    }
    Set<String> quick = new LinkedHashSet<>();
    if (filter != null) {
      for (String f : filter) {
        for (String part : f.split(",", -1)) {
          String v = part.strip();
          if (v.isEmpty()) {
            continue;
          }
          if (!NetworkFleetQueries.QUICK_FILTERS.contains(v)) {
            throw new ApiException(ErrorCode.FILTER_INVALID).detail("filter", "unsupported_value");
          }
          quick.add(v);
        }
      }
    }
    Long deviceId = null;
    String d = NetworkController.blank(device);
    if (d != null) {
      deviceId = network.device(principal(), d).entityId();
    }
    String needle = NetworkController.blank(q);
    if (needle != null && needle.length() > 128) {
      throw new ApiException(ErrorCode.FILTER_INVALID).detail("q", "too_long");
    }
    NetworkFleetQueries.InterfaceList list =
        fleet.interfaces(
            principal(),
            new NetworkFleetQueries.InterfaceQuery(needle, quick, deviceId, teams(team), sort));
    return ResponseEnvelope.builder(list.rows())
        .truncated(list.total() > list.rows().size())
        .counts(list.rows().size(), list.total())
        .build();
  }

  /** The merged network event stream. */
  @GetMapping("/events")
  @ArgosLimits(rangeMax = "30d", rowsMax = NetworkFleetQueries.MAX_EVENTS)
  @ArgosSource({"ndm_event", "ndm_trap", "postgres:alert_events"})
  @Operation(
      operationId = "network_fleet_events_list",
      summary = "Network events across devices",
      description =
          "State events, traps (the 60-second repeat summaries) and network alert firing and"
              + " resolution of the devices the caller may see, newest first (docs/26 3.1.5)."
              + " from and to (ISO-8601, default the last 24 hours, at most 30 days); kind"
              + " (repeatable: state, trap, alert); severity (repeatable: critical, warning,"
              + " info); device (repeatable NETWORK_DEVICE entities, at most 50); site and room"
              + " (facility ids: the devices mounted there); critical=true (critical lines and the"
              + " lines of critical interfaces); team. Unmatched traps (no device) are for"
              + " administrators without a device, site, room or team filter. limit 1 to 1,000"
              + " (default 200), cursor from meta.next_cursor. A device that does not exist or"
              + " that the caller may not see is 404.")
  public ResponseEnvelope<List<NetworkFleetDtos.FleetEvent>> events(
      @RequestParam(value = "from", required = false) @Nullable String from,
      @RequestParam(value = "to", required = false) @Nullable String to,
      @Parameter(
              array = @ArraySchema(schema = @Schema(allowableValues = {"state", "trap", "alert"})))
          @RequestParam(value = "kind", required = false)
          @Nullable List<String> kind,
      @Parameter(
              array =
                  @ArraySchema(schema = @Schema(allowableValues = {"critical", "warning", "info"})))
          @RequestParam(value = "severity", required = false)
          @Nullable List<String> severity,
      @Parameter(array = @ArraySchema(schema = @Schema(pattern = NetworkDtos.ID_PATTERN)))
          @RequestParam(value = "device", required = false)
          @Nullable List<String> device,
      @RequestParam(value = "site", required = false) @Nullable String site,
      @RequestParam(value = "room", required = false) @Nullable String room,
      @RequestParam(value = "critical", required = false) @Nullable Boolean critical,
      @RequestParam(value = "team", required = false) @Nullable List<String> team,
      @RequestParam(value = "limit", required = false, defaultValue = "200") int limit,
      @RequestParam(value = "cursor", required = false) @Nullable String cursor) {
    if (limit < 1 || limit > NetworkFleetQueries.MAX_EVENTS) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED)
          .detail("limit", "max_" + NetworkFleetQueries.MAX_EVENTS);
    }
    NetworkFleetQueries.EventQuery query =
        eventQuery(from, to, kind, severity, device, site, room, critical, team);
    NetworkFleetQueries.EventPage page = fleet.events(principal(), query, limit, cursor);
    ResponseEnvelope.Builder<List<NetworkFleetDtos.FleetEvent>> b =
        ResponseEnvelope.builder(page.rows())
            .range(query.from(), query.to())
            .truncated(page.nextCursor() != null);
    if (page.nextCursor() != null) {
      b.nextCursor(page.nextCursor());
    }
    return b.build();
  }

  /** The counts of the event stream per time bucket and device. */
  @GetMapping("/events/stats")
  @ArgosLimits(rangeMax = "30d", rowsMax = NetworkFleetQueries.MAX_BUCKETS)
  @ArgosSource({"ndm_event", "ndm_trap", "postgres:alert_events"})
  @Operation(
      operationId = "network_fleet_events_stats",
      summary = "Network event counts",
      description =
          "The lines of GET /network/events with the same filters, counted per time bucket (a step"
              + " of 1, 5, 15 or 30 minutes, 1, 3, 6 or 12 hours or 1 day: the smallest with at"
              + " most 360 buckets; every bucket of the range, with critical lines apart) and per"
              + " device (the 50 with the most lines; device null counts unmatched traps). A device"
              + " that does not exist or that the caller may not see is 404.")
  public Envelope<NetworkFleetDtos.EventStats> eventStats(
      @RequestParam(value = "from", required = false) @Nullable String from,
      @RequestParam(value = "to", required = false) @Nullable String to,
      @Parameter(
              array = @ArraySchema(schema = @Schema(allowableValues = {"state", "trap", "alert"})))
          @RequestParam(value = "kind", required = false)
          @Nullable List<String> kind,
      @Parameter(
              array =
                  @ArraySchema(schema = @Schema(allowableValues = {"critical", "warning", "info"})))
          @RequestParam(value = "severity", required = false)
          @Nullable List<String> severity,
      @Parameter(array = @ArraySchema(schema = @Schema(pattern = NetworkDtos.ID_PATTERN)))
          @RequestParam(value = "device", required = false)
          @Nullable List<String> device,
      @RequestParam(value = "site", required = false) @Nullable String site,
      @RequestParam(value = "room", required = false) @Nullable String room,
      @RequestParam(value = "critical", required = false) @Nullable Boolean critical,
      @RequestParam(value = "team", required = false) @Nullable List<String> team) {
    return Envelope.of(
        fleet.stats(
            principal(), eventQuery(from, to, kind, severity, device, site, room, critical, team)));
  }

  /** One performance ranking. */
  @GetMapping("/performance/top")
  @ArgosLimits(rangeMax = "31d", rowsMax = NetworkFleetQueries.MAX_TOP)
  @ArgosSource({"metric_point", "metric_point_1m", "metric_point_1h"})
  @Operation(
      operationId = "network_performance_top",
      summary = "Network performance ranking",
      description =
          "One ranking of the period over the devices the caller may see (docs/26 3.1.7), read"
              + " from the metric rollups with the source selection of /metrics/query: if_util_max"
              + " and if_util_avg (interface utilisation, the larger direction), if_errors,"
              + " if_discards (percent), if_traffic (bit/s), dev_cpu, dev_memory (percent),"
              + " dev_temperature (highest sensor, Celsius), dev_response (ms), dev_availability"
              + " (lowest first: 1 - the average of snmp_device_down), dev_traps (traps received)."
              + " from and to (ISO-8601, default the last 24 hours, at most 31 days), limit 1 to"
              + " 50 (default 10), team.")
  public Envelope<NetworkFleetDtos.Top> top(
      @Parameter(
              required = true,
              schema =
                  @Schema(
                      allowableValues = {
                        "if_util_max",
                        "if_util_avg",
                        "if_errors",
                        "if_discards",
                        "if_traffic",
                        "dev_cpu",
                        "dev_memory",
                        "dev_temperature",
                        "dev_response",
                        "dev_availability",
                        "dev_traps"
                      }))
          @RequestParam(value = "metric")
          String metric,
      @RequestParam(value = "from", required = false) @Nullable String from,
      @RequestParam(value = "to", required = false) @Nullable String to,
      @RequestParam(value = "limit", required = false, defaultValue = "10") int limit,
      @RequestParam(value = "team", required = false) @Nullable List<String> team,
      HttpServletRequest request) {
    if (!NetworkFleetQueries.RANKINGS.containsKey(metric)) {
      throw new ApiException(ErrorCode.FILTER_INVALID).detail("metric", "unsupported_value");
    }
    if (limit < 1 || limit > NetworkFleetQueries.MAX_TOP) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED)
          .detail("limit", "max_" + NetworkFleetQueries.MAX_TOP);
    }
    Instant t = to == null ? clock.instant() : instant("to", to);
    Instant f = from == null ? t.minus(Duration.ofHours(24)) : instant("from", from);
    range(f, t, NetworkFleetQueries.MAX_TOP_RANGE, "max_31d");
    return Envelope.of(fleet.top(principal(), metric, f, t, limit, teams(team), request));
  }

  /** The capacity forecast of the monitored interfaces. */
  @GetMapping("/performance/capacity")
  @ArgosLimits(rangeMax = "30d", rowsMax = NetworkFleetQueries.MAX_CAPACITY_ROWS)
  @ArgosSource({"metric_point_1h"})
  @Operation(
      operationId = "network_performance_capacity",
      summary = "Interface capacity forecast",
      description =
          "Per monitored interface of the devices the caller may see (docs/26 3.1.7, at most"
              + " 5,000 interfaces): the daily p95 of the hourly utilisation (the larger"
              + " direction) of the last 30 whole UTC days, a least-squares line with its slope"
              + " (points a day) and R², and the days it reaches 80 % and 90 % (today when"
              + " already above). Fewer than 14 days with data: insufficient_data; slope at or"
              + " below 0: not_rising; 80 % more than a year away: beyond_horizon. Sorted by"
              + " date_80, then date_90; limit 1 to 500 (default 200), team.")
  public Envelope<NetworkFleetDtos.Capacity> capacity(
      @RequestParam(value = "limit", required = false, defaultValue = "200") int limit,
      @RequestParam(value = "team", required = false) @Nullable List<String> team) {
    if (limit < 1 || limit > NetworkFleetQueries.MAX_CAPACITY_ROWS) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED)
          .detail("limit", "max_" + NetworkFleetQueries.MAX_CAPACITY_ROWS);
    }
    return Envelope.of(fleet.capacity(principal(), teams(team), limit));
  }

  /** The context band of a device. */
  @GetMapping("/devices/{entityId}/context")
  @ArgosLimits(rowsMax = NetworkFleetQueries.OVERVIEW_LIST)
  @Operation(
      operationId = "network_device_context",
      summary = "Context of a network device",
      description =
          "For the device overview (docs/26 3.2): since when it is in its state, its open"
              + " network alerts (at most 50), where it is mounted, its last state events (7 days,"
              + " at most 10) and the states of its LLDP and CDP neighbours.")
  public Envelope<NetworkFleetDtos.DeviceContext> context(
      @PathVariable("entityId") String entityId) {
    ArgosPrincipal p = principal();
    NdmDevice d = network.device(p, entityId);
    return Envelope.of(fleet.context(p, d));
  }

  // --- helpers ---

  private NetworkFleetQueries.EventQuery eventQuery(
      @Nullable String from,
      @Nullable String to,
      @Nullable List<String> kind,
      @Nullable List<String> severity,
      @Nullable List<String> device,
      @Nullable String site,
      @Nullable String room,
      @Nullable Boolean critical,
      @Nullable List<String> team) {
    Instant t = to == null ? clock.instant() : instant("to", to);
    Instant f = from == null ? t.minus(Duration.ofHours(24)) : instant("from", from);
    range(f, t, NetworkFleetQueries.MAX_EVENT_RANGE, "max_30d");
    Set<String> kinds = values("kind", kind, Set.of("state", "trap", "alert"));
    Set<String> severities = values("severity", severity, Set.of("critical", "warning", "info"));
    List<Long> devices = new ArrayList<>();
    if (device != null) {
      for (String v : device) {
        for (String part : v.split(",", -1)) {
          String s = part.strip();
          if (s.isEmpty()) {
            continue;
          }
          try {
            devices.add(EntityIds.parse(s));
          } catch (IllegalArgumentException e) {
            throw new ApiException(ErrorCode.FILTER_INVALID).detail("device", "invalid");
          }
        }
      }
    }
    if (devices.size() > MAX_DEVICE_FILTERS) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED)
          .detail("device", "max_" + MAX_DEVICE_FILTERS);
    }
    // A hidden device named as a filter is 404 like an unknown id (SEC-135).
    network.requireVisible(principal(), devices);
    return new NetworkFleetQueries.EventQuery(
        f,
        t,
        kinds,
        severities,
        devices,
        uuid("site", site),
        uuid("room", room),
        Boolean.TRUE.equals(critical),
        teams(team));
  }

  private static Set<String> values(
      String field, @Nullable List<String> given, Set<String> allowed) {
    Set<String> out = new LinkedHashSet<>();
    if (given == null) {
      return out;
    }
    for (String v : given) {
      for (String part : v.split(",", -1)) {
        String s = part.strip().toLowerCase(Locale.ROOT);
        if (s.isEmpty()) {
          continue;
        }
        if (!allowed.contains(s)) {
          throw new ApiException(ErrorCode.FILTER_INVALID).detail(field, "unsupported_value");
        }
        out.add(s);
      }
    }
    return out.size() == allowed.size() ? Set.of() : out;
  }

  private static @Nullable UUID uuid(String field, @Nullable String text) {
    String s = NetworkController.blank(text);
    if (s == null) {
      return null;
    }
    try {
      return UUID.fromString(s);
    } catch (IllegalArgumentException e) {
      throw new ApiException(ErrorCode.FILTER_INVALID).detail(field, "invalid");
    }
  }

  static List<String> teams(@Nullable List<String> team) {
    if (team == null) {
      return List.of();
    }
    List<String> out = new ArrayList<>();
    for (String t : team) {
      String s = NetworkController.blank(t);
      if (s != null && !out.contains(s)) {
        out.add(s);
      }
    }
    if (out.size() > MAX_TEAMS) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED).detail("team", "max_" + MAX_TEAMS);
    }
    return out;
  }

  private static void range(Instant from, Instant to, Duration max, String detail) {
    if (!from.isBefore(to)) {
      throw new ApiException(ErrorCode.RANGE_INVALID).detail("from", "after_to");
    }
    if (Duration.between(from, to).compareTo(max) > 0) {
      throw new ApiException(ErrorCode.RANGE_INVALID).detail("from", detail);
    }
  }

  private static Instant instant(String field, String text) {
    try {
      return Instant.parse(text);
    } catch (DateTimeParseException e) {
      throw new ApiException(ErrorCode.RANGE_INVALID).detail(field, "iso8601");
    }
  }

  private static ArgosPrincipal principal() {
    return NetworkController.principal();
  }
}
