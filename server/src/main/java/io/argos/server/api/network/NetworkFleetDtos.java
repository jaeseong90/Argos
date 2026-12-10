/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.network;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The JSON of the network area screens that span several devices (docs/26 section 3.1, ADR-0011
 * C-325): overview, interfaces of every device, the merged event stream, performance rankings and
 * the capacity forecast, and the context band of a device. Every list holds only devices the caller
 * may see (PD-5, SEC-135); strings a device reported and operator-typed names are {@code
 * x-argos-untrusted} (render as text only, SEC-124, SEC-131). Response records only.
 */
final class NetworkFleetDtos {

  private NetworkFleetDtos() {}

  /** Where a device is mounted: its first placement (docs/25). */
  @Schema(name = "NetworkLocation")
  record Location(
      @JsonProperty("site_id") String siteId,
      @ArgosUntrusted String site,
      @JsonProperty("room_id") String roomId,
      @ArgosUntrusted String room,
      @JsonProperty("rack_id") String rackId,
      @ArgosUntrusted String rack,
      @Schema(description = "The lowest U it takes") @JsonProperty("u_start") int uStart,
      @JsonProperty("u_size") int uSize) {}

  /** An alert of a network rule that is firing or acknowledged now. */
  @Schema(name = "NetworkOpenAlert")
  record OpenAlert(
      @JsonProperty("event_id") String eventId,
      @Schema(allowableValues = {"warn", "critical"}) String severity,
      @Schema(allowableValues = {"FIRING", "ACKED"}) String state,
      @JsonProperty("rule_name") @ArgosUntrusted String ruleName,
      @Schema(description = "When it fired") Instant since,
      @Schema(description = "The device of the alert group, when the caller may see it")
          NetworkDtos.@Nullable DeviceRef device,
      @Schema(description = "The interface label of the alert group, when any")
          @JsonProperty("interface")
          @ArgosUntrusted
          @Nullable String iface,
      @Nullable Double value,
      @Nullable Double threshold) {}

  // --- overview ---

  /** The status tiles of the overview. */
  @Schema(name = "NetworkOverviewTiles")
  record Tiles(
      @Schema(description = "Visible devices") int devices,
      int down,
      @Schema(description = "SNMP not responding") int unresponsive,
      @Schema(
              description =
                  "Devices up with a value over a threshold (CPU or memory at least 80 %, a"
                      + " hardware warning, an interface at least 80 % utilised or with at least"
                      + " 0.1 % errors or discards)")
          int warning,
      @JsonProperty("critical_links_down") int criticalLinksDown,
      @Schema(description = "Traps in the last hour; null while trap reception is off")
          @JsonProperty("traps_1h")
          @Nullable Long traps1h,
      @JsonProperty("collection_errors") int collectionErrors,
      @JsonProperty("open_alerts") int openAlerts) {}

  /** A device that is down or not responding. */
  @Schema(name = "NetworkProblemDevice")
  record ProblemDevice(
      NetworkDtos.DeviceRef device,
      @Schema(description = "Since when it is in this state, when known") @Nullable Instant since,
      @Nullable Location location,
      @JsonProperty("open_alerts") int openAlerts) {}

  /** A critical interface that is down. */
  @Schema(name = "NetworkLinkDown")
  record LinkDown(
      NetworkDtos.DeviceRef device,
      @JsonProperty("interface_entity_id") @Nullable String interfaceEntityId,
      @ArgosUntrusted String name,
      @JsonProperty("if_alias") @ArgosUntrusted @Nullable String alias,
      @Schema(description = "The last down transition seen, when known") @Nullable Instant since) {}

  /** An interface over a threshold. */
  @Schema(name = "NetworkHotInterface")
  record HotInterface(
      NetworkDtos.DeviceRef device,
      @JsonProperty("interface_entity_id") @Nullable String interfaceEntityId,
      @ArgosUntrusted String name,
      @JsonProperty("if_alias") @ArgosUntrusted @Nullable String alias,
      boolean critical,
      @Schema(description = "The larger direction, percent") @JsonProperty("utilization_percent")
          @Nullable Double utilization,
      @JsonProperty("error_percent") @Nullable Double errorPercent,
      @JsonProperty("discard_percent") @Nullable Double discardPercent,
      @Schema(
              allowableValues = {"warning", "critical"},
              description = "critical from 90 % utilisation or 5 % errors or discards")
          String level) {}

  /** A hardware status that is not ok. */
  @Schema(name = "NetworkHardwareIssue")
  record HardwareIssue(
      @Schema(allowableValues = {"temperature", "fan", "psu", "module"}) String kind,
      @Schema(allowableValues = {"warning", "critical"}) String status) {}

  /** A device over a threshold. */
  @Schema(name = "NetworkHotDevice")
  record HotDevice(
      NetworkDtos.DeviceRef device,
      @JsonProperty("cpu_percent") @Nullable Double cpuPercent,
      @JsonProperty("memory_percent") @Nullable Double memoryPercent,
      List<HardwareIssue> hardware,
      @Schema(
              allowableValues = {"warning", "critical"},
              description = "critical from 90 % CPU or memory or a critical hardware status")
          String level) {}

  /** One line of the merged network event stream. */
  @Schema(name = "NetworkFleetEvent")
  record FleetEvent(
      @Schema(description = "A key of the line, unique in a response") String key,
      Instant ts,
      @Schema(allowableValues = {"state", "trap", "alert"}) String kind,
      @Schema(allowableValues = {"critical", "warning", "info"}) String severity,
      @Schema(description = "The device; null for an unmatched trap (administrators only)")
          NetworkDtos.@Nullable DeviceRef device,
      @Schema(
              description =
                  "The state event type (docs/24 9.3), trap for a trap, firing or resolved for an"
                      + " alert")
          String type,
      @JsonProperty("interface_entity_id") @Nullable String interfaceEntityId,
      @Schema(description = "The interface name, when the line is about one")
          @JsonProperty("interface")
          @ArgosUntrusted
          @Nullable String iface,
      @Nullable String from,
      @Nullable String to,
      @ArgosUntrusted @Nullable String detail,
      @JsonProperty("trap_id") @Nullable String trapId,
      @JsonProperty("trap_name") @ArgosUntrusted @Nullable String trapName,
      @JsonProperty("trap_oid") @ArgosUntrusted @Nullable String trapOid,
      @Schema(description = "Notifications the 60-second trap summary counts")
          @JsonProperty("repeat_count")
          @Nullable Integer repeatCount,
      @Schema(description = "The source address of an unmatched trap") @ArgosUntrusted
          @Nullable String source,
      @JsonProperty("alert_event_id") @Nullable String alertEventId,
      @JsonProperty("rule_name") @ArgosUntrusted @Nullable String ruleName) {}

  /** {@code GET /network/overview}. */
  @Schema(name = "NetworkOverview")
  record Overview(
      @JsonProperty("as_of") Instant asOf,
      @Schema(description = "The newest poll of a visible device") @JsonProperty("last_check")
          @Nullable Instant lastCheck,
      Tiles tiles,
      @Schema(description = "Down first, newest first, at most 50") @JsonProperty("problem_devices")
          List<ProblemDevice> problemDevices,
      @Schema(description = "At most 50") @JsonProperty("critical_links_down")
          List<LinkDown> criticalLinksDown,
      @Schema(description = "Critical first, newest first, at most 50") @JsonProperty("open_alerts")
          List<OpenAlert> openAlerts,
      @Schema(description = "Worst first, at most 10") @JsonProperty("hot_interfaces")
          List<HotInterface> hotInterfaces,
      @Schema(description = "Worst first, at most 10") @JsonProperty("hot_devices")
          List<HotDevice> hotDevices,
      @Schema(description = "The last hour, newest first, at most 20")
          @JsonProperty("recent_events")
          List<FleetEvent> recentEvents,
      @Schema(
              description =
                  "The devices of the problem map (NETWORK_DEVICE entity ids, worst first, at most"
                      + " 50)")
          @JsonProperty("map_devices")
          List<String> mapDevices,
      @JsonProperty("map_devices_total") int mapDevicesTotal) {}

  // --- interfaces ---

  /** One monitored interface of the interface list. */
  @Schema(name = "NetworkFleetInterface")
  record FleetInterface(
      @JsonProperty("entity_id") @Nullable String entityId,
      NetworkDtos.DeviceRef device,
      @JsonProperty("if_index") long ifIndex,
      @ArgosUntrusted String name,
      @Schema(description = "ifAlias per the privacy mode (masked by default)")
          @JsonProperty("if_alias")
          @ArgosUntrusted
          @Nullable String alias,
      @Schema(allowableValues = {"up", "degraded", "down", "off", "absent", "unknown"})
          String status,
      boolean critical,
      @JsonProperty("speed_bps") @Nullable Long speedBps,
      @JsonProperty("expected_speed") @Nullable Long expectedSpeed,
      @Schema(description = "Up below the expected (or 30-day highest) speed")
          @JsonProperty("speed_degraded")
          boolean speedDegraded,
      @JsonProperty("in_utilization") @Nullable Double inUtilization,
      @JsonProperty("out_utilization") @Nullable Double outUtilization,
      @JsonProperty("in_bps") @Nullable Double inBps,
      @JsonProperty("out_bps") @Nullable Double outBps,
      @Schema(description = "The larger direction") @JsonProperty("error_percent")
          @Nullable Double errorPercent,
      @Schema(description = "The larger direction") @JsonProperty("discard_percent")
          @Nullable Double discardPercent,
      @Schema(description = "State changes seen in the last 24 hours; null without event data")
          @JsonProperty("changes_24h")
          @Nullable Integer changes24h,
      @Schema(description = "The last state change seen (30 days)") @JsonProperty("last_change")
          @Nullable Instant lastChange,
      @Schema(
              description =
                  "Problem rank of the default order: 0 down, 1 utilisation at least 90 %, 2"
                      + " errors or discards at least 5 %, 3 utilisation at least 80 %, 4 errors"
                      + " or discards at least 0.1 %, 5 normal")
          int rank) {}

  // --- events ---

  /** The counts of one time bucket. */
  @Schema(name = "NetworkEventBucket")
  record Bucket(Instant ts, int state, int trap, int alert, int critical) {}

  /** The counts of one device in the range. */
  @Schema(name = "NetworkEventDeviceCount")
  record DeviceCount(
      @Schema(description = "Null for the unmatched traps (administrators only)")
          NetworkDtos.@Nullable DeviceRef device,
      int state,
      int trap,
      int alert,
      int total) {}

  /** {@code GET /network/events/stats}. */
  @Schema(name = "NetworkEventStats")
  record EventStats(
      @JsonProperty("step_seconds") int stepSeconds,
      @Schema(description = "Every bucket of the range, oldest first") List<Bucket> buckets,
      @Schema(description = "The devices with the most lines, at most 50")
          List<DeviceCount> devices,
      int state,
      int trap,
      int alert,
      @Schema(description = "Whether trap reception is on") @JsonProperty("traps_enabled")
          boolean trapsEnabled) {}

  // --- performance ---

  /** One row of a ranking. */
  @Schema(name = "NetworkTopRow")
  record TopRow(
      int rank,
      NetworkDtos.DeviceRef device,
      @JsonProperty("interface_entity_id") @Nullable String interfaceEntityId,
      @JsonProperty("interface") @ArgosUntrusted @Nullable String iface,
      @Schema(description = "The ranked value in the unit of the ranking") @Nullable Double value,
      @Schema(description = "The average of the period (largest series)") @Nullable Double avg,
      @Schema(description = "The highest value of the period") @Nullable Double max) {}

  /** {@code GET /network/performance/top}. */
  @Schema(name = "NetworkTop")
  record Top(
      String metric,
      @Schema(description = "percent, bits_per_second, celsius, ms, ratio or count") String unit,
      @Schema(description = "The storage level the period was read from") String source,
      List<TopRow> rows) {}

  /** The forecast of one interface. */
  @Schema(name = "NetworkCapacityRow")
  record CapacityRow(
      NetworkDtos.DeviceRef device,
      @JsonProperty("interface_entity_id") String interfaceEntityId,
      @JsonProperty("interface") @ArgosUntrusted String iface,
      @JsonProperty("if_alias") @ArgosUntrusted @Nullable String alias,
      @Schema(description = "Days with data in the window") int days,
      @Schema(description = "The p95 of the last day with data, percent") @JsonProperty("last_p95")
          @Nullable Double lastP95,
      @Schema(description = "Percentage points a day") @Nullable Double slope,
      @JsonProperty("r_squared") @Nullable Double rSquared,
      @Schema(description = "The day the line reaches 80 % (today when already above)")
          @JsonProperty("date_80")
          @Nullable String date80,
      @JsonProperty("date_90") @Nullable String date90,
      @Schema(
              allowableValues = {"forecast", "insufficient_data", "not_rising", "beyond_horizon"},
              description =
                  "forecast when a date is given; insufficient_data below 14 days of data;"
                      + " not_rising for a slope at or below 0; beyond_horizon when 80 % is more"
                      + " than a year away")
          String status,
      @Schema(description = "The p95 per day of the window, oldest first, null without data")
          List<@Nullable Double> daily) {}

  /** {@code GET /network/performance/capacity}. */
  @Schema(name = "NetworkCapacity")
  record Capacity(
      Instant from,
      Instant to,
      @Schema(description = "Forecasts by date_80, then date_90, then the others")
          List<CapacityRow> rows,
      @Schema(description = "Monitored interfaces considered") int interfaces,
      @JsonProperty("with_forecast") int withForecast) {}

  // --- device context ---

  /** The neighbour states of a device (LLDP and CDP). */
  @Schema(name = "NetworkNeighborSummary")
  record NeighborSummary(
      int total,
      @Schema(description = "Neighbours that are Argos devices the caller may see, by state")
          @JsonProperty("by_state")
          Map<String, Integer> byState,
      @Schema(description = "Neighbours that are not (visible) Argos devices") int unmanaged) {}

  /** {@code GET /network/devices/{entityId}/context}. */
  @Schema(name = "NetworkDeviceContext")
  record DeviceContext(
      @Schema(description = "Since when the device is in its state, when known")
          @Nullable Instant since,
      @JsonProperty("open_alerts") List<OpenAlert> openAlerts,
      @Nullable Location location,
      @Schema(description = "The last state events (7 days, at most 10)")
          @JsonProperty("recent_changes")
          List<NetworkDtos.EventRow> recentChanges,
      NeighborSummary neighbors) {}
}
