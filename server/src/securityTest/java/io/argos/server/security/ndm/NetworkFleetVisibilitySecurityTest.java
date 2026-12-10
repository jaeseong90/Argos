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
 * T-SEC-135, server part: the reads of the network area over several devices (docs/26 section 6
 * SEC-135, ADR-0011 C-327) follow the device visibility (PD-5) with real login sessions on a real
 * server: the overview (tiles, problem lists, problem map), the interfaces of every device, the
 * merged event stream and its counts, the performance rankings and the capacity forecast, and one
 * device's context. A device the caller may not see is in no row, count, ranking or bucket, and
 * naming it as a filter answers 404 like an unknown id; unmatched traps are the administrators'.
 *
 * <p>The seed is shared with the topology and facility reads of the same requirement (impact range,
 * unplaced panel, search; lane TOPO-FACILITY adds their methods here): three loopback switches,
 * {@link #a1} and {@link #a2} assigned to the member's team, {@link #b} assigned to no team (hidden
 * from the member and the outsider); {@link #principals()}, {@link #sees(String)} and {@link
 * #hidden(String, String, ApiResponse, Switch)} say who sees what. Nothing leaves 127.0.0.0/8.
 */
@Tag("req:SEC-135")
@Tag("req:C-327")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class NetworkFleetVisibilitySecurityTest {

  static final String TEAMS = "/api/v1/admin/teams";
  private static final String COLD_START = "1.3.6.1.6.3.1.1.5.1";
  static final String SUFFIX = secret("").substring(0, 8);

  static ServerTestEnvironment env;
  static ArgosTestServer server;
  static ApiTestClient admin;

  /** A viewer of every application. */
  static ApiTestClient all;

  /** An operator of listed applications, member of the team of a1 and a2. */
  static ApiTestClient member;

  /** A viewer of listed applications, member of a team without devices. */
  static ApiTestClient outsider;

  private static final List<FakeSnmpAgent> AGENTS = new ArrayList<>();
  private static final List<String> TEAM_IDS = new ArrayList<>();
  private static String community;
  private static String pollCredential;
  private static String trapCredential;
  static String teamName;
  static Switch a1;
  static Switch a2;
  static Switch b;
  private static boolean trapsOn;

  /** One switch: its device id, NETWORK_DEVICE entity and a monitored NETWORK_INTERFACE entity. */
  record Switch(String name, String address, String deviceId, String entity, String iface) {}

  @BeforeAll
  static void start() throws Exception {
    env = SecuritySuiteAccess.environment();
    Map<String, Object> p = serverProperties(true);
    p.put("argos.ndm.trap-bind", "127.0.0.1");
    p.put("argos.ndm.trap-port", "0");
    p.put("argos.ndm.trap-dir", Files.createTempDirectory("argos-ndm-sec-135").toString());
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
    teamName = "ndm-135-t-" + SUFFIX;
    String team = team(teamName, memberUser);
    team("ndm-135-u-" + SUFFIX, outsiderUser);
    server.bean(EntitySync.class).refreshContext();
    all = session(allUser);
    member = session(memberUser);
    outsider = session(outsiderUser);

    community = secret("comm-135-");
    List<String> sources =
        List.of("127.0.0.61/32", "127.0.0.62/32", "127.0.0.63/32", "127.0.0.64/32");
    pollCredential = credential(admin, v2c("sec-135-poll", community, sources.subList(0, 3)));
    Map<String, Object> trap = v2c("sec-135-trap", community, sources);
    trap.put("usage", List.of("trap"));
    trapCredential = credential(admin, trap);
    a1 = start("sw-135-a1-" + SUFFIX, 61);
    a2 = start("sw-135-a2-" + SUFFIX, 62);
    b = start("sw-135-b-" + SUFFIX, 63);
    for (Switch s : List.of(a1, a2)) {
      ApiResponse assigned =
          admin.put(
              ADMIN + "/devices/" + s.deviceId(),
              Map.of("address", s.address(), "teams", List.of(team)));
      assertThat(assigned.status()).as(assigned.toString()).isEqualTo(200);
    }
  }

  @AfterAll
  static void stop() throws Exception {
    try {
      if (admin != null) {
        if (trapsOn) {
          admin.put(ADMIN + "/traps/settings", Map.of("enabled", false));
        }
        for (Switch s : new Switch[] {a1, a2, b}) {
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

  // --- seed helpers (shared with the topology and facility methods) ---

  static int pg(String sql, Object... args) throws Exception {
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      return ps.executeUpdate();
    }
  }

  static ApiTestClient session(TestUsers.TestUser user) {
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

  /** Who is asked. */
  static Map<String, ApiTestClient> principals() {
    Map<String, ApiTestClient> m = new LinkedHashMap<>();
    m.put("administrator", admin);
    m.put("all applications", all);
    m.put("assigned team", member);
    m.put("unassigned team", outsider);
    return m;
  }

  /** The switches a principal sees (PD-5). */
  static Set<Switch> sees(String principal) {
    return switch (principal) {
      case "administrator", "all applications" -> Set.of(a1, a2, b);
      case "assigned team" -> Set.of(a1, a2);
      default -> Set.of();
    };
  }

  /** A hidden device named in a request: 404 like an unknown id, nothing of it in the body. */
  static void hidden(String who, String path, ApiResponse r, Switch s) {
    assertThat(r.status()).as("%s GET %s: %s", who, path, r).isEqualTo(404);
    assertThat(r.errorCode()).as("%s GET %s", who, path).hasValue("not_found");
    assertThat(r.body()).as("%s GET %s", who, path).doesNotContain(s.name(), s.address());
  }

  /** The body names no switch the principal may not see. */
  static void namesNoHidden(String who, String what, ApiResponse r) {
    assertThat(r.status()).as("%s %s: %s", who, what, r).isEqualTo(200);
    for (Switch s : new Switch[] {a1, a2, b}) {
      if (!sees(who).contains(s)) {
        assertThat(r.body())
            .as("%s %s names a hidden device", who, what)
            .doesNotContain(s.name(), s.entity());
      }
    }
  }

  private static Set<String> deviceIds(JsonNode rows, String path) {
    Set<String> out = new LinkedHashSet<>();
    for (JsonNode n : rows) {
      JsonNode d = n.at(path);
      if (d.isString()) {
        out.add(d.asString());
      }
    }
    return out;
  }

  private static Set<String> entities(Set<Switch> switches) {
    Set<String> out = new LinkedHashSet<>();
    for (Switch s : switches) {
      out.add(s.entity());
    }
    return out;
  }

  private static Set<String> ours() {
    return entities(Set.of(a1, a2, b));
  }

  // --- tests ---

  @Test
  @Order(1)
  @DisplayName(
      "T-SEC-135a overview, interfaces and device context: tiles count the visible devices only,"
          + " the lists and the problem map name no hidden device, a hidden device as the"
          + " interface filter or the context is 404 like an unknown id")
  void overviewInterfacesContext() {
    for (Map.Entry<String, ApiTestClient> e : principals().entrySet()) {
      String who = e.getKey();
      ApiTestClient client = e.getValue();
      Set<String> visible = entities(sees(who));

      ApiResponse overview = client.get(NETWORK + "/overview");
      namesNoHidden(who, "overview", overview);
      JsonNode o = overview.json().path("data");
      int devices = o.path("tiles").path("devices").asInt();
      switch (who) {
        case "assigned team" -> assertThat(devices).as(who).isEqualTo(2);
        case "unassigned team" -> assertThat(devices).as(who).isZero();
        default -> assertThat(devices).as(who).isGreaterThanOrEqualTo(3);
      }
      Set<String> mapped = new LinkedHashSet<>();
      o.path("map_devices").forEach(n -> mapped.add(n.asString()));
      Set<String> listed = deviceIds(o.path("problem_devices"), "/device/entity_id");
      listed.addAll(deviceIds(o.path("hot_interfaces"), "/device/entity_id"));
      listed.addAll(deviceIds(o.path("hot_devices"), "/device/entity_id"));
      listed.addAll(mapped);
      for (String id : listed) {
        if (ours().contains(id)) {
          assertThat(visible).as("%s overview lists %s", who, id).contains(id);
        }
      }

      ApiResponse ifaces = client.get(NETWORK + "/interfaces");
      namesNoHidden(who, "interfaces", ifaces);
      Set<String> ifDevices = deviceIds(ifaces.json().path("data"), "/device/entity_id");
      for (String id : ours()) {
        assertThat(ifDevices.contains(id))
            .as("%s interfaces of %s", who, id)
            .isEqualTo(visible.contains(id));
      }

      for (Switch s : new Switch[] {a1, a2, b}) {
        String byDevice = NETWORK + "/interfaces?device=" + s.entity();
        String context = NETWORK + "/devices/" + s.entity() + "/context";
        if (sees(who).contains(s)) {
          assertThat(client.get(byDevice).status()).as("%s %s", who, byDevice).isEqualTo(200);
          assertThat(client.get(context).status()).as("%s %s", who, context).isEqualTo(200);
        } else {
          hidden(who, byDevice, client.get(byDevice), s);
          hidden(who, context, client.get(context), s);
        }
      }
    }
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SEC-135b events and their counts: trap and state lines of hidden devices are in no line"
          + " or bucket, unmatched traps are the administrators', a hidden device as a filter is"
          + " 404; the counts equal the lines each caller may see")
  void events() throws Exception {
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
      Map<String, Integer> senders = new LinkedHashMap<>();
      senders.put("a1", 61);
      senders.put("b", 63);
      senders.put("unmatched", 64);
      for (Map.Entry<String, Integer> s : senders.entrySet()) {
        try (FakeTrapSender sender =
            new FakeTrapSender(loopback(s.getValue()), loopback(1), port)) {
          sender.v2cTrap(
              community,
              Oid.parse(COLD_START),
              List.of(
                  FakeTrapSender.text(
                      "1.3.6.1.4.1.99999.9.2.0", "f135 " + s.getKey() + " " + SUFFIX)));
        }
      }
      String range =
          "from="
              + java.time.Instant.now()
                  .truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
                  .minus(Duration.ofHours(1));
      // The administrator sees the three traps (a1, b and the unmatched one).
      Awaitility.await()
          .atMost(Duration.ofSeconds(30))
          .pollInterval(Duration.ofMillis(500))
          .until(() -> trapLines(admin, range).size() >= 3);
      Map<String, String> adminTraps = trapLines(admin, range);
      assertThat(adminTraps.values()).contains(a1.entity(), b.entity(), "unmatched");

      for (Map.Entry<String, ApiTestClient> e : principals().entrySet()) {
        String who = e.getKey();
        ApiTestClient client = e.getValue();
        Set<String> visible = entities(sees(who));
        ApiResponse list = client.get(NETWORK + "/events?limit=1000&" + range);
        namesNoHidden(who, "events", list);
        JsonNode rows = list.json().path("data");
        int trapLines = 0;
        int stateLines = 0;
        for (JsonNode line : rows) {
          JsonNode d = line.path("device");
          if (d.isNull() || d.isMissingNode()) {
            assertThat(who)
                .as("an unmatched line for %s: %s", who, line)
                .isEqualTo("administrator");
          } else if (ours().contains(d.path("entity_id").asString())) {
            assertThat(visible)
                .as("%s line %s", who, line)
                .contains(d.path("entity_id").asString());
          }
          if ("trap".equals(line.path("kind").asString())) {
            trapLines++;
          } else if ("state".equals(line.path("kind").asString())) {
            stateLines++;
          }
        }
        assertThat(list.body()).as(who).doesNotContain("f135 b " + SUFFIX);
        if (!who.equals("administrator")) {
          assertThat(list.body()).as(who).doesNotContain("127.0.0.64", "f135 unmatched");
        }
        boolean complete = !list.json().path("meta").path("truncated").asBoolean(false);

        ApiResponse stats = client.get(NETWORK + "/events/stats?" + range);
        namesNoHidden(who, "event counts", stats);
        JsonNode st = stats.json().path("data");
        Set<String> counted = deviceIds(st.path("devices"), "/device/entity_id");
        for (String id : counted) {
          if (ours().contains(id)) {
            assertThat(visible).as("%s counts %s", who, id).contains(id);
          }
        }
        if (complete) {
          assertThat(st.path("trap").asInt()).as("%s trap count = lines", who).isEqualTo(trapLines);
          assertThat(st.path("state").asInt())
              .as("%s state count = lines", who)
              .isEqualTo(stateLines);
        }
        int bucketTraps = 0;
        for (JsonNode bucket : st.path("buckets")) {
          bucketTraps += bucket.path("trap").asInt();
        }
        assertThat(bucketTraps).as("%s buckets = total", who).isEqualTo(st.path("trap").asInt());

        for (Switch s : new Switch[] {a1, a2, b}) {
          String path = NETWORK + "/events?device=" + s.entity();
          String statsPath = NETWORK + "/events/stats?device=" + s.entity();
          if (sees(who).contains(s)) {
            assertThat(client.get(path).status()).as("%s %s", who, path).isEqualTo(200);
            assertThat(client.get(statsPath).status()).as("%s %s", who, statsPath).isEqualTo(200);
          } else {
            hidden(who, path, client.get(path), s);
            hidden(who, statsPath, client.get(statsPath), s);
          }
        }
      }
      // The member counts a1's trap, never b's.
      Map<String, String> memberTraps = trapLines(member, range);
      assertThat(memberTraps.values()).contains(a1.entity()).doesNotContain(b.entity());
      assertThat(trapLines(outsider, range)).isEmpty();
    } finally {
      ApiResponse off = admin.put(ADMIN + "/traps/settings", Map.of("enabled", false));
      assertThat(off.status()).as(off.toString()).isEqualTo(200);
      trapsOn = false;
    }
  }

  /** The seed's trap lines a caller sees: trap id to device entity (or "unmatched"). */
  private static Map<String, String> trapLines(ApiTestClient client, String range) {
    Map<String, String> out = new LinkedHashMap<>();
    for (JsonNode line :
        client.get(NETWORK + "/events?kind=trap&limit=1000&" + range).json().path("data")) {
      String key = line.path("trap_id").asString();
      JsonNode d = line.path("device");
      if (d.isNull() || d.isMissingNode()) {
        if (line.path("source").asString().equals("127.0.0.64")) {
          out.put(key, "unmatched");
        }
      } else if (ours().contains(d.path("entity_id").asString())) {
        out.put(key, d.path("entity_id").asString());
      }
    }
    return out;
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SEC-135c rankings and capacity: no row of a hidden device in any ranking or forecast")
  void performance() {
    List<String> metrics =
        List.of(
            "if_util_max",
            "if_util_avg",
            "if_errors",
            "if_discards",
            "if_traffic",
            "dev_cpu",
            "dev_memory",
            "dev_temperature",
            "dev_response",
            "dev_availability",
            "dev_traps");
    for (Map.Entry<String, ApiTestClient> e : principals().entrySet()) {
      String who = e.getKey();
      ApiTestClient client = e.getValue();
      Set<String> visible = entities(sees(who));
      for (String metric : metrics) {
        ApiResponse top = client.get(NETWORK + "/performance/top?limit=50&metric=" + metric);
        namesNoHidden(who, metric, top);
        for (String id : deviceIds(top.json().path("data").path("rows"), "/device/entity_id")) {
          if (ours().contains(id)) {
            assertThat(visible).as("%s %s ranks %s", who, metric, id).contains(id);
          }
        }
      }
      ApiResponse capacity = client.get(NETWORK + "/performance/capacity");
      namesNoHidden(who, "capacity", capacity);
      for (String id : deviceIds(capacity.json().path("data").path("rows"), "/device/entity_id")) {
        if (ours().contains(id)) {
          assertThat(visible).as("%s capacity of %s", who, id).contains(id);
        }
      }
    }
    // The response-time ranking has every visible device that answered (all of ours for the
    // administrator, the team's two for the member).
    Set<String> memberRanked =
        deviceIds(
            member
                .get(NETWORK + "/performance/top?limit=50&metric=dev_response&from=" + since())
                .json()
                .path("data")
                .path("rows"),
            "/device/entity_id");
    assertThat(memberRanked).doesNotContain(b.entity());
  }

  private static String since() {
    return java.time.Instant.now()
        .truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
        .minus(Duration.ofHours(1))
        .toString();
  }
}
