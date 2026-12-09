/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.embedded.aws;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.auth.Role;
import io.argos.server.config.IntegrationLogs;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.AuditLog;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.aws.FakeAwsServer;
import io.argos.server.testing.aws.FakeAwsServer.DbInstance;
import io.argos.server.testing.aws.FakeAwsServer.Event;
import io.argos.storage.clickhouse.Account;
import io.argos.storage.clickhouse.ClickHouseHttp;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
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
 * T-SV-464 to T-SV-466 (docs/21 section 5.4): CloudWatch collection of an RDS target end to end on
 * the real server (PostgreSQL, ClickHouse) with the AWS endpoints pointed at the in-process fake
 * ({@code argos.testing.aws-endpoint}, a development build key). The registration validation and
 * the write-only secret access key, the access test, the AWS/RDS metrics in the generic metric
 * store, the {@code cloudwatch} item of the collection status, RDS events as Database Monitoring
 * events, and no secret in a response, an audit row, a column or the server log. The database
 * itself is a closed port on 127.0.0.1: CloudWatch keeps flowing while the JDBC connection fails.
 */
@Tag("integration")
@Tag("req:SEC-100")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class CloudWatchCollectionIT {

  static final String BASE = "/api/v1/admin/integrations";
  private static final String KEY_ID = "AKIA0FAKEARGOS000001";
  private static final String KEY_ID_2 = "AKIA0FAKEARGOS000009";

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ApiTestClient admin;
  private static FakeAwsServer fake;
  private static String secret;
  private static int closedPort;
  private static String targetId;
  private static long entityId;
  private static long logOffset;

  @BeforeAll
  static void start() throws Exception {
    IntegrationLogs.ensureLogPath();
    logOffset = IntegrationLogs.offset();
    byte[] b = new byte[30];
    new SecureRandom().nextBytes(b);
    secret = Base64.getEncoder().encodeToString(b);
    fake = FakeAwsServer.start().user(KEY_ID, secret);
    fake.instance(DbInstance.rdsPostgres("orders-1"));
    fake.metric("CPUUtilization", 91.0)
        .metric("FreeableMemory", 2.0e9)
        .metric("DiskQueueDepth", 3.5)
        .metric("FreeStorageSpace", 8.0 * 1024 * 1024 * 1024);
    fake.event(
        new Event(
            "orders-1",
            "db-instance",
            Instant.now().minus(Duration.ofMinutes(20)).truncatedTo(ChronoUnit.SECONDS),
            List.of("failover"),
            "Multi-AZ instance failover completed."));
    try (ServerSocket s = new ServerSocket(0)) {
      closedPort = s.getLocalPort();
    }
    env = ServerTestEnvironment.start();
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    p.put("argos.testing.aws-endpoint", fake.endpoint().toString());
    server = ArgosTestServer.start(env, p);
    TestUsers.TestUser user =
        new TestUsers(env).create(Role.ADMIN, o -> o.mustChangePassword(false));
    admin = server.client();
    assertThat(admin.login(user.username(), user.password()).status()).isEqualTo(200);
  }

  @AfterAll
  static void stop() throws Exception {
    try {
      String log = IntegrationLogs.since(logOffset);
      assertThat(log).as("server log").doesNotContain(secret).doesNotContain(KEY_ID);
      if (fake != null) {
        assertThat(fake.requests())
            .as("every request signed for the registered region, none with the secret")
            .allSatisfy(
                r -> {
                  assertThat(r.region()).isEqualTo(FakeAwsServer.REGION);
                  assertThat(r.raw()).doesNotContain(secret);
                });
      }
    } finally {
      if (fake != null) {
        fake.close();
      }
      if (server != null) {
        server.close();
      }
      if (env != null) {
        env.close();
      }
    }
  }

  private static Map<String, Object> cloudwatch(String keyId, String key) {
    Map<String, Object> c = new LinkedHashMap<>();
    c.put("auth", "access_key");
    c.put("access_key_id", keyId);
    if (key != null) {
      c.put("secret_access_key", key);
    }
    c.put("instance_identifier", "orders-1");
    return c;
  }

  private static Map<String, Object> body(String variant, Map<String, Object> cloudwatch) {
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("vendor", "postgresql");
    b.put("variant", variant);
    b.put("name", "orders-rds");
    b.put("host", "127.0.0.1");
    b.put("port", closedPort);
    b.put("username", "argos_mon");
    b.put("password", "Mon9" + Long.toHexString(System.nanoTime()));
    b.put("tls_mode", "disable");
    if (!variant.equals("self_hosted")) {
      b.put("aws_region", FakeAwsServer.REGION);
    }
    if (cloudwatch != null) {
      b.put("cloudwatch", cloudwatch);
    }
    return b;
  }

  private static void noSecret(ApiResponse r) {
    assertThat(r.body()).as(r.path()).doesNotContain(secret).doesNotContain(KEY_ID);
  }

  private static JsonNode item(String name) {
    ApiResponse r = admin.get(BASE + "/targets/" + targetId + "/health");
    assertThat(r.status()).isEqualTo(200);
    noSecret(r);
    for (JsonNode i : r.json().path("data").path("items")) {
      if (name.equals(i.path("item").asString())) {
        return i;
      }
    }
    return null;
  }

  private static ClickHouseHttp ch() {
    return env.clickHouse(Account.MIGRATOR);
  }

  @Test
  @Order(0)
  @DisplayName(
      "T-SV-466a validation: cloudwatch on a self-hosted target, without a region, without a"
          + " secret, with a malformed key id and on a host that names no instance answer 400"
          + " with the field and a code")
  void validation() {
    ApiResponse self =
        admin.post(BASE + "/targets", body("self_hosted", cloudwatch(KEY_ID, secret)));
    assertThat(self.status()).isEqualTo(400);
    assertThat(self.body()).contains("cloudwatch").contains("not_applicable");
    noSecret(self);

    Map<String, Object> noRegion = body("aws_rds", cloudwatch(KEY_ID, secret));
    noRegion.remove("aws_region");
    ApiResponse region = admin.post(BASE + "/targets", noRegion);
    assertThat(region.status()).isEqualTo(400);
    assertThat(region.body()).contains("aws_region").contains("required");

    ApiResponse noKey = admin.post(BASE + "/targets", body("aws_rds", cloudwatch(KEY_ID, null)));
    assertThat(noKey.status()).isEqualTo(400);
    assertThat(noKey.body()).contains("cloudwatch.secret_access_key").contains("required");

    ApiResponse badId =
        admin.post(BASE + "/targets", body("aws_rds", cloudwatch("AKIA12", secret)));
    assertThat(badId.status()).isEqualTo(400);
    assertThat(badId.body()).contains("cloudwatch.access_key_id");
    noSecret(badId);

    Map<String, Object> noInstance = cloudwatch(KEY_ID, secret);
    noInstance.remove("instance_identifier");
    ApiResponse instance = admin.post(BASE + "/targets", body("aws_rds", noInstance));
    assertThat(instance.status()).isEqualTo(400);
    assertThat(instance.body()).contains("cloudwatch.instance_identifier").contains("required");
    assertThat(fake.requests()).isEmpty();
  }

  @Test
  @Order(1)
  @DisplayName(
      "T-SV-466b the access test: ok with the four steps and the account; a wrong secret is"
          + " aws_auth_failed with a hint; the secret is in no answer and the test is audited")
  void accessTest() {
    Map<String, Object> t = new LinkedHashMap<>();
    t.put("vendor", "postgresql");
    t.put("variant", "aws_rds");
    t.put("host", "127.0.0.1");
    t.put("aws_region", FakeAwsServer.REGION);
    t.put("cloudwatch", cloudwatch(KEY_ID, secret));
    ApiResponse ok = admin.post(BASE + "/targets/test-cloudwatch", t);
    assertThat(ok.status()).as(ok.toString()).isEqualTo(200);
    noSecret(ok);
    JsonNode d = ok.json().path("data");
    assertThat(d.path("status").asString()).isEqualTo("ok");
    assertThat(d.path("steps")).hasSize(4);
    assertThat(d.path("facts").path("account").asString()).isEqualTo(FakeAwsServer.ACCOUNT);
    assertThat(d.path("facts").path("instance_class").asString()).isEqualTo("db.m6g.large");

    t.put("cloudwatch", cloudwatch(KEY_ID, "y".repeat(40)));
    ApiResponse wrong = admin.post(BASE + "/targets/test-cloudwatch", t);
    assertThat(wrong.status()).isEqualTo(200);
    JsonNode w = wrong.json().path("data");
    assertThat(w.path("status").asString()).isEqualTo("failed");
    assertThat(w.path("reason").asString()).isEqualTo("aws_auth_failed");
    assertThat(w.path("hint").asString()).isNotBlank();
    assertThat(AuditLog.rows(env, "INTEGRATION_TARGET_TESTED"))
        .hasSizeGreaterThanOrEqualTo(2)
        .allSatisfy(a -> assertThat(String.valueOf(a.after())).doesNotContain(secret));
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SV-464 create with CloudWatch: 201 with secret_set and a masked key id, the envelope at"
          + " rest; within a minute the AWS/RDS metrics are in the metric store under the"
          + " database entity and the cloudwatch item is ok with the instance facts while the JDBC"
          + " connection fails")
  void collect() throws Exception {
    ApiResponse r = admin.post(BASE + "/targets", body("aws_rds", cloudwatch(KEY_ID, secret)));
    assertThat(r.status()).as(r.toString()).isEqualTo(201);
    noSecret(r);
    JsonNode t = r.json().path("data");
    targetId = t.path("target_id").asString();
    entityId = EntityIds.parse(t.path("entity_id").asString());
    JsonNode cw = t.path("cloudwatch");
    assertThat(cw.path("enabled").asBoolean()).isTrue();
    assertThat(cw.path("secret_set").asBoolean()).isTrue();
    assertThat(cw.has("secret_access_key")).isFalse();
    assertThat(cw.path("access_key_id").asString()).endsWith("0001").startsWith("****");
    assertThat(cw.path("instance_identifier").asString()).isEqualTo("orders-1");
    assertThat(entityId)
        .isEqualTo(EntityIds.of(EntityKind.DATABASE, "postgresql://127.0.0.1:" + closedPort));

    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps =
            c.prepareStatement(
                "SELECT secret_enc, access_key_id FROM argos.integration_cloudwatch"
                    + " WHERE target_id = ?::uuid")) {
      ps.setString(1, targetId);
      try (ResultSet rs = ps.executeQuery()) {
        assertThat(rs.next()).isTrue();
        assertThat(new String(rs.getBytes(1), StandardCharsets.UTF_8))
            .startsWith("v1:")
            .doesNotContain(secret);
        assertThat(rs.getString(2)).isEqualTo(KEY_ID);
      }
    }
    assertThat(AuditLog.rows(env, "INTEGRATION_TARGET_CREATED"))
        .singleElement()
        .satisfies(
            a -> {
              assertThat(a.after()).contains("cloudwatch").doesNotContain(secret);
              assertThat(a.after()).doesNotContain(KEY_ID);
            });

    String entity = Long.toUnsignedString(entityId);
    Awaitility.await()
        .atMost(Duration.ofSeconds(60))
        .pollInterval(Duration.ofSeconds(1))
        .until(
            () ->
                ch().scalarLong(
                            "SELECT count() FROM argos.metric_point WHERE entity_id = "
                                + entity
                                + " AND name = 'aws_rds_cpu_utilization'")
                    > 0);
    assertThat(
            ch().scalar(
                    "SELECT max(value) FROM argos.metric_point WHERE entity_id = "
                        + entity
                        + " AND name = 'aws_rds_cpu_utilization'"))
        .isEqualTo("91");
    assertThat(
            ch().rows(
                    "SELECT DISTINCT name FROM argos.metric_point WHERE entity_id = "
                        + entity
                        + " AND name LIKE 'aws_rds_%' ORDER BY name"))
        .extracting(row -> row.get(0))
        .contains(
            "aws_rds_cpu_utilization",
            "aws_rds_disk_queue_depth",
            "aws_rds_free_storage_space_bytes",
            "aws_rds_free_storage_space_percent",
            "aws_rds_freeable_memory_bytes");
    // No point twice: every (name, ts) once.
    assertThat(
            ch().scalarLong(
                    "SELECT count() - uniqExact(name, ts) FROM argos.metric_point WHERE entity_id ="
                        + " "
                        + entity
                        + " AND name LIKE 'aws_rds_%'"))
        .isZero();

    Awaitility.await()
        .atMost(Duration.ofSeconds(30))
        .pollInterval(Duration.ofMillis(500))
        .until(
            () -> {
              JsonNode i = item("cloudwatch");
              return i != null && "ok".equals(i.path("status").asString());
            });
    JsonNode i = item("cloudwatch");
    assertThat(i.path("facts").path("instance_class").asString()).isEqualTo("db.m6g.large");
    assertThat(i.path("facts").path("engine").asString()).startsWith("postgres");
    assertThat(fake.requests("GetMetricData")).isNotEmpty();
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SV-465 RDS events become Database Monitoring events of the database (type aws_event"
          + " with category and message), stored once")
  void events() {
    String entity = EntityIds.format(entityId);
    Awaitility.await()
        .atMost(Duration.ofSeconds(30))
        .pollInterval(Duration.ofSeconds(1))
        .until(
            () -> {
              ApiResponse r =
                  admin.get("/api/v1/databases/" + entity + "/dbm/events?type=aws_event");
              return r.status() == 200 && r.json().path("data").size() > 0;
            });
    JsonNode e =
        admin.get("/api/v1/databases/" + entity + "/dbm/events?type=aws_event").json().path("data");
    assertThat(e).hasSize(1);
    assertThat(e.get(0).path("type").asString()).isEqualTo("aws_event");
    assertThat(e.get(0).path("category").asString()).isEqualTo("failover");
    assertThat(e.get(0).path("message").asString()).contains("failover completed");
  }

  @Test
  @Order(4)
  @DisplayName(
      "T-SV-466c updates: without a secret the stored one is kept for the same key id, a new key"
          + " id needs the secret again; a denied GetMetricData makes the item critical with"
          + " aws_access_denied and a hint; remove drops the settings")
  void updates() throws Exception {
    Map<String, Object> same = body("aws_rds", cloudwatch(KEY_ID, null));
    same.remove("password");
    ApiResponse kept = admin.put(BASE + "/targets/" + targetId, same);
    assertThat(kept.status()).as(kept.toString()).isEqualTo(200);
    assertThat(kept.json().path("data").path("cloudwatch").path("secret_set").asBoolean()).isTrue();

    Map<String, Object> other = body("aws_rds", cloudwatch(KEY_ID_2, null));
    other.remove("password");
    ApiResponse change = admin.put(BASE + "/targets/" + targetId, other);
    assertThat(change.status()).isEqualTo(400);
    assertThat(change.body())
        .contains("cloudwatch.secret_access_key")
        .contains("required_for_key_change");

    fake.deny("GetMetricData");
    Map<String, Object> faster = cloudwatch(KEY_ID, null);
    faster.put("interval_seconds", 60);
    Map<String, Object> b = body("aws_rds", faster);
    b.remove("password");
    // Saving polls again now.
    assertThat(admin.put(BASE + "/targets/" + targetId, b).status()).isEqualTo(200);
    Awaitility.await()
        .atMost(Duration.ofSeconds(30))
        .pollInterval(Duration.ofMillis(500))
        .until(
            () -> {
              JsonNode i = item("cloudwatch");
              return i != null && "aws_access_denied".equals(i.path("reason").asString());
            });
    JsonNode i = item("cloudwatch");
    assertThat(i.path("status").asString()).isEqualTo("critical");
    assertThat(i.path("hint").asString()).contains("cloudwatch:GetMetricData");
    fake.allow("GetMetricData");

    Map<String, Object> remove = new LinkedHashMap<>();
    remove.put("auth", "access_key");
    remove.put("remove", true);
    Map<String, Object> r = body("aws_rds", remove);
    r.remove("password");
    ApiResponse removed = admin.put(BASE + "/targets/" + targetId, r);
    assertThat(removed.status()).as(removed.toString()).isEqualTo(200);
    assertThat(
            removed.json().path("data").path("cloudwatch").isNull()
                || removed.json().path("data").path("cloudwatch").isMissingNode())
        .isTrue();
    assertThat(item("cloudwatch")).isNull();
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps =
            c.prepareStatement(
                "SELECT count(*) FROM argos.integration_cloudwatch WHERE target_id = ?::uuid")) {
      ps.setString(1, targetId);
      try (ResultSet rs = ps.executeQuery()) {
        assertThat(rs.next()).isTrue();
        assertThat(rs.getLong(1)).isZero();
      }
    }
    for (AuditLog.Row a : AuditLog.rows(env, "INTEGRATION_TARGET_UPDATED")) {
      assertThat(String.valueOf(a.before()) + a.after())
          .doesNotContain(secret)
          .doesNotContain(KEY_ID);
    }
  }
}
