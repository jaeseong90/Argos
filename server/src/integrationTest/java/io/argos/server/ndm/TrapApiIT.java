/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.auth.Role;
import io.argos.server.integrations.spi.snmp.AuthProtocol;
import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.PrivProtocol;
import io.argos.server.integrations.spi.snmp.VarBind;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.AuditLog;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.snmp.FakeTrapSender;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import tools.jackson.databind.JsonNode;

/**
 * T-SV-348: SNMP trap reception end to end (ADR-0011 C-307, docs/24 sections 8 and 11, SEC-123) on
 * the real server with PostgreSQL and ClickHouse: the listener switched on by the settings API
 * (UDP, ephemeral port), traps and informs of every version from the in-JVM sender on loopback and
 * from net-snmp {@code snmptrap}/{@code snmpinform} in the test SNMP image, matched to loopback
 * devices, stored, listed and filtered, shown with masked varbinds, hidden from viewers who do not
 * see the device (unmatched traps: administrators only), overrides, top unmatched sources and the
 * audit of setting changes. No packet leaves the machine: devices are loopback addresses nothing
 * answers ({@code argos.testing.ndm-allow-loopback=true}), the container sends to the host only.
 */
@Tag("integration")
@Tag("req:C-307")
@Tag("req:SEC-123")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class TrapApiIT {

  static final String BASE = "/api/v1/network";
  static final String ADMIN = "/api/v1/admin/network";
  static final String LINK_DOWN = "1.3.6.1.6.3.1.1.5.3";
  static final String LINK_UP = "1.3.6.1.6.3.1.1.5.4";
  static final String COLD_START = "1.3.6.1.6.3.1.1.5.1";
  static final String ENTERPRISE = "1.3.6.1.4.1.99999.2";
  static final String IF_INDEX = "1.3.6.1.2.1.2.2.1.1.";
  static final String IF_ALIAS = "1.3.6.1.2.1.31.1.1.1.18.";
  static final List<String> DOCKER_SCOPE =
      List.of("127.0.0.0/8", "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16");

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ApiTestClient admin;
  private static ApiTestClient viewer;
  private static ApiTestClient listed;
  private static String community;
  private static String dockerCommunity;
  private static String v3User;
  private static String authPass;
  private static String privPass;
  private static String pollCredential;
  private static String switchEntity;
  private static String routerEntity;
  private static int port;
  private static String engineId;
  private static Path trapDir;

  @BeforeAll
  static void start() throws Exception {
    trapDir = Files.createTempDirectory("argos-trap-it");
    env = ServerTestEnvironment.start();
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    p.put("argos.testing.ndm-allow-loopback", "true");
    p.put("argos.ndm.trap-bind", "0.0.0.0");
    p.put("argos.ndm.trap-port", "0");
    p.put("argos.ndm.trap-dir", trapDir.toString());
    server = ArgosTestServer.start(env, p);
    TestUsers users = new TestUsers(env);
    TestUsers.TestUser a = users.create(Role.ADMIN, o -> o.mustChangePassword(false));
    TestUsers.TestUser v = users.create(Role.VIEWER, o -> o.mustChangePassword(false));
    TestUsers.TestUser l = users.create(Role.VIEWER, o -> o.mustChangePassword(false));
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps =
            c.prepareStatement("UPDATE argos.users SET app_scope = 'listed' WHERE id = ?")) {
      ps.setObject(1, l.id());
      assertThat(ps.executeUpdate()).isEqualTo(1);
    }
    admin = server.client();
    assertThat(admin.login(a.username(), a.password()).status()).isEqualTo(200);
    viewer = server.client().newBrowser();
    assertThat(viewer.login(v.username(), v.password()).status()).isEqualTo(200);
    listed = server.client().newBrowser();
    assertThat(listed.login(l.username(), l.password()).status()).isEqualTo(200);

    community = NdmItData.secret("trap-comm-");
    dockerCommunity = NdmItData.secret("trap-dock-");
    v3User = "trapops" + NdmItData.secret("").substring(0, 6);
    authPass = NdmItData.secret("auth-");
    privPass = NdmItData.secret("priv-");
    pollCredential = credential(v2c("trap-poll", community, List.of("poll", "trap"), null));
    credential(v2c("trap-docker", dockerCommunity, List.of("trap"), DOCKER_SCOPE));
    Map<String, Object> v3 = new LinkedHashMap<>();
    v3.put("name", "trap-v3");
    v3.put("version", "v3");
    v3.put("user", v3User);
    v3.put("auth_protocol", "sha256");
    v3.put("auth_passphrase", authPass);
    v3.put("priv_protocol", "aes128");
    v3.put("priv_passphrase", privPass);
    v3.put("usage", List.of("trap"));
    v3.put("scope", DOCKER_SCOPE);
    credential(v3);
    // Two devices on loopback addresses nothing answers (polls fail; traps still match them).
    switchEntity = deviceEntity("127.0.0.7", "trap-sw");
    routerEntity = deviceEntity("127.0.0.9", "trap-rt");

    assertThat(admin.get(ADMIN + "/traps/settings").json().path("data").path("enabled").asBoolean())
        .as("off by default")
        .isFalse();
    ApiResponse on = admin.put(ADMIN + "/traps/settings", Map.of("enabled", true));
    assertThat(on.status()).as(on.toString()).isEqualTo(200);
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
    JsonNode s = admin.get(ADMIN + "/traps/settings").json().path("data");
    port = s.path("bound_port").asInt();
    engineId = s.path("engine_id").asString();
    assertThat(port).isPositive();
    assertThat(engineId).matches("[0-9a-f]{10,64}");
  }

  @AfterAll
  static void stop() throws Exception {
    try {
      if (server != null) {
        server.close();
      }
    } finally {
      if (env != null) {
        env.close();
      }
    }
  }

  private static Map<String, Object> v2c(
      String name, String secret, List<String> usage, List<String> scope) {
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("name", name);
    b.put("version", "v2c");
    b.put("community", secret);
    b.put("usage", usage);
    b.put("scope", scope == null ? List.of("127.0.0.0/8") : scope);
    return b;
  }

  private static String credential(Map<String, Object> body) {
    ApiResponse r = admin.post(ADMIN + "/credentials", body);
    assertThat(r.status()).as(r.toString()).isEqualTo(201);
    return r.json().path("data").path("id").asString();
  }

  private static String deviceEntity(String address, String name) {
    ApiResponse r = NdmItData.device(admin, address, 1161, name, pollCredential);
    assertThat(r.status()).as(r.toString()).isEqualTo(201);
    return r.json().path("data").path("entity_id").asString();
  }

  private static InetAddress ip(String text) {
    try {
      return InetAddress.getByName(text);
    } catch (UnknownHostException e) {
      throw new IllegalStateException(e);
    }
  }

  private static FakeTrapSender sender(String bind) {
    return new FakeTrapSender(ip(bind), InetAddress.getLoopbackAddress(), port);
  }

  private static FakeTrapSender.V3User user() {
    return new FakeTrapSender.V3User(
        v3User, AuthProtocol.SHA256, authPass, PrivProtocol.AES128, privPass);
  }

  private static List<VarBind> ifVarbinds(int ifIndex, String extra) {
    List<VarBind> vbs = new ArrayList<>();
    vbs.add(FakeTrapSender.integer(IF_INDEX + ifIndex, ifIndex));
    vbs.add(FakeTrapSender.text(IF_ALIAS + ifIndex, "uplink " + extra));
    vbs.add(FakeTrapSender.text("1.3.6.1.4.1.99999.9.1.0", "contact " + extra + "@example.com"));
    return vbs;
  }

  private static JsonNode list(ApiTestClient client, String query) {
    ApiResponse r = client.get(BASE + "/traps?limit=500" + query);
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    return r.json().path("data");
  }

  private static JsonNode awaitTrap(Predicate<JsonNode> match) {
    JsonNode[] found = new JsonNode[1];
    Awaitility.await()
        .atMost(Duration.ofSeconds(30))
        .pollInterval(Duration.ofMillis(500))
        .until(
            () -> {
              for (JsonNode t : list(admin, "")) {
                if (match.test(t)) {
                  found[0] = t;
                  return true;
                }
              }
              return false;
            });
    return found[0];
  }

  private static boolean hasVarbindValue(String id, String value) {
    for (JsonNode vb : admin.get(BASE + "/traps/" + id).json().path("data").path("varbinds")) {
      if (value.equals(vb.path("value").asString())) {
        return true;
      }
    }
    return false;
  }

  private static void noSecret(String text) {
    assertThat(text)
        .doesNotContain(community)
        .doesNotContain(dockerCommunity)
        .doesNotContain(authPass)
        .doesNotContain(privPass);
  }

  @Test
  @Order(0)
  @DisplayName(
      "T-SV-348a v1, v2c, v3 traps and informs stored and matched; list filters, limit and cursor")
  void receiveAndList() {
    try (FakeTrapSender sw = sender("127.0.0.7");
        FakeTrapSender other = sender("127.0.0.8");
        FakeTrapSender stranger = sender("127.0.0.20")) {
      sw.v2cTrap(community, Oid.parse(LINK_DOWN), ifVarbinds(1, "a1"));
      sw.v3Trap(user(), Oid.parse(LINK_UP), ifVarbinds(2, "a2"));
      other.v1Trap(
          community,
          Oid.parse(ENTERPRISE),
          6,
          42,
          ip("127.0.0.9"),
          4242L,
          List.of(FakeTrapSender.text("1.3.6.1.4.1.99999.2.1.0", "fan 2 failed")));
      assertThat(
              sw.v2cInform(
                  community, Oid.parse(LINK_DOWN), ifVarbinds(3, "a3"), Duration.ofSeconds(5)))
          .as("the inform is answered")
          .isNotNull();
      stranger.v2cTrap(community, Oid.parse(LINK_DOWN), ifVarbinds(4, "a4"));
    }
    awaitTrap(t -> "unmatched".equals(t.path("match_method").asString()));
    Awaitility.await().atMost(Duration.ofSeconds(30)).until(() -> list(admin, "").size() >= 5);
    JsonNode all = list(admin, "");
    assertThat(all.size()).isEqualTo(5);
    for (JsonNode t : all) {
      String oid = t.path("trap_oid").asString();
      String match = t.path("match_method").asString();
      switch (t.path("version").asString()) {
        case "v1" -> {
          assertThat(oid).isEqualTo(ENTERPRISE + ".0.42");
          assertThat(match).isEqualTo("agent_addr");
          assertThat(t.path("device_entity_id").asString()).isEqualTo(routerEntity);
          assertThat(t.path("source").asString()).isEqualTo("127.0.0.8");
          assertThat(t.path("severity").asString()).isEqualTo("info");
          assertThat(t.path("trap_name").isNull()).isTrue();
        }
        case "v3" -> {
          assertThat(oid).isEqualTo(LINK_UP);
          assertThat(match).isEqualTo("source");
          assertThat(t.path("device_entity_id").asString()).isEqualTo(switchEntity);
          assertThat(t.path("trap_name").asString()).isEqualTo("linkUp");
          assertThat(t.path("engine_id").asString()).matches("[0-9a-f]{26}");
          assertThat(t.path("flags").toString()).doesNotContain("auth_no_priv");
        }
        default -> {
          assertThat(t.path("version").asString()).isEqualTo("v2c");
          assertThat(oid).isEqualTo(LINK_DOWN);
          assertThat(t.path("trap_name").asString()).isEqualTo("linkDown");
          assertThat(t.path("trap_mib").asString()).isEqualTo("IF-MIB");
          assertThat(t.path("severity").asString()).isEqualTo("warning");
          if ("127.0.0.20".equals(t.path("source").asString())) {
            assertThat(match).isEqualTo("unmatched");
            assertThat(t.path("device_entity_id").isNull()).isTrue();
          } else {
            assertThat(match).isEqualTo("source");
            assertThat(t.path("device").path("name").asString()).isEqualTo("trap-sw");
          }
        }
      }
      assertThat(t.path("repeat_count").asLong()).isEqualTo(1);
      noSecret(t.toString());
    }
    assertThat(all.toString()).contains("\"inform\"");

    // Filters.
    assertThat(list(admin, "&device=" + routerEntity).size()).isEqualTo(1);
    assertThat(list(admin, "&device=" + switchEntity).size()).isEqualTo(3);
    assertThat(list(admin, "&severity=warning").size()).isEqualTo(3);
    assertThat(list(admin, "&severity=info").size()).isEqualTo(2);
    assertThat(list(admin, "&q=" + ENTERPRISE).size()).isEqualTo(1);
    assertThat(list(admin, "&q=1.3.6.1.6.3.1.1.5").size()).isEqualTo(4);
    assertThat(list(admin, "&q=" + LINK_DOWN).size()).isEqualTo(3);
    assertThat(list(admin, "&q=linkup").size()).isEqualTo(1);
    assertThat(list(admin, "&match=agent_addr").size()).isEqualTo(1);
    assertThat(list(admin, "&match=source").size()).isEqualTo(3);
    assertThat(list(admin, "&unmatched=true").size()).isEqualTo(1);
    assertThat(list(admin, "&match=unmatched").size()).isEqualTo(1);
    // Newest first, limit and cursor.
    JsonNode first = admin.get(BASE + "/traps?limit=2").json();
    assertThat(first.path("data").size()).isEqualTo(2);
    String cursor = first.path("meta").path("next_cursor").asString();
    assertThat(cursor).isNotBlank();
    JsonNode second = admin.get(BASE + "/traps?limit=2&cursor=" + cursor).json();
    assertThat(second.path("data").size()).isEqualTo(2);
    JsonNode third =
        admin
            .get(
                BASE
                    + "/traps?limit=2&cursor="
                    + second.path("meta").path("next_cursor").asString())
            .json();
    assertThat(third.path("data").size()).isEqualTo(1);
    List<String> ids = new ArrayList<>();
    for (JsonNode page : List.of(first.path("data"), second.path("data"), third.path("data"))) {
      for (JsonNode t : page) {
        ids.add(t.path("id").asString());
      }
    }
    assertThat(ids).doesNotHaveDuplicates().hasSize(5);
    assertThat(Instant.parse(first.path("data").get(0).path("ts").asString()))
        .isAfterOrEqualTo(Instant.parse(first.path("data").get(1).path("ts").asString()));
    // Refused parameters.
    assertThat(admin.get(BASE + "/traps?limit=501").status()).isEqualTo(400);
    assertThat(admin.get(BASE + "/traps?severity=fatal").status()).isEqualTo(400);
    assertThat(admin.get(BASE + "/traps?match=guess").status()).isEqualTo(400);
    assertThat(
            admin.get(BASE + "/traps?from=2026-01-01T00:00:00Z&to=2026-06-01T00:00:00Z").status())
        .isEqualTo(400);
    assertThat(admin.get(BASE + "/traps?cursor=%21%21").status()).isEqualTo(400);
    JsonNode s = admin.get(ADMIN + "/traps/settings").json().path("data");
    assertThat(s.path("last_hour_total").asLong()).isGreaterThanOrEqualTo(5);
    noSecret(s.toString());
  }

  @Test
  @Order(1)
  @DisplayName(
      "T-SV-348b detail: v1 fields, varbind table masked before storage, ifAlias '****', no secret")
  void detail() {
    JsonNode v1 = list(admin, "&match=agent_addr").get(0);
    ApiResponse r = admin.get(BASE + "/traps/" + v1.path("id").asString());
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    JsonNode d = r.json().path("data");
    assertThat(d.path("trap").path("id").asString()).isEqualTo(v1.path("id").asString());
    assertThat(d.path("v1").path("enterprise").asString()).isEqualTo(ENTERPRISE);
    assertThat(d.path("v1").path("generic").asInt()).isEqualTo(6);
    assertThat(d.path("v1").path("specific").asLong()).isEqualTo(42);
    assertThat(d.path("v1").path("agent_addr").asString()).isEqualTo("127.0.0.9");
    assertThat(d.path("uptime_ticks").asLong()).isEqualTo(4242L);
    assertThat(d.path("credential_id").asString()).isEqualTo(pollCredential);
    assertThat(d.path("varbinds").size()).isEqualTo(1);
    assertThat(d.path("varbinds").get(0).path("value").asString()).isEqualTo("fan 2 failed");

    JsonNode down =
        awaitTrap(
            t ->
                "v2c".equals(t.path("version").asString())
                    && "source".equals(t.path("match_method").asString())
                    && !t.path("flags").toString().contains("inform"));
    JsonNode dd = admin.get(BASE + "/traps/" + down.path("id").asString()).json().path("data");
    assertThat(dd.path("v1").isNull()).isTrue();
    JsonNode vbs = dd.path("varbinds");
    assertThat(vbs.size()).isEqualTo(3);
    assertThat(vbs.get(0).path("oid").asString()).isEqualTo(IF_INDEX + "1");
    assertThat(vbs.get(0).path("name").asString()).isEqualTo("ifIndex");
    assertThat(vbs.get(0).path("type").asString()).isEqualTo("integer");
    assertThat(vbs.get(0).path("value").asString()).isEqualTo("1");
    assertThat(vbs.get(1).path("value").asString()).as("ifAlias is sensitive").isEqualTo("****");
    assertThat(vbs.get(2).path("value").asString()).isEqualTo("contact <email>");
    noSecret(dd.toString());
    assertThat(dd.toString()).doesNotContain("a1@example.com").doesNotContain("uplink a1");

    assertThat(admin.get(BASE + "/traps/0190a3c4-0000-7000-8000-000000000000").status())
        .isEqualTo(404);
    assertThat(admin.get(BASE + "/traps/not-a-uuid").status()).isIn(400, 404);
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SV-348c visibility follows the device, unmatched admin only, overrides, sources, audit")
  void visibilityAndAdmin() throws Exception {
    String unmatchedId = list(admin, "&unmatched=true").get(0).path("id").asString();
    String matchedId = list(admin, "&device=" + switchEntity).get(0).path("id").asString();
    // A viewer who sees every application sees the device traps, never unmatched ones.
    JsonNode seen = list(viewer, "");
    assertThat(seen.size()).isEqualTo(4);
    for (JsonNode t : seen) {
      assertThat(t.path("device_entity_id").isNull()).isFalse();
    }
    assertThat(viewer.get(BASE + "/traps?unmatched=true").status()).isEqualTo(403);
    assertThat(viewer.get(BASE + "/traps?match=unmatched").status()).isEqualTo(403);
    assertThat(viewer.get(BASE + "/traps/" + unmatchedId).status()).isEqualTo(404);
    assertThat(viewer.get(BASE + "/traps/" + matchedId).status()).isEqualTo(200);
    // A listed viewer without a team sees no device and so no trap.
    assertThat(list(listed, "").size()).isZero();
    assertThat(listed.get(BASE + "/traps/" + matchedId).status()).isEqualTo(404);
    assertThat(listed.get(BASE + "/traps?device=" + switchEntity).status()).isEqualTo(404);
    // Administration endpoints are for administrators.
    assertThat(viewer.get(ADMIN + "/traps/settings").status()).isEqualTo(403);
    assertThat(viewer.get(ADMIN + "/traps/overrides").status()).isEqualTo(403);
    assertThat(viewer.get(ADMIN + "/traps/unmatched-sources").status()).isEqualTo(403);
    assertThat(viewer.put(ADMIN + "/traps/settings", Map.of("enabled", false)).status())
        .isEqualTo(403);

    // Top unmatched sources.
    JsonNode sources = admin.get(ADMIN + "/traps/unmatched-sources").json().path("data");
    assertThat(sources.size()).isEqualTo(1);
    assertThat(sources.get(0).path("source").asString()).isEqualTo("127.0.0.20");
    assertThat(sources.get(0).path("count").asLong()).isEqualTo(1);
    assertThat(sources.get(0).path("last_trap_oid").asString()).isEqualTo(LINK_DOWN);
    assertThat(sources.get(0).path("rewritten").asBoolean()).isFalse();

    // Overrides: the enterprise trap becomes critical, coldStart is ignored (counted, not stored).
    Map<String, Object> o1 = new LinkedHashMap<>();
    o1.put("trap_oid", ENTERPRISE + ".0.42");
    o1.put("severity", "critical");
    Map<String, Object> o2 = new LinkedHashMap<>();
    o2.put("trap_oid", COLD_START);
    o2.put("ignored", true);
    ApiResponse put = admin.put(ADMIN + "/traps/overrides", Map.of("overrides", List.of(o1, o2)));
    assertThat(put.status()).as(put.toString()).isEqualTo(200);
    JsonNode overrides = admin.get(ADMIN + "/traps/overrides").json().path("data");
    assertThat(overrides.size()).isEqualTo(2);
    assertThat(
            admin
                .put(
                    ADMIN + "/traps/overrides",
                    Map.of("overrides", List.of(Map.of("trap_oid", "linkDown", "ignored", true))))
                .status())
        .isEqualTo(400);
    try (FakeTrapSender other = sender("127.0.0.8");
        FakeTrapSender sw = sender("127.0.0.7")) {
      sw.v2cTrap(
          community,
          Oid.parse(COLD_START),
          List.of(FakeTrapSender.text("1.3.6.1.4.1.99999.9.2.0", "boot")));
      other.v1Trap(
          community,
          Oid.parse(ENTERPRISE),
          6,
          42,
          ip("127.0.0.9"),
          4343L,
          List.of(FakeTrapSender.text("1.3.6.1.4.1.99999.2.1.0", "fan 3 failed")));
    }
    JsonNode critical = awaitTrap(t -> "critical".equals(t.path("severity").asString()));
    assertThat(critical.path("trap_oid").asString()).isEqualTo(ENTERPRISE + ".0.42");
    assertThat(hasVarbindValue(critical.path("id").asString(), "fan 3 failed")).isTrue();
    // The ignored coldStart was handled before the later trap (one queue, one writer).
    assertThat(list(admin, "&q=" + COLD_START).size()).isZero();
    assertThat(admin.put(ADMIN + "/traps/overrides", Map.of("overrides", List.of())).status())
        .isEqualTo(200);

    // Settings changes are audited without secrets; retention bounds.
    assertThat(admin.put(ADMIN + "/traps/settings", Map.of("retention_days", 6)).status())
        .isEqualTo(400);
    ApiResponse ret = admin.put(ADMIN + "/traps/settings", Map.of("retention_days", 14));
    assertThat(ret.status()).as(ret.toString()).isEqualTo(200);
    assertThat(ret.json().path("data").path("retention_days").asInt()).isEqualTo(14);
    List<AuditLog.Row> rows = AuditLog.rows(env, "NDM_TRAP_SETTINGS_CHANGED");
    assertThat(rows).hasSizeGreaterThanOrEqualTo(2);
    AuditLog.Row last = rows.get(rows.size() - 1);
    assertThat(last.result()).isEqualTo("success");
    assertThat(last.after()).contains("14");
    noSecret(String.valueOf(last.before()) + last.after());
    String ttl =
        env.clickHouse(io.argos.storage.clickhouse.Account.READER)
            .scalar(
                "SELECT engine_full FROM system.tables WHERE database = 'argos'"
                    + " AND name = 'ndm_trap'");
    assertThat(ttl).contains("toIntervalDay(14)");
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SV-348d net-snmp snmptrap v2c and snmpinform v3 from a container: stored, inform answered")
  @SuppressWarnings("deprecation") // withDockerfilePath keeps test/ndm as the build context
  void netSnmp() throws Exception {
    Path context =
        Path.of(System.getProperty("argos.repositoryRoot", "..")).resolve("test/ndm").normalize();
    ImageFromDockerfile image =
        new ImageFromDockerfile("argos-test/snmpsim", false)
            .withFileFromPath(".", context)
            .withDockerfilePath("snmpsim/Dockerfile");
    try (GenericContainer<?> c =
        new GenericContainer<>(image)
            .withLabel(ServerTestEnvironment.CONTAINER_LABEL, "trap-sender")
            .withExtraHost("host.docker.internal", "host-gateway")
            .withCreateContainerCmdModifier(
                cmd -> {
                  cmd.withEntrypoint("sh", "-c", "echo argos-trap-sender-ready; exec sleep 900");
                  Objects.requireNonNull(cmd.getHostConfig()).withMemory(256L << 20);
                })
            .waitingFor(Wait.forLogMessage("(?s).*argos-trap-sender-ready.*", 1))
            .withStartupTimeout(Duration.ofMinutes(10))) {
      c.start();
      String target = "host.docker.internal:" + port;
      ExecResult trap =
          c.execInContainer(
              "env",
              "MIBS=",
              "HOME=/tmp",
              "SNMP_PERSISTENT_DIR=/tmp/snmp",
              "snmptrap",
              "-v",
              "2c",
              "-c",
              dockerCommunity,
              target,
              "",
              LINK_DOWN,
              IF_INDEX + "7",
              "i",
              "7",
              "1.3.6.1.6.3.18.1.3.0",
              "a",
              "127.0.0.9");
      assertThat(trap.getExitCode()).as("snmptrap: %s", trap.getStderr()).isZero();
      JsonNode v2 =
          awaitTrap(
              t ->
                  "trap_address".equals(t.path("match_method").asString())
                      && "v2c".equals(t.path("version").asString()));
      assertThat(v2.path("device_entity_id").asString()).isEqualTo(routerEntity);
      assertThat(v2.path("trap_name").asString()).isEqualTo("linkDown");

      ExecResult inform =
          c.execInContainer(
              "env",
              "MIBS=",
              "HOME=/tmp",
              "SNMP_PERSISTENT_DIR=/tmp/snmp",
              "snmpinform",
              "-v",
              "3",
              "-u",
              v3User,
              "-l",
              "authPriv",
              "-a",
              "SHA-256",
              "-A",
              authPass,
              "-x",
              "AES",
              "-X",
              privPass,
              "-e",
              "0x" + engineId,
              "-r",
              "2",
              "-t",
              "5",
              target,
              "",
              LINK_UP,
              IF_INDEX + "8",
              "i",
              "8",
              "1.3.6.1.6.3.18.1.3.0",
              "a",
              "127.0.0.9");
      assertThat(inform.getExitCode())
          .as("snmpinform acknowledged: %s", inform.getStderr())
          .isZero();
      JsonNode v3 =
          awaitTrap(
              t ->
                  "trap_address".equals(t.path("match_method").asString())
                      && "v3".equals(t.path("version").asString()));
      assertThat(v3.path("device_entity_id").asString()).isEqualTo(routerEntity);
      assertThat(v3.path("trap_oid").asString()).isEqualTo(LINK_UP);
      assertThat(v3.path("flags").toString()).contains("inform");
      noSecret(trap.getStdout() + trap.getStderr() + inform.getStdout() + inform.getStderr());
    }
  }

  @Test
  @Order(4)
  @DisplayName("T-SV-348e switched off: the port is closed at once, stored traps stay readable")
  void off() {
    ApiResponse r = admin.put(ADMIN + "/traps/settings", Map.of("enabled", false));
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    Awaitility.await()
        .atMost(Duration.ofSeconds(15))
        .until(
            () ->
                !admin
                    .get(ADMIN + "/traps/settings")
                    .json()
                    .path("data")
                    .path("listening")
                    .asBoolean());
    assertThat(admin.get(ADMIN + "/traps/settings").json().path("data").path("bound_port").asInt())
        .isZero();
    assertThat(list(admin, "").size()).isPositive();
  }
}
