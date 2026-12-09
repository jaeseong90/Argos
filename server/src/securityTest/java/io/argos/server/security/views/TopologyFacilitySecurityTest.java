/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.security.views;

import static org.assertj.core.api.Assertions.assertThat;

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
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
 * T-SEC-131~133: the security of the topology and facility views (docs/25 section 6, SEC-131 to
 * SEC-133, ADR-0011 C-322) with real login sessions on a real server. Two operators of listed
 * applications are members of two teams; each team has one network device (loopback addresses
 * nobody answers; nothing leaves 127.0.0.0/8) and the two devices are LLDP neighbours mounted in
 * the same rack. Each operator sees their own device and only the existence of the other: no name,
 * address, label, notes, status or figures, on the map, the rack, the status grid, the locate and
 * link answers and in the CSV import. Viewers may read and not write; every write is audited.
 */
@Tag("req:SEC-131")
@Tag("req:SEC-132")
@Tag("req:SEC-133")
@Tag("req:C-322")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class TopologyFacilitySecurityTest {

  private static final String ADMIN_NET = "/api/v1/admin/network";
  private static final String TOPO = "/api/v1/network/topology";
  private static final String FAC = "/api/v1/facility";
  private static final SecureRandom RANDOM = new SecureRandom();
  private static final String SUFFIX = secret("").substring(0, 8);

  /** Seeded into everything of device two; must never reach the operator of team one. */
  private static final String SENTINEL = "hidSentinel" + SUFFIX;

  private static final String XSS = "<img src=x onerror=alert(1)>\"'&";

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ApiTestClient admin;
  private static ApiTestClient one;
  private static ApiTestClient two;
  private static ApiTestClient viewer;
  private static TestUsers.TestUser oneUser;

  private static final List<String> TEAMS = new ArrayList<>();
  private static final List<String> DEVICES = new ArrayList<>();
  private static String credential;
  private static String dev1;
  private static String dev2;
  private static String ent1;
  private static String ent2;
  private static String name2;
  private static String siteId;
  private static String roomId;
  private static String rackId;
  private static String hiddenItem;
  private static String mapId;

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
    TestUsers.TestUser twoUser = users.create(Role.OPERATOR, o -> o.mustChangePassword(false));
    TestUsers.TestUser viewerUser = users.create(Role.VIEWER, o -> o.mustChangePassword(false));
    for (TestUsers.TestUser u : List.of(oneUser, twoUser)) {
      try (Connection c = env.connect(PgAccount.APP);
          PreparedStatement ps =
              c.prepareStatement("UPDATE argos.users SET app_scope = 'listed' WHERE id = ?")) {
        ps.setObject(1, u.id());
        assertThat(ps.executeUpdate()).isEqualTo(1);
      }
    }
    admin = session(adminUser);
    String teamOne = team("views-one-" + SUFFIX, oneUser);
    String teamTwo = team("views-two-" + SUFFIX, twoUser);
    server.bean(EntitySync.class).refreshContext();
    one = session(oneUser);
    two = session(twoUser);
    viewer = session(viewerUser);

    Map<String, Object> cred = new LinkedHashMap<>();
    cred.put("name", "views-sec-" + SUFFIX);
    cred.put("version", "v2c");
    cred.put("community", secret("comm-"));
    cred.put("scope", List.of("127.0.0.0/8"));
    ApiResponse c = admin.post(ADMIN_NET + "/credentials", cred);
    assertThat(c.status()).as(c.toString()).isEqualTo(201);
    credential = c.json().path("data").path("id").asString();
    name2 = "sw-" + SENTINEL;
    JsonNode d1 = device("127.0.0.71", "sw-views-one-" + SUFFIX, teamOne);
    JsonNode d2 = device("127.0.0.72", name2, teamTwo);
    dev1 = d1.path("device_id").asString();
    dev2 = d2.path("device_id").asString();
    ent1 = d1.path("entity_id").asString();
    ent2 = d2.path("entity_id").asString();
    Instant now = Instant.now();
    neighbor(dev1, 1, "chassis-" + SENTINEL, "Gi0/1", name2, UUID.fromString(dev2), now);
    neighbor(dev2, 1, "chassis-one", "Gi0/1", "sw-views-one", UUID.fromString(dev1), now);
    neighbor(dev1, 2, "00:11:22:33:44:55", "port 1", XSS, null, now);

    // The admin builds the rack: device one at U10, device two at U12 with label and notes.
    siteId = created(admin.post(FAC + "/sites", Map.of("name", "Views Sec " + SUFFIX)));
    roomId =
        created(
            admin.post(
                FAC + "/rooms",
                Map.of("site_id", siteId, "name", "Room 1", "grid_cols", 10, "grid_rows", 10)));
    rackId =
        created(
            admin.post(FAC + "/racks", Map.of("room_id", roomId, "name", "R1", "x", 0, "y", 0)));
    created(admin.post(FAC + "/items", item(10, ent1, null, null)));
    hiddenItem =
        created(
            admin.post(FAC + "/items", item(12, ent2, "label-" + SENTINEL, "notes-" + SENTINEL)));
  }

  @AfterAll
  static void stop() {
    try {
      if (admin != null) {
        if (mapId != null) {
          admin.delete(TOPO + "/maps/" + mapId + "?version=2");
        }
        if (siteId != null) {
          JsonNode sites = admin.get(FAC + "/sites").json().path("data");
          for (JsonNode s : sites) {
            if (s.path("id").asString().equals(siteId)) {
              admin.delete(FAC + "/sites/" + siteId + "?version=" + s.path("version").asInt());
            }
          }
        }
        for (String d : DEVICES) {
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

  private static String team(String name, TestUsers.TestUser member) {
    ApiResponse created = admin.post("/api/v1/admin/teams", Map.of("name", name));
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    String id = created.json().path("data").path("team").path("id").asString();
    TEAMS.add(id);
    ApiResponse members =
        admin.put(
            "/api/v1/admin/teams/" + id + "/members",
            Map.of("user_ids", List.of(member.id().toString())));
    assertThat(members.status()).as(members.toString()).isEqualTo(200);
    return id;
  }

  private static JsonNode device(String address, String name, String team) {
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("address", address);
    b.put("port", 1161);
    b.put("name", name);
    b.put("credential_id", credential);
    b.put("teams", List.of(team));
    b.put("items", Map.of("snmp_topology", Map.of("enabled", false)));
    ApiResponse r = admin.post(ADMIN_NET + "/devices", b);
    assertThat(r.status()).as(r.toString()).isEqualTo(201);
    DEVICES.add(r.json().path("data").path("device_id").asString());
    return r.json().path("data");
  }

  private static void neighbor(
      String device,
      long localIf,
      String chassis,
      String port,
      String sysName,
      UUID matched,
      Instant at)
      throws Exception {
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps =
            c.prepareStatement(
                "INSERT INTO argos.ndm_neighbors (device_id, protocol, local_if_index,"
                    + " remote_chassis_id, remote_port_id, remote_sys_name, matched_device_id,"
                    + " first_seen, last_seen) VALUES (?, 'lldp', ?, ?, ?, ?, ?, ?, ?)")) {
      ps.setObject(1, UUID.fromString(device));
      ps.setLong(2, localIf);
      ps.setString(3, chassis);
      ps.setString(4, port);
      ps.setString(5, sysName);
      ps.setObject(6, matched);
      ps.setTimestamp(7, java.sql.Timestamp.from(at));
      ps.setTimestamp(8, java.sql.Timestamp.from(at));
      assertThat(ps.executeUpdate()).isEqualTo(1);
    }
  }

  private static Map<String, Object> item(int u, String entity, String label, String notes) {
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("rack_id", rackId);
    b.put("u_start", u);
    b.put("face", "front");
    if (entity != null) {
      b.put("entity_id", entity);
    }
    if (label != null) {
      b.put("label", label);
    }
    if (notes != null) {
      b.put("notes", notes);
    }
    return b;
  }

  private static String created(ApiResponse r) {
    assertThat(r.status()).as(r.toString()).isEqualTo(201);
    return r.json().path("data").path("id").asString();
  }

  private static String detail(ApiResponse r, String field) {
    for (JsonNode d : r.json().path("error").path("details")) {
      if (field.equals(d.path("field").asString(""))) {
        return d.path("reason").asString();
      }
    }
    return null;
  }

  // =============================================================================================
  // SEC-131
  // =============================================================================================

  @Test
  @Order(1)
  @DisplayName(
      "T-SEC-131a collected and typed names are data: an LLDP system name and a site, room, rack"
          + " and label with markup come back byte for byte as JSON strings, never as markup, and"
          + " the OpenAPI marks every such field x-argos-untrusted")
  void untrustedText() throws Exception {
    server.bean(TopologyService.class).invalidate();
    ApiResponse g = admin.get(TOPO + "?device=" + ent1 + "&include_unmanaged=true");
    assertThat(g.status()).isEqualTo(200);
    assertThat(g.header("Content-Type").orElse("")).startsWith("application/json");
    String phone = TopologyGraph.unmanagedId("00:11:22:33:44:55");
    String name = null;
    for (JsonNode n : g.json().path("data").path("nodes")) {
      if (n.path("id").asString().equals(phone)) {
        name = n.path("name").asString();
      }
    }
    assertThat(name).isEqualTo(XSS);
    ApiResponse site = admin.post(FAC + "/sites", Map.of("name", XSS + SUFFIX));
    String id = created(site);
    assertThat(site.json().path("data").path("name").asString()).isEqualTo(XSS + SUFFIX);
    assertThat(site.body()).doesNotContain("&lt;").doesNotContain("&amp;");
    assertThat(admin.delete(FAC + "/sites/" + id + "?version=1").status()).isEqualTo(204);

    Path spec = Path.of("..", "docs", "api", "openapi.yaml");
    if (!Files.exists(spec)) {
      spec = Path.of("docs", "api", "openapi.yaml");
    }
    String yaml = Files.readString(spec);
    for (String schema :
        List.of(
            "TopologyNode",
            "TopologyLinkEnd",
            "TopologyLinkEndDetail",
            "TopologyMapSummary",
            "FacilitySite",
            "FacilityRoom",
            "FacilityRack",
            "FacilityRackItem",
            "FacilityEntity",
            "FacilityLocation",
            "StatusGridTile")) {
      String block = block(yaml, schema);
      assertThat(block).as(schema).contains("x-argos-untrusted: true");
    }
  }

  /** The text of one component schema of the committed spec. */
  private static String block(String yaml, String schema) {
    int start = yaml.indexOf("\n    " + schema + ":\n");
    assertThat(start).as(schema + " in the spec").isPositive();
    int end = yaml.indexOf("\n    ", start + schema.length() + 7);
    while (end > 0 && yaml.charAt(end + 5) == ' ') {
      end = yaml.indexOf("\n    ", end + 1);
    }
    return yaml.substring(start, end < 0 ? yaml.length() : end);
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SEC-131b control characters are refused in every typed name, label and note (line breaks"
          + " allowed in notes and descriptions only)")
  void controlCharacters() {
    ApiResponse site = admin.post(FAC + "/sites", Map.of("name", "a\u0000b"));
    assertThat(site.status()).isEqualTo(400);
    assertThat(detail(site, "name")).isEqualTo("control_character");
    ApiResponse label = admin.post(FAC + "/items", item(30, null, "x\u001b[31m", null));
    assertThat(detail(label, "label")).isEqualTo("control_character");
    ApiResponse notes = admin.post(FAC + "/items", item(30, null, "ok", "line\nbreak\u0007"));
    assertThat(detail(notes, "notes")).isEqualTo("control_character");
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("name", "map\u0001");
    ApiResponse m = admin.post(TOPO + "/maps", map);
    assertThat(m.status()).isEqualTo(400);
    assertThat(detail(m, "name")).isEqualTo("control_character");
  }

  // =============================================================================================
  // SEC-132
  // =============================================================================================

  @Test
  @Order(10)
  @DisplayName(
      "T-SEC-132a the map: each operator sees their own device, the other is left out and only"
          + " counted in hidden_devices, the link between them is not drawn and its detail answers"
          + " 404; a saved map that names both devices hides the other device the same way, in its"
          + " graph, detail and list, and a replace by the operator keeps it")
  void mapVisibility() {
    server.bean(TopologyService.class).invalidate();
    // Scoped to the two devices: other classes of this suite share the database.
    String both = "?device=" + ent1 + "&device=" + ent2;
    ApiResponse g = one.get(TOPO + both + "&include_unmanaged=true");
    assertThat(g.status()).isEqualTo(200);
    JsonNode data = g.json().path("data");
    List<String> nodes = new ArrayList<>();
    for (JsonNode n : data.path("nodes")) {
      if (n.path("kind").asString().equals("device")) {
        nodes.add(n.path("id").asString());
      }
    }
    assertThat(nodes).containsExactly(ent1);
    assertThat(data.path("hidden_devices").asInt()).isEqualTo(1);
    assertThat(g.body()).doesNotContain(SENTINEL).doesNotContain(ent2);
    String link = TopologyGraph.linkId(ent1, ent2);
    assertThat(one.get(TOPO + "/links/" + link).status()).isEqualTo(404);
    assertThat(admin.get(TOPO + "/links/" + link).status()).isEqualTo(200);
    JsonNode adminGraph = admin.get(TOPO + both).json().path("data");
    assertThat(adminGraph.path("hidden_devices").asInt()).isZero();
    assertThat(adminGraph.toString()).contains(ent2);

    Map<String, Object> body = new LinkedHashMap<>();
    body.put("name", "Both " + SUFFIX);
    body.put("scope", Map.of("devices", List.of(ent1, ent2)));
    body.put("layout_mode", "manual");
    body.put("layout", Map.of(ent1, List.of(10, 10), ent2, List.of(50, 50)));
    ApiResponse saved = admin.post(TOPO + "/maps", body);
    mapId = created(saved);
    ApiResponse mine = one.get(TOPO + "?map=" + mapId);
    assertThat(mine.status()).isEqualTo(200);
    assertThat(mine.json().path("data").path("hidden_devices").asInt()).isEqualTo(1);
    assertThat(mine.json().path("data").path("map").path("layout").has(ent2))
        .as("the layout of a hidden device is not given out")
        .isFalse();
    assertThat(mine.body()).doesNotContain(SENTINEL).doesNotContain(ent2);
    ApiResponse theirs = two.get(TOPO + "?map=" + mapId);
    assertThat(theirs.json().path("data").path("hidden_devices").asInt()).isEqualTo(1);
    assertThat(theirs.body()).doesNotContain(ent1);

    // The saved map itself: the hidden device is left out of its scope and layout and counted.
    ApiResponse detail = one.get(TOPO + "/maps/" + mapId);
    assertThat(detail.status()).isEqualTo(200);
    JsonNode d = detail.json().path("data");
    assertThat(d.path("scope").path("devices").toString()).isEqualTo("[\"" + ent1 + "\"]");
    assertThat(d.path("layout").has(ent1)).isTrue();
    assertThat(d.path("hidden_devices").asInt()).isEqualTo(1);
    assertThat(detail.body()).doesNotContain(ent2);
    ApiResponse list = one.get(TOPO + "/maps");
    assertThat(list.body()).contains(mapId).doesNotContain(ent2);
    // A replace by the operator keeps what they cannot see.
    Map<String, Object> replace = new LinkedHashMap<>(body);
    replace.put("scope", Map.of("devices", List.of(ent1)));
    replace.put("layout", Map.of(ent1, List.of(20, 20)));
    replace.put("version", d.path("version").asInt());
    ApiResponse replaced = one.put(TOPO + "/maps/" + mapId, replace);
    assertThat(replaced.status()).as(replaced.toString()).isEqualTo(200);
    assertThat(replaced.body()).doesNotContain(ent2);
    JsonNode stored = admin.get(TOPO + "/maps/" + mapId).json().path("data");
    assertThat(stored.path("hidden_devices").asInt()).isZero();
    assertThat(stored.path("scope").path("devices").toString()).contains(ent1).contains(ent2);
    assertThat(stored.path("layout").path(ent1).toString()).isEqualTo("[20,20]");
    assertThat(stored.path("layout").path(ent2).toString()).isEqualTo("[50,50]");
  }

  @Test
  @Order(11)
  @DisplayName(
      "T-SEC-132b the rack: the other team's device is a hidden block (no entity, label, notes,"
          + " status or figures) counted as hidden and left out of the status; it cannot be read"
          + " through locate, changed or deleted (404 as unknown), nor mounted (entity_not_found)")
  void rackVisibility() {
    ApiResponse r = one.get(FAC + "/racks/" + rackId);
    assertThat(r.status()).isEqualTo(200);
    assertThat(r.body()).doesNotContain(SENTINEL).doesNotContain(ent2);
    JsonNode hidden = null;
    for (JsonNode i : r.json().path("data").path("items")) {
      if (i.path("id").asString().equals(hiddenItem)) {
        hidden = i;
      }
    }
    assertThat(hidden).isNotNull();
    assertThat(hidden.path("target").asString()).isEqualTo("hidden");
    for (String f : List.of("entity", "label", "notes", "status", "metrics")) {
      assertThat(hidden.path(f).isNull() || hidden.path(f).isMissingNode()).as(f).isTrue();
    }
    assertThat(hidden.path("u_start").asInt()).isEqualTo(12);
    assertThat(r.json().path("data").path("counts").path("hidden").asInt()).isEqualTo(1);
    JsonNode adminRack = admin.get(FAC + "/racks/" + rackId).json().path("data");
    assertThat(adminRack.toString()).contains("label-" + SENTINEL);
    assertThat(adminRack.path("counts").path("hidden").asInt()).isZero();
    assertThat(one.get(FAC + "/rooms/" + roomId).body()).doesNotContain(SENTINEL);
    assertThat(one.get(FAC + "/sites").body()).doesNotContain(SENTINEL);

    assertThat(one.get(FAC + "/locate?entity=" + ent2).status()).isEqualTo(404);
    assertThat(one.get(FAC + "/locate?entity=" + ent1).status()).isEqualTo(200);
    Map<String, Object> change = item(12, null, "mine now", null);
    change.remove("rack_id");
    change.put("version", 1);
    assertThat(one.put(FAC + "/items/" + hiddenItem, change).status()).isEqualTo(404);
    assertThat(one.delete(FAC + "/items/" + hiddenItem + "?version=1").status()).isEqualTo(404);
    ApiResponse mount = one.post(FAC + "/items", item(20, ent2, null, null));
    assertThat(mount.status()).isEqualTo(400);
    assertThat(detail(mount, "entity_id")).isEqualTo("entity_not_found");
    ApiResponse unknown = one.post(FAC + "/items", item(20, "123456789", null, null));
    assertThat(detail(unknown, "entity_id"))
        .as("the same answer as an entity that does not exist")
        .isEqualTo("entity_not_found");
  }

  @Test
  @Order(12)
  @DisplayName(
      "T-SEC-132c the CSV import and the status grid: a hidden device answers entity_not_found by"
          + " name and by id, the slot of a hidden item is not taken over, the grid counts only"
          + " visible devices")
  void importAndGrid() {
    String csv =
        "site,room,rack,u_start,face,entity,label\n"
            + "Views Sec "
            + SUFFIX
            + ",Room 1,R1,30,front,"
            + name2
            + ",\n"
            + "Views Sec "
            + SUFFIX
            + ",Room 1,R1,31,front,"
            + ent2
            + ",\n"
            + "Views Sec "
            + SUFFIX
            + ",Room 1,R1,32,front,no-such-device,\n"
            + "Views Sec "
            + SUFFIX
            + ",Room 1,R1,12,front,,take over\n";
    ApiResponse r = one.post(FAC + "/import", Map.of("csv", csv, "dry_run", true));
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    List<String> reasons = new ArrayList<>();
    for (JsonNode row : r.json().path("data").path("results")) {
      reasons.add(row.path("reason").asString());
    }
    assertThat(reasons)
        .containsExactly("entity_not_found", "entity_not_found", "entity_not_found", "hidden_item");
    assertThat(r.body()).doesNotContain(SENTINEL);
    JsonNode grid = one.get("/api/v1/status-grid?kind=network_device").json().path("data");
    assertThat(grid.path("total").asInt()).isEqualTo(1);
    assertThat(grid.path("tiles").get(0).path("entity_id").asString()).isEqualTo(ent1);
    assertThat(grid.toString()).doesNotContain(SENTINEL);
  }

  // =============================================================================================
  // SEC-133
  // =============================================================================================

  @Test
  @Order(20)
  @DisplayName(
      "T-SEC-133a roles: a viewer reads the map, sites, racks and the status grid and gets 403 on"
          + " every write (maps, sites, rooms, racks, structures, items, import)")
  void viewerCannotWrite() {
    assertThat(viewer.get(TOPO).status()).isEqualTo(200);
    assertThat(viewer.get(TOPO + "/maps").status()).isEqualTo(200);
    assertThat(viewer.get(FAC + "/sites").status()).isEqualTo(200);
    assertThat(viewer.get("/api/v1/status-grid?kind=host").status()).isEqualTo(200);
    Map<String, Object> any = Map.of("name", "x");
    String id = UUID.randomUUID().toString();
    List<ApiResponse> writes =
        List.of(
            viewer.post(TOPO + "/maps", any),
            viewer.put(TOPO + "/maps/" + id, any),
            viewer.delete(TOPO + "/maps/" + id + "?version=1"),
            viewer.post(FAC + "/sites", any),
            viewer.put(FAC + "/sites/" + siteId, any),
            viewer.delete(FAC + "/sites/" + siteId + "?version=1"),
            viewer.post(FAC + "/rooms", any),
            viewer.put(FAC + "/rooms/" + roomId, any),
            viewer.delete(FAC + "/rooms/" + roomId + "?version=1"),
            viewer.post(FAC + "/racks", any),
            viewer.put(FAC + "/racks/" + rackId, any),
            viewer.delete(FAC + "/racks/" + rackId + "?version=1"),
            viewer.post(FAC + "/structures", any),
            viewer.put(FAC + "/structures/" + id, any),
            viewer.delete(FAC + "/structures/" + id + "?version=1"),
            viewer.post(FAC + "/items", any),
            viewer.put(FAC + "/items/" + hiddenItem, any),
            viewer.delete(FAC + "/items/" + hiddenItem + "?version=1"),
            viewer.post(FAC + "/import", Map.of("csv", "site\n", "dry_run", true)));
    for (ApiResponse w : writes) {
      assertThat(w.status()).as(w.toString()).isEqualTo(403);
    }
    assertThat(admin.get(FAC + "/racks/" + rackId).json().path("data").path("items").size())
        .as("nothing changed")
        .isEqualTo(2);
  }

  @Test
  @Order(21)
  @DisplayName(
      "T-SEC-133b audit: every write names its actor, target and changed fields"
          + " (TOPOLOGY_MAP_CHANGED, FACILITY_CHANGED per object kind, FACILITY_IMPORTED with its"
          + " counts), and a refused write leaves no row")
  void audited() {
    String actor = oneUser.id().toString();
    int maps = AuditLog.rows(env, "TOPOLOGY_MAP_CHANGED").size();
    int changes = AuditLog.rows(env, "FACILITY_CHANGED").size();
    int imports = AuditLog.rows(env, "FACILITY_IMPORTED").size();
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("name", "Audit " + SUFFIX);
    String map = created(one.post(TOPO + "/maps", m));
    Map<String, Object> structure = new LinkedHashMap<>();
    structure.put("room_id", roomId);
    structure.put("kind", "ups");
    structure.put("x", 5);
    structure.put("y", 5);
    structure.put("w", 1);
    structure.put("h", 1);
    String s = created(one.post(FAC + "/structures", structure));
    structure.put("label", "UPS 1");
    structure.put("version", 1);
    assertThat(one.put(FAC + "/structures/" + s, structure).status()).isEqualTo(200);
    assertThat(one.delete(FAC + "/structures/" + s + "?version=2").status()).isEqualTo(204);
    assertThat(
            one.post(
                    FAC + "/import",
                    Map.of(
                        "csv",
                        "site,room,rack,u_start,face,label\nA,B,C,1,front,x\n",
                        "dry_run",
                        true))
                .status())
        .isEqualTo(200);
    assertThat(one.post(FAC + "/sites", Map.of("name", "")).status()).isEqualTo(400);
    assertThat(one.delete(TOPO + "/maps/" + map + "?version=1").status()).isEqualTo(204);

    List<AuditLog.Row> mapRows = AuditLog.rows(env, "TOPOLOGY_MAP_CHANGED");
    assertThat(mapRows.size() - maps).isEqualTo(2);
    for (AuditLog.Row row : mapRows.subList(maps, mapRows.size())) {
      assertThat(row.actorId()).isEqualTo(actor);
      assertThat(row.targetType()).isEqualTo("topology_map");
      assertThat(row.targetId()).isEqualTo(map);
      assertThat(row.requestId()).isNotBlank();
    }
    List<AuditLog.Row> rows = AuditLog.rows(env, "FACILITY_CHANGED");
    assertThat(rows.size() - changes)
        .as("create, update, delete; the refused site none")
        .isEqualTo(3);
    List<AuditLog.Row> mine = rows.subList(changes, rows.size());
    assertThat(mine)
        .extracting(AuditLog.Row::reason)
        .containsExactly("created", "updated", "deleted");
    assertThat(mine)
        .allSatisfy(row -> assertThat(row.targetType()).isEqualTo("facility_structure"));
    assertThat(mine).allSatisfy(row -> assertThat(row.actorId()).isEqualTo(actor));
    AuditLog.Row update = mine.get(1);
    assertThat(update.after()).contains("\"label\"").doesNotContain("\"kind\"");
    assertThat(update.after()).contains("UPS 1");
    List<AuditLog.Row> importRows = AuditLog.rows(env, "FACILITY_IMPORTED");
    assertThat(importRows.size() - imports).isEqualTo(1);
    AuditLog.Row imported = importRows.get(importRows.size() - 1);
    assertThat(imported.actorId()).isEqualTo(actor);
    assertThat(imported.targetType()).isEqualTo("setting");
    assertThat(imported.targetId()).isEqualTo("facility.import");
    assertThat(imported.reason()).isEqualTo("dry_run");
    assertThat(imported.after()).contains("\"rows\"");
  }

  @Test
  @Order(22)
  @DisplayName(
      "T-SEC-133c the server enforces the limits: names and notes by length (400), layouts of at"
          + " most 600 positions and coordinates of 0 to 10,000, 2,000 import rows, 1 MB bodies")
  void limits() {
    ApiResponse longName = one.post(FAC + "/sites", Map.of("name", "x".repeat(65)));
    assertThat(longName.status()).isEqualTo(400);
    assertThat(detail(longName, "name")).isEqualTo("length");
    ApiResponse longNotes = one.post(FAC + "/items", item(40, null, "x", "n".repeat(257)));
    assertThat(detail(longNotes, "notes")).isEqualTo("length");
    Map<String, Object> layout = new LinkedHashMap<>();
    for (int i = 0; i < 601; i++) {
      layout.put(Integer.toString(1000 + i), List.of(1, 1));
    }
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("name", "Big " + SUFFIX);
    map.put("layout_mode", "manual");
    map.put("layout", layout);
    ApiResponse big = one.post(TOPO + "/maps", map);
    assertThat(big.status()).isEqualTo(400);
    assertThat(big.json().path("error").path("code").asString()).isEqualTo("limit_exceeded");
    map.put("layout", Map.of(ent1, List.of(10_001, 0)));
    assertThat(detail(one.post(TOPO + "/maps", map), "layout." + ent1))
        .isEqualTo("invalid_position");
    StringBuilder rows = new StringBuilder("site,room,rack,u_start,face\n");
    for (int i = 0; i < 2001; i++) {
      rows.append("S,R,K,1,front\n");
    }
    ApiResponse tooMany =
        one.post(FAC + "/import", Map.of("csv", rows.toString(), "dry_run", true));
    assertThat(tooMany.status()).isEqualTo(400);
    assertThat(tooMany.json().path("error").path("code").asString()).isEqualTo("limit_exceeded");
    ApiResponse huge =
        one.post(FAC + "/import", Map.of("csv", "x".repeat(1_100_000), "dry_run", true));
    assertThat(huge.status()).isEqualTo(400);
    assertThat(huge.json().path("error").path("code").asString()).isEqualTo("payload_too_large");
  }
}
