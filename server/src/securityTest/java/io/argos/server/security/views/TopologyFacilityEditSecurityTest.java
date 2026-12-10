/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.security.views;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.api.network.TopologyImpactService;
import io.argos.server.api.network.TopologyService;
import io.argos.server.auth.Role;
import io.argos.server.entity.EntitySync;
import io.argos.server.ndm.topology.TopologyGraph;
import io.argos.server.security.SecuritySuiteAccess;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.AuditLog;
import io.argos.server.testing.auth.TestUsers;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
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
 * T-SEC-136a~e and T-SEC-135 (impact, unplaced, search): the topology and facility editing APIs of
 * docs/26 sections 3.3, 3.4 and 4 (ADR-0011 C-327, C-328) with real login sessions on a real
 * server. Manual links, map annotations and the room and rack batches are written by operators and
 * administrators only, with the server's limits, one audit record per write and none for a refused
 * one; operator text comes back as written; an entity the user may not see answers like an unknown
 * one. The impact of a device, the unplaced entities and the facility search follow the device
 * visibility (SEC-135): hidden nodes are counted only, never named. Seven loopback devices that
 * never answer SNMP (two of another team, one of them named with a sentinel); neighbour rows
 * written as the topology item would write them; nothing leaves 127.0.0.0/8.
 */
@Tag("req:SEC-136")
@Tag("req:SEC-135")
@Tag("req:C-327")
@Tag("req:C-328")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class TopologyFacilityEditSecurityTest {

  private static final String ADMIN_NET = "/api/v1/admin/network";
  private static final String TOPO = "/api/v1/network/topology";
  private static final String FAC = "/api/v1/facility";
  private static final SecureRandom RANDOM = new SecureRandom();
  private static final String SUFFIX = secret("").substring(0, 8);

  /** Seeded into the devices of team two; must never reach the operator of team one. */
  private static final String SENTINEL = "editSentinel" + SUFFIX;

  private static final String XSS = "<img src=x onerror=alert(1)>\"'&";

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ApiTestClient admin;
  private static ApiTestClient one;
  private static ApiTestClient viewer;
  private static TestUsers.TestUser oneUser;

  private static final List<String> TEAMS = new ArrayList<>();
  private static final Map<String, String> DEVICE = new HashMap<>();
  private static final Map<String, String> ENT = new HashMap<>();
  private static String credential;
  private static String siteId;
  private static String roomId;
  private static String rackId;
  private static String hiddenItem;
  private static final List<String> MAPS = new ArrayList<>();

  private static String secret(String prefix) {
    byte[] b = new byte[12];
    RANDOM.nextBytes(b);
    return prefix + HexFormat.of().formatHex(b);
  }

  @BeforeAll
  static void start() throws Exception {
    env = SecuritySuiteAccess.environment();
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("argos.ratelimit.login-per-ip-per-minute", "100000");
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    p.put("argos.testing.ndm-allow-loopback", "true");
    server = ArgosTestServer.start(env, p);
    TestUsers users = new TestUsers(env);
    TestUsers.TestUser adminUser = users.create(Role.ADMIN, o -> o.mustChangePassword(false));
    oneUser = users.create(Role.OPERATOR, o -> o.mustChangePassword(false));
    TestUsers.TestUser viewerUser = users.create(Role.VIEWER, o -> o.mustChangePassword(false));
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps =
            c.prepareStatement("UPDATE argos.users SET app_scope = 'listed' WHERE id = ?")) {
      ps.setObject(1, oneUser.id());
      assertThat(ps.executeUpdate()).isEqualTo(1);
    }
    admin = session(adminUser);
    String teamOne = team("edit-one-" + SUFFIX, oneUser);
    String teamTwo = team("edit-two-" + SUFFIX, null);
    server.bean(EntitySync.class).refreshContext();
    one = session(oneUser);
    viewer = session(viewerUser);

    Map<String, Object> cred = new LinkedHashMap<>();
    cred.put("name", "edit-sec-" + SUFFIX);
    cred.put("version", "v2c");
    cred.put("community", secret("comm-"));
    cred.put("scope", List.of("127.0.0.0/8"));
    ApiResponse c = admin.post(ADMIN_NET + "/credentials", cred);
    assertThat(c.status()).as(c.toString()).isEqualTo(201);
    credential = c.json().path("data").path("id").asString();
    // The core c with three leaves, then the hidden x behind it with y (visible) and z (hidden).
    device("c", "127.0.0.81", "edit-c-" + SUFFIX, teamOne);
    device("a1", "127.0.0.82", "edit-a1-" + SUFFIX, teamOne);
    device("a2", "127.0.0.83", "edit-a2-" + SUFFIX, teamOne);
    device("a3", "127.0.0.84", "edit-a3-" + SUFFIX, teamOne);
    device("x", "127.0.0.85", "sw-x-" + SENTINEL, teamTwo);
    device("y", "127.0.0.86", "edit-y-" + SUFFIX, teamOne);
    device("z", "127.0.0.87", "sw-z-" + SENTINEL, teamTwo);
    neighbor("c", 1, "a1", "chassis-a1");
    neighbor("c", 2, "a2", "chassis-a2");
    neighbor("c", 3, "a3", "chassis-a3");
    neighbor("c", 4, "x", "chassis-" + SENTINEL + "-x");
    neighbor("x", 1, "y", "chassis-y");
    neighbor("x", 2, "z", "chassis-" + SENTINEL + "-z");
    neighbor("z", 1, null, "phone-" + SENTINEL);
    server.bean(TopologyService.class).invalidate();
    server.bean(TopologyImpactService.class).invalidate();

    siteId = created(admin.post(FAC + "/sites", Map.of("name", "Edit Sec " + SUFFIX)));
    roomId =
        created(
            admin.post(
                FAC + "/rooms",
                Map.of("site_id", siteId, "name", "Room E", "grid_cols", 10, "grid_rows", 10)));
    rackId =
        created(
            admin.post(FAC + "/racks", Map.of("room_id", roomId, "name", "E1", "x", 0, "y", 0)));
    created(admin.post(FAC + "/items", item(10, ENT.get("c"), null)));
    hiddenItem = created(admin.post(FAC + "/items", item(12, ENT.get("x"), "label-" + SENTINEL)));
  }

  @AfterAll
  static void stop() {
    try {
      if (admin != null) {
        for (String m : MAPS) {
          JsonNode d = admin.get(TOPO + "/maps/" + m).json().path("data");
          if (d.has("version")) {
            admin.delete(TOPO + "/maps/" + m + "?version=" + d.path("version").asInt());
          }
        }
        if (siteId != null) {
          for (JsonNode s : admin.get(FAC + "/sites").json().path("data")) {
            if (s.path("id").asString().equals(siteId)) {
              admin.delete(FAC + "/sites/" + siteId + "?version=" + s.path("version").asInt());
            }
          }
        }
        for (String d : DEVICE.values()) {
          admin.delete(ADMIN_NET + "/devices/" + d);
        }
        if (credential != null) {
          admin.delete(ADMIN_NET + "/credentials/" + credential);
        }
        for (String t : TEAMS) {
          admin.delete("/api/v1/admin/teams/" + t);
        }
      }
    } finally {
      if (server != null) {
        server.close();
      }
    }
  }

  private static ApiTestClient session(TestUsers.TestUser u) {
    ApiTestClient c = server.client().newBrowser();
    ApiResponse r = c.login(u.username(), u.password());
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    return c;
  }

  private static String team(String name, TestUsers.@Nullable TestUser member) {
    ApiResponse created = admin.post("/api/v1/admin/teams", Map.of("name", name));
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    String id = created.json().path("data").path("team").path("id").asString();
    TEAMS.add(id);
    if (member != null) {
      ApiResponse members =
          admin.put(
              "/api/v1/admin/teams/" + id + "/members",
              Map.of("user_ids", List.of(member.id().toString())));
      assertThat(members.status()).as(members.toString()).isEqualTo(200);
    }
    return id;
  }

  private static void device(String key, String address, String name, String team) {
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("address", address);
    b.put("port", 1161);
    b.put("name", name);
    b.put("credential_id", credential);
    b.put("teams", List.of(team));
    b.put("items", Map.of("snmp_topology", Map.of("enabled", false)));
    ApiResponse r = admin.post(ADMIN_NET + "/devices", b);
    assertThat(r.status()).as(r.toString()).isEqualTo(201);
    DEVICE.put(key, r.json().path("data").path("device_id").asString());
    ENT.put(key, r.json().path("data").path("entity_id").asString());
  }

  private static void neighbor(String local, long localIf, @Nullable String remote, String chassis)
      throws Exception {
    Instant now = Instant.now();
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps =
            c.prepareStatement(
                "INSERT INTO argos.ndm_neighbors (device_id, protocol, local_if_index,"
                    + " remote_chassis_id, remote_port_id, remote_sys_name, matched_device_id,"
                    + " first_seen, last_seen) VALUES (?, 'lldp', ?, ?, 'eth0', ?, ?, ?, ?)")) {
      ps.setObject(1, UUID.fromString(DEVICE.get(local)));
      ps.setLong(2, localIf);
      ps.setString(3, chassis);
      ps.setString(4, remote == null ? "phone-" + SENTINEL : "sys-" + remote);
      ps.setObject(5, remote == null ? null : UUID.fromString(DEVICE.get(remote)));
      ps.setTimestamp(6, Timestamp.from(now));
      ps.setTimestamp(7, Timestamp.from(now));
      assertThat(ps.executeUpdate()).isEqualTo(1);
    }
  }

  private static Map<String, Object> item(int u, String entity, @Nullable String label) {
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("rack_id", rackId);
    b.put("u_start", u);
    b.put("face", "front");
    b.put("entity_id", entity);
    if (label != null) {
      b.put("label", label);
    }
    return b;
  }

  private static String created(ApiResponse r) {
    assertThat(r.status()).as(r.toString()).isEqualTo(201);
    return r.json().path("data").path("id").asString();
  }

  private static @Nullable String detail(ApiResponse r, String field) {
    for (JsonNode d : r.json().path("error").path("details")) {
      if (field.equals(d.path("field").asString(""))) {
        return d.path("reason").asString();
      }
    }
    return null;
  }

  /** The error of a response without its request id: code, message and details. */
  private static String error(ApiResponse r) {
    JsonNode e = r.json().path("error");
    return r.status() + " " + e.path("code") + " " + e.path("message") + " " + e.path("details");
  }

  private static Map<String, Object> link(String a, String b, @Nullable String text) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("a_device", a);
    m.put("b_device", b);
    if (text != null) {
      m.put("description", text);
    }
    return m;
  }

  private static Map<String, Object> rackOp(String op, Object... fields) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("op", op);
    for (int i = 0; i < fields.length; i += 2) {
      m.put((String) fields[i], fields[i + 1]);
    }
    return m;
  }

  private static int audits(String action) {
    return AuditLog.rows(env, action).size();
  }

  // =============================================================================================
  // SEC-136
  // =============================================================================================

  @Test
  @Order(1)
  @DisplayName(
      "T-SEC-136a roles: a viewer reads manual links, the impact, unplaced entities and the search"
          + " and gets 403 on every manual link, annotation and batch write; refused writes leave"
          + " no audit row")
  void viewerRefused() {
    int topo = audits("TOPOLOGY_MAP_CHANGED");
    int fac = audits("FACILITY_CHANGED");
    assertThat(viewer.get(TOPO + "/manual-links").status()).isEqualTo(200);
    assertThat(viewer.get(TOPO + "/impact?device=" + ENT.get("c")).status()).isEqualTo(200);
    assertThat(viewer.get(FAC + "/unplaced").status()).isEqualTo(200);
    assertThat(viewer.get(FAC + "/search?q=edit").status()).isEqualTo(200);
    String some = UUID.randomUUID().toString();
    Map<String, Object> annotated = new LinkedHashMap<>();
    annotated.put("name", "Viewer map " + SUFFIX);
    annotated.put("scope", Map.of("devices", List.of(ENT.get("c"))));
    annotated.put(
        "annotations",
        Map.of("notes", List.of(Map.of("id", "n1", "x", 0, "y", 0, "text", "note"))));
    List<ApiResponse> writes =
        List.of(
            viewer.post(TOPO + "/manual-links", link(ENT.get("c"), ENT.get("a1"), null)),
            viewer.put(TOPO + "/manual-links/" + some, link(ENT.get("c"), ENT.get("a1"), null)),
            viewer.delete(TOPO + "/manual-links/" + some + "?version=1"),
            viewer.post(TOPO + "/maps", annotated),
            viewer.post(
                FAC + "/rooms/" + roomId + "/batch",
                Map.of("ops", List.of(Map.of("op", "create", "target", "rack", "name", "V1")))),
            viewer.post(
                FAC + "/racks/" + rackId + "/batch",
                Map.of("ops", List.of(rackOp("create", "u_start", 1, "label", "V")))));
    for (ApiResponse w : writes) {
      assertThat(w.status()).as(w.toString()).isEqualTo(403);
    }
    assertThat(audits("TOPOLOGY_MAP_CHANGED")).isEqualTo(topo);
    assertThat(audits("FACILITY_CHANGED")).isEqualTo(fac);
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SEC-136b limits by the server: 501 room ops, 201 rack ops and 51 annotations of a kind"
          + " are limit_exceeded; a refused write leaves no audit row")
  void limits() {
    int fac = audits("FACILITY_CHANGED");
    int topo = audits("TOPOLOGY_MAP_CHANGED");
    List<Map<String, Object>> roomOps = new ArrayList<>();
    for (int i = 0; i < 501; i++) {
      roomOps.add(Map.of("op", "create", "target", "structure", "kind", "other", "x", 0, "y", 0));
    }
    ApiResponse room = one.post(FAC + "/rooms/" + roomId + "/batch", Map.of("ops", roomOps));
    assertThat(room.status()).isEqualTo(400);
    assertThat(room.json().path("error").path("code").asString()).isEqualTo("limit_exceeded");
    assertThat(detail(room, "ops")).isEqualTo("too_many");
    List<Map<String, Object>> rackOps = new ArrayList<>();
    for (int i = 0; i < 201; i++) {
      rackOps.add(rackOp("create", "u_start", 1, "face", "front", "label", "B"));
    }
    ApiResponse rack = one.post(FAC + "/racks/" + rackId + "/batch", Map.of("ops", rackOps));
    assertThat(rack.status()).isEqualTo(400);
    assertThat(detail(rack, "ops")).isEqualTo("too_many");
    List<Map<String, Object>> notes = new ArrayList<>();
    for (int i = 0; i < 51; i++) {
      notes.add(Map.of("id", "n" + i, "x", 0, "y", 0, "text", "note"));
    }
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("name", "Limits " + SUFFIX);
    map.put("scope", Map.of("devices", List.of(ENT.get("c"))));
    map.put("annotations", Map.of("notes", notes));
    ApiResponse many = one.post(TOPO + "/maps", map);
    assertThat(many.status()).isEqualTo(400);
    assertThat(detail(many, "annotations.notes")).isEqualTo("too_many");
    assertThat(audits("FACILITY_CHANGED")).isEqualTo(fac);
    assertThat(audits("TOPOLOGY_MAP_CHANGED")).isEqualTo(topo);
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SEC-136c every write is audited with the operator as actor: a manual link created,"
          + " replaced and deleted (target manual_link, before and after), a map with annotations,"
          + " one room batch and one rack batch (FACILITY_CHANGED with the counts)")
  void audited() {
    int topo = audits("TOPOLOGY_MAP_CHANGED");
    int fac = audits("FACILITY_CHANGED");
    ApiResponse l = one.post(TOPO + "/manual-links", link(ENT.get("a1"), ENT.get("a2"), "first"));
    assertThat(l.status()).as(l.toString()).isEqualTo(201);
    String id = l.json().path("data").path("id").asString();
    Map<String, Object> replace = link(ENT.get("a1"), ENT.get("a2"), "second");
    replace.put("version", 1);
    assertThat(one.put(TOPO + "/manual-links/" + id, replace).status()).isEqualTo(200);
    assertThat(one.delete(TOPO + "/manual-links/" + id + "?version=2").status()).isEqualTo(204);
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("name", "Audited " + SUFFIX);
    map.put("scope", Map.of("devices", List.of(ENT.get("c"))));
    map.put(
        "annotations",
        Map.of(
            "areas",
            List.of(
                Map.of(
                    "id", "a1", "x", 0, "y", 0, "w", 10, "h", 10, "name", "Z", "color", "blue"))));
    MAPS.add(created(one.post(TOPO + "/maps", map)));
    assertThat(
            one.post(
                    FAC + "/rooms/" + roomId + "/batch",
                    Map.of(
                        "ops",
                        List.of(
                            Map.of(
                                "op",
                                "create",
                                "target",
                                "structure",
                                "kind",
                                "wall",
                                "x",
                                9,
                                "y",
                                9,
                                "w",
                                1,
                                "h",
                                1))))
                .status())
        .isEqualTo(200);
    assertThat(
            one.post(
                    FAC + "/racks/" + rackId + "/batch",
                    Map.of(
                        "ops",
                        List.of(rackOp("create", "u_start", 1, "face", "rear", "label", "PP"))))
                .status())
        .isEqualTo(200);

    List<AuditLog.Row> t = AuditLog.rows(env, "TOPOLOGY_MAP_CHANGED");
    List<AuditLog.Row> topoRows = t.subList(topo, t.size());
    assertThat(topoRows).hasSize(4);
    assertThat(topoRows).extracting(AuditLog.Row::actorId).containsOnly(oneUser.id().toString());
    assertThat(topoRows.subList(0, 3))
        .extracting(AuditLog.Row::targetType)
        .containsOnly("manual_link");
    assertThat(topoRows.get(1).before()).contains("first");
    assertThat(topoRows.get(1).after()).contains("second");
    assertThat(topoRows.get(2).after()).isNull();
    assertThat(topoRows.get(3).targetType()).isEqualTo("topology_map");
    assertThat(topoRows.get(3).after()).contains("areas");
    List<AuditLog.Row> f = AuditLog.rows(env, "FACILITY_CHANGED");
    List<AuditLog.Row> facRows = f.subList(fac, f.size());
    assertThat(facRows).as("one record per batch").hasSize(2);
    assertThat(facRows).extracting(AuditLog.Row::actorId).containsOnly(oneUser.id().toString());
    assertThat(facRows.get(0).targetType()).isEqualTo("facility_room");
    assertThat(facRows.get(0).after()).contains("create_structures");
    assertThat(facRows.get(1).targetType()).isEqualTo("facility_rack");
    assertThat(facRows.get(1).after()).contains("create_items");
  }

  @Test
  @Order(4)
  @DisplayName(
      "T-SEC-136d hidden entities: a manual link to a device the operator may not see, mounting"
          + " it in a batch and changing or deleting its item answer exactly like an unknown id"
          + " (entity_not_found, gone); links with a hidden end are counted only; the hidden item"
          + " still takes its U; the sentinel never comes back")
  void hiddenEntities() {
    String unknown = "987654321987";
    ApiResponse hiddenLink =
        one.post(TOPO + "/manual-links", link(ENT.get("c"), ENT.get("x"), null));
    ApiResponse unknownLink = one.post(TOPO + "/manual-links", link(ENT.get("c"), unknown, null));
    assertThat(detail(hiddenLink, "b_device")).isEqualTo("entity_not_found");
    assertThat(error(hiddenLink)).isEqualTo(error(unknownLink));

    ApiResponse mountHidden =
        one.post(
            FAC + "/racks/" + rackId + "/batch",
            Map.of(
                "ops",
                List.of(
                    rackOp("create", "u_start", 20, "face", "front", "entity_id", ENT.get("x")))));
    ApiResponse mountUnknown =
        one.post(
            FAC + "/racks/" + rackId + "/batch",
            Map.of(
                "ops",
                List.of(rackOp("create", "u_start", 20, "face", "front", "entity_id", unknown))));
    assertThat(detail(mountHidden, "ops[0].entity_id")).isEqualTo("entity_not_found");
    assertThat(error(mountHidden)).isEqualTo(error(mountUnknown));

    for (String op : List.of("update", "delete")) {
      ApiResponse hidden =
          one.post(
              FAC + "/racks/" + rackId + "/batch",
              Map.of("ops", List.of(rackOp(op, "id", hiddenItem, "version", 1, "label", "mine"))));
      ApiResponse gone =
          one.post(
              FAC + "/racks/" + rackId + "/batch",
              Map.of(
                  "ops",
                  List.of(
                      rackOp(
                          op, "id", UUID.randomUUID().toString(), "version", 1, "label", "mine"))));
      assertThat(detail(hidden, "ops[0].id")).as(op).isEqualTo("gone");
      assertThat(error(hidden)).as(op).isEqualTo(error(gone));
    }
    ApiResponse over =
        one.post(
            FAC + "/racks/" + rackId + "/batch",
            Map.of(
                "ops", List.of(rackOp("create", "u_start", 12, "face", "front", "label", "Mine"))));
    assertThat(detail(over, "ops[0].u_start"))
        .as("the hidden block takes U12")
        .isEqualTo("overlap");

    // The administrator links c to the hidden x.
    ApiResponse adminLink =
        admin.post(TOPO + "/manual-links", link(ENT.get("c"), ENT.get("x"), SENTINEL));
    assertThat(adminLink.status()).as(adminLink.toString()).isEqualTo(201);
    ApiResponse mine = one.get(TOPO + "/manual-links");
    assertThat(mine.status()).isEqualTo(200);
    assertThat(mine.json().path("data").path("hidden_links").asInt()).isGreaterThanOrEqualTo(1);
    assertThat(mine.body()).doesNotContain(SENTINEL).doesNotContain(ENT.get("x"));
    assertThat(one.get(TOPO + "/manual-links?device=" + ENT.get("x")).status()).isEqualTo(404);
    ApiResponse rack = one.get(FAC + "/racks/" + rackId);
    assertThat(rack.body()).doesNotContain(SENTINEL);
    assertThat(
            admin
                .delete(
                    TOPO
                        + "/manual-links/"
                        + adminLink.json().path("data").path("id").asString()
                        + "?version=1")
                .status())
        .isEqualTo(204);
  }

  @Test
  @Order(5)
  @DisplayName(
      "T-SEC-136e operator text is data: a manual link description, an area name and a note with"
          + " markup come back byte for byte; control characters are refused")
  void textIsData() {
    ApiResponse l = one.post(TOPO + "/manual-links", link(ENT.get("a2"), ENT.get("a3"), XSS));
    assertThat(l.status()).as(l.toString()).isEqualTo(201);
    assertThat(l.json().path("data").path("description").asString()).isEqualTo(XSS);
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("name", "Text " + SUFFIX);
    map.put("scope", Map.of("devices", List.of(ENT.get("c"))));
    map.put(
        "annotations",
        Map.of(
            "areas",
            List.of(
                Map.of("id", "a1", "x", 0, "y", 0, "w", 10, "h", 10, "name", XSS, "color", "gray")),
            "notes",
            List.of(Map.of("id", "n1", "x", 0, "y", 20, "text", XSS + "\n" + XSS))));
    String id = created(one.post(TOPO + "/maps", map));
    MAPS.add(id);
    JsonNode an = one.get(TOPO + "/maps/" + id).json().path("data").path("annotations");
    assertThat(an.path("areas").get(0).path("name").asString()).isEqualTo(XSS);
    assertThat(an.path("notes").get(0).path("text").asString()).isEqualTo(XSS + "\n" + XSS);
    ApiResponse control =
        one.post(TOPO + "/manual-links", link(ENT.get("a1"), ENT.get("a3"), "a\u001bb"));
    assertThat(detail(control, "description")).isEqualTo("control_character");
    assertThat(
            one.delete(
                    TOPO
                        + "/manual-links/"
                        + l.json().path("data").path("id").asString()
                        + "?version=1")
                .status())
        .isEqualTo(204);
  }

  // =============================================================================================
  // SEC-135: impact, unplaced, search
  // =============================================================================================

  @Test
  @Order(10)
  @DisplayName(
      "T-SEC-135i impact: the operator of team one sees the visible affected devices and the links"
          + " between them; the hidden devices and the unmanaged neighbour only they report are"
          + " counted in hidden_affected, never named; a hidden device's impact is 404 like an"
          + " unknown one; the administrator sees all")
  void impactVisibility() {
    ApiResponse r = one.get(TOPO + "/impact?device=" + ENT.get("c"));
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    JsonNode d = r.json().path("data");
    assertThat(d.path("root_basis").asString()).isEqualTo("self");
    Set<String> ids = new HashSet<>();
    d.path("affected").forEach(n -> ids.add(n.path("id").asString()));
    assertThat(ids)
        .containsExactlyInAnyOrder(ENT.get("a1"), ENT.get("a2"), ENT.get("a3"), ENT.get("y"));
    assertThat(d.path("affected_devices").asInt()).isEqualTo(4);
    assertThat(d.path("affected_unmanaged").asInt()).isZero();
    assertThat(d.path("hidden_affected").asInt()).as("x, z and the phone z reports").isEqualTo(3);
    Set<String> links = new HashSet<>();
    d.path("links").forEach(n -> links.add(n.asString()));
    assertThat(links)
        .containsExactlyInAnyOrder(
            TopologyGraph.linkId(ENT.get("c"), ENT.get("a1")),
            TopologyGraph.linkId(ENT.get("c"), ENT.get("a2")),
            TopologyGraph.linkId(ENT.get("c"), ENT.get("a3")));
    assertThat(r.body())
        .doesNotContain(SENTINEL)
        .doesNotContain(ENT.get("x"))
        .doesNotContain(ENT.get("z"));

    ApiResponse hidden = one.get(TOPO + "/impact?device=" + ENT.get("x"));
    ApiResponse unknown = one.get(TOPO + "/impact?device=987654321987");
    assertThat(hidden.status()).isEqualTo(404);
    assertThat(error(hidden)).isEqualTo(error(unknown));

    JsonNode all = admin.get(TOPO + "/impact?device=" + ENT.get("x")).json().path("data");
    Set<String> adminIds = new HashSet<>();
    all.path("affected").forEach(n -> adminIds.add(n.path("id").asString()));
    assertThat(adminIds)
        .contains(ENT.get("y"), ENT.get("z"), TopologyGraph.unmanagedId("phone-" + SENTINEL));
    assertThat(all.path("hidden_affected").asInt()).isZero();
  }

  @Test
  @Order(11)
  @DisplayName(
      "T-SEC-135u unplaced entities: the operator of team one gets the visible unmounted devices,"
          + " never one of team two; the administrator gets both")
  void unplacedVisibility() {
    ApiResponse mine = one.get(FAC + "/unplaced?kind=network_device");
    assertThat(mine.status()).as(mine.toString()).isEqualTo(200);
    Set<String> ids = new HashSet<>();
    mine.json().path("data").forEach(n -> ids.add(n.path("entity").path("id").asString()));
    assertThat(ids)
        .contains(ENT.get("a1"), ENT.get("y"))
        .doesNotContain(ENT.get("z"), ENT.get("c"));
    assertThat(mine.body()).doesNotContain(SENTINEL);
    ApiResponse all = admin.get(FAC + "/unplaced?kind=network_device&q=" + enc(SENTINEL));
    Set<String> adminIds = new HashSet<>();
    all.json().path("data").forEach(n -> adminIds.add(n.path("entity").path("id").asString()));
    assertThat(adminIds).as("x is mounted, z is not").containsExactly(ENT.get("z"));
  }

  @Test
  @Order(12)
  @DisplayName(
      "T-SEC-135s facility search: the hidden device's name and its item's label find nothing for"
          + " the operator of team one (as an unknown text); the administrator finds both")
  void searchVisibility() {
    ApiResponse mine = one.get(FAC + "/search?q=" + enc(SENTINEL));
    assertThat(mine.status()).as(mine.toString()).isEqualTo(200);
    assertThat(mine.json().path("data")).isEmpty();
    assertThat(mine.body()).doesNotContain(SENTINEL);
    ApiResponse visible = one.get(FAC + "/search?q=" + enc("edit-c-" + SUFFIX));
    assertThat(visible.json().path("data")).hasSize(1);
    assertThat(visible.json().path("data").get(0).path("u_start").asInt()).isEqualTo(10);
    JsonNode all = admin.get(FAC + "/search?q=" + enc(SENTINEL)).json().path("data");
    Set<String> matches = new HashSet<>();
    all.forEach(n -> matches.add(n.path("match").asString()));
    assertThat(matches).contains("entity", "label");
  }

  // =============================================================================================
  // SEC-136: the manual link limit
  // =============================================================================================

  @Test
  @Order(20)
  @DisplayName(
      "T-SEC-136f the 5,000 manual links limit is the server's: with 5,000 stored the next create"
          + " is limit_exceeded manual_links too_many and leaves no audit row")
  void manualLinkLimit() throws Exception {
    String marker = "bulk-" + SUFFIX;
    int stored;
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement count =
            c.prepareStatement("SELECT count(*) FROM argos.topology_manual_links");
        ResultSet rs = count.executeQuery()) {
      rs.next();
      stored = rs.getInt(1);
    }
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps =
            c.prepareStatement(
                "INSERT INTO argos.topology_manual_links (id, a_device_id, b_device_id,"
                    + " description) VALUES (?, ?, ?, ?)")) {
      for (int i = stored; i < 5000; i++) {
        ps.setObject(1, UUID.randomUUID());
        ps.setObject(2, UUID.fromString(DEVICE.get("a1")));
        ps.setObject(3, UUID.fromString(DEVICE.get("a2")));
        ps.setString(4, marker);
        ps.addBatch();
      }
      ps.executeBatch();
    }
    try {
      int topo = audits("TOPOLOGY_MAP_CHANGED");
      ApiResponse r = one.post(TOPO + "/manual-links", link(ENT.get("a1"), ENT.get("a3"), null));
      assertThat(r.status()).as(r.toString()).isEqualTo(400);
      assertThat(r.json().path("error").path("code").asString()).isEqualTo("limit_exceeded");
      assertThat(detail(r, "manual_links")).isEqualTo("too_many");
      assertThat(audits("TOPOLOGY_MAP_CHANGED")).isEqualTo(topo);
    } finally {
      try (Connection c = env.connect(PgAccount.APP);
          PreparedStatement ps =
              c.prepareStatement("DELETE FROM argos.topology_manual_links WHERE description = ?")) {
        ps.setString(1, marker);
        ps.executeUpdate();
      }
    }
  }

  private static String enc(String s) {
    return URLEncoder.encode(s, StandardCharsets.UTF_8);
  }
}
