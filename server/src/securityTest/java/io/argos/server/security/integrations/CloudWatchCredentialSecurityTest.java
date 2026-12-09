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
import io.argos.server.testing.aws.FakeAwsServer;
import io.argos.server.testing.aws.FakeAwsServer.DbInstance;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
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

/**
 * SEC-100 for the AWS credentials of CloudWatch collection (docs/21 section 5.4): the secret access
 * key is administrator-only, write-only, a master key envelope bound to its target, in no response,
 * column, audit row, log line or request; it signs requests only with its own access key id. The
 * AWS endpoints are the in-process fake ({@code argos.testing.aws-endpoint}); real login sessions
 * on the real server.
 */
@Tag("req:SEC-100")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class CloudWatchCredentialSecurityTest {

  private static final String BASE = "/api/v1/admin/integrations";
  private static final String KEY_ID = "AKIA0FAKEARGOS000081";
  private static final String OTHER_KEY_ID = "AKIA0FAKEARGOS000089";
  private static final String ALPHANUMERIC =
      "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";

  /** A valid secret access key (40 characters) that starts with the leak sentinel. */
  private static final String SENTINEL = secret("ARGOSSEEDcw");

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static FakeAwsServer fake;
  private static int closedPort;
  private static int otherClosedPort;
  private static String targetId;

  private static String secret(String prefix) {
    SecureRandom r = new SecureRandom();
    StringBuilder b = new StringBuilder(prefix);
    while (b.length() < 40) {
      b.append(ALPHANUMERIC.charAt(r.nextInt(ALPHANUMERIC.length())));
    }
    return b.toString();
  }

  @BeforeAll
  static void start() throws Exception {
    env = SecuritySuiteAccess.environment();
    fake = FakeAwsServer.start().user(KEY_ID, SENTINEL);
    fake.instance(DbInstance.rdsPostgres("orders-sec")).metric("CPUUtilization", 12.0);
    try (ServerSocket s = new ServerSocket(0);
        ServerSocket o = new ServerSocket(0)) {
      closedPort = s.getLocalPort();
      otherClosedPort = o.getLocalPort();
    }
    Path dir = Files.createTempDirectory("argos-cloudwatch-security");
    TestMasterKey key = TestMasterKey.create(dir);
    Map<String, Object> p = new LinkedHashMap<>();
    p.put(key.property(), key.file().toString());
    p.put("argos.integrations.driver-dir", dir.resolve("drivers").toString());
    p.put("argos.integrations.work-dir", dir.resolve("work").toString());
    p.put("argos.testing.aws-endpoint", fake.endpoint().toString());
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    server = SecuritySuiteAccess.start(p);
  }

  @AfterAll
  static void stop() throws Exception {
    try {
      if (server != null) {
        server.close();
      }
      String log = Files.readString(SecuritySuiteAccess.logFile(), StandardCharsets.UTF_8);
      assertThat(log).as("server log").doesNotContain(SENTINEL).doesNotContain(KEY_ID);
      assertThat(fake.requests())
          .as("SigV4: the secret never leaves the server; every request for the region")
          .allSatisfy(
              r -> {
                assertThat(r.raw()).doesNotContain(SENTINEL);
                assertThat(r.region()).isEqualTo(FakeAwsServer.REGION);
              });
    } finally {
      if (fake != null) {
        fake.close();
      }
    }
  }

  private static Map<String, Object> cloudwatch(String keyId, String secret) {
    Map<String, Object> c = new LinkedHashMap<>();
    c.put("auth", "access_key");
    c.put("access_key_id", keyId);
    if (secret != null) {
      c.put("secret_access_key", secret);
    }
    c.put("instance_identifier", "orders-sec");
    return c;
  }

  private static Map<String, Object> body(String keyId, String secret) {
    return body(keyId, secret, closedPort);
  }

  /** A target on {@code port}: one database server is monitored once (duplicate_instance). */
  private static Map<String, Object> body(String keyId, String secret, int port) {
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("vendor", "postgresql");
    b.put("variant", "aws_rds");
    b.put("name", "sec-cw-" + UUID.randomUUID());
    b.put("host", "127.0.0.1");
    b.put("port", port);
    b.put("username", "argos_mon");
    b.put("password", "Mon9" + Long.toHexString(System.nanoTime()));
    b.put("tls_mode", "disable");
    b.put("aws_region", FakeAwsServer.REGION);
    b.put("cloudwatch", cloudwatch(keyId, secret));
    return b;
  }

  private static Map<String, Object> test(String keyId, String secret, String target) {
    Map<String, Object> t = new LinkedHashMap<>();
    t.put("vendor", "postgresql");
    t.put("variant", "aws_rds");
    t.put("host", "127.0.0.1");
    t.put("port", closedPort);
    t.put("aws_region", FakeAwsServer.REGION);
    t.put("cloudwatch", cloudwatch(keyId, secret));
    if (target != null) {
      t.put("target_id", target);
    }
    return t;
  }

  private static void clean(ApiResponse r) {
    assertThat(r.body()).as(r.path()).doesNotContain(SENTINEL).doesNotContain(KEY_ID);
  }

  @Test
  @Order(1)
  @DisplayName(
      "T-SEC-100e viewers and operators get 403 on the CloudWatch access test, anonymous requests"
          + " 401; nothing reaches AWS")
  void roles() {
    fake.clearRequests();
    for (String role : List.of("viewer", "operator")) {
      ApiResponse r =
          SecuritySuiteAccess.client(server, role)
              .post(BASE + "/targets/test-cloudwatch", test(KEY_ID, SENTINEL, null));
      assertThat(r.status()).as(role).isEqualTo(403);
      clean(r);
    }
    ApiResponse anonymous =
        SecuritySuiteAccess.client(server, null)
            .post(BASE + "/targets/test-cloudwatch", test(KEY_ID, SENTINEL, null));
    assertThat(anonymous.status()).isEqualTo(401);
    // Only the access test asks for the caller identity: none ran.
    assertThat(fake.requests("GetCallerIdentity")).isEmpty();
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SEC-100f the secret access key is write-only: no response holds it (the key id only"
          + " masked), the column holds a master key envelope, no column, audit row or log line"
          + " holds the secret or the full key id")
  void writeOnly() throws Exception {
    ApiTestClient admin = SecuritySuiteAccess.client(server, "admin");
    ApiResponse created = admin.post(BASE + "/targets", body(KEY_ID, SENTINEL));
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    targetId = created.json().path("data").path("target_id").asString();
    ApiResponse stored =
        admin.post(BASE + "/targets/test-cloudwatch", test(KEY_ID, null, targetId));
    assertThat(stored.status()).as(stored.toString()).isEqualTo(200);
    assertThat(stored.json().path("data").path("status").asString()).isEqualTo("ok");
    for (ApiResponse r :
        List.of(
            created,
            stored,
            admin.get(BASE + "/targets"),
            admin.get(BASE + "/targets/" + targetId),
            admin.get(BASE + "/targets/" + targetId + "/health"))) {
      assertThat(r.status()).as(r.path()).isBetween(200, 201);
      clean(r);
    }
    try (Connection c = env.connect(PgAccount.OWNER);
        PreparedStatement ps =
            c.prepareStatement(
                "SELECT * FROM argos.integration_cloudwatch WHERE target_id = ?::uuid")) {
      ps.setString(1, targetId);
      try (ResultSet rs = ps.executeQuery()) {
        assertThat(rs.next()).isTrue();
        ResultSetMetaData md = rs.getMetaData();
        for (int i = 1; i <= md.getColumnCount(); i++) {
          Object v = rs.getObject(i);
          String text =
              v instanceof byte[] b ? new String(b, StandardCharsets.UTF_8) : String.valueOf(v);
          assertThat(text).as(md.getColumnName(i)).doesNotContain(SENTINEL);
          if (md.getColumnName(i).equals("secret_enc")) {
            assertThat(text).startsWith("v1:");
          }
        }
      }
    }
    for (AuditLog.Row row : AuditLog.all(env)) {
      if (row.action().startsWith("INTEGRATION_TARGET_")) {
        assertThat(row.before() + row.after() + row.reason() + row.targetName())
            .doesNotContain(SENTINEL)
            .doesNotContain(KEY_ID);
      }
    }
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SEC-100g the secret envelope is bound to its target: copied to another target's row it"
          + " does not open there, the stored-secret test answers 409 secret_unavailable and"
          + " signs nothing")
  void envelopeBoundToRow() throws Exception {
    ApiTestClient admin = SecuritySuiteAccess.client(server, "admin");
    ApiResponse other =
        admin.post(BASE + "/targets", body(KEY_ID, secret("other"), otherClosedPort));
    assertThat(other.status()).as(other.toString()).isEqualTo(201);
    String otherId = other.json().path("data").path("target_id").asString();
    try (Connection c = env.connect(PgAccount.OWNER);
        PreparedStatement ps =
            c.prepareStatement(
                "UPDATE argos.integration_cloudwatch SET secret_enc = (SELECT secret_enc FROM"
                    + " argos.integration_cloudwatch WHERE target_id = ?::uuid) WHERE target_id"
                    + " = ?::uuid")) {
      ps.setString(1, targetId);
      ps.setString(2, otherId);
      assertThat(ps.executeUpdate()).isEqualTo(1);
    }
    fake.clearRequests();
    ApiResponse test = admin.post(BASE + "/targets/test-cloudwatch", test(KEY_ID, null, otherId));
    assertThat(test.status()).as(test.toString()).isEqualTo(409);
    assertThat(test.errorCode()).hasValue("secret_unavailable");
    clean(test);
    // Only the access test asks for the caller identity (the runner polls the first target).
    assertThat(fake.requests("GetCallerIdentity"))
        .as("nothing signed with the copied envelope")
        .isEmpty();
    assertThat(admin.delete(BASE + "/targets/" + otherId).status()).isEqualTo(204);
  }

  @Test
  @Order(4)
  @DisplayName(
      "T-SEC-100h the stored secret signs only with its own access key id: a test or change"
          + " to another key id without the secret is refused before any AWS request")
  void keyBound() {
    ApiTestClient admin = SecuritySuiteAccess.client(server, "admin");
    fake.clearRequests();
    ApiResponse test =
        admin.post(BASE + "/targets/test-cloudwatch", test(OTHER_KEY_ID, null, targetId));
    assertThat(test.status()).isEqualTo(400);
    assertThat(test.body()).contains("required_for_key_change");
    clean(test);
    ApiResponse put = admin.put(BASE + "/targets/" + targetId, body(OTHER_KEY_ID, null));
    assertThat(put.status()).isEqualTo(400);
    assertThat(put.body()).contains("required_for_key_change");
    assertThat(fake.requests("GetCallerIdentity")).isEmpty();
    assertThat(fake.requests())
        .as("no AWS request with another key id")
        .noneMatch(r -> OTHER_KEY_ID.equals(r.accessKeyId()));
    assertThat(admin.delete(BASE + "/targets/" + targetId).status()).isEqualTo(204);
  }
}
