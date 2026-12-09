/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.network;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The JSON of the topology map API ({@code /api/v1/network/topology}; docs/25 sections 2.1 to 2.4,
 * ADR-0011 C-322). Names a device reports (sysName of a neighbour, interface names) and operator
 * text (map names and descriptions) are {@code x-argos-untrusted}: render as text only (SEC-131).
 * Request and response records are separate (the contract lint refuses a schema used both ways).
 */
final class TopologyDtos {

  private TopologyDtos() {}

  /** A node id: an unsigned decimal entity id or {@code u:} and 16 hex digits (unmanaged). */
  static final String NODE_ID_PATTERN = "^([0-9]{1,20}|u:[0-9a-f]{16})$";

  /** A link id: 16 hex digits. */
  static final String LINK_ID_PATTERN = "^[0-9a-f]{16}$";

  // --- graph ---

  /** Where a device is mounted (the first placement of the entity). */
  @Schema(name = "TopologyLocation")
  record Location(
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("site_id") String siteId,
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted String site,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("room_id") String roomId,
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted String room,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("rack_id") String rackId,
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted String rack,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("u_start") int uStart) {}

  /** One node of the graph: an Argos device or an unmanaged neighbour. */
  @Schema(name = "TopologyNode")
  record Node(
      @Schema(
              description =
                  "The node id: the NETWORK_DEVICE entity (unsigned decimal) or u: and 16 hex"
                      + " digits of the neighbour's chassis id (unmanaged)",
              pattern = NODE_ID_PATTERN,
              requiredMode = RequiredMode.REQUIRED)
          String id,
      @Schema(
              allowableValues = {"device", "unmanaged"},
              requiredMode = RequiredMode.REQUIRED)
          String kind,
      @Schema(description = "The NETWORK_DEVICE entity of a device node", pattern = "^[0-9]{1,20}$")
          @JsonProperty("entity_id")
          @Nullable String entityId,
      @Schema(
              description =
                  "The display name of a device, the LLDP or CDP system name (or chassis id) of an"
                      + " unmanaged neighbour",
              requiredMode = RequiredMode.REQUIRED)
          @ArgosUntrusted
          String name,
      @Schema(description = "The management address (device) or the advertised address")
          @Nullable String address,
      @Nullable String namespace,
      @Schema(
              description = "The device type of the profile (router, switch, firewall, ...)",
              allowableValues = {
                "router",
                "switch",
                "firewall",
                "load_balancer",
                "wireless",
                "server",
                "storage",
                "ups",
                "printer",
                "other"
              })
          @JsonProperty("device_type")
          @Nullable String deviceType,
      @Schema(description = "Vendor key") @ArgosUntrusted @Nullable String vendor,
      @Schema(
              description = "The device state as in /network/devices; unknown for unmanaged nodes",
              allowableValues = {"unknown", "up", "unresponsive", "down", "disabled"},
              requiredMode = RequiredMode.REQUIRED)
          String state,
      @Schema(
              description =
                  "Active (FIRING or ACKED) alerts whose device label is this device's name",
              requiredMode = RequiredMode.REQUIRED)
          @JsonProperty("open_alerts")
          int openAlerts,
      @Schema(description = "Assigned teams by name", requiredMode = RequiredMode.REQUIRED)
          @ArgosUntrusted
          List<String> teams,
      @Schema(description = "Where the device is mounted, or null") @Nullable Location location,
      @Schema(
              description =
                  "When the device's LLDP and CDP neighbours were last read (snmp_topology), or"
                      + " null")
          @JsonProperty("neighbors_collected_at")
          @Nullable Instant neighborsCollectedAt,
      @Schema(
              description =
                  "The neighbour table is older than three snmp_topology intervals (its links are"
                      + " stale)",
              requiredMode = RequiredMode.REQUIRED)
          @JsonProperty("neighbors_stale")
          boolean neighborsStale,
      @Schema(description = "The chassis id an unmanaged neighbour advertises")
          @JsonProperty("chassis_id")
          @ArgosUntrusted
          @Nullable String chassisId) {}

  /** One end of a link member. */
  @Schema(name = "TopologyLinkEnd")
  record End(
      @Schema(pattern = NODE_ID_PATTERN, requiredMode = RequiredMode.REQUIRED) String node,
      @Schema(
              description =
                  "The interface name (ifName, ifDescr or the port id the neighbour advertised)")
          @JsonProperty("interface")
          @ArgosUntrusted
          @Nullable String iface,
      @Schema(description = "The ifIndex on an Argos device") @JsonProperty("if_index")
          @Nullable Long ifIndex,
      @Schema(
              description = "The NETWORK_INTERFACE entity of a monitored interface",
              pattern = "^[0-9]{1,20}$")
          @JsonProperty("interface_entity_id")
          @Nullable String interfaceEntityId) {}

  /** A physical link: one per pair of nodes; parallel links are its members. */
  @Schema(name = "TopologyLink")
  record Link(
      @Schema(
              description = "Stable id: 16 hex digits of the sorted node pair",
              pattern = LINK_ID_PATTERN,
              requiredMode = RequiredMode.REQUIRED)
          String id,
      @Schema(requiredMode = RequiredMode.REQUIRED) End a,
      @Schema(requiredMode = RequiredMode.REQUIRED) End b,
      @Schema(
              description =
                  "The worst member status: down (an admin-up monitored end is oper-down) >"
                      + " high_util (an end at or above the map's util_threshold in or out) > ok"
                      + " (a monitored end without a problem) > unknown (no monitored end)",
              allowableValues = {"down", "high_util", "ok", "unknown"},
              requiredMode = RequiredMode.REQUIRED)
          String status,
      @Schema(
              description =
                  "both_sides when both devices report the link, one_side when one does (for a"
                      + " bundle: one_side when any member is one-sided)",
              allowableValues = {"both_sides", "one_side"},
              requiredMode = RequiredMode.REQUIRED)
          String observed,
      @Schema(
              description = "Every observing device's neighbour table is stale",
              requiredMode = RequiredMode.REQUIRED)
          boolean stale,
      @Schema(
              description = "Parallel links between the two nodes (LAG members); 1 for one link",
              requiredMode = RequiredMode.REQUIRED)
          int members,
      @Schema(description = "Members whose status is down", requiredMode = RequiredMode.REQUIRED)
          @JsonProperty("members_down")
          int membersDown,
      @Schema(description = "The highest speed of the members' ends, bit/s")
          @JsonProperty("speed_bps")
          @Nullable Long speedBps,
      @Schema(description = "The highest in or out utilisation of the members' ends, percent")
          @JsonProperty("utilization_percent")
          @Nullable Double utilizationPercent,
      @Schema(description = "lldp and/or cdp", requiredMode = RequiredMode.REQUIRED)
          List<String> protocols) {}

  /** An administrator dependency between two devices without a physical link (dashed arrow). */
  @Schema(name = "TopologyDependency")
  record Dependency(
      @Schema(
              description = "The child (dependent) node",
              pattern = NODE_ID_PATTERN,
              requiredMode = RequiredMode.REQUIRED)
          String from,
      @Schema(
              description = "The upstream node it depends on",
              pattern = NODE_ID_PATTERN,
              requiredMode = RequiredMode.REQUIRED)
          String to) {}

  /** The saved map a graph was drawn for. */
  @Schema(name = "TopologyMapRef")
  record MapRef(
      @Schema(requiredMode = RequiredMode.REQUIRED) String id,
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted String name,
      @Schema(
              allowableValues = {"auto", "manual"},
              requiredMode = RequiredMode.REQUIRED)
          @JsonProperty("layout_mode")
          String layoutMode,
      @Schema(
              description = "Saved node positions: node id to [x, y] (grid units)",
              requiredMode = RequiredMode.REQUIRED)
          Map<String, List<Integer>> layout,
      @Schema(requiredMode = RequiredMode.REQUIRED) int version) {}

  /** {@code GET /network/topology}. */
  @Schema(name = "NetworkTopology")
  record Graph(
      @Schema(requiredMode = RequiredMode.REQUIRED) List<Node> nodes,
      @Schema(requiredMode = RequiredMode.REQUIRED) List<Link> links,
      @Schema(requiredMode = RequiredMode.REQUIRED) List<Dependency> dependencies,
      @Schema(
              description =
                  "Devices of the scope (or linked to its devices) the user may not see; they and"
                      + " their links are left out",
              requiredMode = RequiredMode.REQUIRED)
          @JsonProperty("hidden_devices")
          int hiddenDevices,
      @Schema(
              description =
                  "Nodes beyond 600 (500 devices, 100 unmanaged) or links beyond 2,000 were cut by"
                      + " name",
              requiredMode = RequiredMode.REQUIRED)
          boolean truncated,
      @Schema(description = "When the graph was computed", requiredMode = RequiredMode.REQUIRED)
          @JsonProperty("as_of")
          Instant asOf,
      @Schema(
              description = "The utilisation threshold of high_util, percent",
              requiredMode = RequiredMode.REQUIRED)
          @JsonProperty("util_threshold")
          int utilThreshold,
      @Schema(description = "The saved map, when map named one") @Nullable MapRef map) {}

  // --- link detail ---

  /** One end of a link member in the detail. */
  @Schema(name = "TopologyLinkEndDetail")
  record EndDetail(
      @Schema(pattern = NODE_ID_PATTERN, requiredMode = RequiredMode.REQUIRED) String node,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("node_name") @ArgosUntrusted
          String nodeName,
      @JsonProperty("interface") @ArgosUntrusted @Nullable String iface,
      @JsonProperty("if_index") @Nullable Long ifIndex,
      @Schema(pattern = "^[0-9]{1,20}$") @JsonProperty("interface_entity_id")
          @Nullable String interfaceEntityId,
      @Schema(
              description = "The interface is monitored on an Argos device",
              requiredMode = RequiredMode.REQUIRED)
          boolean monitored,
      @Schema(
              description = "The interface status (docs/24 6.4), null when unknown",
              allowableValues = {"up", "degraded", "down", "off", "absent", "unknown"})
          @Nullable String status,
      @JsonProperty("admin_status") @Nullable Integer adminStatus,
      @JsonProperty("oper_status") @Nullable Integer operStatus,
      @Schema(description = "bit/s") @JsonProperty("speed_bps") @Nullable Long speedBps,
      @JsonProperty("in_bps") @Nullable Double inBps,
      @JsonProperty("out_bps") @Nullable Double outBps,
      @JsonProperty("in_utilization_percent") @Nullable Double inUtilizationPercent,
      @JsonProperty("out_utilization_percent") @Nullable Double outUtilizationPercent,
      @JsonProperty("in_error_percent") @Nullable Double inErrorPercent,
      @JsonProperty("out_error_percent") @Nullable Double outErrorPercent,
      @Schema(description = "When the rates were computed (fresh: the last 4 minutes)")
          @JsonProperty("rates_at")
          @Nullable Instant ratesAt) {}

  /** One member of a link. */
  @Schema(name = "TopologyLinkMember")
  record Member(
      @Schema(
              description = "Stable id: 16 hex digits of the sorted interface pair",
              pattern = LINK_ID_PATTERN,
              requiredMode = RequiredMode.REQUIRED)
          String id,
      @Schema(requiredMode = RequiredMode.REQUIRED) EndDetail a,
      @Schema(requiredMode = RequiredMode.REQUIRED) EndDetail b,
      @Schema(
              allowableValues = {"down", "high_util", "ok", "unknown"},
              requiredMode = RequiredMode.REQUIRED)
          String status,
      @Schema(
              allowableValues = {"both_sides", "one_side"},
              requiredMode = RequiredMode.REQUIRED)
          String observed,
      @Schema(requiredMode = RequiredMode.REQUIRED) boolean stale,
      @Schema(requiredMode = RequiredMode.REQUIRED) List<String> protocols,
      @Schema(description = "The latest time a neighbour row of this link was seen")
          @JsonProperty("last_seen")
          @Nullable Instant lastSeen) {}

  /** {@code GET /network/topology/links/{linkId}}. */
  @Schema(name = "TopologyLinkDetail")
  record LinkDetail(
      @Schema(pattern = LINK_ID_PATTERN, requiredMode = RequiredMode.REQUIRED) String id,
      @Schema(requiredMode = RequiredMode.REQUIRED) Node a,
      @Schema(requiredMode = RequiredMode.REQUIRED) Node b,
      @Schema(
              allowableValues = {"down", "high_util", "ok", "unknown"},
              requiredMode = RequiredMode.REQUIRED)
          String status,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("util_threshold")
          int utilThreshold,
      @Schema(
              description = "At most 64, ordered by the first end's ifIndex",
              requiredMode = RequiredMode.REQUIRED)
          List<Member> members) {}

  // --- saved maps ---

  /** The scope of a saved map. */
  @Schema(name = "TopologyScope")
  record Scope(
      @Schema(description = "Team names (any of)", requiredMode = RequiredMode.REQUIRED)
          @ArgosUntrusted
          List<String> teams,
      @Schema(description = "Namespaces (any of)", requiredMode = RequiredMode.REQUIRED)
          List<String> namespaces,
      @Schema(description = "Device types (any of)", requiredMode = RequiredMode.REQUIRED)
          @JsonProperty("device_types")
          List<String> deviceTypes,
      @Schema(description = "Tags key or key:value (any of)", requiredMode = RequiredMode.REQUIRED)
          @ArgosUntrusted
          List<String> tags,
      @Schema(
              description = "NETWORK_DEVICE entities (unsigned decimal, any of, at most 500)",
              requiredMode = RequiredMode.REQUIRED)
          List<String> devices,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("include_unmanaged")
          boolean includeUnmanaged,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("include_dependencies")
          boolean includeDependencies,
      @Schema(
              description = "high_util threshold, 50 to 99 percent",
              requiredMode = RequiredMode.REQUIRED)
          @JsonProperty("util_threshold")
          int utilThreshold) {}

  /** One saved map in the list. */
  @Schema(name = "TopologyMapSummary")
  record MapSummary(
      @Schema(requiredMode = RequiredMode.REQUIRED) String id,
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted String name,
      @ArgosUntrusted @Nullable String description,
      @Schema(requiredMode = RequiredMode.REQUIRED) Scope scope,
      @Schema(
              allowableValues = {"auto", "manual"},
              requiredMode = RequiredMode.REQUIRED)
          @JsonProperty("layout_mode")
          String layoutMode,
      @Schema(description = "Saved node positions", requiredMode = RequiredMode.REQUIRED)
          @JsonProperty("positions")
          int positions,
      @Schema(
              description =
                  "Devices the map names (scope or layout) that you may not see: left out of"
                      + " scope.devices and layout, kept when the map is replaced (SEC-132)",
              requiredMode = RequiredMode.REQUIRED)
          @JsonProperty("hidden_devices")
          int hiddenDevices,
      @Schema(requiredMode = RequiredMode.REQUIRED) int version,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("updated_at") Instant updatedAt,
      @JsonProperty("updated_by") @ArgosUntrusted @Nullable String updatedBy) {}

  /** {@code GET /network/topology/maps/{mapId}}. */
  @Schema(name = "TopologyMapDetail")
  record MapDetail(
      @Schema(requiredMode = RequiredMode.REQUIRED) String id,
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted String name,
      @ArgosUntrusted @Nullable String description,
      @Schema(requiredMode = RequiredMode.REQUIRED) Scope scope,
      @Schema(
              allowableValues = {"auto", "manual"},
              requiredMode = RequiredMode.REQUIRED)
          @JsonProperty("layout_mode")
          String layoutMode,
      @Schema(
              description = "Node id to [x, y] (grid units, 0 to 10,000), at most 600",
              requiredMode = RequiredMode.REQUIRED)
          Map<String, List<Integer>> layout,
      @Schema(
              description =
                  "Devices the map names (scope or layout) that you may not see: left out of"
                      + " scope.devices and layout, kept when the map is replaced (SEC-132)",
              requiredMode = RequiredMode.REQUIRED)
          @JsonProperty("hidden_devices")
          int hiddenDevices,
      @Schema(requiredMode = RequiredMode.REQUIRED) int version,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("created_at") Instant createdAt,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("updated_at") Instant updatedAt,
      @JsonProperty("updated_by") @ArgosUntrusted @Nullable String updatedBy) {}

  /** The scope of a map request; absent lists are empty, absent switches their defaults. */
  @Schema(name = "TopologyScopeRequest")
  record ScopeRequest(
      @Nullable List<String> teams,
      @Nullable List<String> namespaces,
      @JsonProperty("device_types") @Nullable List<String> deviceTypes,
      @Nullable List<String> tags,
      @Nullable List<String> devices,
      @Schema(description = "Default true") @JsonProperty("include_unmanaged")
          @Nullable Boolean includeUnmanaged,
      @Schema(description = "Default true") @JsonProperty("include_dependencies")
          @Nullable Boolean includeDependencies,
      @Schema(description = "50 to 99, default 80") @JsonProperty("util_threshold")
          @Nullable Integer utilThreshold) {}

  /** {@code POST /network/topology/maps} and {@code PUT .../maps/{mapId}}. */
  @Schema(name = "TopologyMapRequest")
  record MapRequest(
      @Schema(description = "1 to 64 characters, unique", requiredMode = RequiredMode.REQUIRED)
          String name,
      @Schema(description = "At most 256 characters") @Nullable String description,
      @Nullable ScopeRequest scope,
      @Schema(
              allowableValues = {"auto", "manual"},
              description = "Default auto")
          @JsonProperty("layout_mode")
          @Nullable String layoutMode,
      @Schema(description = "Node id to [x, y] (integers 0 to 10,000), at most 600")
          @Nullable Map<String, List<Integer>> layout,
      @Schema(description = "Required to replace: the version read (409 version_conflict)")
          @Nullable Integer version) {}
}
