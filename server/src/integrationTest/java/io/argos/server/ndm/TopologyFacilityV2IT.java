/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.api.network.TopologyImpactService;
import io.argos.server.api.network.TopologyService;
import io.argos.server.auth.Role;
import io.argos.server.entity.EntitySources;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityUpsert;
import io.argos.server.ndm.topology.TopologyGraph;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.AuditLog;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.snmp.FakeSnmpAgent;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.awaitility.Awaitility;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import tools.jackson.databind.JsonNode;

/**
 * T-SV-517s~528: the network area's topology tools and the facility editor of docs/26 sections 3.3
 * and 4 (ADR-0011 C-327, C-328) on the real server with PostgreSQL: manual links (CRUD, merge with
 * the observed graph, audit), the impact of a device, the map annotations and sub-map nodes, the
 * room and rack batches of an edit session (template, conflicts, the final layout, all or nothing),
 * the unplaced entities and the facility search. Two in-JVM fake SNMP agents on loopback are two
 * switches with real interfaces; four more devices never answer. Neighbour rows are written as the
 * topology item would write them.
 */
@Tag("integration")
@Tag("req:C-327")
@Tag("req:C-328")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class TopologyFacilityV2IT {

  private static final String TOPO = "/api/v1/network/topology";
  private static final String FAC = "/api/v1/facility";
  private static final String SUFFIX = NdmItData.secret("").substring(0, 6);

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ApiTestClient admin;
  private static ApiTestClient operator;
  private static ApiTestClient viewer;
  private static FakeSnmpAgent agentA;
  private static FakeSnmpAgent agentB;

  /** Devices by letter: A and B answer SNMP, C to F never do. */
  private static final Map<String, UUID> DEVICE = new HashMap<>();

  private static final Map<String, String> ENT = new HashMap<>();
  private static final Map<String, String> NAME = new HashMap<>();

  private static String manualId;
  private static String roomId;
  private static final Map<String, JsonNode> RACKS = new HashMap<>();
  private static final List<String> HOSTS = new ArrayList<>();

  @BeforeAll
  static void start() throws Exception {
    env = ServerTestEnvironment.start();
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    p.put("argos.testing.ndm-allow-loopback", "true");
    server = ArgosTestServer.start(env, p);
    TestUsers users = new TestUsers(env);
    TestUsers.TestUser a = users.create(Role.ADMIN, o -> o.mustChangePassword(false));
    TestUsers.TestUser o = users.create(Role.OPERATOR, x -> x.mustChangePassword(false));
    TestUsers.TestUser v = users.create(Role.VIEWER, x -> x.mustChangePassword(false));
    admin = server.client();
    assertThat(admin.login(a.username(), a.password()).status()).isEqualTo(200);
    operator = server.client().newBrowser();
    assertThat(operator.login(o.username(), o.password()).status()).isEqualTo(200);
    viewer = server.client().newBrowser();
    assertThat(viewer.login(v.username(), v.password()).status()).isEqualTo(200);

    String community = NdmItData.secret("comm-");
    agentA = NdmItData.agent(community, "v2-a-" + SUFFIX);
    agentB = NdmItData.agent(community, "v2-b-" + SUFFIX);
    String cred = NdmItData.v2cCredential(admin, "v2-v2c-" + SUFFIX, community);
    device("a", "127.0.0.1", agentA.port(), cred);
    device("b", "127.0.0.1", agentB.port(), cred);
    device("c", "127.0.0.7", 1161, cred);
    device("d", "127.0.0.8", 1161, cred);
    device("e", "127.0.0.9", 1161, cred);
    device("f", "127.0.0.10", 1161, cred);
    for (String d : List.of("a", "b")) {
      Awaitility.await()
          .atMost(Duration.ofSeconds(120))
          .pollInterval(Duration.ofSeconds(1))
          .until(
              () -> {
                JsonNode x =
                    admin
                        .get("/api/v1/network/devices/" + ENT.get(d))
                        .json()
                        .path("data")
                        .path("device");
                return "up".equals(x.path("state").asString())
                    && x.path("interfaces_total").asInt() == 2;
              });
    }
  }

  @AfterAll
  static void stop() {
    try {
      for (FakeSnmpAgent x : new FakeSnmpAgent[] {agentA, agentB}) {
        if (x != null) {
          x.close();
        }
      }
      if (server != null) {
        server.close();
      }
    } finally {
      if (env != null) {
        env.close();
      }
    }
  }

  private static void device(String letter, String address, int port, String cred) {
    String name = "v2-" + letter + "-" + SUFFIX;
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("address", address);
    b.put("port", port);
    b.put("name", name);
    b.put("credential_id", cred);
    Map<String, Object> items = new LinkedHashMap<>();
    items.put("snmp_reachability", Map.of("enabled", true, "interval_seconds", 10));
    items.put("snmp_if_state", Map.of("enabled", true, "interval_seconds", 15));
    items.put("snmp_interfaces", Map.of("enabled", true, "interval_seconds", 15));
    items.put("snmp_topology", Map.of("enabled", false));
    b.put("items", items);
    ApiResponse r = admin.post("/api/v1/admin/network/devices", b);
    assertThat(r.status()).as(r.toString()).isEqualTo(201);
    DEVICE.put(letter, UUID.fromString(r.json().path("data").path("device_id").asString()));
    ENT.put(letter, r.json().path("data").path("entity_id").asString());
    NAME.put(letter, name);
  }

  /** A neighbour row of {@code local} naming {@code remote} (a device letter, or null). */
  private static void neighbor(
      String local, long localIf, @Nullable String remote, String chassis, String port)
      throws Exception {
    Instant now = Instant.now();
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps =
            c.prepareStatement(
                "INSERT INTO argos.ndm_neighbors (device_id, protocol, local_if_index,"
                    + " remote_chassis_id, remote_port_id, remote_sys_name, remote_mgmt_addr,"
                    + " matched_device_id, first_seen, last_seen)"
                    + " VALUES (?, 'lldp', ?, ?, ?, ?, NULL, ?, ?, ?)")) {
      ps.setObject(1, DEVICE.get(local));
      ps.setLong(2, localIf);
      ps.setString(3, chassis);
      ps.setString(4, port);
      ps.setString(5, remote == null ? "phone-" + SUFFIX : NAME.get(remote));
      ps.setObject(6, remote == null ? null : DEVICE.get(remote));
      ps.setTimestamp(7, Timestamp.from(now));
      ps.setTimestamp(8, Timestamp.from(now));
      assertThat(ps.executeUpdate()).isEqualTo(1);
    }
    server.bean(TopologyService.class).invalidate();
    server.bean(TopologyImpactService.class).invalidate();
  }

  private static String reason(ApiResponse r, String field) {
    for (JsonNode d : r.json().path("error").path("details")) {
      if (d.path("field").asString().equals(field)) {
        return d.path("reason").asString();
      }
    }
    return "(none in " + r.body() + ")";
  }

  private static String code(ApiResponse r) {
    return r.json().path("error").path("code").asString();
  }

  private static JsonNode ok(ApiResponse r, int status) {
    assertThat(r.status()).as(r.toString()).isEqualTo(status);
    return r.json().path("data");
  }

  private static String enc(String s) {
    return URLEncoder.encode(s, StandardCharsets.UTF_8);
  }

  private static Map<String, Object> link(
      String a, @Nullable Integer aIf, String b, @Nullable Integer bIf, @Nullable String text) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("a_device", a);
    if (aIf != null) {
      m.put("a_if_index", aIf);
    }
    m.put("b_device", b);
    if (bIf != null) {
      m.put("b_if_index", bIf);
    }
    if (text != null) {
      m.put("description", text);
    }
    return m;
  }

  private static @Nullable JsonNode graphLink(JsonNode g, String id) {
    for (JsonNode l : g.path("links")) {
      if (l.path("id").asString().equals(id)) {
        return l;
      }
    }
    return null;
  }

  // =============================================================================================
  // manual links
  // =============================================================================================

  @Test
  @Order(1)
  @DisplayName(
      "T-SV-518 manual links: an operator adds a link between two interfaces (201, the ends with"
          + " names and monitored interface entities, status from the interfaces, link_id of the"
          + " pair), lists it (all and per device), replaces the description with the version read"
          + " (409 on a stale version), deletes it; the graph shows it as a manual link; each write"
          + " is one TOPOLOGY_MAP_CHANGED record on target manual_link; a viewer may not write")
  void manualLinkCrud() {
    int auditBefore = AuditLog.rows(env, "TOPOLOGY_MAP_CHANGED").size();
    assertThat(viewer.post(TOPO + "/manual-links", link(ENT.get("a"), 1, ENT.get("b"), 1, null)))
        .extracting(ApiResponse::status)
        .isEqualTo(403);
    JsonNode created =
        ok(
            operator.post(
                TOPO + "/manual-links",
                link(ENT.get("a"), 1, ENT.get("b"), 1, "Patched through panel P-01")),
            201);
    manualId = created.path("id").asString();
    assertThat(created.path("a").path("device").asString()).isEqualTo(ENT.get("a"));
    assertThat(created.path("a").path("device_name").asString()).isEqualTo(NAME.get("a"));
    assertThat(created.path("a").path("interface").asString()).isEqualTo("Gi0/1");
    assertThat(created.path("a").path("if_index").asLong()).isEqualTo(1);
    assertThat(created.path("a").path("interface_entity_id").asString()).matches("[0-9]+");
    assertThat(created.path("a").path("interface_status").asString()).isEqualTo("up");
    assertThat(created.path("b").path("interface").asString()).isEqualTo("Gi0/1");
    assertThat(created.path("status").asString()).isEqualTo("ok");
    assertThat(created.path("observed").asBoolean()).isFalse();
    assertThat(created.path("version").asInt()).isEqualTo(1);
    assertThat(created.path("link_id").asString())
        .isEqualTo(TopologyGraph.linkId(ENT.get("a"), ENT.get("b")));
    assertThat(created.path("description").asString()).isEqualTo("Patched through panel P-01");

    JsonNode all = ok(operator.get(TOPO + "/manual-links"), 200);
    assertThat(all.path("links").size()).isEqualTo(1);
    assertThat(all.path("hidden_links").asInt()).isZero();
    assertThat(ok(viewer.get(TOPO + "/manual-links?device=" + ENT.get("b")), 200).path("links"))
        .as("a viewer reads them, per device")
        .hasSize(1);
    assertThat(ok(operator.get(TOPO + "/manual-links?device=" + ENT.get("c")), 200).path("links"))
        .isEmpty();

    JsonNode g = ok(admin.get(TOPO + "?include_unmanaged=true"), 200);
    JsonNode l = graphLink(g, created.path("link_id").asString());
    assertThat(l).as("the manual link is a link of the graph").isNotNull();
    assertThat(l.path("observed").asString()).isEqualTo("manual");
    assertThat(l.path("manual_links").asInt()).isEqualTo(1);
    assertThat(l.path("protocols").toString()).contains("manual");
    assertThat(l.path("members").asInt()).isEqualTo(1);
    JsonNode detail = ok(admin.get(TOPO + "/links/" + created.path("link_id").asString()), 200);
    assertThat(detail.path("members").get(0).path("observed").asString()).isEqualTo("manual");
    assertThat(detail.path("members").get(0).path("manual_link_id").asString()).isEqualTo(manualId);

    Map<String, Object> replace = link(ENT.get("a"), 1, ENT.get("b"), 1, "Panel P-02");
    replace.put("version", 1);
    JsonNode replaced = ok(operator.put(TOPO + "/manual-links/" + manualId, replace), 200);
    assertThat(replaced.path("version").asInt()).isEqualTo(2);
    assertThat(replaced.path("description").asString()).isEqualTo("Panel P-02");
    ApiResponse stale = operator.put(TOPO + "/manual-links/" + manualId, replace);
    assertThat(stale.status()).isEqualTo(409);
    assertThat(code(stale)).isEqualTo("version_conflict");

    // A second link, then deleted: the first stays for the merge test.
    JsonNode second =
        ok(
            operator.post(
                TOPO + "/manual-links", link(ENT.get("c"), null, ENT.get("d"), null, null)),
            201);
    assertThat(second.path("status").asString()).as("no interface chosen").isEqualTo("unknown");
    assertThat(second.path("a").path("interface").isNull()).isTrue();
    String secondId = second.path("id").asString();
    assertThat(operator.delete(TOPO + "/manual-links/" + secondId + "?version=2").status())
        .isEqualTo(409);
    assertThat(operator.delete(TOPO + "/manual-links/" + secondId + "?version=1").status())
        .isEqualTo(204);
    assertThat(operator.delete(TOPO + "/manual-links/" + secondId + "?version=1").status())
        .isEqualTo(404);

    List<AuditLog.Row> rows = AuditLog.rows(env, "TOPOLOGY_MAP_CHANGED");
    List<AuditLog.Row> mine = rows.subList(auditBefore, rows.size());
    assertThat(mine).as("create, replace, create, delete").hasSize(4);
    assertThat(mine).extracting(AuditLog.Row::targetType).containsOnly("manual_link");
    assertThat(mine.get(0).targetId()).isEqualTo(manualId);
    assertThat(mine.get(0).targetName()).contains(NAME.get("a")).contains(NAME.get("b"));
    assertThat(mine.get(1).before()).contains("Patched through panel P-01");
    assertThat(mine.get(1).after()).contains("Panel P-02");
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SV-519 manual link validation: the same device, an unknown device, an unknown interface,"
          + " a description over 128 characters or with control characters, a duplicate in either"
          + " direction (409 already_exists), a missing version; nothing is stored")
  void manualLinkValidation() {
    String a = ENT.get("a");
    String b = ENT.get("b");
    assertThat(reason(operator.post(TOPO + "/manual-links", link(a, 1, a, 2, null)), "b_device"))
        .isEqualTo("same_device");
    assertThat(
            reason(
                operator.post(TOPO + "/manual-links", link("987654321", 1, b, 1, null)),
                "a_device"))
        .isEqualTo("entity_not_found");
    assertThat(reason(operator.post(TOPO + "/manual-links", link("x1", 1, b, 1, null)), "a_device"))
        .isEqualTo("invalid");
    assertThat(reason(operator.post(TOPO + "/manual-links", link(a, 99, b, 1, null)), "a_if_index"))
        .isEqualTo("interface_not_found");
    assertThat(
            reason(
                operator.post(TOPO + "/manual-links", link(a, 2, b, 2, "x".repeat(129))),
                "description"))
        .isEqualTo("length");
    assertThat(
            reason(
                operator.post(TOPO + "/manual-links", link(a, 2, b, 2, "a\u0007b")), "description"))
        .isEqualTo("control_character");
    ApiResponse dup = operator.post(TOPO + "/manual-links", link(b, 1, a, 1, null));
    assertThat(dup.status()).isEqualTo(409);
    assertThat(code(dup)).isEqualTo("already_exists");
    assertThat(
            reason(
                operator.put(TOPO + "/manual-links/" + manualId, link(a, 1, b, 1, null)),
                "version"))
        .isEqualTo("required");
    assertThat(ok(operator.get(TOPO + "/manual-links"), 200).path("links")).hasSize(1);
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SV-517s an LLDP observation of the same connection wins: the manual link is observed, the"
          + " graph link is the observed one (lldp) and still counts the manual link")
  void observationWins() throws Exception {
    neighbor("a", 1, "b", "chassis-b-" + SUFFIX, "Gi0/1");
    JsonNode links = ok(operator.get(TOPO + "/manual-links"), 200).path("links");
    assertThat(links.get(0).path("observed").asBoolean()).isTrue();
    JsonNode g = ok(admin.get(TOPO + "?include_unmanaged=true"), 200);
    JsonNode l = graphLink(g, TopologyGraph.linkId(ENT.get("a"), ENT.get("b")));
    assertThat(l).isNotNull();
    assertThat(l.path("observed").asString()).isNotEqualTo("manual");
    assertThat(l.path("protocols").toString()).contains("lldp").doesNotContain("manual");
    assertThat(l.path("manual_links").asInt()).isEqualTo(1);
    assertThat(l.path("members").asInt()).as("one connection, not two").isEqualTo(1);
    JsonNode member =
        ok(admin.get(TOPO + "/links/" + l.path("id").asString()), 200).path("members").get(0);
    assertThat(member.path("observed").asString()).isNotEqualTo("manual");
    assertThat(
            member.path("manual_link_id").isNull() || member.path("manual_link_id").isMissingNode())
        .as("an observed member is not the manual link")
        .isTrue();
  }

  // =============================================================================================
  // impact
  // =============================================================================================

  @Test
  @Order(4)
  @DisplayName(
      "T-SV-520 impact: with A the core (most links), B down takes D, E and the phone behind E"
          + " (reason path), the links between them with the graph's ids; A down is its own root"
          + " (self) and takes all; a leaf takes nothing; an unknown device is 404, a missing one"
          + " 400")
  void impact() throws Exception {
    // A - B (observed above), A - C, A - F, B - D, D - E, E - phone (unmanaged).
    neighbor("a", 2, "c", "chassis-c-" + SUFFIX, "eth0");
    neighbor("a", 3, "f", "chassis-f-" + SUFFIX, "eth0");
    neighbor("b", 2, "d", "chassis-d-" + SUFFIX, "eth0");
    neighbor("d", 1, "e", "chassis-e-" + SUFFIX, "eth0");
    neighbor("e", 1, null, "phone-chassis-" + SUFFIX, "port-1");
    JsonNode r = ok(viewer.get(TOPO + "/impact?device=" + ENT.get("b")), 200);
    assertThat(r.path("device").asString()).isEqualTo(ENT.get("b"));
    assertThat(r.path("root_basis").asString()).isEqualTo("core");
    assertThat(r.path("root").path("id").asString()).isEqualTo(ENT.get("a"));
    assertThat(r.path("root").path("name").asString()).isEqualTo(NAME.get("a"));
    Map<String, JsonNode> affected = new LinkedHashMap<>();
    for (JsonNode n : r.path("affected")) {
      affected.put(n.path("id").asString(), n);
    }
    String phone = TopologyGraph.unmanagedId("phone-chassis-" + SUFFIX);
    assertThat(affected.keySet()).containsExactlyInAnyOrder(ENT.get("d"), ENT.get("e"), phone);
    assertThat(affected.get(ENT.get("d")).path("kind").asString()).isEqualTo("device");
    assertThat(affected.get(ENT.get("d")).path("reason").asString()).isEqualTo("path");
    assertThat(affected.get(phone).path("kind").asString()).isEqualTo("unmanaged");
    assertThat(r.path("affected_devices").asInt()).isEqualTo(2);
    assertThat(r.path("affected_unmanaged").asInt()).isEqualTo(1);
    assertThat(r.path("hidden_affected").asInt()).isZero();
    assertThat(r.path("truncated").asBoolean()).isFalse();
    Set<String> ids = new HashSet<>();
    r.path("links").forEach(x -> ids.add(x.asString()));
    assertThat(ids)
        .containsExactlyInAnyOrder(
            TopologyGraph.linkId(ENT.get("b"), ENT.get("d")),
            TopologyGraph.linkId(ENT.get("d"), ENT.get("e")),
            TopologyGraph.linkId(ENT.get("e"), phone));
    JsonNode g = ok(viewer.get(TOPO + "?include_unmanaged=true"), 200);
    for (String id : ids) {
      assertThat(graphLink(g, id)).as("the impact's link ids are the graph's: " + id).isNotNull();
    }

    JsonNode self = ok(viewer.get(TOPO + "/impact?device=" + ENT.get("a")), 200);
    assertThat(self.path("root_basis").asString()).isEqualTo("self");
    assertThat(self.path("affected_devices").asInt()).isEqualTo(5);
    assertThat(self.path("affected_unmanaged").asInt()).isEqualTo(1);

    JsonNode leaf = ok(viewer.get(TOPO + "/impact?device=" + ENT.get("c")), 200);
    assertThat(leaf.path("root_basis").asString()).isEqualTo("core");
    assertThat(leaf.path("affected")).isEmpty();
    assertThat(leaf.path("links")).isEmpty();

    assertThat(viewer.get(TOPO + "/impact?device=987654321").status()).isEqualTo(404);
    ApiResponse missing = viewer.get(TOPO + "/impact");
    assertThat(missing.status()).isEqualTo(400);
    assertThat(reason(missing, "device")).isEqualTo("required");
  }

  // =============================================================================================
  // annotations
  // =============================================================================================

  @Test
  @Order(5)
  @DisplayName(
      "T-SV-521 map annotations: area boxes, text notes and a sub-map node are saved with the map"
          + " and read back as written; the map drawn (GET ?map=) carries the sub-map's state from its"
          + " devices; over 50, a bad colour, an unknown map, a long note are refused; a deleted"
          + " target map shows as deleted")
  void annotations() {
    Map<String, Object> scope = new LinkedHashMap<>();
    scope.put("devices", List.of(ENT.get("b"), ENT.get("d"), ENT.get("e")));
    scope.put("include_unmanaged", false);
    Map<String, Object> target = new LinkedHashMap<>();
    target.put("name", "Access " + SUFFIX);
    target.put("scope", scope);
    JsonNode t = ok(operator.post(TOPO + "/maps", target), 201);
    String targetId = t.path("id").asString();

    Map<String, Object> area = new LinkedHashMap<>();
    area.put("id", "area-1");
    area.put("x", 0);
    area.put("y", 0);
    area.put("w", 300);
    area.put("h", 200);
    area.put("name", "DMZ <b>zone</b>");
    area.put("color", "red");
    Map<String, Object> note = new LinkedHashMap<>();
    note.put("id", "note-1");
    note.put("x", 10);
    note.put("y", 220);
    note.put("text", "Uplinks go to the second floor\nTicket 1234");
    Map<String, Object> sub = new LinkedHashMap<>();
    sub.put("id", "sub-1");
    sub.put("x", 400);
    sub.put("y", 40);
    sub.put("map_id", targetId);
    Map<String, Object> annotations = new LinkedHashMap<>();
    annotations.put("areas", List.of(area));
    annotations.put("notes", List.of(note));
    annotations.put("submaps", List.of(sub));
    annotations.put("utilization_labels", true);
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("name", "Overview " + SUFFIX);
    Map<String, Object> coreScope = new LinkedHashMap<>();
    coreScope.put("devices", List.of(ENT.get("a"), ENT.get("c")));
    body.put("scope", coreScope);
    body.put("annotations", annotations);
    JsonNode m = ok(operator.post(TOPO + "/maps", body), 201);
    String mapId = m.path("id").asString();
    JsonNode read = ok(operator.get(TOPO + "/maps/" + mapId), 200);
    JsonNode an = read.path("annotations");
    assertThat(an.path("areas").get(0).path("name").asString()).isEqualTo("DMZ <b>zone</b>");
    assertThat(an.path("areas").get(0).path("color").asString()).isEqualTo("red");
    assertThat(an.path("areas").get(0).path("w").asInt()).isEqualTo(300);
    assertThat(an.path("notes").get(0).path("text").asString())
        .isEqualTo("Uplinks go to the second floor\nTicket 1234");
    assertThat(an.path("submaps").get(0).path("map_id").asString()).isEqualTo(targetId);
    assertThat(an.path("utilization_labels").asBoolean()).isTrue();

    JsonNode ref = ok(viewer.get(TOPO + "?map=" + mapId), 200).path("map");
    assertThat(ref.path("id").asString()).isEqualTo(mapId);
    assertThat(ref.path("annotations").path("areas").get(0).path("name").asString())
        .isEqualTo("DMZ <b>zone</b>");
    JsonNode s = ref.path("submaps").get(0);
    assertThat(s.path("id").asString()).isEqualTo("sub-1");
    assertThat(s.path("name").asString()).isEqualTo("Access " + SUFFIX);
    assertThat(s.path("devices").asInt()).isEqualTo(3);
    assertThat(s.path("status").asString())
        .as("B is up, D and E never answer")
        .isIn("warning", "unknown");

    Map<String, Object> many = new LinkedHashMap<>(annotations);
    List<Map<String, Object>> areas = new ArrayList<>();
    for (int i = 0; i < 51; i++) {
      Map<String, Object> x = new LinkedHashMap<>(area);
      x.put("id", "a" + i);
      areas.add(x);
    }
    many.put("areas", areas);
    Map<String, Object> bad = new LinkedHashMap<>(body);
    bad.put("name", "Bad " + SUFFIX);
    bad.put("annotations", many);
    ApiResponse tooMany = operator.post(TOPO + "/maps", bad);
    assertThat(tooMany.status()).isEqualTo(400);
    assertThat(reason(tooMany, "annotations.areas")).isEqualTo("too_many");
    Map<String, Object> pink = new LinkedHashMap<>(area);
    pink.put("color", "pink");
    bad.put("annotations", Map.of("areas", List.of(pink)));
    assertThat(reason(operator.post(TOPO + "/maps", bad), "annotations.areas[0].color"))
        .isEqualTo("invalid");
    Map<String, Object> lost = new LinkedHashMap<>(sub);
    lost.put("map_id", UUID.randomUUID().toString());
    bad.put("annotations", Map.of("submaps", List.of(lost)));
    assertThat(reason(operator.post(TOPO + "/maps", bad), "annotations.submaps[0].map_id"))
        .isEqualTo("not_found");
    Map<String, Object> longNote = new LinkedHashMap<>(note);
    longNote.put("text", "x".repeat(257));
    bad.put("annotations", Map.of("notes", List.of(longNote)));
    assertThat(reason(operator.post(TOPO + "/maps", bad), "annotations.notes[0].text"))
        .isEqualTo("length");

    assertThat(operator.delete(TOPO + "/maps/" + targetId + "?version=1").status()).isEqualTo(204);
    assertThat(
            ok(viewer.get(TOPO + "?map=" + mapId), 200)
                .path("map")
                .path("submaps")
                .get(0)
                .path("status")
                .asString())
        .isEqualTo("deleted");
  }

  // =============================================================================================
  // facility: room batch
  // =============================================================================================

  private static Map<String, Object> createRack(
      String ref, String name, int x, int y, String facing) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("op", "create");
    m.put("target", "rack");
    m.put("ref", ref);
    m.put("name", name);
    m.put("x", x);
    m.put("y", y);
    m.put("facing", facing);
    return m;
  }

  private static Map<String, Object> createStructure(
      String kind, @Nullable String label, int x, int y, int w, int h) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("op", "create");
    m.put("target", "structure");
    m.put("kind", kind);
    if (label != null) {
      m.put("label", label);
    }
    m.put("x", x);
    m.put("y", y);
    m.put("w", w);
    m.put("h", h);
    return m;
  }

  private static Map<String, Object> update(JsonNode rack, Object... fields) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("op", "update");
    m.put("target", "rack");
    m.put("id", rack.path("id").asString());
    m.put("version", rack.path("version").asInt());
    for (int i = 0; i < fields.length; i += 2) {
      m.put((String) fields[i], fields[i + 1]);
    }
    return m;
  }

  private static ApiResponse roomBatch(
      ApiTestClient c, List<Map<String, Object>> ops, @Nullable Map<String, Object> room) {
    Map<String, Object> body = new LinkedHashMap<>();
    if (room != null) {
      body.put("room", room);
    }
    body.put("ops", ops);
    return c.post(FAC + "/rooms/" + roomId + "/batch", body);
  }

  private static JsonNode room() {
    JsonNode r = ok(operator.get(FAC + "/rooms/" + roomId), 200);
    RACKS.clear();
    for (JsonNode k : r.path("racks")) {
      RACKS.put(k.path("name").asString(), k);
    }
    return r;
  }

  @Test
  @Order(10)
  @DisplayName(
      "T-SV-522 room template in one save: 4 rows of 10 racks with alternating facing, the cold"
          + " and hot aisles, a wall, cooling and a UPS along the walls; a dry run first stores"
          + " nothing; the save creates all 46 in one transaction, answers the ids per ref and the"
          + " room as read again; one FACILITY_CHANGED record on the room with the counts")
  void roomTemplate() {
    String siteId =
        ok(operator.post(FAC + "/sites", Map.of("name", "V2 DC " + SUFFIX)), 201)
            .path("id")
            .asString();
    Map<String, Object> room = new LinkedHashMap<>();
    room.put("site_id", siteId);
    room.put("name", "Hall T");
    room.put("grid_cols", 40);
    room.put("grid_rows", 20);
    roomId = ok(operator.post(FAC + "/rooms", room), 201).path("id").asString();
    List<Map<String, Object>> ops = new ArrayList<>();
    String[] rows = {"A", "B", "C", "D"};
    for (int r = 0; r < rows.length; r++) {
      for (int i = 1; i <= 10; i++) {
        String name = rows[r] + String.format("%02d", i);
        ops.add(createRack("r-" + name, name, 1 + i, 2 + 2 * r, r % 2 == 0 ? "S" : "N"));
      }
    }
    ops.add(createStructure("aisle", "Cold aisle", 2, 3, 10, 1));
    ops.add(createStructure("aisle", "Hot aisle", 2, 5, 10, 1));
    ops.add(createStructure("aisle", "Cold aisle", 2, 7, 10, 1));
    ops.add(createStructure("wall", null, 0, 0, 40, 1));
    ops.add(createStructure("cooling", "CRAC-1", 0, 2, 1, 4));
    ops.add(createStructure("ups", "UPS-1", 39, 2, 1, 2));
    int auditBefore = AuditLog.rows(env, "FACILITY_CHANGED").size();

    Map<String, Object> dry = new LinkedHashMap<>();
    dry.put("ops", ops);
    dry.put("dry_run", true);
    JsonNode tried = ok(operator.post(FAC + "/rooms/" + roomId + "/batch", dry), 200);
    assertThat(tried.path("dry_run").asBoolean()).isTrue();
    assertThat(tried.path("counts").path("created").asInt()).isEqualTo(46);
    assertThat(tried.path("created")).isEmpty();
    assertThat(tried.path("room").isNull()).isTrue();
    assertThat(room().path("racks")).as("a dry run stores nothing").isEmpty();

    JsonNode saved = ok(roomBatch(operator, ops, null), 200);
    assertThat(saved.path("counts").path("created").asInt()).isEqualTo(46);
    assertThat(saved.path("created")).hasSize(46);
    assertThat(saved.path("created").get(0).path("ref").asString()).isEqualTo("r-A01");
    assertThat(saved.path("created").get(0).path("target").asString()).isEqualTo("rack");
    assertThat(saved.path("created").get(45).path("target").asString()).isEqualTo("structure");
    JsonNode read = room();
    assertThat(read.path("racks")).hasSize(40);
    assertThat(read.path("structures")).hasSize(6);
    assertThat(saved.path("room").path("racks")).as("the answer is the room as read").hasSize(40);
    assertThat(RACKS.get("A01").path("x").asInt()).isEqualTo(2);
    assertThat(RACKS.get("A01").path("y").asInt()).isEqualTo(2);
    assertThat(RACKS.get("A01").path("facing").asString()).isEqualTo("S");
    assertThat(RACKS.get("B10").path("facing").asString()).isEqualTo("N");
    assertThat(RACKS.get("D10").path("x").asInt()).isEqualTo(11);
    assertThat(RACKS.get("A01").path("u_height").asInt()).isEqualTo(42);
    assertThat(RACKS.get("A01").path("numbering").asString()).isEqualTo("bottom_up");
    String refA01 = saved.path("created").get(0).path("id").asString();
    assertThat(RACKS.get("A01").path("id").asString()).isEqualTo(refA01);
    List<String> kinds = new ArrayList<>();
    read.path("structures").forEach(x -> kinds.add(x.path("kind").asString()));
    assertThat(kinds).contains("wall", "aisle", "cooling", "ups");

    List<AuditLog.Row> rowsAfter = AuditLog.rows(env, "FACILITY_CHANGED");
    List<AuditLog.Row> mine = rowsAfter.subList(auditBefore, rowsAfter.size());
    assertThat(mine).as("the dry run and the save, one record each").hasSize(2);
    assertThat(mine).extracting(AuditLog.Row::targetType).containsOnly("facility_room");
    assertThat(mine.get(0).reason()).isEqualTo("batch_dry_run");
    assertThat(mine.get(1).reason()).isEqualTo("batch");
    assertThat(mine.get(1).after())
        .containsPattern("\"create_racks\":\\s?40")
        .containsPattern("\"ops\":\\s?46");
  }

  @Test
  @Order(11)
  @DisplayName(
      "T-SV-523 two sessions: what another session changed or deleted since the read makes the"
          + " whole save 409 version_conflict with one detail per stale op (version stale, id"
          + " gone, room.version stale); nothing of the stale save is stored")
  void conflict() {
    room();
    JsonNode a01 = RACKS.get("A01");
    JsonNode a02 = RACKS.get("A02");
    JsonNode a03 = RACKS.get("A03");
    JsonNode readRoom = ok(operator.get(FAC + "/rooms/" + roomId), 200);
    // The other session: notes on A01, A03 deleted, the room's notes.
    Map<String, Object> del = new LinkedHashMap<>();
    del.put("op", "delete");
    del.put("target", "rack");
    del.put("id", a03.path("id").asString());
    del.put("version", a03.path("version").asInt());
    Map<String, Object> roomPatch = new LinkedHashMap<>();
    roomPatch.put("name", "Hall T");
    roomPatch.put("grid_cols", 40);
    roomPatch.put("grid_rows", 20);
    roomPatch.put("notes", "Changed by admin");
    roomPatch.put("version", readRoom.path("version").asInt());
    ok(roomBatch(admin, List.of(update(a01, "notes", "admin was here"), del), roomPatch), 200);

    Map<String, Object> mine = new LinkedHashMap<>(roomPatch);
    mine.put("notes", "Mine");
    ApiResponse stale =
        roomBatch(
            operator,
            List.of(
                update(a01, "notes", "operator"),
                update(a03, "x", 30),
                update(a02, "notes", "fine on its own"),
                createRack("new", "Z01", 30, 10, "S")),
            mine);
    assertThat(stale.status()).isEqualTo(409);
    assertThat(code(stale)).isEqualTo("version_conflict");
    assertThat(reason(stale, "ops[0].version")).isEqualTo("stale");
    assertThat(reason(stale, "ops[1].id")).isEqualTo("gone");
    assertThat(reason(stale, "room.version")).isEqualTo("stale");
    assertThat(stale.json().path("error").path("details")).as("A02 is not stale").hasSize(3);
    JsonNode after = room();
    assertThat(RACKS).doesNotContainKey("Z01").doesNotContainKey("A03");
    assertThat(RACKS.get("A01").path("notes").asString()).isEqualTo("admin was here");
    assertThat(RACKS.get("A02").path("version").asInt()).isEqualTo(a02.path("version").asInt());
    assertThat(after.path("notes").asString()).isEqualTo("Changed by admin");
  }

  @Test
  @Order(12)
  @DisplayName(
      "T-SV-524 the final layout counts, not the order of the ops: two racks swap places and"
          + " names in one save (an update keeps what it does not carry); an overlap, a cell"
          + " outside the grid, a taken name (case ignored), a reserved name, a rack lower than"
          + " its items and a grid that would cut an object are refused on the op or the room")
  void finalLayout() {
    room();
    JsonNode a01 = RACKS.get("A01");
    JsonNode a02 = RACKS.get("A02");
    ok(roomBatch(operator, List.of(update(a01, "x", 3), update(a02, "x", 2)), null), 200);
    room();
    assertThat(RACKS.get("A01").path("x").asInt()).isEqualTo(3);
    assertThat(RACKS.get("A02").path("x").asInt()).isEqualTo(2);
    assertThat(RACKS.get("A01").path("notes").asString())
        .as("kept: the update carried x only")
        .isEqualTo("admin was here");
    assertThat(RACKS.get("A01").path("facing").asString()).isEqualTo("S");
    a01 = RACKS.get("A01");
    a02 = RACKS.get("A02");
    ok(
        roomBatch(operator, List.of(update(a01, "name", "A02"), update(a02, "name", "A01")), null),
        200);
    room();
    assertThat(RACKS.get("A01").path("id").asString()).isEqualTo(a02.path("id").asString());
    assertThat(RACKS.get("A02").path("id").asString()).isEqualTo(a01.path("id").asString());

    ApiResponse over = roomBatch(operator, List.of(createRack("o", "Z01", 2, 2, "S")), null);
    assertThat(over.status()).isEqualTo(400);
    assertThat(reason(over, "ops[0].x")).isEqualTo("overlap");
    Map<String, Object> wide = createRack("w", "Z01", 39, 10, "S");
    wide.put("w", 2);
    assertThat(reason(roomBatch(operator, List.of(wide), null), "ops[0].x"))
        .isEqualTo("outside_grid");
    assertThat(
            reason(
                roomBatch(operator, List.of(createRack("t", "a05", 30, 10, "S")), null),
                "ops[0].name"))
        .isEqualTo("taken");
    assertThat(
            reason(
                roomBatch(operator, List.of(createRack("t", "~Z", 30, 10, "S")), null),
                "ops[0].name"))
        .isEqualTo("invalid");
    Map<String, Object> shrink = new LinkedHashMap<>();
    JsonNode current = ok(operator.get(FAC + "/rooms/" + roomId), 200);
    shrink.put("name", "Hall T");
    shrink.put("grid_cols", 20);
    shrink.put("grid_rows", 20);
    shrink.put("version", current.path("version").asInt());
    assertThat(reason(roomBatch(operator, List.of(), shrink), "room.grid_cols"))
        .as("the UPS and the wall reach column 39")
        .isEqualTo("outside_grid");

    // A rack lower than an item it holds.
    JsonNode a04 = RACKS.get("A04");
    Map<String, Object> item = new LinkedHashMap<>();
    item.put("rack_id", a04.path("id").asString());
    item.put("u_start", 40);
    item.put("u_size", 1);
    item.put("face", "front");
    item.put("label", "Top switch");
    ok(operator.post(FAC + "/items", item), 201);
    assertThat(
            reason(
                roomBatch(operator, List.of(update(a04, "u_height", 30)), null), "ops[0].u_height"))
        .isEqualTo("outside_rack");
    // Nothing of the refused saves is stored.
    room();
    assertThat(RACKS).doesNotContainKey("Z01").doesNotContainKey("~Z");
    assertThat(RACKS.get("A04").path("u_height").asInt()).isEqualTo(42);
  }

  @Test
  @Order(13)
  @DisplayName(
      "T-SV-528 the wall kind and large structures: a wall by the single write, a 60 x 40"
          + " structure over a whole 60 x 40 room in a batch; wider than the grid limits is"
          + " out_of_range")
  void wallAndLargeStructures() {
    Map<String, Object> wall = new LinkedHashMap<>();
    wall.put("room_id", roomId);
    wall.put("kind", "wall");
    wall.put("x", 0);
    wall.put("y", 19);
    wall.put("w", 40);
    wall.put("h", 1);
    JsonNode w = ok(operator.post(FAC + "/structures", wall), 201);
    assertThat(w.path("kind").asString()).isEqualTo("wall");
    String siteId = ok(operator.get(FAC + "/rooms/" + roomId), 200).path("site_id").asString();
    Map<String, Object> big = new LinkedHashMap<>();
    big.put("site_id", siteId);
    big.put("name", "Hall W");
    big.put("grid_cols", 60);
    big.put("grid_rows", 40);
    String bigRoom = ok(operator.post(FAC + "/rooms", big), 201).path("id").asString();
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("ops", List.of(createStructure("other", "Raised floor", 0, 0, 61, 40)));
    ApiResponse tooWide = operator.post(FAC + "/rooms/" + bigRoom + "/batch", body);
    assertThat(reason(tooWide, "ops[0].w")).isEqualTo("out_of_range");
    body.put("ops", List.of(createStructure("other", "Raised floor", 0, 0, 60, 40)));
    JsonNode saved = ok(operator.post(FAC + "/rooms/" + bigRoom + "/batch", body), 200);
    JsonNode s = saved.path("room").path("structures").get(0);
    assertThat(s.path("w").asInt()).isEqualTo(60);
    assertThat(s.path("h").asInt()).isEqualTo(40);
  }

  // =============================================================================================
  // facility: rack batch, unplaced, search
  // =============================================================================================

  private static Map<String, Object> createItem(
      String ref,
      int start,
      int size,
      String face,
      @Nullable String entity,
      @Nullable String label) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("op", "create");
    m.put("ref", ref);
    m.put("u_start", start);
    m.put("u_size", size);
    m.put("face", face);
    if (entity != null) {
      m.put("entity_id", entity);
    }
    if (label != null) {
      m.put("label", label);
    }
    return m;
  }

  private static ApiResponse rackBatch(String rackId, List<Map<String, Object>> ops) {
    return operator.post(FAC + "/racks/" + rackId + "/batch", Map.of("ops", ops));
  }

  @Test
  @Order(20)
  @DisplayName(
      "T-SV-525 rack batch: devices by entity and a patch panel by label in one save, moved and"
          + " unmounted with the version read; an overlap on the same face (a full item takes"
          + " both), outside the rack, an unknown entity, more than 200 ops and a stale version"
          + " are refused and store nothing; one FACILITY_CHANGED record on the rack")
  void rackBatchSave() {
    EntityRegistry registry = server.bean(EntityRegistry.class);
    for (int i = 0; i < 3; i++) {
      String name = "v2-host-" + SUFFIX + "-" + i;
      long id =
          registry.upsert(
              new EntityUpsert(EntityKind.HOST, name, name, null, Map.of(), EntitySources.AGENT));
      HOSTS.add(EntityIds.format(id));
    }
    room();
    String rackId = RACKS.get("B01").path("id").asString();
    int auditBefore = AuditLog.rows(env, "FACILITY_CHANGED").size();
    Map<String, Object> panel = createItem("pp", 10, 1, "rear", null, "PP-01 " + SUFFIX);
    panel.put("kind", "patch_panel");
    JsonNode saved =
        ok(
            rackBatch(
                rackId,
                List.of(
                    createItem("h0", 1, 2, "front", HOSTS.get(0), null),
                    createItem("h1", 3, 1, "full", HOSTS.get(1), null),
                    panel)),
            200);
    assertThat(saved.path("created")).hasSize(3);
    assertThat(saved.path("created").get(2).path("target").asString()).isEqualTo("item");
    JsonNode items = saved.path("rack").path("items");
    assertThat(items).hasSize(3);
    Map<String, JsonNode> byRef = new HashMap<>();
    for (JsonNode c : saved.path("created")) {
      for (JsonNode i : items) {
        if (i.path("id").asString().equals(c.path("id").asString())) {
          byRef.put(c.path("ref").asString(), i);
        }
      }
    }
    assertThat(byRef.get("h0").path("kind").asString()).isEqualTo("device");
    assertThat(byRef.get("pp").path("kind").asString()).isEqualTo("patch_panel");

    ApiResponse over = rackBatch(rackId, List.of(createItem("x", 3, 1, "rear", null, "Blank")));
    assertThat(reason(over, "ops[0].u_start")).as("h1 is full depth").isEqualTo("overlap");
    assertThat(
            reason(
                rackBatch(rackId, List.of(createItem("x", 42, 2, "front", null, "X"))),
                "ops[0].u_start"))
        .isEqualTo("outside_rack");
    assertThat(
            reason(
                rackBatch(rackId, List.of(createItem("x", 20, 1, "front", "987654321", null))),
                "ops[0].entity_id"))
        .isEqualTo("entity_not_found");
    List<Map<String, Object>> tooMany = new ArrayList<>();
    for (int i = 0; i < 201; i++) {
      tooMany.add(createItem("b" + i, 20, 1, "front", null, "Blank"));
    }
    ApiResponse limit = rackBatch(rackId, tooMany);
    assertThat(limit.status()).isEqualTo(400);
    assertThat(code(limit)).isEqualTo("limit_exceeded");

    // Move h0 up and unmount h1 into a labelled spare, in one save.
    Map<String, Object> move = new LinkedHashMap<>();
    move.put("op", "update");
    move.put("id", byRef.get("h0").path("id").asString());
    move.put("version", byRef.get("h0").path("version").asInt());
    move.put("u_start", 5);
    Map<String, Object> spare = new LinkedHashMap<>();
    spare.put("op", "update");
    spare.put("id", byRef.get("h1").path("id").asString());
    spare.put("version", byRef.get("h1").path("version").asInt());
    spare.put("entity_id", "");
    spare.put("label", "Spare");
    JsonNode moved = ok(rackBatch(rackId, List.of(move, spare)), 200);
    for (JsonNode i : moved.path("rack").path("items")) {
      if (i.path("id").asString().equals(byRef.get("h0").path("id").asString())) {
        assertThat(i.path("u_start").asInt()).isEqualTo(5);
        assertThat(i.path("u_size").asInt()).as("kept").isEqualTo(2);
        assertThat(i.path("entity").path("id").asString()).isEqualTo(HOSTS.get(0));
      }
      if (i.path("id").asString().equals(byRef.get("h1").path("id").asString())) {
        assertThat(i.path("entity").isMissingNode() || i.path("entity").isNull()).isTrue();
        assertThat(i.path("label").asString()).isEqualTo("Spare");
      }
    }
    ApiResponse stale = rackBatch(rackId, List.of(move));
    assertThat(stale.status()).isEqualTo(409);
    assertThat(reason(stale, "ops[0].version")).isEqualTo("stale");

    List<AuditLog.Row> rows = AuditLog.rows(env, "FACILITY_CHANGED");
    List<AuditLog.Row> mine = rows.subList(auditBefore, rows.size());
    assertThat(mine).as("two saves; refused saves write nothing").hasSize(2);
    assertThat(mine).extracting(AuditLog.Row::targetType).containsOnly("facility_rack");
    assertThat(mine.get(0).after()).containsPattern("\"create_items\":\\s?3");
  }

  @Test
  @Order(21)
  @DisplayName(
      "T-SV-526 unplaced entities: the visible mountable entities not in any rack, filtered by"
          + " kind and text, by name, 200 a page with a cursor that continues exactly; a bad kind"
          + " or cursor is refused")
  void unplaced() {
    EntityRegistry registry = server.bean(EntityRegistry.class);
    String prefix = "v2-unpl-" + SUFFIX + "-";
    for (int i = 0; i < 205; i++) {
      String name = prefix + String.format("%03d", i);
      registry.upsert(
          new EntityUpsert(EntityKind.HOST, name, name, null, Map.of(), EntitySources.AGENT));
    }
    ApiResponse first = operator.get(FAC + "/unplaced?kind=host&q=" + enc(prefix));
    JsonNode page1 = ok(first, 200);
    assertThat(page1).hasSize(200);
    assertThat(page1.get(0).path("entity").path("name").asString()).isEqualTo(prefix + "000");
    assertThat(page1.get(0).path("entity").path("kind").asString()).isEqualTo("host");
    String cursor = first.json().path("meta").path("next_cursor").asString();
    assertThat(cursor).isNotBlank();
    assertThat(first.json().path("meta").path("truncated").asBoolean()).isTrue();
    ApiResponse second =
        operator.get(FAC + "/unplaced?kind=host&q=" + enc(prefix) + "&cursor=" + enc(cursor));
    JsonNode page2 = ok(second, 200);
    assertThat(page2).hasSize(5);
    assertThat(page2.get(0).path("entity").path("name").asString()).isEqualTo(prefix + "200");
    assertThat(
            second.json().path("meta").path("next_cursor").isMissingNode()
                || second.json().path("meta").path("next_cursor").isNull())
        .isTrue();
    // Mounted entities are not unplaced.
    JsonNode mounted = ok(operator.get(FAC + "/unplaced?q=" + enc("v2-host-" + SUFFIX)), 200);
    List<String> ids = new ArrayList<>();
    mounted.forEach(x -> ids.add(x.path("entity").path("id").asString()));
    assertThat(ids).doesNotContain(HOSTS.get(0)).contains(HOSTS.get(2));
    assertThat(ok(operator.get(FAC + "/unplaced?kind=database&q=" + enc(prefix)), 200)).isEmpty();
    assertThat(reason(operator.get(FAC + "/unplaced?kind=rack"), "kind")).isEqualTo("invalid");
    ApiResponse bad = operator.get(FAC + "/unplaced?kind=host&q=" + enc(prefix) + "&cursor=x");
    assertThat(bad.status()).isEqualTo(400);
    assertThat(code(bad)).isEqualTo("filter_invalid");
  }

  @Test
  @Order(22)
  @DisplayName(
      "T-SV-527 facility search: a mounted entity by name finds its rack and U, an item label and"
          + " a rack name are found too; q is required and at most 64 characters")
  void search() {
    room();
    String rackId = RACKS.get("B01").path("id").asString();
    JsonNode hits = ok(operator.get(FAC + "/search?q=" + enc("v2-host-" + SUFFIX + "-0")), 200);
    assertThat(hits).isNotEmpty();
    JsonNode h = hits.get(0);
    assertThat(h.path("match").asString()).isEqualTo("entity");
    assertThat(h.path("entity").path("id").asString()).isEqualTo(HOSTS.get(0));
    assertThat(h.path("rack_id").asString()).isEqualTo(rackId);
    assertThat(h.path("rack").asString()).isEqualTo("B01");
    assertThat(h.path("room_id").asString()).isEqualTo(roomId);
    assertThat(h.path("u_start").asInt()).isEqualTo(5);
    assertThat(h.path("u_size").asInt()).isEqualTo(2);

    JsonNode label = ok(operator.get(FAC + "/search?q=" + enc("PP-01 " + SUFFIX)), 200);
    assertThat(label).hasSize(1);
    assertThat(label.get(0).path("match").asString()).isEqualTo("label");
    assertThat(label.get(0).path("u_start").asInt()).isEqualTo(10);
    assertThat(label.get(0).path("face").asString()).isEqualTo("rear");

    JsonNode racks = ok(operator.get(FAC + "/search?q=D10"), 200);
    boolean found = false;
    for (JsonNode x : racks) {
      if (x.path("match").asString().equals("rack")
          && x.path("room_id").asString().equals(roomId)) {
        found = true;
        assertThat(x.path("rack").asString()).isEqualTo("D10");
      }
    }
    assertThat(found).isTrue();
    assertThat(reason(operator.get(FAC + "/search"), "q")).isEqualTo("required");
    assertThat(reason(operator.get(FAC + "/search?q=" + "x".repeat(65)), "q")).isEqualTo("length");
  }
}
