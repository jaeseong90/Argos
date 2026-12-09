/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.auth.Role;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.AuditLog;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.snmp.FakeSnmpAgent;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
 * T-SV-329: network device administration end to end (ADR-0011 C-307, SEC-120, SEC-122) on the real
 * server with PostgreSQL and ClickHouse; devices are in-JVM fake agents on loopback ({@code
 * argos.testing.ndm-allow-loopback=true}). No packet leaves loopback: refused addresses are never
 * stored (documentation and multicast ranges only).
 */
@Tag("integration")
@Tag("req:C-307")
@Tag("req:SEC-120")
@Tag("req:SEC-122")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class NetworkAdminApiIT {

  static final String BASE = "/api/v1/admin/network";

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ApiTestClient admin;
  private static ApiTestClient viewer;
  private static FakeSnmpAgent agent;
  private static String community;
  private static String authPass;
  private static String privPass;
  private static String credentialId;
  private static String deviceId;
  private static String deviceEntity;

  @BeforeAll
  static void start() {
    env = ServerTestEnvironment.start();
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    p.put("argos.testing.ndm-allow-loopback", "true");
    server = ArgosTestServer.start(env, p);
    TestUsers users = new TestUsers(env);
    TestUsers.TestUser a = users.create(Role.ADMIN, o -> o.mustChangePassword(false));
    TestUsers.TestUser v = users.create(Role.VIEWER, o -> o.mustChangePassword(false));
    admin = server.client();
    assertThat(admin.login(a.username(), a.password()).status()).isEqualTo(200);
    viewer = server.client().newBrowser();
    assertThat(viewer.login(v.username(), v.password()).status()).isEqualTo(200);
    community = NdmItData.secret("comm-");
    authPass = NdmItData.secret("auth-");
    privPass = NdmItData.secret("priv-");
    agent = NdmItData.agent(community, "sw-admin-it");
  }

  @AfterAll
  static void stop() {
    try {
      if (agent != null) {
        agent.close();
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

  private static void noSecret(String text) {
    assertThat(text).doesNotContain(community).doesNotContain(authPass).doesNotContain(privPass);
  }

  @Test
  @Order(0)
  @DisplayName("T-SV-329c credentials are write-only: no secret in responses, rows or audit")
  void credentials() throws Exception {
    assertThat(viewer.get(BASE + "/credentials").status()).isEqualTo(403);
    credentialId = NdmItData.v2cCredential(admin, "it-v2c", community);
    Map<String, Object> v3 = new LinkedHashMap<>();
    v3.put("name", "it-v3");
    v3.put("version", "v3");
    v3.put("user", "ops");
    v3.put("auth_protocol", "sha256");
    v3.put("auth_passphrase", authPass);
    v3.put("priv_protocol", "aes128");
    v3.put("priv_passphrase", privPass);
    v3.put("scope", List.of("127.0.0.0/24"));
    ApiResponse created = admin.post(BASE + "/credentials", v3);
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    JsonNode c = created.json().path("data");
    assertThat(c.path("auth_passphrase_set").asBoolean()).isTrue();
    assertThat(c.path("priv_passphrase_set").asBoolean()).isTrue();
    assertThat(c.path("security_level").asString()).isEqualTo("auth_priv");
    assertThat(c.has("auth_passphrase")).isFalse();
    String v3Id = c.path("id").asString();
    // No protocol: refused (no silent MD5/DES fall-back), aes256 without its key extension refused.
    Map<String, Object> bad = new LinkedHashMap<>(v3);
    bad.put("name", "it-v3-bad");
    bad.remove("auth_protocol");
    assertThat(admin.post(BASE + "/credentials", bad).body()).contains("auth_protocol");
    bad.put("auth_protocol", "sha256");
    bad.put("priv_protocol", "aes256");
    assertThat(admin.post(BASE + "/credentials", bad).body()).contains("priv_protocol");
    // A wider scope needs the secrets again; a narrower one does not.
    ApiResponse wider =
        admin.put(BASE + "/credentials/" + v3Id, Map.of("scope", List.of("127.0.0.0/8")));
    assertThat(wider.status()).isEqualTo(400);
    assertThat(wider.body()).contains("secret_required_for_wider_scope");
    ApiResponse narrower =
        admin.put(BASE + "/credentials/" + v3Id, Map.of("scope", List.of("127.0.0.0/25")));
    assertThat(narrower.status()).as(narrower.toString()).isEqualTo(200);
    ApiResponse list = admin.get(BASE + "/credentials");
    assertThat(list.status()).isEqualTo(200);
    noSecret(list.body());
    noSecret(created.body());
    try (Connection conn = env.connect(PgAccount.APP);
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT community_enc, auth_key_enc, priv_key_enc FROM argos.ndm_credentials")) {
      try (ResultSet rs = ps.executeQuery()) {
        int rows = 0;
        while (rs.next()) {
          rows++;
          for (int i = 1; i <= 3; i++) {
            byte[] b = rs.getBytes(i);
            if (b != null) {
              String stored = new String(b, StandardCharsets.UTF_8);
              assertThat(stored).startsWith("v1:");
              noSecret(stored);
            }
          }
        }
        assertThat(rows).isEqualTo(2);
      }
    }
    for (String event : List.of("NDM_CREDENTIAL_CREATED", "NDM_CREDENTIAL_UPDATED")) {
      List<AuditLog.Row> rows = AuditLog.rows(env, event);
      assertThat(rows).isNotEmpty();
      for (AuditLog.Row r : rows) {
        noSecret(String.valueOf(r.before()) + r.after());
      }
    }
    ApiResponse deleted = admin.delete(BASE + "/credentials/" + v3Id);
    assertThat(deleted.status()).isEqualTo(204);
    assertThat(AuditLog.rows(env, "NDM_CREDENTIAL_DELETED")).hasSize(1);
  }

  @Test
  @Order(1)
  @DisplayName(
      "T-SV-329a device create, read, change; refused addresses (host name, multicast) are 400"
          + " and never stored")
  void devices() {
    ApiResponse host = admin.post(BASE + "/devices", Map.of("address", "switch.example.com"));
    assertThat(host.status()).isEqualTo(400);
    assertThat(host.body()).contains("not_an_ip_literal");
    ApiResponse multicast = admin.post(BASE + "/devices", Map.of("address", "224.0.0.9"));
    assertThat(multicast.status()).isEqualTo(400);
    assertThat(multicast.body()).contains("address_blocked_multicast");
    ApiResponse outOfScope =
        admin.post(
            BASE + "/devices", Map.of("address", "192.0.2.10", "credential_id", credentialId));
    assertThat(outOfScope.status()).isEqualTo(400);
    assertThat(outOfScope.body()).contains("credential_out_of_scope");
    ApiResponse r = NdmItData.device(admin, "127.0.0.1", agent.port(), "sw-admin-it", credentialId);
    assertThat(r.status()).as(r.toString()).isEqualTo(201);
    JsonNode d = r.json().path("data");
    deviceId = d.path("device_id").asString();
    deviceEntity = d.path("entity_id").asString();
    assertThat(d.path("identity_key").asString()).isEqualTo("default/127.0.0.1:" + agent.port());
    assertThat(d.path("items").path("snmp_reachability").path("interval_seconds").asInt())
        .isEqualTo(10);
    ApiResponse dup =
        NdmItData.device(admin, "127.0.0.1", agent.port(), "sw-admin-dup", credentialId);
    assertThat(dup.status()).isEqualTo(409);
    ApiResponse badInterval =
        admin.put(
            BASE + "/devices/" + deviceId,
            Map.of(
                "address",
                "127.0.0.1",
                "items",
                Map.of("snmp_interfaces", Map.of("enabled", true, "interval_seconds", 7))));
    assertThat(badInterval.status()).isEqualTo(400);
    ApiResponse renamed =
        admin.put(
            BASE + "/devices/" + deviceId,
            Map.of("address", "127.0.0.1", "port", agent.port(), "name", "sw-admin-renamed"));
    assertThat(renamed.status()).as(renamed.toString()).isEqualTo(200);
    assertThat(renamed.json().path("data").path("name").asString()).isEqualTo("sw-admin-renamed");
    assertThat(admin.get(BASE + "/devices/" + deviceId).status()).isEqualTo(200);
    assertThat(admin.get(BASE + "/devices").json().path("data").size()).isEqualTo(1);
    assertThat(viewer.get(BASE + "/devices").status()).isEqualTo(403);
    ApiResponse test =
        admin.post(
            BASE + "/devices/test",
            Map.of("address", "127.0.0.1", "port", agent.port(), "credential_id", credentialId));
    assertThat(test.status()).as(test.toString()).isEqualTo(200);
    JsonNode t = test.json().path("data");
    assertThat(t.path("ok").asBoolean()).as(t.toString()).isTrue();
    assertThat(t.path("sys_name").asString()).isEqualTo("sw-admin-it");
    noSecret(test.body());
  }

  @Test
  @Order(2)
  @DisplayName("T-SV-329b CSV import: dry run stores nothing, rows are validated, 500 rows at most")
  void importCsv() throws Exception {
    String csv =
        """
        address,port,name,credential
        127.0.0.2,1161,csv-a,it-v2c
        127.0.0.3,1161,csv-b,it-v2c
        not-an-ip,161,csv-c,it-v2c
        """;
    ApiResponse dry = admin.post(BASE + "/devices/import", Map.of("csv", csv, "dry_run", true));
    assertThat(dry.status()).as(dry.toString()).isEqualTo(200);
    JsonNode d = dry.json().path("data");
    assertThat(d.path("dry_run").asBoolean()).isTrue();
    assertThat(d.path("rows").asInt()).isEqualTo(3);
    assertThat(d.path("created").asInt()).isEqualTo(2);
    assertThat(d.path("refused").path("3").asString()).isEqualTo("not_an_ip_literal");
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps =
            c.prepareStatement("SELECT count(*) FROM argos.ndm_devices WHERE source = 'csv'")) {
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        assertThat(rs.getInt(1)).isZero();
      }
    }
    StringBuilder big = new StringBuilder("address\n");
    for (int i = 0; i < 501; i++) {
      big.append("127.0.1.").append(i % 250 + 1).append('\n');
    }
    ApiResponse tooMany = admin.post(BASE + "/devices/import", Map.of("csv", big.toString()));
    assertThat(tooMany.status()).isEqualTo(400);
    assertThat(tooMany.body()).contains("limit_exceeded");
    assertThat(AuditLog.rows(env, "NDM_DEVICE_IMPORTED")).isNotEmpty();
  }

  @Test
  @Order(3)
  @DisplayName("T-SV-329d interface override: critical and expected speed stored and audited")
  void interfaceOverride() {
    Awaitility.await()
        .atMost(Duration.ofSeconds(60))
        .pollInterval(Duration.ofSeconds(1))
        .until(
            () ->
                admin
                        .get(
                            "/api/v1/network/devices/"
                                + deviceEntity
                                + "/interfaces?monitored=true")
                        .json()
                        .path("data")
                        .size()
                    > 0);
    JsonNode first =
        admin
            .get("/api/v1/network/devices/" + deviceEntity + "/interfaces?monitored=true")
            .json()
            .path("data")
            .get(0);
    String entity = first.path("entity_id").asString();
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("critical", true);
    body.put("expected_speed", 1_000_000_000L);
    ApiResponse r = admin.put(BASE + "/interfaces/" + entity, body);
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    JsonNode row = r.json().path("data");
    assertThat(row.path("critical_override").asBoolean()).isTrue();
    assertThat(row.path("critical").asBoolean()).isTrue();
    assertThat(row.path("expected_speed").asLong()).isEqualTo(1_000_000_000L);
    assertThat(admin.put(BASE + "/interfaces/" + entity, Map.of("metric_groups", "all")).status())
        .isEqualTo(400);
    assertThat(AuditLog.rows(env, "NDM_INTERFACE_OVERRIDE")).hasSize(1);
  }

  @Test
  @Order(4)
  @DisplayName("T-SV-329e dependencies: a cycle is refused, the parents are listed")
  void dependencies() {
    ApiResponse other = NdmItData.device(admin, "127.0.0.4", 1161, "dep-parent", credentialId);
    assertThat(other.status()).as(other.toString()).isEqualTo(201);
    String parent = other.json().path("data").path("device_id").asString();
    ApiResponse set =
        admin.put(
            BASE + "/devices/" + deviceId + "/dependencies", Map.of("parents", List.of(parent)));
    assertThat(set.status()).as(set.toString()).isEqualTo(200);
    assertThat(set.json().path("data").path("parents").get(0).path("device_id").asString())
        .isEqualTo(parent);
    ApiResponse cycle =
        admin.put(
            BASE + "/devices/" + parent + "/dependencies", Map.of("parents", List.of(deviceId)));
    assertThat(cycle.status()).isEqualTo(400);
    assertThat(cycle.body()).contains("cycle_or_depth");
    ApiResponse self =
        admin.put(
            BASE + "/devices/" + deviceId + "/dependencies", Map.of("parents", List.of(deviceId)));
    assertThat(self.status()).isEqualTo(400);
    assertThat(
            admin
                .get(BASE + "/devices/" + deviceId + "/dependencies")
                .json()
                .path("data")
                .path("parents")
                .size())
        .isEqualTo(1);
    assertThat(admin.delete(BASE + "/devices/" + parent).status()).isEqualTo(204);
  }

  @Test
  @Order(5)
  @DisplayName(
      "T-SV-329f audit rows of every change and test, no secret; profiles reload; delete answers"
          + " 204 then 404")
  void auditAndDelete() {
    ApiResponse reload = admin.post(BASE + "/profiles/reload", Map.of());
    assertThat(reload.status()).as(reload.toString()).isEqualTo(200);
    assertThat(admin.delete(BASE + "/devices/" + deviceId).status()).isEqualTo(204);
    assertThat(admin.get(BASE + "/devices/" + deviceId).status()).isEqualTo(404);
    for (String event :
        List.of(
            "NDM_DEVICE_CREATED",
            "NDM_DEVICE_UPDATED",
            "NDM_DEVICE_DELETED",
            "NDM_DEVICE_IMPORTED",
            "NDM_DEVICE_TESTED",
            "NDM_DEPENDENCY_CHANGED",
            "NDM_INTERFACE_OVERRIDE",
            "NDM_PROFILE_RELOADED",
            "NDM_CREDENTIAL_CREATED")) {
      List<AuditLog.Row> rows = AuditLog.rows(env, event);
      assertThat(rows).as(event).isNotEmpty();
      for (AuditLog.Row r : rows) {
        noSecret(String.valueOf(r.before()) + r.after() + r.reason());
      }
    }
    assertThat(AuditLog.rows(env, "NDM_DEVICE_TESTED").get(0).targetName()).isEqualTo("127.0.0.1");
  }

  @Test
  @Order(-1)
  @DisplayName(
      "T-SV-336d before any device the recommended network rules are listed without the hint;"
          + " viewers are refused")
  void recommendedBeforeDevices() {
    assertThat(viewer.get(BASE + "/recommended-rules").status()).isEqualTo(403);
    ApiResponse r = admin.get(BASE + "/recommended-rules");
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    JsonNode d = r.json().path("data");
    assertThat(d.path("devices").asInt()).isZero();
    assertThat(d.path("missing").asInt()).isEqualTo(16);
    assertThat(d.path("show_hint").asBoolean()).isFalse();
    assertThat(d.path("templates").size()).isEqualTo(17);
    for (JsonNode t : d.path("templates")) {
      assertThat(t.path("key").asString()).startsWith("ndm_");
      assertThat(t.path("created").asBoolean()).isFalse();
      assertThat(t.path("recommended").asBoolean())
          .as(t.path("key").asString())
          .isEqualTo(!"ndm_trap".equals(t.path("key").asString()));
    }
  }

  @Test
  @Order(6)
  @DisplayName(
      "T-SV-336a applying the recommended network rules creates the 16 recommended server rules"
          + " once (audited), the trap template only when named, and the hint goes away")
  void recommendedApply() {
    int devices = admin.get(BASE + "/devices").json().path("data").size();
    JsonNode before = admin.get(BASE + "/recommended-rules").json().path("data");
    assertThat(before.path("devices").asInt()).isEqualTo(devices);
    assertThat(before.path("show_hint").asBoolean()).isEqualTo(devices > 0);
    assertThat(viewer.post(BASE + "/recommended-rules/apply", Map.of()).status()).isEqualTo(403);

    ApiResponse applied = admin.post(BASE + "/recommended-rules/apply", Map.of());
    assertThat(applied.status()).as(applied.toString()).isEqualTo(200);
    assertThat(applied.json().path("data").path("created").size()).isEqualTo(16);
    assertThat(applied.json().path("data").path("skipped").size()).isZero();
    JsonNode after = admin.get(BASE + "/recommended-rules").json().path("data");
    assertThat(after.path("missing").asInt()).isZero();
    assertThat(after.path("show_hint").asBoolean()).isFalse();

    ApiResponse again =
        admin.post(
            BASE + "/recommended-rules/apply",
            Map.of("keys", List.of("ndm_trap", "ndm_device_down", "error_rate")));
    assertThat(again.status()).as(again.toString()).isEqualTo(200);
    assertThat(again.json().path("data").path("created").size()).isEqualTo(1);
    Map<String, String> skipped = new LinkedHashMap<>();
    again
        .json()
        .path("data")
        .path("skipped")
        .forEach(k -> skipped.put(k.path("key").asString(), k.path("reason").asString()));
    assertThat(skipped)
        .containsEntry("ndm_device_down", "exists")
        .containsEntry("error_rate", "unknown_template")
        .hasSize(2);
    for (JsonNode t :
        admin.get(BASE + "/recommended-rules").json().path("data").path("templates")) {
      assertThat(t.path("created").asBoolean()).as(t.path("key").asString()).isTrue();
    }
    // The rules are server rules with the ndm label the default inhibition rules match.
    int ndmRules = 0;
    for (JsonNode rule : admin.get("/api/v1/alerts/rules").json().path("data")) {
      if (rule.path("labels").has("ndm")) {
        ndmRules++;
      }
    }
    assertThat(ndmRules).isEqualTo(17);
    List<AuditLog.Row> created = new ArrayList<>();
    for (AuditLog.Row row : AuditLog.rows(env, "RULE_CREATED")) {
      if (String.valueOf(row.after()).contains("network_recommended")) {
        created.add(row);
      }
    }
    assertThat(created).hasSize(17);
  }

  @Test
  @Order(7)
  @DisplayName(
      "T-SV-306a T-SV-306b T-SV-306d connection test: every step with its result, reason and time"
          + " (address, scope, system, profile, sample against the agent; a silent port fails the"
          + " system step with timeout and stops), audited as NDM_DEVICE_TESTED with the result;"
          + " at most 10 tests per user and minute (429 with Retry-After)")
  void connectionTest() throws SocketException {
    ApiResponse good =
        admin.post(
            BASE + "/devices/test",
            Map.of("address", "127.0.0.1", "port", agent.port(), "credential_id", credentialId));
    assertThat(good.status()).as(good.toString()).isEqualTo(200);
    JsonNode g = good.json().path("data");
    List<String> steps = new ArrayList<>();
    for (JsonNode step : g.path("steps")) {
      steps.add(step.path("step").asString());
      assertThat(step.path("ok").asBoolean()).as(step.toString()).isTrue();
      assertThat(step.path("millis").asLong()).as(step.toString()).isNotNegative();
    }
    assertThat(steps).containsExactly("address", "scope", "system", "profile", "sample");
    assertThat(g.path("profile").asString()).isNotBlank();
    assertThat(g.path("missing_oids").isNumber()).isTrue();

    int silentPort;
    try (DatagramSocket probe = new DatagramSocket(0, InetAddress.getLoopbackAddress())) {
      silentPort = probe.getLocalPort();
    }
    ApiResponse silent =
        admin.post(
            BASE + "/devices/test",
            Map.of("address", "127.0.0.1", "port", silentPort, "credential_id", credentialId));
    assertThat(silent.status()).as(silent.toString()).isEqualTo(200);
    JsonNode s = silent.json().path("data");
    assertThat(s.path("ok").asBoolean()).isFalse();
    JsonNode last = s.path("steps").path(s.path("steps").size() - 1);
    assertThat(last.path("step").asString()).isEqualTo("system");
    assertThat(last.path("ok").asBoolean()).isFalse();
    assertThat(last.path("reason").asString()).isEqualTo("timeout");
    noSecret(silent.body());

    List<AuditLog.Row> tested = AuditLog.rows(env, "NDM_DEVICE_TESTED");
    assertThat(tested).extracting(AuditLog.Row::result).contains("success", "failure");
    for (AuditLog.Row row : tested) {
      noSecret(String.valueOf(row.before()) + row.after() + row.reason());
    }

    int ok = 0;
    ApiResponse limited = null;
    for (int i = 0; i < 11 && limited == null; i++) {
      ApiResponse r =
          admin.post(
              BASE + "/devices/test",
              Map.of("address", "127.0.0.1", "port", agent.port(), "credential_id", credentialId));
      if (r.status() == 429) {
        limited = r;
      } else {
        assertThat(r.status()).as(r.toString()).isEqualTo(200);
        ok++;
      }
    }
    assertThat(limited).as("the 11th test within a minute is refused").isNotNull();
    assertThat(ok).isLessThanOrEqualTo(10 - 2);
    assertThat(limited.header("Retry-After")).isPresent();
  }
}
