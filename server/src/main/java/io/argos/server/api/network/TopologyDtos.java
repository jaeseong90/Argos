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
 * ADR-0011 C-322; impact, manual links and annotations of docs/26 sections 3.3 and 3.4, C-327).
 * Names a device reports (sysName of a neighbour, interface names) and operator text (map names and
 * descriptions, manual link descriptions, annotation names and texts) are {@code
 * x-argos-untrusted}: render as text only (SEC-131). Request and response records are separate (the
 * contract lint refuses a schema used both ways).
 */
final class TopologyDtos {

  private TopologyDtos() {}

  /** A node id: an unsigned decimal entity id or {@code u:} and 16 hex digits (unmanaged). */
  static final String NODE_ID_PATTERN = "^([0-9]{1,20}|u:[0-9a-f]{16})$";

  /** A link id: 16 hex digits. */
  static final String LINK_ID_PATTERN = "^[0-9a-f]{16}$";

  /** An annotation id: 1 to 32 letters, digits, underscores or hyphens (chosen by the client). */
  static final String ANNOTATION_ID_PATTERN = "^[A-Za-z0-9_-]{1,32}$";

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
                      + " bundle: one_side when any observed member is one-sided), manual when"
                      + " every member is a manual link an operator drew (docs/26 section 3.3)",
              allowableValues = {"both_sides", "one_side", "manual"},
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
      @Schema(
              description = "lldp and/or cdp, and manual for the members operators drew",
              requiredMode = RequiredMode.REQUIRED)
          List<String> protocols,
      @Schema(
              description =
                  "Manual links between the two nodes, those an LLDP or CDP observation supersedes"
                      + " included (they are listed as observed by GET .../manual-links)",
              requiredMode = RequiredMode.REQUIRED)
          @JsonProperty("manual_links")
          int manualLinks) {}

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
      @Schema(requiredMode = RequiredMode.REQUIRED) int version,
      @Schema(requiredMode = RequiredMode.REQUIRED) Annotations annotations,
      @Schema(
              description =
                  "The state of each sub-map node's map: its worst device state as you see it",
              requiredMode = RequiredMode.REQUIRED)
          List<SubmapStatus> submaps) {}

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
              description = "manual: a manual link an operator drew (protocols [manual])",
              allowableValues = {"both_sides", "one_side", "manual"},
              requiredMode = RequiredMode.REQUIRED)
          String observed,
      @Schema(requiredMode = RequiredMode.REQUIRED) boolean stale,
      @Schema(requiredMode = RequiredMode.REQUIRED) List<String> protocols,
      @Schema(description = "The latest time a neighbour row of this link was seen")
          @JsonProperty("last_seen")
          @Nullable Instant lastSeen,
      @Schema(description = "The manual link a manual member is (GET .../manual-links)")
          @JsonProperty("manual_link_id")
          @Nullable String manualLinkId) {}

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
      @Schema(requiredMode = RequiredMode.REQUIRED) Annotations annotations,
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
          @Nullable Integer version,
      @Schema(description = "Area boxes, text notes and sub-map nodes; absent: none")
          @Nullable AnnotationsRequest annotations) {}

  // --- annotations (docs/26 section 3.3) ---

  /** An area box drawn behind the nodes. */
  @Schema(name = "TopologyAreaBox")
  record AreaBox(
      @Schema(pattern = ANNOTATION_ID_PATTERN, requiredMode = RequiredMode.REQUIRED) String id,
      @Schema(description = "Grid units, 0 to 10,000", requiredMode = RequiredMode.REQUIRED) int x,
      @Schema(requiredMode = RequiredMode.REQUIRED) int y,
      @Schema(description = "Grid units, 1 to 10,000", requiredMode = RequiredMode.REQUIRED) int w,
      @Schema(requiredMode = RequiredMode.REQUIRED) int h,
      @Schema(description = "1 to 64 characters", requiredMode = RequiredMode.REQUIRED)
          @ArgosUntrusted
          String name,
      @Schema(
              allowableValues = {"blue", "green", "orange", "red", "purple", "gray"},
              requiredMode = RequiredMode.REQUIRED)
          String color) {}

  /** A text note on the map. */
  @Schema(name = "TopologyTextNote")
  record TextNote(
      @Schema(pattern = ANNOTATION_ID_PATTERN, requiredMode = RequiredMode.REQUIRED) String id,
      @Schema(requiredMode = RequiredMode.REQUIRED) int x,
      @Schema(requiredMode = RequiredMode.REQUIRED) int y,
      @Schema(description = "1 to 256 characters", requiredMode = RequiredMode.REQUIRED)
          @ArgosUntrusted
          String text) {}

  /** A node that opens another saved map. */
  @Schema(name = "TopologySubmapNode")
  record SubmapNode(
      @Schema(pattern = ANNOTATION_ID_PATTERN, requiredMode = RequiredMode.REQUIRED) String id,
      @Schema(requiredMode = RequiredMode.REQUIRED) int x,
      @Schema(requiredMode = RequiredMode.REQUIRED) int y,
      @Schema(description = "The saved map it opens", requiredMode = RequiredMode.REQUIRED)
          @JsonProperty("map_id")
          String mapId) {}

  /** The annotations of a saved map. */
  @Schema(name = "TopologyAnnotations")
  record Annotations(
      @Schema(description = "At most 50", requiredMode = RequiredMode.REQUIRED) List<AreaBox> areas,
      @Schema(description = "At most 50", requiredMode = RequiredMode.REQUIRED)
          List<TextNote> notes,
      @Schema(description = "At most 50", requiredMode = RequiredMode.REQUIRED)
          List<SubmapNode> submaps,
      @Schema(
              description = "Show the utilisation percent on the links",
              requiredMode = RequiredMode.REQUIRED)
          @JsonProperty("utilization_labels")
          boolean utilizationLabels) {

    static final Annotations NONE = new Annotations(List.of(), List.of(), List.of(), false);
  }

  /** The state of the map a sub-map node opens. */
  @Schema(name = "TopologySubmapStatus")
  record SubmapStatus(
      @Schema(description = "The sub-map node id", requiredMode = RequiredMode.REQUIRED) String id,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("map_id") String mapId,
      @Schema(description = "The map's name, null when it was deleted") @ArgosUntrusted
          @Nullable String name,
      @Schema(
              description =
                  "The worst state of the map's devices you may see: down (a device down),"
                      + " warning (unresponsive or with an open alert), ok, unknown (no device"
                      + " or none known), deleted (the map is gone)",
              allowableValues = {"down", "warning", "ok", "unknown", "deleted"},
              requiredMode = RequiredMode.REQUIRED)
          String status,
      @Schema(requiredMode = RequiredMode.REQUIRED) int devices,
      @Schema(requiredMode = RequiredMode.REQUIRED) int down,
      @Schema(requiredMode = RequiredMode.REQUIRED) int warning) {}

  /** An area box of a map request. */
  @Schema(name = "TopologyAreaBoxRequest")
  record AreaBoxRequest(
      @Schema(requiredMode = RequiredMode.REQUIRED) String id,
      @Schema(requiredMode = RequiredMode.REQUIRED) Integer x,
      @Schema(requiredMode = RequiredMode.REQUIRED) Integer y,
      @Schema(requiredMode = RequiredMode.REQUIRED) Integer w,
      @Schema(requiredMode = RequiredMode.REQUIRED) Integer h,
      @Schema(requiredMode = RequiredMode.REQUIRED) String name,
      @Schema(
              allowableValues = {"blue", "green", "orange", "red", "purple", "gray"},
              requiredMode = RequiredMode.REQUIRED)
          String color) {}

  /** A text note of a map request. */
  @Schema(name = "TopologyTextNoteRequest")
  record TextNoteRequest(
      @Schema(requiredMode = RequiredMode.REQUIRED) String id,
      @Schema(requiredMode = RequiredMode.REQUIRED) Integer x,
      @Schema(requiredMode = RequiredMode.REQUIRED) Integer y,
      @Schema(requiredMode = RequiredMode.REQUIRED) String text) {}

  /** A sub-map node of a map request. */
  @Schema(name = "TopologySubmapNodeRequest")
  record SubmapNodeRequest(
      @Schema(requiredMode = RequiredMode.REQUIRED) String id,
      @Schema(requiredMode = RequiredMode.REQUIRED) Integer x,
      @Schema(requiredMode = RequiredMode.REQUIRED) Integer y,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("map_id") String mapId) {}

  /** The annotations of a map request; absent lists are empty. */
  @Schema(name = "TopologyAnnotationsRequest")
  record AnnotationsRequest(
      @Nullable List<AreaBoxRequest> areas,
      @Nullable List<TextNoteRequest> notes,
      @Nullable List<SubmapNodeRequest> submaps,
      @Schema(description = "Default false") @JsonProperty("utilization_labels")
          @Nullable Boolean utilizationLabels) {}

  // --- impact (docs/26 section 3.3) ---

  /** A node the failed device takes down. */
  @Schema(name = "TopologyImpactNode")
  record ImpactNode(
      @Schema(pattern = NODE_ID_PATTERN, requiredMode = RequiredMode.REQUIRED) String id,
      @Schema(
              allowableValues = {"device", "unmanaged"},
              requiredMode = RequiredMode.REQUIRED)
          String kind,
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted String name,
      @Schema(
              description = "The device state as in /network/devices; unknown for unmanaged nodes",
              allowableValues = {"unknown", "up", "unresponsive", "down", "disabled"},
              requiredMode = RequiredMode.REQUIRED)
          String state,
      @Schema(
              description =
                  "dependency: it depends on the device (administrator dependencies); path: every"
                      + " path from the root to it goes through the device",
              allowableValues = {"dependency", "path"},
              requiredMode = RequiredMode.REQUIRED)
          String reason) {}

  /** The root the impact was computed from. */
  @Schema(name = "TopologyImpactRoot")
  record ImpactRoot(
      @Schema(pattern = NODE_ID_PATTERN, requiredMode = RequiredMode.REQUIRED) String id,
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted String name) {}

  /** {@code GET /network/topology/impact}. */
  @Schema(name = "TopologyImpact")
  record Impact(
      @Schema(
              description = "The device (NETWORK_DEVICE entity) the impact is of",
              pattern = "^[0-9]{1,20}$",
              requiredMode = RequiredMode.REQUIRED)
          String device,
      @Schema(
              allowableValues = {"unknown", "up", "unresponsive", "down", "disabled"},
              requiredMode = RequiredMode.REQUIRED)
          String state,
      @Schema(
              description =
                  "The root (the first when there are several), null when there is none or you"
                      + " may not see it")
          @Nullable ImpactRoot root,
      @Schema(
              description =
                  "dependency: the top of the administrator dependencies; core: the device with"
                      + " the most links (of the map when map is given); self: the device is the"
                      + " root, so its whole connected part is affected; none: no link and no"
                      + " dependency",
              allowableValues = {"dependency", "core", "self", "none"},
              requiredMode = RequiredMode.REQUIRED)
          @JsonProperty("root_basis")
          String rootBasis,
      @Schema(
              description =
                  "Affected nodes you may see, worst state first, then by name; at most 2,000",
              requiredMode = RequiredMode.REQUIRED)
          List<ImpactNode> affected,
      @Schema(description = "Affected devices you may see", requiredMode = RequiredMode.REQUIRED)
          @JsonProperty("affected_devices")
          int affectedDevices,
      @Schema(description = "Affected unmanaged neighbours", requiredMode = RequiredMode.REQUIRED)
          @JsonProperty("affected_unmanaged")
          int affectedUnmanaged,
      @Schema(
              description =
                  "Affected devices you may not see, and unmanaged neighbours only they report:"
                      + " counted only (SEC-135)",
              requiredMode = RequiredMode.REQUIRED)
          @JsonProperty("hidden_affected")
          int hiddenAffected,
      @Schema(
              description =
                  "The ids of the links between the device and the affected nodes (as in GET"
                      + " /network/topology)",
              requiredMode = RequiredMode.REQUIRED)
          List<String> links,
      @Schema(
              description =
                  "The list was cut at 2,000 nodes, or the network has more than 5,000 devices"
                      + " (the first 5,000 by name were used)",
              requiredMode = RequiredMode.REQUIRED)
          boolean truncated,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("as_of") Instant asOf) {}

  // --- manual links (docs/26 sections 3.3 and 3.4) ---

  /** One end of a manual link. */
  @Schema(name = "TopologyManualLinkEnd")
  record ManualLinkEnd(
      @Schema(
              description = "The NETWORK_DEVICE entity",
              pattern = "^[0-9]{1,20}$",
              requiredMode = RequiredMode.REQUIRED)
          String device,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("device_name") @ArgosUntrusted
          String deviceName,
      @Schema(description = "The chosen interface's name, null without one")
          @JsonProperty("interface")
          @ArgosUntrusted
          @Nullable String iface,
      @Schema(description = "Its current ifIndex, null when it is gone from the inventory")
          @JsonProperty("if_index")
          @Nullable Long ifIndex,
      @Schema(
              description = "Its NETWORK_INTERFACE entity when monitored",
              pattern = "^[0-9]{1,20}$")
          @JsonProperty("interface_entity_id")
          @Nullable String interfaceEntityId,
      @Schema(
              description = "Its status (docs/24 6.4) when monitored",
              allowableValues = {"up", "degraded", "down", "off", "absent", "unknown"})
          @JsonProperty("interface_status")
          @Nullable String interfaceStatus) {}

  /** A link an operator drew between two devices. */
  @Schema(name = "TopologyManualLink")
  record ManualLink(
      @Schema(requiredMode = RequiredMode.REQUIRED) String id,
      @Schema(requiredMode = RequiredMode.REQUIRED) ManualLinkEnd a,
      @Schema(requiredMode = RequiredMode.REQUIRED) ManualLinkEnd b,
      @ArgosUntrusted @Nullable String description,
      @Schema(
              description =
                  "From the chosen interfaces as for an observed link (threshold 80): unknown"
                      + " without a monitored one",
              allowableValues = {"down", "high_util", "ok", "unknown"},
              requiredMode = RequiredMode.REQUIRED)
          String status,
      @Schema(
              description =
                  "An LLDP or CDP observation reports the same connection; the map draws the"
                      + " observation",
              requiredMode = RequiredMode.REQUIRED)
          boolean observed,
      @Schema(
              description = "The id of the link of the two devices in GET /network/topology",
              pattern = LINK_ID_PATTERN,
              requiredMode = RequiredMode.REQUIRED)
          @JsonProperty("link_id")
          String linkId,
      @Schema(requiredMode = RequiredMode.REQUIRED) int version,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("created_at") Instant createdAt,
      @JsonProperty("created_by") @ArgosUntrusted @Nullable String createdBy,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("updated_at") Instant updatedAt,
      @JsonProperty("updated_by") @ArgosUntrusted @Nullable String updatedBy) {}

  /** {@code GET /network/topology/manual-links}. */
  @Schema(name = "TopologyManualLinks")
  record ManualLinks(
      @Schema(description = "Oldest first, at most 5,000", requiredMode = RequiredMode.REQUIRED)
          List<ManualLink> links,
      @Schema(
              description = "Links with an end you may not see: left out, counted only",
              requiredMode = RequiredMode.REQUIRED)
          @JsonProperty("hidden_links")
          int hiddenLinks) {}

  /** {@code POST /network/topology/manual-links} and {@code PUT .../manual-links/{id}}. */
  @Schema(name = "TopologyManualLinkRequest")
  record ManualLinkRequest(
      @Schema(
              description = "A NETWORK_DEVICE entity you may see",
              requiredMode = RequiredMode.REQUIRED)
          @JsonProperty("a_device")
          String aDevice,
      @Schema(description = "An interface of the first device (ifIndex), optional")
          @JsonProperty("a_if_index")
          @Nullable Long aIfIndex,
      @Schema(
              description = "Another NETWORK_DEVICE entity you may see",
              requiredMode = RequiredMode.REQUIRED)
          @JsonProperty("b_device")
          String bDevice,
      @Schema(description = "An interface of the second device (ifIndex), optional")
          @JsonProperty("b_if_index")
          @Nullable Long bIfIndex,
      @Schema(description = "At most 128 characters") @Nullable String description,
      @Schema(description = "Required to replace: the version read (409 version_conflict)")
          @Nullable Integer version) {}
}
