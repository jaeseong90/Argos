/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.network;

import io.argos.server.api.Envelope;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosAudit;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.api.openapi.ArgosSource;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.ndm.topology.TopologyScope;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * The topology map: {@code /api/v1/network/topology} (docs/25 section 2, ADR-0011 C-322). The graph
 * is built from the LLDP and CDP neighbours, the interfaces and the administrator dependencies of
 * the devices the user may see (SEC-132: hidden devices and their links are left out, counted in
 * {@code hidden_devices}); saved maps hold a scope, node positions and annotations. The impact of a
 * device and manual links are of docs/26 sections 3.3 and 3.4 (ADR-0011 C-327). Viewers read;
 * operators and administrators write maps and manual links (SEC-133, audit {@code
 * TOPOLOGY_MAP_CHANGED}).
 */
@RestController
@RequestMapping("/api/v1/network/topology")
public class TopologyController {

  private final TopologyService topology;
  private final TopologyMapService maps;
  private final TopologyImpactService impact;
  private final ManualLinkService manualLinks;

  public TopologyController(
      TopologyService topology,
      TopologyMapService maps,
      TopologyImpactService impact,
      ManualLinkService manualLinks) {
    this.topology = topology;
    this.maps = maps;
    this.impact = impact;
    this.manualLinks = manualLinks;
  }

  /** The graph of a saved map or of a filter. */
  @GetMapping
  @RequiresRole(Role.VIEWER)
  @ArgosLimits(rowsMax = TopologyService.MAX_LINKS)
  @ArgosSource({
    "postgres:ndm_neighbors",
    "postgres:ndm_interfaces",
    "postgres:ndm_dependencies",
    "memory:ndm_runner"
  })
  @Operation(
      operationId = "network_topology_get",
      summary = "Topology graph",
      description =
          "Nodes (the visible devices of the scope and, with include_unmanaged, the LLDP and CDP"
              + " neighbours that are not Argos devices), physical links (both sides merged,"
              + " parallel links bundled) with their status, and administrator dependencies"
              + " between devices without a link. map: a saved map (its scope and positions; 404"
              + " for an unknown map); otherwise the filters team, namespace, type, tag (key or"
              + " key:value) and device (entity id), each repeatable (values of one filter are"
              + " alternatives, filters combine), and include_unmanaged, include_dependencies"
              + " (default true) and util_threshold (50 to 99, default 80). Devices the user may"
              + " not see are left out with their links (hidden_devices counts them). At most 500"
              + " devices, 100 unmanaged nodes and 2,000 links, cut by name (truncated). Cached"
              + " for 15 seconds per visibility and scope.")
  public Envelope<TopologyDtos.Graph> graph(
      @Parameter(description = "A saved map id") @RequestParam(value = "map", required = false)
          @Nullable String map,
      @RequestParam(value = "team", required = false) @Nullable List<String> team,
      @RequestParam(value = "namespace", required = false) @Nullable List<String> namespace,
      @RequestParam(value = "type", required = false) @Nullable List<String> type,
      @RequestParam(value = "tag", required = false) @Nullable List<String> tag,
      @Parameter(schema = @Schema(pattern = "^[0-9]{1,20}$"))
          @RequestParam(value = "device", required = false)
          @Nullable List<String> device,
      @RequestParam(value = "include_unmanaged", required = false)
          @Nullable Boolean includeUnmanaged,
      @RequestParam(value = "include_dependencies", required = false)
          @Nullable Boolean includeDependencies,
      @RequestParam(value = "util_threshold", required = false) @Nullable Integer utilThreshold) {
    ArgosPrincipal p = NetworkController.principal();
    TopologyDtos.Graph g;
    if (map != null && !map.isBlank()) {
      g = topology.graphOfMap(p, uuid(map, "map"));
    } else {
      TopologyScope scope =
          TopologyRequests.scope(
              team,
              namespace,
              type,
              tag,
              device,
              includeUnmanaged,
              includeDependencies,
              utilThreshold);
      g = topology.graph(p, scope);
    }
    return Envelope.of(g, g.truncated());
  }

  /** One link with its members. */
  @GetMapping("/links/{linkId}")
  @RequiresRole(Role.VIEWER)
  @ArgosLimits(rowsMax = TopologyService.MAX_MEMBERS)
  @ArgosSource({"postgres:ndm_neighbors", "postgres:ndm_interfaces", "memory:ndm_runner"})
  @Operation(
      operationId = "network_topology_link_get",
      summary = "Topology link",
      description =
          "The two nodes and the members of a link (a bundle of parallel links): per end the"
              + " interface, whether it is monitored, its status, admin and oper status, speed,"
              + " in and out bit/s, utilisation and error percent of the last poll (the values of"
              + " the interface tab). map (its util_threshold) or util_threshold (50 to 99,"
              + " default 80). 404 for an unknown link and for a link to a device the user may"
              + " not see.")
  public Envelope<TopologyDtos.LinkDetail> link(
      @Parameter(schema = @Schema(pattern = TopologyDtos.LINK_ID_PATTERN)) @PathVariable("linkId")
          String linkId,
      @RequestParam(value = "map", required = false) @Nullable String map,
      @RequestParam(value = "util_threshold", required = false) @Nullable Integer utilThreshold) {
    if (linkId == null || !linkId.matches("[0-9a-f]{16}")) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("linkId", "invalid");
    }
    ArgosPrincipal p = NetworkController.principal();
    UUID mapId = map == null || map.isBlank() ? null : uuid(map, "map");
    Integer threshold =
        utilThreshold == null ? null : TopologyRequests.threshold(utilThreshold, "util_threshold");
    return Envelope.of(topology.link(p, linkId, mapId, threshold));
  }

  /** What goes when a device goes down. */
  @GetMapping("/impact")
  @RequiresRole(Role.VIEWER)
  @ArgosLimits(rowsMax = TopologyImpactService.MAX_AFFECTED)
  @ArgosSource({
    "postgres:ndm_neighbors",
    "postgres:topology_manual_links",
    "postgres:ndm_dependencies",
    "memory:ndm_runner"
  })
  @Operation(
      operationId = "network_topology_impact",
      summary = "Impact of a device",
      description =
          "What the network loses if the device goes down, whatever its state now (docs/26"
              + " section 3.3). The whole network is read (at most 5,000 devices by name, LLDP and"
              + " CDP links, manual links, administrator dependencies from the upstream device to"
              + " the dependent one); the root is the top of the dependencies of the device's"
              + " connected part, else the device with the most links (of the map when map is"
              + " given). Affected: what the root no longer reaches without the device, and its"
              + " dependents (8 levels); when the device is the root, its whole connected part."
              + " Devices you may not see are only counted (hidden_affected); 404 for an unknown"
              + " device or one you may not see. Cached for 15 seconds.")
  public Envelope<TopologyDtos.Impact> impact(
      @Parameter(
              description = "The NETWORK_DEVICE entity id",
              schema = @Schema(pattern = "^[0-9]{1,20}$"),
              required = true)
          @RequestParam(value = "device", required = false)
          @Nullable String device,
      @Parameter(description = "A saved map id (the core is chosen among its devices)")
          @RequestParam(value = "map", required = false)
          @Nullable String map) {
    long id = entityId(device, "device");
    UUID mapId = map == null || map.isBlank() ? null : uuid(map, "map");
    TopologyDtos.Impact r = impact.impact(NetworkController.principal(), id, mapId);
    return Envelope.of(r, r.truncated());
  }

  /** The manual links. */
  @GetMapping("/manual-links")
  @RequiresRole(Role.VIEWER)
  @ArgosLimits(rowsMax = ManualLinkService.MAX_LINKS)
  @ArgosSource({"postgres:topology_manual_links", "postgres:ndm_interfaces", "memory:ndm_runner"})
  @Operation(
      operationId = "network_topology_manual_links_list",
      summary = "Manual links",
      description =
          "The links operators drew (oldest first, at most 5,000): the two devices with the"
              + " chosen interfaces and their state, the status (from the chosen interfaces,"
              + " unknown without a monitored one), observed when LLDP or CDP reports the same"
              + " connection, and the id of the link in GET /network/topology. device: only the"
              + " links of that device (404 for an unknown device or one you may not see). Links"
              + " with an end you may not see are left out (hidden_links counts them).")
  public Envelope<TopologyDtos.ManualLinks> listManualLinks(
      @Parameter(schema = @Schema(pattern = "^[0-9]{1,20}$"))
          @RequestParam(value = "device", required = false)
          @Nullable String device) {
    Long id = device == null || device.isBlank() ? null : entityId(device, "device");
    return Envelope.of(manualLinks.list(NetworkController.principal(), id));
  }

  /** Draws a manual link. */
  @PostMapping("/manual-links")
  @ResponseStatus(HttpStatus.CREATED)
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.TOPOLOGY_MAP_CHANGED)
  @Operation(
      operationId = "network_topology_manual_links_create",
      summary = "Draw a manual link",
      description =
          "a_device and b_device (NETWORK_DEVICE entity ids you may see: 400 entity_not_found"
              + " otherwise, b_device same_device when equal), a_if_index and b_if_index (an"
              + " interface of each, optional: interface_not_found), description (at most 128"
              + " characters). 409 already_exists for the same devices and interfaces,"
              + " limit_exceeded (manual_links: too_many) beyond 5,000.")
  public Envelope<TopologyDtos.ManualLink> createManualLink(
      @RequestBody(required = false) TopologyDtos.@Nullable ManualLinkRequest body,
      HttpServletRequest request) {
    ArgosPrincipal p = NetworkController.principal();
    return Envelope.of(
        manualLinks.create(TopologyRequests.link(body, false), p, Actor.user(p, request)));
  }

  /** Replaces a manual link. */
  @PutMapping("/manual-links/{linkId}")
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.TOPOLOGY_MAP_CHANGED)
  @Operation(
      operationId = "network_topology_manual_links_update",
      summary = "Replace a manual link",
      description =
          "The whole link as for create plus version (the version read): 409 version_conflict"
              + " when it changed since; 404 for an unknown link or one with an end you may not"
              + " see.")
  public Envelope<TopologyDtos.ManualLink> updateManualLink(
      @PathVariable("linkId") String linkId,
      @RequestBody(required = false) TopologyDtos.@Nullable ManualLinkRequest body,
      HttpServletRequest request) {
    UUID id = uuid(linkId, "linkId");
    ArgosPrincipal p = NetworkController.principal();
    return Envelope.of(
        manualLinks.update(id, TopologyRequests.link(body, true), p, Actor.user(p, request)));
  }

  /** Deletes a manual link. */
  @DeleteMapping("/manual-links/{linkId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.TOPOLOGY_MAP_CHANGED)
  @Operation(
      operationId = "network_topology_manual_links_delete",
      summary = "Delete a manual link",
      description = "version: the version read (409 version_conflict when it changed since).")
  public void deleteManualLink(
      @PathVariable("linkId") String linkId,
      @RequestParam(value = "version", required = false) @Nullable Integer version,
      HttpServletRequest request) {
    UUID id = uuid(linkId, "linkId");
    if (version == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("version", "required");
    }
    ArgosPrincipal p = NetworkController.principal();
    manualLinks.delete(id, version, p, Actor.user(p, request));
  }

  /** The saved maps. */
  @GetMapping("/maps")
  @RequiresRole(Role.VIEWER)
  @ArgosLimits(rowsMax = TopologyMapService.MAX_MAPS)
  @ArgosSource({"postgres:topology_maps"})
  @Operation(
      operationId = "network_topology_maps_list",
      summary = "Saved topology maps",
      description =
          "Every saved map by name (at most 100); the scope and the count of positions. Devices"
              + " you may not see are left out of the scope and only counted (hidden_devices).")
  public Envelope<List<TopologyDtos.MapSummary>> listMaps() {
    return Envelope.of(maps.list(NetworkController.principal()));
  }

  /** One saved map. */
  @GetMapping("/maps/{mapId}")
  @RequiresRole(Role.VIEWER)
  @ArgosLimits(rowsMax = TopologyRequests.MAX_POSITIONS)
  @ArgosSource({"postgres:topology_maps"})
  @Operation(
      operationId = "network_topology_maps_get",
      summary = "One saved topology map",
      description =
          "The map with its scope and node positions; 404 for an unknown map. Devices you may"
              + " not see are left out of the scope and the layout and only counted"
              + " (hidden_devices).")
  public Envelope<TopologyDtos.MapDetail> getMap(@PathVariable("mapId") String mapId) {
    return Envelope.of(maps.get(uuid(mapId, "mapId"), NetworkController.principal()));
  }

  /** Saves a new map. */
  @PostMapping("/maps")
  @ResponseStatus(HttpStatus.CREATED)
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.TOPOLOGY_MAP_CHANGED)
  @Operation(
      operationId = "network_topology_maps_create",
      summary = "Save a topology map",
      description =
          "name (1 to 64 characters, unique: 409 already_exists), description (at most 256),"
              + " scope (teams, namespaces, device_types, tags, devices at most 500,"
              + " include_unmanaged, include_dependencies, util_threshold 50 to 99), layout_mode"
              + " (auto or manual), layout (node id to [x, y], integers 0 to 10,000, at most"
              + " 600), annotations (docs/26 section 3.3: areas with name 1 to 64 and one of six"
              + " colours, notes 1 to 256 characters, submaps naming a saved map, at most 50 of"
              + " each, utilization_labels). 400 invalid_request with one detail per field,"
              + " limit_exceeded (maps: too_many) beyond 100 maps (annotations.areas, .notes or"
              + " .submaps: too_many beyond 50).")
  public Envelope<TopologyDtos.MapDetail> createMap(
      @RequestBody(required = false) TopologyDtos.@Nullable MapRequest body,
      HttpServletRequest request) {
    ArgosPrincipal p = NetworkController.principal();
    return Envelope.of(maps.create(TopologyRequests.map(body, false), p, Actor.user(p, request)));
  }

  /** Replaces a map. */
  @PutMapping("/maps/{mapId}")
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.TOPOLOGY_MAP_CHANGED)
  @Operation(
      operationId = "network_topology_maps_update",
      summary = "Replace a topology map",
      description =
          "The whole map as for create plus version (the version read): 409 version_conflict"
              + " when the map changed since, 404 for an unknown map. The devices of the map you"
              + " may not see stay in its scope and layout.")
  public Envelope<TopologyDtos.MapDetail> updateMap(
      @PathVariable("mapId") String mapId,
      @RequestBody(required = false) TopologyDtos.@Nullable MapRequest body,
      HttpServletRequest request) {
    UUID id = uuid(mapId, "mapId");
    ArgosPrincipal p = NetworkController.principal();
    return Envelope.of(
        maps.update(id, TopologyRequests.map(body, true), p, Actor.user(p, request)));
  }

  /** Deletes a map. */
  @DeleteMapping("/maps/{mapId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.TOPOLOGY_MAP_CHANGED)
  @Operation(
      operationId = "network_topology_maps_delete",
      summary = "Delete a topology map",
      description =
          "version: the version read (409 version_conflict when the map changed since). Widgets"
              + " that show the map then show that it was deleted.")
  public void deleteMap(
      @PathVariable("mapId") String mapId,
      @RequestParam(value = "version", required = false) @Nullable Integer version,
      HttpServletRequest request) {
    UUID id = uuid(mapId, "mapId");
    if (version == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("version", "required");
    }
    ArgosPrincipal p = NetworkController.principal();
    maps.delete(id, version, Actor.user(p, request));
  }

  static long entityId(@Nullable String text, String field) {
    if (text == null || text.isBlank()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail(field, "required");
    }
    try {
      return EntityIds.parse(text.strip());
    } catch (IllegalArgumentException e) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail(field, "invalid");
    }
  }

  static UUID uuid(String text, String field) {
    try {
      if (text == null || text.length() != 36) {
        throw new IllegalArgumentException(field);
      }
      return UUID.fromString(text);
    } catch (IllegalArgumentException e) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail(field, "invalid");
    }
  }
}
