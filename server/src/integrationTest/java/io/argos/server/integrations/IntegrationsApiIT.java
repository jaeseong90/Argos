/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.auth.Role;
import io.argos.server.config.IntegrationLogs;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.AuditLog;
import io.argos.server.testing.auth.TestUsers;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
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
 * T-SV-147: the database monitoring administration end to end (ADR-0011 C-295 (4), SEC-100) on the
 * real server with PostgreSQL and ClickHouse: the monitored database is the test's own PostgreSQL
 * reached with a non-superuser monitoring account. Create (validation, write-only password,
 * envelope at rest, audit), the runner connects and reports the health, changes that need the
 * password again, the dry test with the stored or a wrong password, the drivers and items catalogs,
 * duplicates, deletion; no password in a response, the audit or the server log.
 */
@Tag("integration")
@Tag("req:C-295")
@Tag("req:SEC-100")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class IntegrationsApiIT {

  static final String BASE = "/api/v1/admin/integrations";

  private static final SecureRandom RANDOM = new SecureRandom();

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ApiTestClient admin;
  private static String monPassword;
  private static String host;
  private static int port;
  private static String targetId;
  private static long logOffset;
  private static Path dir;

  @BeforeAll
  static void start() throws Exception {
    IntegrationLogs.ensureLogPath();
    logOffset = IntegrationLogs.offset();
    env = ServerTestEnvironment.start();
    dir = Files.createTempDirectory("argos-integrations-api");
    Path drivers = Files.createDirectories(dir.resolve("drivers"));
    // A jar that names the MySQL driver class but holds no loadable class: listed, not usable.
    try (OutputStream os = Files.newOutputStream(drivers.resolve("mysql-connector-j-9.1.0.jar"));
        JarOutputStream jar = new JarOutputStream(os)) {
      jar.putNextEntry(new JarEntry("com/mysql/cj/jdbc/Driver.class"));
      jar.write(new byte[] {1, 2, 3});
      jar.closeEntry();
    }
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    p.put("argos.integrations.driver-dir", drivers.toString());
    p.put("argos.integrations.work-dir", dir.resolve("work").toString());
    server = ArgosTestServer.start(env, p);
    TestUsers.TestUser user =
        new TestUsers(env).create(Role.ADMIN, o -> o.mustChangePassword(false));
    admin = server.client();
    assertThat(admin.login(user.username(), user.password()).status()).isEqualTo(200);

    monPassword =
        "Mon9" + Long.toHexString(RANDOM.nextLong()) + Long.toHexString(RANDOM.nextLong());
    var pg = env.postgresContainer();
    host = pg.getHost();
    port = pg.getMappedPort(5432);
    try (Connection c =
            DriverManager.getConnection(
                "jdbc:postgresql://" + host + ":" + port + "/postgres",
                pg.getUsername(),
                pg.getPassword());
        Statement st = c.createStatement()) {
      st.execute("CREATE ROLE argos_dbm_it LOGIN PASSWORD '" + monPassword + "'");
      st.execute("GRANT pg_monitor TO argos_dbm_it");
    }
  }

  @AfterAll
  static void stop() throws Exception {
    try {
      String log = IntegrationLogs.since(logOffset);
      assertThat(log).as("server log").doesNotContain(monPassword);
    } finally {
      if (server != null) {
        server.close();
      }
      if (env != null) {
        env.close();
      }
    }
  }

  private static Map<String, Object> body(String name, String h, String password, String tls) {
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("vendor", "postgresql");
    b.put("name", name);
    b.put("host", h);
    b.put("port", port);
    b.put("username", "argos_dbm_it");
    if (password != null) {
      b.put("password", password);
    }
    b.put("tls_mode", tls);
    return b;
  }

  private static void noSecret(ApiResponse r) {
    assertThat(r.body()).doesNotContain(monPassword);
  }

  @Test
  @Order(0)
  @DisplayName(
      "T-SV-147a validation: missing and invalid fields answer 400 with the field and a code")
  void validation() {
    ApiResponse missing = admin.post(BASE + "/targets", Map.of("vendor", "postgresql"));
    assertThat(missing.status()).isEqualTo(400);
    Map<String, Object> aurora = body("x", "db1.example.com", "pw", "verify_full");
    aurora.put("vendor", "oracle");
    aurora.put("oracle_service", "ORCL");
    aurora.put("variant", "aws_aurora");
    ApiResponse variant = admin.post(BASE + "/targets", aurora);
    assertThat(variant.status()).isEqualTo(400);
    assertThat(variant.body()).contains("variant").contains("not_supported");
    Map<String, Object> badHost = body("x", "db;x", "pw", "disable");
    assertThat(admin.post(BASE + "/targets", badHost).body()).contains("host");
    Map<String, Object> noPw = body("x", "db1.example.com", null, "disable");
    assertThat(admin.post(BASE + "/targets", noPw).body())
        .contains("password")
        .contains("required");
  }

  @Test
  @Order(1)
  @DisplayName(
      "T-SV-147b create: 201 with password_set only, the envelope at rest, the audit row without"
          + " the password; the runner connects and reports ok with the server version")
  void create() throws Exception {
    ApiResponse r = admin.post(BASE + "/targets", body("orders-db", host, monPassword, "disable"));
    assertThat(r.status()).as(r.toString()).isEqualTo(201);
    noSecret(r);
    JsonNode t = r.json().path("data");
    targetId = t.path("target_id").asString();
    assertThat(t.path("password_set").asBoolean()).isTrue();
    assertThat(t.has("password")).isFalse();
    assertThat(t.path("driver").asString()).isEqualTo("auto");
    assertThat(t.path("variant").asString()).isEqualTo("self_hosted");
    String identity = "postgresql://" + TargetRules.host(host) + ":" + port;
    assertThat(t.path("identity_key").asString()).isEqualTo(identity);
    assertThat(t.path("entity_id").asString())
        .isEqualTo(
            EntityIds.format(
                EntityIds.of(io.argos.server.entity.api.EntityKind.DATABASE, identity)));
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps =
            c.prepareStatement(
                "SELECT password_enc FROM argos.integration_targets WHERE id = ?::uuid")) {
      ps.setString(1, targetId);
      try (ResultSet rs = ps.executeQuery()) {
        assertThat(rs.next()).isTrue();
        String stored = new String(rs.getBytes(1), StandardCharsets.UTF_8);
        assertThat(stored).startsWith("v1:").doesNotContain(monPassword);
      }
    }
    List<AuditLog.Row> audit = AuditLog.rows(env, "INTEGRATION_TARGET_CREATED");
    assertThat(audit)
        .singleElement()
        .satisfies(
            a -> {
              assertThat(a.targetId()).isEqualTo(targetId);
              assertThat(a.after()).contains("argos_dbm_it").doesNotContain(monPassword);
            });

    Awaitility.await()
        .atMost(Duration.ofSeconds(30))
        .pollInterval(Duration.ofMillis(500))
        .until(() -> "connected".equals(health().path("status").path("state").asString()));
    JsonNode h = health();
    assertThat(h.path("status").path("overall").asString()).isEqualTo("ok");
    assertThat(h.path("server_version").asString()).startsWith("16.");
    assertThat(h.path("driver_in_use").asString()).isEqualTo("shipped");
    assertThat(h.path("driver_support").asString()).isEqualTo("supported");
    JsonNode item = h.path("items").get(0);
    assertThat(item.path("item").asString()).isEqualTo("connection");
    assertThat(item.path("facts").path("server_version").asString()).startsWith("PostgreSQL 16");

    EntityRegistry entities =
        server.context().getBeanProvider(EntityRegistry.class).getIfAvailable();
    if (entities != null) {
      assertThat(
              entities.find(EntityIds.of(io.argos.server.entity.api.EntityKind.DATABASE, identity)))
          .hasValueSatisfying(
              e -> {
                // The producer tag; db_vendor and db_instance are the catalog's computed keys.
                assertThat(e.tags()).containsEntry("db_variant", "self_hosted");
                assertThat(e.name()).isEqualTo("orders-db");
              });
    }
  }

  private static JsonNode health() {
    ApiResponse r = admin.get(BASE + "/targets/" + targetId + "/health");
    assertThat(r.status()).isEqualTo(200);
    noSecret(r);
    return r.json().path("data");
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SV-147g /databases/{entityId}/monitoring: administrators see monitored, ok and the item"
          + " status without secrets; a viewer who may not see the database gets 404; a"
          + " non-database or malformed id 404 or 400")
  void monitoringRead() throws Exception {
    String identity = "postgresql://" + TargetRules.host(host) + ":" + port;
    String entityId =
        EntityIds.format(EntityIds.of(io.argos.server.entity.api.EntityKind.DATABASE, identity));
    ApiResponse bad = admin.get("/api/v1/databases/x1/monitoring");
    assertThat(bad.status()).isEqualTo(400);
    if (server.context().getBeanProvider(EntityRegistry.class).getIfAvailable() == null) {
      // Without the entity catalog every database answers 404.
      assertThat(admin.get("/api/v1/databases/" + entityId + "/monitoring").status())
          .isEqualTo(404);
      return;
    }
    ApiResponse r = admin.get("/api/v1/databases/" + entityId + "/monitoring");
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    noSecret(r);
    JsonNode m = r.json().path("data");
    assertThat(m.path("monitored").asBoolean()).isTrue();
    assertThat(m.path("overall").asString()).isEqualTo("ok");
    JsonNode instance = m.path("instances").get(0);
    assertThat(instance.path("role").asString()).isEqualTo("instance");
    assertThat(instance.path("items").get(0).path("item").asString()).isEqualTo("connection");
    assertThat(r.body()).doesNotContain("argos_dbm_it").doesNotContain("password");

    // A viewer of the listed application scope without grants: no service that uses the
    // database, no team (C-289). Viewers of the all scope see every entity.
    TestUsers.TestUser viewer =
        new TestUsers(env).create(Role.VIEWER, o -> o.mustChangePassword(false));
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps =
            c.prepareStatement("UPDATE argos.users SET app_scope = 'listed' WHERE id = ?")) {
      ps.setObject(1, viewer.id());
      assertThat(ps.executeUpdate()).isEqualTo(1);
    }
    ApiTestClient v = server.client();
    assertThat(v.login(viewer.username(), viewer.password()).status()).isEqualTo(200);
    assertThat(v.get("/api/v1/databases/" + entityId + "/monitoring").status()).isEqualTo(404);
    assertThat(admin.get("/api/v1/databases/12345/monitoring").status()).isEqualTo(404);
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SV-147c changes: a rename keeps the password; a new host or a weaker TLS mode without"
          + " the password answers 400 required_for_destination_change; duplicates 409")
  void changes() {
    ApiResponse rename =
        admin.put(BASE + "/targets/" + targetId, body("orders-primary", host, null, "disable"));
    assertThat(rename.status()).as(rename.toString()).isEqualTo(200);
    assertThat(rename.json().path("data").path("name").asString()).isEqualTo("orders-primary");
    ApiResponse moved =
        admin.put(
            BASE + "/targets/" + targetId,
            body("orders-primary", "db9.example.com", null, "disable"));
    assertThat(moved.status()).isEqualTo(400);
    assertThat(moved.body()).contains("required_for_destination_change");
    ApiResponse stronger =
        admin.put(BASE + "/targets/" + targetId, body("orders-primary", host, null, "verify_full"));
    assertThat(stronger.status()).as("a stronger TLS mode keeps the password").isEqualTo(200);
    ApiResponse weaker =
        admin.put(BASE + "/targets/" + targetId, body("orders-primary", host, null, "disable"));
    assertThat(weaker.status()).isEqualTo(400);
    ApiResponse back =
        admin.put(
            BASE + "/targets/" + targetId, body("orders-primary", host, monPassword, "disable"));
    assertThat(back.status()).isEqualTo(200);
    noSecret(back);
    assertThat(AuditLog.rows(env, "INTEGRATION_TARGET_UPDATED"))
        .hasSize(3)
        .allSatisfy(
            a -> assertThat(a.after()).doesNotContain(monPassword).contains("password_changed"));

    ApiResponse dupName =
        admin.post(BASE + "/targets", body("ORDERS-PRIMARY", "db7.example.com", "x1", "disable"));
    assertThat(dupName.status()).isEqualTo(409);
    ApiResponse dupInstance = admin.post(BASE + "/targets", body("other", host, "x1", "disable"));
    assertThat(dupInstance.status()).isEqualTo(409);
    assertThat(dupInstance.body()).contains("duplicate_instance");
  }

  @Test
  @Order(4)
  @DisplayName(
      "T-SV-147d dry test: the stored password for the same destination, a wrong password fails"
          + " auth_failed without echoing it, another host without a password is refused; audited")
  void test() {
    Map<String, Object> same = body(null, host, null, "disable");
    same.remove("name");
    same.put("target_id", targetId);
    ApiResponse ok = admin.post(BASE + "/targets/test", same);
    assertThat(ok.status()).as(ok.toString()).isEqualTo(200);
    assertThat(ok.json().path("data").path("status").asString()).isEqualTo("ok");
    assertThat(ok.json().path("data").path("server_version").asString()).startsWith("16.");
    noSecret(ok);

    String wrong = "Wrong" + Long.toHexString(RANDOM.nextLong());
    Map<String, Object> bad = body(null, host, wrong, "disable");
    bad.remove("name");
    ApiResponse failed = admin.post(BASE + "/targets/test", bad);
    assertThat(failed.status()).isEqualTo(200);
    assertThat(failed.json().path("data").path("status").asString()).isEqualTo("failed");
    assertThat(failed.json().path("data").path("reason").asString()).isEqualTo(Reasons.AUTH_FAILED);
    assertThat(failed.body()).doesNotContain(wrong);

    Map<String, Object> elsewhere = body(null, "db9.example.com", null, "disable");
    elsewhere.remove("name");
    elsewhere.put("target_id", targetId);
    ApiResponse refused = admin.post(BASE + "/targets/test", elsewhere);
    assertThat(refused.status()).isEqualTo(400);
    assertThat(refused.body()).contains("required_for_destination_change");
    assertThat(AuditLog.rows(env, "INTEGRATION_TARGET_TESTED"))
        .hasSizeGreaterThanOrEqualTo(2)
        .allSatisfy(a -> assertThat(String.valueOf(a.after()) + a.reason()).doesNotContain(wrong));
  }

  @Test
  @Order(5)
  @DisplayName(
      "T-SV-147e drivers: shipped PostgreSQL and SQL Server with their supported versions and the"
          + " target using PostgreSQL; a broken MySQL jar listed with its SHA-256, not usable;"
          + " items catalog")
  void drivers() {
    ApiResponse r = admin.get(BASE + "/drivers");
    assertThat(r.status()).isEqualTo(200);
    JsonNode d = r.json().path("data");
    assertThat(d.path("directory_state").asString()).isIn("ok", "insecure_permissions");
    JsonNode pg = vendor(d, "postgresql");
    assertThat(pg.path("shipped").asBoolean()).isTrue();
    JsonNode shipped = pg.path("candidates").get(0);
    assertThat(shipped.path("id").asString()).isEqualTo("shipped");
    assertThat(shipped.path("supported_servers").asString()).isEqualTo("8.4+");
    assertThat(shipped.path("used_by").get(0).path("target_id").asString()).isEqualTo(targetId);
    JsonNode sqlServer = vendor(d, "sqlserver").path("candidates").get(0);
    assertThat(sqlServer.path("usable").asBoolean()).isTrue();
    assertThat(sqlServer.path("version").asString()).startsWith("13.");
    JsonNode mysql = vendor(d, "mysql").path("candidates").get(0);
    assertThat(mysql.path("id").asString()).isEqualTo("mysql-connector-j-9.1.0.jar");
    assertThat(mysql.path("usable").asBoolean()).isFalse();
    assertThat(mysql.path("reason").asString()).isEqualTo(Reasons.DRIVER_LOAD_FAILED);
    assertThat(mysql.path("jar").path("sha256").asString()).hasSize(64);
    assertThat(vendor(d, "oracle").path("candidates").size()).isZero();

    ApiResponse items = admin.get(BASE + "/items");
    assertThat(items.json().path("data").get(0).path("id").asString()).isEqualTo("connection");
    assertThat(items.json().path("data").get(0).path("optional").asBoolean()).isFalse();
  }

  private static JsonNode vendor(JsonNode drivers, String vendor) {
    for (JsonNode v : drivers.path("vendors")) {
      if (vendor.equals(v.path("vendor").asString())) {
        return v;
      }
    }
    throw new AssertionError("no vendor " + vendor);
  }

  @Test
  @Order(6)
  @DisplayName(
      "T-SV-147f list and delete: the list shows the status; delete 204, then 404; audited")
  void listAndDelete() {
    ApiResponse list = admin.get(BASE + "/targets");
    assertThat(list.status()).isEqualTo(200);
    noSecret(list);
    assertThat(list.json().path("data").get(0).path("status").path("state").asString())
        .isNotBlank();
    assertThat(admin.delete(BASE + "/targets/" + targetId).status()).isEqualTo(204);
    assertThat(admin.get(BASE + "/targets/" + targetId).status()).isEqualTo(404);
    assertThat(admin.get(BASE + "/targets/not-a-uuid").status()).isEqualTo(400);
    assertThat(AuditLog.rows(env, "INTEGRATION_TARGET_DELETED"))
        .singleElement()
        .satisfies(a -> assertThat(a.before()).doesNotContain(monPassword));
  }
}
