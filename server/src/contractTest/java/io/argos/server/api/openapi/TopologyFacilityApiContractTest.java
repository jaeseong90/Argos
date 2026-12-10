/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.openapi;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.testing.auth.ApiResponse;
import io.argos.servertest.security.matrix.OpenApiSpec;
import io.argos.servertest.security.matrix.PermissionMatrix;
import io.argos.servertest.security.matrix.PermissionMatrix.Identity;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * T-SV-418: the topology map, facility and status grid API in the OpenAPI document of the running
 * web layer (docs/14 section 4.28, docs/25, ADR-0011 C-322): user-typed and device-reported strings
 * are x-argos-untrusted (SEC-131), lists carry their row caps, reads are for viewers and writes for
 * operators with their audit event (SEC-133), and the permission matrix of 16 section 7.10 holds
 * over these operations before any handler runs. T-SV-529: the same for the impact, manual link,
 * map annotation, facility batch, unplaced and find operations of docs/26 sections 3.3, 3.4 and
 * chapter 4 (ADR-0011 C-327, C-328; SEC-135, SEC-136).
 */
@Tag("req:C-322")
@Tag("req:C-327")
@Tag("req:C-328")
@Tag("req:SEC-136")
@Tag("req:SEC-131")
@Tag("req:SEC-133")
class TopologyFacilityApiContractTest {

  private static final List<String> PREFIXES =
      List.of("/api/v1/network/topology", "/api/v1/facility/", "/api/v1/status-grid");

  /** Strings users type or devices report, per schema. */
  private static final Map<String, Set<String>> UNTRUSTED =
      Map.ofEntries(
          Map.entry("TopologyNode", Set.of("name", "chassis_id", "teams")),
          Map.entry("TopologyLinkEnd", Set.of("interface")),
          Map.entry("TopologyLinkEndDetail", Set.of("node_name", "interface")),
          Map.entry("TopologyLocation", Set.of("site", "room", "rack")),
          Map.entry("TopologyMapRef", Set.of("name")),
          Map.entry("TopologyMapSummary", Set.of("name", "description", "updated_by")),
          Map.entry("TopologyMapDetail", Set.of("name", "description", "updated_by")),
          Map.entry("FacilitySite", Set.of("name", "description")),
          Map.entry("FacilityRoomSummary", Set.of("name")),
          Map.entry("FacilityRoom", Set.of("site_name", "name", "notes")),
          Map.entry("FacilityRackCell", Set.of("name", "notes")),
          Map.entry("FacilityStructure", Set.of("label")),
          Map.entry("FacilityRack", Set.of("room_name", "site_name", "name", "notes")),
          Map.entry("FacilityRackItem", Set.of("label", "notes")),
          Map.entry("FacilityEntity", Set.of("name")),
          Map.entry("FacilityLocation", Set.of("site", "room", "rack")),
          Map.entry("StatusGridTile", Set.of("name")),
          Map.entry("TopologyAreaBox", Set.of("name")),
          Map.entry("TopologyTextNote", Set.of("text")),
          Map.entry("TopologySubmapStatus", Set.of("name")),
          Map.entry("TopologyImpactNode", Set.of("name")),
          Map.entry("TopologyImpactRoot", Set.of("name")),
          Map.entry("TopologyManualLinkEnd", Set.of("device_name", "interface")),
          Map.entry("TopologyManualLink", Set.of("description", "created_by", "updated_by")),
          Map.entry("FacilitySearchHit", Set.of("label", "site", "room", "rack")));

  private static ContractServer server;
  private static OpenApiSpec spec;

  @BeforeAll
  static void start() {
    server = ContractServer.start();
    spec = server.spec();
  }

  @AfterAll
  static void stop() {
    if (server != null) {
      server.close();
    }
  }

  @Test
  @DisplayName(
      "T-SV-418a names, labels, notes and LLDP/CDP values of the views are x-argos-untrusted, and"
          + " the lists carry x-argos-limits with their row caps")
  void untrustedAndLimits() {
    List<String> missing = new ArrayList<>();
    UNTRUSTED.forEach(
        (schema, properties) -> {
          JsonNode props = spec.resolve(componentRef(schema)).path("properties");
          assertThat(props.isObject()).as("schema %s", schema).isTrue();
          for (String property : properties) {
            JsonNode p = props.path(property);
            assertThat(p.isMissingNode()).as("%s.%s exists", schema, property).isFalse();
            if (!untrusted(p)) {
              missing.add(schema + "." + property);
            }
          }
        });
    assertThat(missing).as("strings without x-argos-untrusted").isEmpty();
    Map<String, Integer> rows =
        Map.of(
            "GET /api/v1/network/topology/maps", 100,
            "GET /api/v1/facility/sites", 50,
            "GET /api/v1/facility/locate", 50,
            "GET /api/v1/status-grid", 500,
            "POST /api/v1/facility/import", 2_000,
            "GET /api/v1/network/topology/impact", 2_000,
            "GET /api/v1/network/topology/manual-links", 5_000,
            "GET /api/v1/facility/unplaced", 200,
            "GET /api/v1/facility/search", 50);
    rows.forEach(
        (key, max) ->
            assertThat(operation(key).node().path("x-argos-limits").path("rows_max").asInt())
                .as(key)
                .isEqualTo(max));
  }

  @Test
  @DisplayName(
      "T-SV-418b permission matrix of the views: reads for viewers, writes for operators with"
          + " TOPOLOGY_MAP_CHANGED, FACILITY_CHANGED or FACILITY_IMPORTED; anonymous and every role"
          + " on every operation are allowed or refused before the handler as the document says")
  void permissions() {
    List<OpenApiSpec.Operation> ops = views();
    // 28 of C-322, and impact, manual links (4), unplaced, search, room and rack batch (C-327,
    // C-328).
    assertThat(ops).hasSize(37);
    Map<String, String> wrong = new TreeMap<>();
    for (OpenApiSpec.Operation op : ops) {
      String role = op.role().orElse("(none)");
      String audit = op.audit().orElse("(none)");
      String expectedRole = op.unsafe() ? "operator" : "viewer";
      String expectedAudit =
          !op.unsafe()
              ? "(none)"
              : op.path().startsWith("/api/v1/network/topology/maps")
                      || op.path().startsWith("/api/v1/network/topology/manual-links")
                  ? "TOPOLOGY_MAP_CHANGED"
                  : op.path().equals("/api/v1/facility/import")
                      ? "FACILITY_IMPORTED"
                      : "FACILITY_CHANGED";
      if (!role.equals(expectedRole) || !audit.equals(expectedAudit)) {
        wrong.put(op.key(), role + " " + audit);
      }
    }
    assertThat(wrong).as("operations with another role or audit event").isEmpty();

    JsonMapper json = JsonMapper.builder().build();
    ApiResponse document = server.client("viewer").get("/api/v1/openapi");
    assertThat(document.status()).isEqualTo(200);
    ObjectNode doc = (ObjectNode) json.readTree(document.body());
    ObjectNode paths = (ObjectNode) doc.path("paths");
    for (String path : List.copyOf(paths.propertyNames())) {
      if (PREFIXES.stream().noneMatch(path::startsWith)) {
        paths.remove(path);
      }
    }
    OpenApiSpec viewSpec = OpenApiSpec.parse(json.writeValueAsString(doc));
    assertThat(viewSpec.operations()).hasSameSizeAs(ops);
    Map<Identity, io.argos.server.testing.auth.ApiTestClient> clients =
        new EnumMap<>(Identity.class);
    for (Identity identity : Identity.values()) {
      clients.put(
          identity,
          server.client(identity.role() == null ? null : identity.role().extensionValue()));
    }
    PermissionMatrix.Result result =
        PermissionMatrix.run(
            viewSpec,
            (identity, request) ->
                clients
                    .get(identity)
                    .send(request.method(), request.path(), request.body(), Map.of()),
            Set.of(),
            PermissionMatrix.ServerErrors.TOLERATE);
    result.writeReport(
        Path.of(
            System.getProperty("argos.repositoryRoot", ".."),
            "server",
            "build",
            "reports",
            "permission-matrix-views.md"),
        "Permission matrix of the topology, facility and status grid API (web layer, contract"
            + " suite)");
    assertThat(result.failures()).isEmpty();
    assertThat(result.rows()).hasSameSizeAs(ops);
  }

  // --- helpers ---

  private static List<OpenApiSpec.Operation> views() {
    return spec.operations().stream()
        .filter(op -> PREFIXES.stream().anyMatch(op.path()::startsWith))
        .toList();
  }

  private static OpenApiSpec.Operation operation(String key) {
    return spec.operations().stream()
        .filter(o -> o.key().equals(key))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no operation " + key));
  }

  /** The marker on the property, on its array items or on its map values. */
  private static boolean untrusted(JsonNode property) {
    return property.path("x-argos-untrusted").asBoolean(false)
        || property.path("items").path("x-argos-untrusted").asBoolean(false)
        || property.path("additionalProperties").path("x-argos-untrusted").asBoolean(false);
  }

  private static JsonNode componentRef(String name) {
    return JsonMapper.builder()
        .build()
        .readTree("{\"$ref\":\"#/components/schemas/" + name + "\"}");
  }
}
