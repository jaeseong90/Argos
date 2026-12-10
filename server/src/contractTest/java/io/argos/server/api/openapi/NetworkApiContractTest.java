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
import java.util.LinkedHashMap;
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
 * The network device API in the OpenAPI document of the running web layer (docs/14 network section,
 * docs/24 section 11; T-SV-330a and b): strings a device reported are marked {@code
 * x-argos-untrusted}, lists carry {@code x-argos-limits}, reads are for viewers and management for
 * administrators with its audit events, and the permission matrix of the network operations holds
 * for anonymous and every role. Trap operations are the trap work's and only share the role rules.
 */
@Tag("req:C-307")
class NetworkApiContractTest {

  private static final String READ = "/api/v1/network/";
  private static final String ADMIN = "/api/v1/admin/network/";

  /** Device-reported properties per schema (docs/14: sysName, sysDescr, if*, hardware, LLDP). */
  private static final Map<String, Set<String>> UNTRUSTED =
      Map.ofEntries(
          Map.entry(
              "NetworkDeviceRow", Set.of("name", "sys_name", "vendor", "model", "os_version")),
          Map.entry(
              "NetworkDeviceDetail", Set.of("sys_descr", "sys_contact", "sys_location", "serial")),
          Map.entry("NetworkDeviceRef", Set.of("name")),
          Map.entry(
              "NetworkInterface",
              Set.of("name", "basis", "if_name", "if_descr", "if_alias", "mac")),
          Map.entry(
              "NetworkHardware",
              Set.of("name", "descr", "model", "serial", "firmware", "software", "hardware_rev")),
          Map.entry(
              "NetworkNeighbor",
              Set.of(
                  "local_interface",
                  "remote_chassis_id",
                  "remote_port_id",
                  "remote_sys_name",
                  "remote_port_desc")),
          Map.entry("NetworkItemHealth", Set.of("facts")),
          Map.entry("NetworkTestResult", Set.of("sys_name", "sys_descr")),
          Map.entry("ResultView", Set.of("sys_name", "sys_descr")));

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
      "T-SV-330a strings a device reported (sysName, sysDescr, ifName, ifDescr, ifAlias, hardware,"
          + " LLDP/CDP values, facts) are x-argos-untrusted, and every network list carries"
          + " x-argos-limits with the documented row and range caps")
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
    assertThat(missing).as("device-reported strings without x-argos-untrusted").isEmpty();

    List<String> unlimited = new ArrayList<>();
    for (OpenApiSpec.Operation op : network()) {
      if (op.method().equals("GET") && returnsList(op)) {
        JsonNode limits = op.node().path("x-argos-limits");
        if (limits.path("rows_max").asInt(0) <= 0) {
          unlimited.add(op.key());
        }
      }
    }
    assertThat(unlimited).as("list operations without x-argos-limits.rows_max").isEmpty();

    Map<String, Integer> rows =
        Map.of(
            "GET /api/v1/network/devices", 200,
            "GET /api/v1/network/devices/{entityId}/interfaces", 200,
            "GET /api/v1/network/devices/{entityId}/hardware", 2_000,
            "GET /api/v1/network/devices/{entityId}/neighbors", 2_048,
            "GET /api/v1/network/devices/{entityId}/events", 500);
    rows.forEach(
        (key, max) ->
            assertThat(operation(key).node().path("x-argos-limits").path("rows_max").asInt())
                .as(key)
                .isEqualTo(max));
    assertThat(
            operation("GET /api/v1/network/devices/{entityId}/events")
                .node()
                .path("x-argos-limits")
                .path("range_max")
                .asString())
        .isEqualTo("90d");
  }

  @Test
  @DisplayName(
      "T-SV-330b permission matrix of the network API: reads for viewers, management for"
          + " administrators with its audit event; anonymous and every role on every network"
          + " operation are allowed or refused before the handler as the document says")
  void permissions() {
    List<OpenApiSpec.Operation> ops = network();
    assertThat(ops).hasSizeGreaterThan(30);
    Map<String, String> wrongRole = new TreeMap<>();
    for (OpenApiSpec.Operation op : ops) {
      // Saved topology maps and manual links are edited by operators (docs/25 section 6,
      // SEC-133; docs/26 section 3.3, SEC-136); the rest of the read side is for viewers and the
      // management side for administrators.
      String expected =
          op.path().startsWith(ADMIN)
              ? "admin"
              : op.unsafe()
                      && (op.path().startsWith(READ + "topology/maps")
                          || op.path().startsWith(READ + "topology/manual-links"))
                  ? "operator"
                  : "viewer";
      String role = op.role().orElse("(none)");
      if (!role.equals(expected)) {
        wrongRole.put(op.key(), role);
      }
      if (op.path().startsWith(ADMIN) && op.unsafe()) {
        assertThat(op.audit()).as("%s audit", op.key()).isPresent();
      }
    }
    assertThat(wrongRole).as("network operations with another role").isEmpty();

    Map<String, String> audit = new LinkedHashMap<>();
    audit.put("POST /api/v1/admin/network/devices", "NDM_DEVICE_CREATED");
    audit.put("PUT /api/v1/admin/network/devices/{id}", "NDM_DEVICE_UPDATED");
    audit.put("DELETE /api/v1/admin/network/devices/{id}", "NDM_DEVICE_DELETED");
    audit.put("POST /api/v1/admin/network/devices/import", "NDM_DEVICE_IMPORTED");
    audit.put("POST /api/v1/admin/network/devices/test", "NDM_DEVICE_TESTED");
    audit.put("PUT /api/v1/admin/network/devices/{id}/dependencies", "NDM_DEPENDENCY_CHANGED");
    audit.put("PUT /api/v1/admin/network/interfaces/{entityId}", "NDM_INTERFACE_OVERRIDE");
    audit.put("POST /api/v1/admin/network/profiles/reload", "NDM_PROFILE_RELOADED");
    audit.put("POST /api/v1/admin/network/credentials", "NDM_CREDENTIAL_CREATED");
    audit.put("PUT /api/v1/admin/network/credentials/{id}", "NDM_CREDENTIAL_UPDATED");
    audit.put("DELETE /api/v1/admin/network/credentials/{id}", "NDM_CREDENTIAL_DELETED");
    audit.put("POST /api/v1/admin/network/discovery/ranges", "NDM_DISCOVERY_RANGE_CREATED");
    audit.put("PUT /api/v1/admin/network/discovery/ranges/{id}", "NDM_DISCOVERY_RANGE_UPDATED");
    audit.put("DELETE /api/v1/admin/network/discovery/ranges/{id}", "NDM_DISCOVERY_RANGE_DELETED");
    audit.put("POST /api/v1/admin/network/discovery/ranges/{id}/run", "NDM_DISCOVERY_RUN");
    audit.put("POST /api/v1/admin/network/recommended-rules/apply", "RULE_CREATED");
    audit.forEach((key, event) -> assertThat(operation(key).audit()).as(key).contains(event));

    // The matrix of 16 section 7.10 over the network operations alone.
    JsonMapper json = JsonMapper.builder().build();
    ApiResponse document = server.client("viewer").get("/api/v1/openapi");
    assertThat(document.status()).isEqualTo(200);
    ObjectNode doc = (ObjectNode) json.readTree(document.body());
    ObjectNode paths = (ObjectNode) doc.path("paths");
    for (String path : List.copyOf(paths.propertyNames())) {
      if (!path.startsWith(READ) && !path.startsWith(ADMIN)) {
        paths.remove(path);
      }
    }
    OpenApiSpec networkSpec = OpenApiSpec.parse(json.writeValueAsString(doc));
    assertThat(networkSpec.operations()).hasSameSizeAs(ops);
    Map<Identity, io.argos.server.testing.auth.ApiTestClient> clients =
        new EnumMap<>(Identity.class);
    for (Identity identity : Identity.values()) {
      clients.put(
          identity,
          server.client(identity.role() == null ? null : identity.role().extensionValue()));
    }
    PermissionMatrix.Result result =
        PermissionMatrix.run(
            networkSpec,
            (identity, request) ->
                clients
                    .get(identity)
                    .send(request.method(), request.path(), request.body(), Map.of()),
            Set.of(), // no network handler checks a credential itself (handlerRefusals)
            PermissionMatrix.ServerErrors.TOLERATE);
    result.writeReport(
        Path.of(
            System.getProperty("argos.repositoryRoot", ".."),
            "server",
            "build",
            "reports",
            "permission-matrix-network.md"),
        "Permission matrix of the network API (web layer, contract suite)");
    assertThat(result.failures()).isEmpty();
    assertThat(result.rows()).hasSameSizeAs(ops);
  }

  // --- helpers ---

  /** The network operations (reads and management), sorted by path and method. */
  private static List<OpenApiSpec.Operation> network() {
    return spec.operations().stream()
        .filter(op -> op.path().startsWith(READ) || op.path().startsWith(ADMIN))
        .toList();
  }

  private static OpenApiSpec.Operation operation(String key) {
    return spec.operations().stream()
        .filter(o -> o.key().equals(key))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no operation " + key));
  }

  /** Whether the 200 response's {@code data} is an array (a list envelope). */
  private static boolean returnsList(OpenApiSpec.Operation op) {
    JsonNode schema =
        spec.resolve(
            op.node()
                .path("responses")
                .path("200")
                .path("content")
                .path("application/json")
                .path("schema"));
    return spec.resolve(schema.path("properties").path("data"))
        .path("type")
        .asString("")
        .equals("array");
  }

  /** The marker on the property, on its array items or on its map values. */
  private static boolean untrusted(JsonNode property) {
    return property.path("x-argos-untrusted").asBoolean(false)
        || property.path("items").path("x-argos-untrusted").asBoolean(false)
        || property.path("additionalProperties").path("x-argos-untrusted").asBoolean(false);
  }

  /** A {@code $ref} to a component schema, for {@link OpenApiSpec#resolve}. */
  private static JsonNode componentRef(String name) {
    return JsonMapper.builder()
        .build()
        .readTree("{\"$ref\":\"#/components/schemas/" + name + "\"}");
  }
}
