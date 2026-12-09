/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.security.ndm;

import static io.argos.server.security.ndm.NdmSecuritySupport.ADMIN;
import static io.argos.server.security.ndm.NdmSecuritySupport.NETWORK;
import static io.argos.server.security.ndm.NdmSecuritySupport.credential;
import static io.argos.server.security.ndm.NdmSecuritySupport.device;
import static io.argos.server.security.ndm.NdmSecuritySupport.loopback;
import static io.argos.server.security.ndm.NdmSecuritySupport.secret;
import static io.argos.server.security.ndm.NdmSecuritySupport.serverProperties;
import static io.argos.server.security.ndm.NdmSecuritySupport.v2c;
import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.auth.Role;
import io.argos.server.entity.EntitySync;
import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.security.SecuritySuiteAccess;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.snmp.FakeSnmpAgent;
import io.argos.server.testing.snmp.FakeTrapSender;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.awaitility.Awaitility;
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
 * T-SEC-120b/c, server part: who sees network devices and traps (SEC-124 (3), docs/24 section 13
 * PD-5, ADR-0011 C-307) with real login sessions on a real server. An administrator and a user of
 * every application see every device; a user of listed applications sees the devices assigned to
 * one of their teams and nothing of the others (404 like an unknown id, for the device, its
 * interfaces, hardware, neighbours, events, collection status, catalog entities and traps);
 * unmatched traps are shown to administrators only. Two loopback switches, one assigned to a team;
 * nothing leaves 127.0.0.0/8. The rendering part (T-SEC-120a) and the trap screen (T-SEC-120c
 * component) are Vitest tests of the network screens.
 */
@Tag("req:SEC-124")
@Tag("req:C-307")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class NdmVisibilitySecurityTest {

  private static final String TEAMS = "/api/v1/admin/teams";
  private static final String ENTITIES = "/api/v1/entities";
  private static final String COLD_START = "1.3.6.1.6.3.1.1.5.1";
  private static final String SUFFIX = secret("").substring(0, 8);

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ApiTestClient admin;

  /** A viewer of every application. */
  private static ApiTestClient all;

  /** An operator of listed applications, member of the team switch A is assigned to. */
  private static ApiTestClient member;

  /** A viewer of listed applications, member of a team without devices. */
  private static ApiTestClient outsider;

  private static final List<FakeSnmpAgent> AGENTS = new ArrayList<>();
  private static final List<String> TEAM_IDS = new ArrayList<>();
  private static String community;
  private static String pollCredential;
  private static String trapCredential;
  private static String teamName;
  private static Switch a;
  private static Switch b;
  private static boolean trapsOn;

  /** One switch: its device id, NETWORK_DEVICE entity and a monitored NETWORK_INTERFACE entity. */
  private record Switch(
      String name, String address, String deviceId, String entity, String iface) {}

  @BeforeAll
  static void start() throws Exception {
    env = SecuritySuiteAccess.environment();
    Map<String, Object> p = serverProperties(true);
    p.put("argos.ndm.trap-bind", "127.0.0.1");
    p.put("argos.ndm.trap-port", "0");
    p.put("argos.ndm.trap-dir", Files.createTempDirectory("argos-ndm-sec-vis").toString());
    server = ArgosTestServer.start(env, p);
    TestUsers users = new TestUsers(env);
    TestUsers.TestUser adminUser = users.create(Role.ADMIN, o -> o.mustChangePassword(false));
    TestUsers.TestUser allUser = users.create(Role.VIEWER, o -> o.mustChangePassword(false));
    TestUsers.TestUser memberUser = users.create(Role.OPERATOR, o -> o.mustChangePassword(false));
    TestUsers.TestUser outsiderUser = users.create(Role.VIEWER, o -> o.mustChangePassword(false));
    for (TestUsers.TestUser u : List.of(memberUser, outsiderUser)) {
      assertThat(pg("UPDATE argos.users SET app_scope = 'listed' WHERE id = ?", u.id()))
          .isEqualTo(1);
    }
    admin = session(adminUser);
    teamName = "ndm-sec-t-" + SUFFIX;
    String teamT = team(teamName, memberUser);
    team("ndm-sec-u-" + SUFFIX, outsiderUser);
    // Team membership reaches the catalog with its next context load: now.
    server.bean(EntitySync.class).refreshContext();
    all = session(allUser);
    member = session(memberUser);
    outsider = session(outsiderUser);

    community = secret("comm-120-");
    List<String> sources = List.of("127.0.0.51/32", "127.0.0.52/32", "127.0.0.53/32");
    pollCredential = credential(admin, v2c("sec-120-poll", community, sources.subList(0, 2)));
    Map<String, Object> trap = v2c("sec-120-trap", community, sources);
    trap.put("usage", List.of("trap"));
    trapCredential = credential(admin, trap);
    a = start("sw-sec-120-a-" + SUFFIX, 51);
    b = start("sw-sec-120-b-" + SUFFIX, 52);

    // PD-5 assigns a device to a team on the device (docs/24 V034 team_entities, C-307 lane
    // NDM-TEAMS): the administration API writes the row and the catalog reflects it at once, so
    // the member sees the device without a reload.
    ApiResponse assigned =
        admin.put(
            ADMIN + "/devices/" + a.deviceId(),
            Map.of("address", a.address(), "teams", List.of(teamT)));
    assertThat(assigned.status()).as(assigned.toString()).isEqualTo(200);
    assertThat(assigned.json().path("data").path("teams").toString()).contains(teamT, teamName);
    assertThat(
            admin
                .get(NETWORK + "/devices/" + a.entity())
                .json()
                .path("data")
                .path("device")
                .path("teams")
                .toString())
        .contains(teamName);
  }

  @AfterAll
  static void stop() throws Exception {
    try {
      if (admin != null) {
        if (trapsOn) {
          admin.put(ADMIN + "/traps/settings", Map.of("enabled", false));
        }
        for (Switch s : new Switch[] {a, b}) {
          if (s != null) {
            admin.delete(ADMIN + "/devices/" + s.deviceId());
          }
        }
        for (String id : new String[] {pollCredential, trapCredential}) {
          if (id != null) {
            admin.delete(ADMIN + "/credentials/" + id);
          }
        }
        for (String id : TEAM_IDS) {
          admin.delete(TEAMS + "/" + id);
        }
      }
      for (FakeSnmpAgent agent : AGENTS) {
        agent.close();
      }
    } finally {
      if (server != null) {
        server.close();
      }
    }
    if (community != null) {
      assertThat(NdmSecuritySupport.serverLog()).as("server log").doesNotContain(community);
    }
  }

  private static int pg(String sql, Object... args) throws Exception {
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      return ps.executeUpdate();
    }
  }

  /** A real login session (its own cookie jar). */
  private static ApiTestClient session(TestUsers.TestUser user) {
    ApiTestClient client = server.client().newBrowser();
    ApiResponse r = client.login(user.username(), user.password());
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    return client;
  }

  private static String team(String name, TestUsers.TestUser memberUser) {
    ApiResponse created = admin.post(TEAMS, Map.of("name", name));
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    String id = created.json().path("data").path("team").path("id").asString();
    TEAM_IDS.add(id);
    ApiResponse members =
        admin.put(
            TEAMS + "/" + id + "/members", Map.of("user_ids", List.of(memberUser.id().toString())));
    assertThat(members.status()).as(members.toString()).isEqualTo(200);
    return id;
  }

  /** Starts a loopback switch on 127.0.0.{@code host}, adds it and waits for a monitored port. */
  private static Switch start(String name, int host) throws Exception {
    FakeSnmpAgent agent =
        FakeSnmpAgent.builder()
            .bind(loopback(host), 0)
            .community(community)
            .records(NdmSecuritySupport.plainSwitch(name))
            .liveSysUpTime()
            .start();
    AGENTS.add(agent);
    String address = agent.address().getHostAddress();
    ApiResponse created =
        admin.post(ADMIN + "/devices", device(address, agent.port(), name, pollCredential));
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    String deviceId = created.json().path("data").path("device_id").asString();
    String entity = created.json().path("data").path("entity_id").asString();
    String[] iface = new String[1];
    Awaitility.await()
        .atMost(Duration.ofSeconds(90))
        .pollInterval(Duration.ofSeconds(1))
        .until(
            () -> {
              JsonNode d = admin.get(NETWORK + "/devices/" + entity).json().path("data");
              if (!"up".equals(d.path("device").path("state").asString())) {
                return false;
              }
              for (JsonNode i :
                  admin.get(NETWORK + "/devices/" + entity + "/interfaces").json().path("data")) {
                if (i.path("entity_id").isString()) {
                  iface[0] = i.path("entity_id").asString();
                  return true;
                }
              }
              return false;
            });
    return new Switch(name, address, deviceId, entity, iface[0]);
  }

  private static Set<String> column(ApiResponse list, String field) {
    assertThat(list.status()).as(list.toString()).isEqualTo(200);
    Set<String> out = new LinkedHashSet<>();
    for (JsonNode n : list.json().path("data")) {
      out.add(n.path(field).asString());
    }
    return out;
  }

  /** Who is asked, and which of the two switches each one sees (PD-5). */
  private static Map<String, ApiTestClient> principals() {
    Map<String, ApiTestClient> m = new LinkedHashMap<>();
    m.put("administrator", admin);
    m.put("all applications", all);
    m.put("assigned team", member);
    m.put("unassigned team", outsider);
    return m;
  }

  private static Set<Switch> sees(String principal) {
    return switch (principal) {
      case "administrator", "all applications" -> Set.of(a, b);
      case "assigned team" -> Set.of(a);
      default -> Set.of();
    };
  }

  private static void hidden(String who, String path, ApiResponse r, Switch s) {
    assertThat(r.status()).as("%s GET %s: %s", who, path, r).isEqualTo(404);
    assertThat(r.errorCode()).as("%s GET %s", who, path).hasValue("not_found");
    assertThat(r.body()).as("%s GET %s", who, path).doesNotContain(s.name(), s.address());
  }

  @Test
  @Order(1)
  @DisplayName(
      "T-SEC-120b team visibility matrix with real sessions (administrator, all applications,"
          + " assigned team, unassigned team): device list, the device, its interfaces, hardware,"
          + " neighbours, events, collection status, interface and catalog entities and the"
          + " summary; a hidden device is 404 like an unknown id and named in no response")
  void teamMatrix() {
    String unknown = Long.toUnsignedString(NdmSecuritySupport.RANDOM.nextLong() | 1L);
    for (Map.Entry<String, ApiTestClient> e : principals().entrySet()) {
      String who = e.getKey();
      ApiTestClient client = e.getValue();
      Set<Switch> visible = sees(who);
      ApiResponse list = client.get(NETWORK + "/devices?limit=200");
      Set<String> listed = column(list, "entity_id");
      Set<String> catalog = column(client.get(ENTITIES + "?kind=network_device&limit=200"), "id");
      for (Switch s : new Switch[] {a, b}) {
        boolean shown = visible.contains(s);
        assertThat(listed.contains(s.entity())).as("%s lists %s", who, s.name()).isEqualTo(shown);
        assertThat(catalog.contains(s.entity()))
            .as("%s finds %s in the catalog", who, s.name())
            .isEqualTo(shown);
        if (!shown) {
          assertThat(list.body()).as("%s device list", who).doesNotContain(s.name(), s.address());
        }
        List<String> paths =
            List.of(
                NETWORK + "/devices/" + s.entity(),
                NETWORK + "/devices/" + s.entity() + "/interfaces",
                NETWORK + "/devices/" + s.entity() + "/hardware",
                NETWORK + "/devices/" + s.entity() + "/neighbors",
                NETWORK + "/devices/" + s.entity() + "/events",
                NETWORK + "/devices/" + s.entity() + "/monitoring",
                NETWORK + "/interfaces/" + s.iface(),
                ENTITIES + "/" + s.entity(),
                ENTITIES + "/" + s.iface());
        for (String path : paths) {
          ApiResponse r = client.get(path);
          if (shown) {
            assertThat(r.status()).as("%s GET %s: %s", who, path, r).isEqualTo(200);
          } else {
            hidden(who, path, r, s);
          }
        }
      }
      // An unknown id answers like a hidden one.
      ApiResponse none = client.get(NETWORK + "/devices/" + unknown);
      assertThat(none.status()).as("%s unknown device: %s", who, none).isEqualTo(404);
      assertThat(none.errorCode()).hasValue("not_found");

      JsonNode summary = client.get(NETWORK + "/summary").json().path("data");
      int total = summary.path("devices_total").asInt();
      switch (who) {
        case "assigned team" -> assertThat(total).as(who).isEqualTo(1);
        case "unassigned team" -> assertThat(total).as(who).isZero();
        default -> assertThat(total).as(who).isGreaterThanOrEqualTo(2);
      }
    }
    // The assignment is shown to those who see the device, and filters by team.
    JsonNode mine = member.get(NETWORK + "/devices/" + a.entity()).json().path("data");
    assertThat(mine.path("device").path("teams").toString()).contains(teamName);
    assertThat(column(member.get(NETWORK + "/devices?team=" + teamName), "entity_id"))
        .containsExactly(a.entity());
    // Seeing a device does not open the administration of devices.
    for (ApiTestClient c : List.of(all, member, outsider)) {
      assertThat(c.get(ADMIN + "/devices").status()).isEqualTo(403);
      assertThat(c.get(ADMIN + "/devices/" + a.deviceId()).status()).isEqualTo(403);
    }
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SEC-120c (server) unmatched traps are listed and shown to administrators only (403 for"
          + " the unmatched filters, 404 for one trap), device traps follow the device; the"
          + " summary's traps_1h counts what each one sees")
  void unmatchedTraps() throws Exception {
    ApiResponse on = admin.put(ADMIN + "/traps/settings", Map.of("enabled", true));
    assertThat(on.status()).as(on.toString()).isEqualTo(200);
    trapsOn = true;
    try {
      Awaitility.await()
          .atMost(Duration.ofSeconds(15))
          .until(
              () ->
                  admin
                      .get(ADMIN + "/traps/settings")
                      .json()
                      .path("data")
                      .path("listening")
                      .asBoolean());
      int port =
          admin.get(ADMIN + "/traps/settings").json().path("data").path("bound_port").asInt();
      Map<String, String> sources = new LinkedHashMap<>();
      sources.put("a", "127.0.0.51");
      sources.put("b", "127.0.0.52");
      sources.put("unmatched", "127.0.0.53");
      int host = 51;
      for (Map.Entry<String, String> s : sources.entrySet()) {
        try (FakeTrapSender sender = new FakeTrapSender(loopback(host++), loopback(1), port)) {
          sender.v2cTrap(
              community,
              Oid.parse(COLD_START),
              List.of(
                  FakeTrapSender.text(
                      "1.3.6.1.4.1.99999.9.2.0", "vis " + s.getKey() + " " + SUFFIX)));
        }
      }
      Map<String, JsonNode> traps = new LinkedHashMap<>();
      Awaitility.await()
          .atMost(Duration.ofSeconds(30))
          .pollInterval(Duration.ofMillis(500))
          .until(
              () -> {
                traps.clear();
                for (JsonNode t : admin.get(NETWORK + "/traps?limit=500").json().path("data")) {
                  for (Map.Entry<String, String> s : sources.entrySet()) {
                    if (COLD_START.equals(t.path("trap_oid").asString())
                        && s.getValue().equals(t.path("source").asString())) {
                      traps.put(s.getKey(), t);
                    }
                  }
                }
                return traps.size() == 3;
              });
      assertThat(traps.get("a").path("device_entity_id").asString()).isEqualTo(a.entity());
      assertThat(traps.get("b").path("device_entity_id").asString()).isEqualTo(b.entity());
      assertThat(traps.get("unmatched").path("device_entity_id").isNull()).isTrue();
      String ta = traps.get("a").path("id").asString();
      String tb = traps.get("b").path("id").asString();
      String tu = traps.get("unmatched").path("id").asString();

      // Administrator: everything, the unmatched filter lists the unmatched trap only.
      assertThat(column(admin.get(NETWORK + "/traps?limit=500"), "id")).contains(ta, tb, tu);
      assertThat(column(admin.get(NETWORK + "/traps?unmatched=true&limit=500"), "id"))
          .contains(tu)
          .doesNotContain(ta, tb);
      assertThat(admin.get(NETWORK + "/traps/" + tu).status()).isEqualTo(200);

      Map<String, Set<String>> expected = new LinkedHashMap<>();
      expected.put("all applications", Set.of(ta, tb));
      expected.put("assigned team", Set.of(ta));
      expected.put("unassigned team", Set.of());
      Map<String, Switch> byTrap = Map.of(ta, a, tb, b);
      for (Map.Entry<String, Set<String>> e : expected.entrySet()) {
        String who = e.getKey();
        ApiTestClient client = principals().get(who);
        ApiResponse list = client.get(NETWORK + "/traps?limit=500");
        Set<String> ids = column(list, "id");
        for (JsonNode t : list.json().path("data")) {
          assertThat(t.path("device_entity_id").isNull())
              .as("%s sees an unmatched trap: %s", who, t)
              .isFalse();
        }
        assertThat(list.body()).as(who).doesNotContain("127.0.0.53", "vis unmatched");
        for (String id : List.of(ta, tb, tu)) {
          boolean shown = e.getValue().contains(id);
          assertThat(ids.contains(id)).as("%s lists trap %s", who, id).isEqualTo(shown);
          ApiResponse one = client.get(NETWORK + "/traps/" + id);
          if (shown) {
            assertThat(one.status()).as("%s trap: %s", who, one).isEqualTo(200);
          } else {
            assertThat(one.status()).as("%s trap: %s", who, one).isEqualTo(404);
            assertThat(one.errorCode()).hasValue("not_found");
            assertThat(one.body()).doesNotContain("vis ", "127.0.0.5");
          }
        }
        for (Switch s : new Switch[] {a, b}) {
          String path = NETWORK + "/traps?device=" + s.entity();
          ApiResponse byDevice = client.get(path);
          if (sees(who).contains(s)) {
            assertThat(byDevice.status()).as("%s GET %s: %s", who, path, byDevice).isEqualTo(200);
            Set<String> mineIds = column(byDevice, "id");
            assertThat(mineIds).as(who).doesNotContain(tu);
            for (Map.Entry<String, Switch> t : byTrap.entrySet()) {
              assertThat(mineIds.contains(t.getKey())).isEqualTo(t.getValue().equals(s));
            }
          } else {
            hidden(who, path, byDevice, s);
          }
        }
        for (String filter : List.of("unmatched=true", "match=unmatched")) {
          ApiResponse r = client.get(NETWORK + "/traps?" + filter);
          assertThat(r.status()).as("%s %s: %s", who, filter, r).isEqualTo(403);
          assertThat(r.body()).doesNotContain("127.0.0.53");
        }
        assertThat(client.get(ADMIN + "/traps/unmatched-sources").status()).isEqualTo(403);
      }

      // traps_1h counts the traps each one sees (unmatched ones for administrators only).
      long adminCount = traps1h(admin);
      long allCount = traps1h(all);
      assertThat(traps1h(member)).as("assigned team").isEqualTo(1);
      assertThat(traps1h(outsider)).as("unassigned team").isZero();
      assertThat(allCount).as("all applications").isGreaterThanOrEqualTo(2);
      assertThat(adminCount).as("administrator").isGreaterThanOrEqualTo(allCount + 1);
    } finally {
      ApiResponse off = admin.put(ADMIN + "/traps/settings", Map.of("enabled", false));
      assertThat(off.status()).as(off.toString()).isEqualTo(200);
      trapsOn = false;
    }
  }

  private static long traps1h(ApiTestClient client) {
    JsonNode n = client.get(NETWORK + "/summary").json().path("data").path("traps_1h");
    assertThat(n.isNumber()).as("traps_1h with reception on: %s", n).isTrue();
    return n.asLong();
  }
}
