/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.security.integrations;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.security.SecuritySuiteAccess;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.alert.TestMasterKey;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.AuditLog;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * SEC-100 (ADR-0011 C-295 (4)): database monitoring targets are administrator objects, their
 * passwords are write-only and encrypted at rest, appear in no response, audit row or log, and are
 * sent only to the destination they were entered for. Real login sessions on the real server.
 */
@Tag("req:SEC-100")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class IntegrationTargetSecurityTest {

  private static final String BASE = "/api/v1/admin/integrations";
  private static final String SENTINEL = "ARGOS_SEED_dbm" + Long.toHexString(System.nanoTime());

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static Path dir;
  private static String targetId;

  @BeforeAll
  static void start() throws Exception {
    env = SecuritySuiteAccess.environment();
    dir = Files.createTempDirectory("argos-dbm-security");
    TestMasterKey key = TestMasterKey.create(dir);
    Map<String, Object> p = new LinkedHashMap<>();
    p.put(key.property(), key.file().toString());
    p.put("argos.integrations.driver-dir", dir.resolve("drivers").toString());
    p.put("argos.integrations.work-dir", dir.resolve("work").toString());
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    server = SecuritySuiteAccess.start(p);
  }

  @AfterAll
  static void stop() throws Exception {
    if (server != null) {
      server.close();
    }
    String log = Files.readString(SecuritySuiteAccess.logFile(), StandardCharsets.UTF_8);
    assertThat(log).as("server log").doesNotContain(SENTINEL);
  }

  private static Map<String, Object> body(String host, int port, String password) {
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("vendor", "postgresql");
    b.put("name", "sec-" + UUID.randomUUID());
    b.put("host", host);
    b.put("port", port);
    b.put("username", "argos_mon");
    if (password != null) {
      b.put("password", password);
    }
    b.put("tls_mode", "disable");
    return b;
  }

  @Test
  @Order(1)
  @DisplayName(
      "T-SEC-100a viewers and operators get 403 on every database monitoring endpoint, anonymous"
          + " requests 401")
  void roles() {
    String id = UUID.randomUUID().toString();
    List<String[]> calls =
        List.of(
            new String[] {"GET", BASE + "/targets"},
            new String[] {"POST", BASE + "/targets"},
            new String[] {"GET", BASE + "/targets/" + id},
            new String[] {"PUT", BASE + "/targets/" + id},
            new String[] {"DELETE", BASE + "/targets/" + id},
            new String[] {"POST", BASE + "/targets/test"},
            new String[] {"GET", BASE + "/targets/" + id + "/health"},
            new String[] {"GET", BASE + "/drivers"},
            new String[] {"GET", BASE + "/items"});
    for (String role : List.of("viewer", "operator")) {
      ApiTestClient c = SecuritySuiteAccess.client(server, role);
      for (String[] call : calls) {
        ApiResponse r = c.send(call[0], call[1], body("db1.example.com", 5432, SENTINEL), Map.of());
        assertThat(r.status()).as(role + " " + call[0] + " " + call[1]).isEqualTo(403);
      }
    }
    ApiTestClient anonymous = SecuritySuiteAccess.client(server, null);
    assertThat(anonymous.get(BASE + "/targets").status()).isEqualTo(401);
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SEC-100c the password is write-only: no response, audit row or column holds it; the"
          + " column holds a master key envelope")
  void writeOnly() throws Exception {
    ApiTestClient admin = SecuritySuiteAccess.client(server, "admin");
    ApiResponse created = admin.post(BASE + "/targets", body("127.0.0.1", 1, SENTINEL));
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    targetId = created.json().path("data").path("target_id").asString();
    for (ApiResponse r :
        List.of(
            created,
            admin.get(BASE + "/targets"),
            admin.get(BASE + "/targets/" + targetId),
            admin.get(BASE + "/targets/" + targetId + "/health"),
            admin.get(BASE + "/drivers"))) {
      assertThat(r.status()).as(r.path()).isBetween(200, 201);
      assertThat(r.body()).as(r.path()).doesNotContain(SENTINEL);
    }
    try (Connection c = env.connect(PgAccount.OWNER);
        PreparedStatement ps =
            c.prepareStatement("SELECT * FROM argos.integration_targets WHERE id = ?::uuid")) {
      ps.setString(1, targetId);
      try (ResultSet rs = ps.executeQuery()) {
        assertThat(rs.next()).isTrue();
        ResultSetMetaData md = rs.getMetaData();
        for (int i = 1; i <= md.getColumnCount(); i++) {
          Object v = rs.getObject(i);
          String text =
              v instanceof byte[] b ? new String(b, StandardCharsets.UTF_8) : String.valueOf(v);
          assertThat(text).as(md.getColumnName(i)).doesNotContain(SENTINEL);
          if (md.getColumnName(i).equals("password_enc")) {
            assertThat(text).startsWith("v1:");
          }
        }
      }
    }
    for (AuditLog.Row row : AuditLog.all(env)) {
      if (row.action().startsWith("INTEGRATION_TARGET_")) {
        assertThat(row.before() + row.after() + row.reason() + row.targetName())
            .doesNotContain(SENTINEL);
      }
    }
  }

  @Test
  @Order(4)
  @DisplayName(
      "T-SEC-100b a password envelope copied to another target's row does not open there (the"
          + " associated data is the target id): the stored-password test answers 409"
          + " secret_unavailable and connects nowhere")
  void envelopeBoundToRow() throws Exception {
    ApiTestClient admin = SecuritySuiteAccess.client(server, "admin");
    ApiResponse other = admin.post(BASE + "/targets", body("127.0.0.2", 2, "other-password-1"));
    assertThat(other.status()).as(other.toString()).isEqualTo(201);
    String otherId = other.json().path("data").path("target_id").asString();
    try (Connection c = env.connect(PgAccount.OWNER);
        PreparedStatement ps =
            c.prepareStatement(
                "UPDATE argos.integration_targets SET password_enc = (SELECT password_enc FROM"
                    + " argos.integration_targets WHERE id = ?::uuid) WHERE id = ?::uuid")) {
      ps.setString(1, targetId);
      ps.setString(2, otherId);
      assertThat(ps.executeUpdate()).isEqualTo(1);
    }
    Map<String, Object> same = body("127.0.0.2", 2, null);
    same.put("target_id", otherId);
    ApiResponse test = admin.post(BASE + "/targets/test", same);
    assertThat(test.status()).as(test.toString()).isEqualTo(409);
    assertThat(test.errorCode()).hasValue("secret_unavailable");
    assertThat(test.body()).doesNotContain(SENTINEL);
    assertThat(admin.delete(BASE + "/targets/" + otherId).status()).isEqualTo(204);
  }

  @Test
  @Order(5)
  @DisplayName(
      "T-SEC-100d the stored password is sent only to its destination: a test or change to another"
          + " host without the password is refused before any connection")
  void destination() throws Exception {
    ApiTestClient admin = SecuritySuiteAccess.client(server, "admin");
    try (ServerSocket trap = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      trap.setSoTimeout(1500);
      Map<String, Object> elsewhere = body("127.0.0.1", trap.getLocalPort(), null);
      elsewhere.put("target_id", targetId);
      ApiResponse test = admin.post(BASE + "/targets/test", elsewhere);
      assertThat(test.status()).isEqualTo(400);
      assertThat(test.body()).contains("required_for_destination_change");
      ApiResponse put =
          admin.put(BASE + "/targets/" + targetId, body("127.0.0.1", trap.getLocalPort(), null));
      assertThat(put.status()).isEqualTo(400);
      AtomicInteger accepted = new AtomicInteger();
      try {
        trap.accept().close();
        accepted.incrementAndGet();
      } catch (SocketTimeoutException expected) {
        // nothing connected
      }
      assertThat(accepted).hasValue(0);
    }
    assertThat(admin.delete(BASE + "/targets/" + targetId).status()).isEqualTo(204);
  }
}
