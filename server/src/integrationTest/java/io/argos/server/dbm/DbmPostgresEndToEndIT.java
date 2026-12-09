/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.dbm;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.auth.Role;
import io.argos.server.config.IntegrationLogs;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.TestUsers;
import io.argos.storage.clickhouse.Account;
import io.argos.storage.clickhouse.ClickHouseHttp;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import org.awaitility.Awaitility;
import org.awaitility.core.ConditionTimeoutException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;

/**
 * The Database Monitoring chain end to end on a real PostgreSQL (ADR-0011 C-306, docs/21): the
 * setup SQL read from the API and run by a superuser, the target registered through the API, the
 * server's own integrations runner with the PostgreSQL collector items, the DBM core storing into
 * the real ClickHouse and PostgreSQL, and the read API as a viewer: top queries, query detail with
 * plans, active sessions with a lock chain, blocking, waits, settings, overview and the database
 * list columns. A PII sentinel in the workload's literals reaches no response, stored column or log
 * line. One target container (PostgreSQL 17), besides the server's own two.
 */
@Tag("integration")
@Tag("req:C-306")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DbmPostgresEndToEndIT {

  // Official image, alpine variant, pinned by digest (the PostgreSQL collector IT's 17).
  private static final String IMAGE =
      "postgres:17-alpine"
          + "@sha256:f9cf3e1f0066f0eb0c48707d864f0ac5941e9ff454a072077d97a4d278d07d73";

  private static final SecureRandom RANDOM = new SecureRandom();
  private static final String SENTINEL =
      "ARGOSSEEDE2E" + HexFormat.of().toHexDigits(RANDOM.nextInt());
  private static final String SUPERUSER = "it_admin";
  private static final String MONITOR = "argos_monitor";
  private static final String APP_USER = "shop_app";

  private static final List<String> BODIES = new CopyOnWriteArrayList<>();

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ApiTestClient admin;
  private static ApiTestClient viewer;
  private static PostgreSQLContainer pg;
  private static String superPassword;
  private static String monitorPassword;
  private static String appPassword;
  private static long logOffset;
  private static Path dir;
  private static ExecutorService pool;
  private static final AtomicBoolean RUNNING = new AtomicBoolean(true);
  private static Instant started;
  private static String entityId;
  private static String querySignature;

  @BeforeAll
  static void start() throws Exception {
    IntegrationLogs.ensureLogPath();
    logOffset = IntegrationLogs.offset();
    superPassword = password();
    monitorPassword = password();
    appPassword = password();
    pg =
        new PostgreSQLContainer(DockerImageName.parse(IMAGE).asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("shop")
            .withUsername(SUPERUSER)
            .withPassword(superPassword)
            .withCommand(
                "postgres",
                "-c",
                "fsync=off",
                "-c",
                "shared_preload_libraries=pg_stat_statements",
                "-c",
                "track_activity_query_size=4096",
                "-c",
                "track_io_timing=on",
                "-c",
                "deadlock_timeout=200ms")
            .withLabel("argos.it", "dbm-e2e");
    pg.start();
    superuser(
        "CREATE ROLE " + APP_USER + " LOGIN PASSWORD '" + appPassword + "'",
        "CREATE TABLE orders (id bigserial PRIMARY KEY, customer integer NOT NULL,"
            + " note text NOT NULL)",
        "INSERT INTO orders (customer, note) SELECT g % 100, 'note-' || g"
            + " FROM generate_series(1, 1000) g",
        "CREATE INDEX orders_customer ON orders (customer)",
        "CREATE TABLE lock_a (id integer PRIMARY KEY, v integer NOT NULL)",
        "INSERT INTO lock_a VALUES (1, 0)",
        "GRANT SELECT, UPDATE ON ALL TABLES IN SCHEMA public TO " + APP_USER,
        "ANALYZE");

    env = ServerTestEnvironment.start();
    dir = Files.createTempDirectory("argos-dbm-e2e");
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    p.put("argos.integrations.driver-dir", Files.createDirectories(dir.resolve("d")).toString());
    p.put("argos.integrations.work-dir", dir.resolve("w").toString());
    server = ArgosTestServer.start(env, p);
    TestUsers users = new TestUsers(env);
    TestUsers.TestUser a = users.create(Role.ADMIN, o -> o.mustChangePassword(false));
    admin = server.client();
    assertThat(admin.login(a.username(), a.password()).status()).isEqualTo(200);
    TestUsers.TestUser v = users.create(Role.VIEWER, o -> o.mustChangePassword(false));
    viewer = server.client();
    assertThat(viewer.login(v.username(), v.password()).status()).isEqualTo(200);
    pool = Executors.newCachedThreadPool();
    started = Instant.now().truncatedTo(ChronoUnit.SECONDS);
  }

  @AfterAll
  static void stop() throws Exception {
    RUNNING.set(false);
    try {
      if (pool != null) {
        pool.shutdownNow();
        var unused = pool.awaitTermination(30, TimeUnit.SECONDS);
      }
      if (server != null) {
        server.close();
      }
    } finally {
      try {
        if (env != null) {
          env.close();
        }
      } finally {
        if (pg != null) {
          pg.stop();
        }
      }
    }
  }

  // --- helpers -------------------------------------------------------------------------------

  private static String password() {
    String alphabet = "abcdefghijkmnopqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    StringBuilder out = new StringBuilder("Ar9");
    for (int i = 0; i < 24; i++) {
      out.append(alphabet.charAt(RANDOM.nextInt(alphabet.length())));
    }
    return out.toString();
  }

  private static String url() {
    return url("shop");
  }

  private static String url(String db) {
    return "jdbc:postgresql://" + pg.getHost() + ":" + pg.getMappedPort(5432) + "/" + db;
  }

  private static void superuser(String... statements) throws SQLException {
    try (Connection c = DriverManager.getConnection(url(), SUPERUSER, superPassword);
        Statement st = c.createStatement()) {
      for (String s : statements) {
        st.execute(s);
      }
    }
  }

  private static Connection app() throws SQLException {
    return DriverManager.getConnection(url(), APP_USER, appPassword);
  }

  private static ApiResponse get(ApiTestClient client, String path) {
    ApiResponse r = client.get(path);
    BODIES.add(r.body());
    return r;
  }

  private static JsonNode data(String path) {
    ApiResponse r = get(viewer, path);
    assertThat(r.status()).as(path + " " + r.body()).isEqualTo(200);
    return r.json().path("data");
  }

  private static JsonNode await(String path, Predicate<JsonNode> ready) {
    JsonNode[] last = new JsonNode[1];
    Awaitility.await()
        .atMost(150, TimeUnit.SECONDS)
        .pollInterval(2, TimeUnit.SECONDS)
        .until(
            () -> {
              last[0] = data(path);
              return ready.test(last[0]);
            });
    return last[0];
  }

  private static String base() {
    return "/api/v1/databases/" + entityId + "/dbm";
  }

  /** The monitoring entry of one item of the target, as the API returns it (diagnostics). */
  private static String itemReport(String item) {
    ApiResponse r = get(admin, "/api/v1/databases/" + entityId + "/monitoring");
    for (JsonNode instance : r.json().path("data").path("instances")) {
      for (JsonNode i : instance.path("items")) {
        if (item.equals(i.path("item").asString())) {
          return i.toString();
        }
      }
    }
    return "(no entry; status " + r.status() + ")";
  }

  private static String range() {
    return "from=" + started.minus(5, ChronoUnit.MINUTES) + "&to=" + Instant.now().plusSeconds(60);
  }

  /** The workload: one prepared statement of the application, many times a second. */
  private static void workload() {
    Future<?> unused =
        pool.submit(
            () -> {
              while (RUNNING.get()) {
                try (Connection c = app();
                    PreparedStatement ps =
                        c.prepareStatement("SELECT id, note FROM orders WHERE customer = ?")) {
                  for (int i = 0; i < 50 && RUNNING.get(); i++) {
                    ps.setInt(1, i % 100);
                    try (ResultSet rs = ps.executeQuery()) {
                      while (rs.next()) {
                        rs.getLong(1);
                      }
                    }
                  }
                  Thread.sleep(200);
                } catch (SQLException e) {
                  // The container may stop at the end of the class.
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  return;
                }
              }
            });
  }

  /**
   * A statement that runs for seconds with the sentinel as a literal: the activity sample and the
   * plan see the literal, the core keeps neither.
   */
  private static void slowStatementWithSentinel() {
    Future<?> unused =
        pool.submit(
            () -> {
              while (RUNNING.get()) {
                try (Connection c = app();
                    Statement st = c.createStatement()) {
                  st.execute(
                      "SELECT count(*) FROM orders WHERE note = '"
                          + SENTINEL
                          + "' OR pg_sleep(0.01) IS NULL");
                } catch (SQLException e) {
                  // Stopped with the container.
                }
              }
            });
  }

  // --- the chain -----------------------------------------------------------------------------

  @Test
  @Order(1)
  @DisplayName(
      "T-SV-168a setup and registration: the install SQL of the API (PostgreSQL 17, self-hosted)"
          + " runs as a superuser with the <password> placeholder replaced; the target created"
          + " through the API connects and its DBM items report ok")
  void setupAndRegister() throws Exception {
    ApiResponse install =
        get(
            admin,
            "/api/v1/admin/integrations/install-sql?vendor=postgresql&version=17&username="
                + MONITOR
                + "&databases=shop");
    assertThat(install.status()).as(install.body()).isEqualTo(200);
    JsonNode steps = install.json().path("data").path("steps");
    assertThat(steps.size()).isPositive();
    for (JsonNode step : steps) {
      String sql = step.path("sql").asString();
      assertThat(sql).doesNotContain(monitorPassword);
      String db = step.path("database").isString() ? step.path("database").asString() : "shop";
      try (Connection c = DriverManager.getConnection(url(db), SUPERUSER, superPassword);
          Statement st = c.createStatement()) {
        st.execute(sql.replace("<password>", monitorPassword));
      }
    }

    Map<String, Object> items = new LinkedHashMap<>();
    items.put("pg_query_metrics", Map.of("enabled", true, "interval_seconds", 10));
    items.put("pg_activity", Map.of("enabled", true, "interval_seconds", 5));
    items.put("pg_plans", Map.of("enabled", true, "interval_seconds", 10));
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("vendor", "postgresql");
    body.put("name", "dbm-e2e");
    body.put("host", pg.getHost());
    body.put("port", pg.getMappedPort(5432));
    body.put("database", "shop");
    body.put("username", MONITOR);
    body.put("password", monitorPassword);
    body.put("tls_mode", "disable");
    body.put("items", items);
    ApiResponse created = admin.post("/api/v1/admin/integrations/targets", body);
    assertThat(created.status()).as(created.body()).isEqualTo(201);
    assertThat(created.body()).doesNotContain(monitorPassword);
    entityId = created.json().path("data").path("entity_id").asString();
    assertThat(entityId).matches("[0-9]{1,20}");
    workload();
    slowStatementWithSentinel();

    Awaitility.await()
        .atMost(120, TimeUnit.SECONDS)
        .pollInterval(2, TimeUnit.SECONDS)
        .until(
            () -> {
              ApiResponse r = get(admin, "/api/v1/databases/" + entityId + "/monitoring");
              if (r.status() != 200) {
                return false;
              }
              Map<String, String> status = new LinkedHashMap<>();
              for (JsonNode instance : r.json().path("data").path("instances")) {
                for (JsonNode item : instance.path("items")) {
                  status.put(item.path("item").asString(), item.path("status").asString());
                }
              }
              return "ok".equals(status.get("pg_query_metrics"))
                  && "ok".equals(status.get("pg_activity"))
                  && "ok".equals(status.get("pg_settings"));
            });
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SV-168b top queries: the application's prepared statement is a row with the core's"
          + " masked text (? for $1), its database and calls from the second poll on; the query"
          + " detail repeats the totals, has buckets and the per-user breakdown")
  void topQueries() {
    JsonNode rows =
        await(
            base() + "/queries?" + range() + "&limit=200",
            d -> {
              for (JsonNode row : d) {
                if (row.path("text").asString("").contains("FROM orders WHERE customer = ?")
                    && row.path("calls").asLong() > 0) {
                  return true;
                }
              }
              return false;
            });
    JsonNode row = null;
    for (JsonNode r : rows) {
      if (r.path("text").asString("").contains("FROM orders WHERE customer = ?")) {
        row = r;
      }
    }
    assertThat(row).isNotNull();
    assertThat(row.path("text").asString()).doesNotContain("$1");
    assertThat(row.path("other").asBoolean()).isFalse();
    assertThat(row.path("command").asString()).isEqualToIgnoringCase("SELECT");
    assertThat(row.path("total_time_ms").asDouble()).isPositive();
    assertThat(row.path("columns").size()).isPositive();
    querySignature = row.path("signature").asString();
    assertThat(querySignature).matches("[0-9]{1,20}");

    JsonNode detail = data(base() + "/queries/" + querySignature + "?" + range());
    assertThat(detail.path("signature").asString()).isEqualTo(querySignature);
    assertThat(detail.path("totals").path("calls").asLong()).isPositive();
    assertThat(detail.path("buckets").size()).isPositive();
    List<String> users = new ArrayList<>();
    for (JsonNode b : detail.path("breakdown")) {
      users.add(b.path("user").asString());
      assertThat(b.path("database").asString()).isEqualTo("shop");
    }
    assertThat(users).contains(APP_USER);
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SV-168c plans: the plans item's estimated plans reach the query detail (PostgreSQL JSON,"
          + " cost and rows) and the plan view shows the node table; no plan keeps a literal")
  void plans() {
    JsonNode detail;
    try {
      detail =
          await(
              base() + "/queries/" + querySignature + "?" + range(),
              d -> d.path("plans").size() > 0);
    } catch (ConditionTimeoutException e) {
      // The item's own report (status, reason, facts: candidates, explained, refused ...) says
      // where the plans stopped.
      throw new AssertionError(
          "no plan reached the query detail; pg_plans reported: " + itemReport("pg_plans"), e);
    }
    JsonNode plan = detail.path("plans").get(0);
    assertThat(plan.path("format").asString()).isEqualTo("postgresql_json");
    String planSignature = plan.path("plan_signature").asString();
    JsonNode view = data(base() + "/plans/" + planSignature + "?signature=" + querySignature);
    assertThat(view.path("plan").asString()).isNotBlank();
    assertThat(view.path("nodes").size()).isPositive();
    assertThat(view.path("nodes").get(0).path("operation").asString()).isNotBlank();
  }

  @Test
  @Order(4)
  @DisplayName(
      "T-SV-168d active sessions and blocking: a held row lock and a waiting UPDATE become a"
          + " snapshot with one blocked session under its root blocker; the blocking summary"
          + " names the root blocker; the sentinel statement is sampled masked")
  void activityAndBlocking() throws Exception {
    Connection holder = app();
    holder.setAutoCommit(false);
    try (Statement st = holder.createStatement()) {
      st.execute("UPDATE lock_a SET v = v + 1 WHERE id = 1");
    }
    Future<?> waiter =
        pool.submit(
            () -> {
              try (Connection c = app();
                  Statement st = c.createStatement()) {
                st.execute("UPDATE lock_a SET v = v + 1 WHERE id = 1");
              }
              return null;
            });
    try {
      JsonNode activity =
          await(
              base() + "/activity",
              d ->
                  d.path("snapshot").path("blocked").asInt() > 0
                      && d.path("blocking_tree").size() > 0);
      boolean sentinelSampled = false;
      boolean lockWait = false;
      for (JsonNode s : activity.path("sessions")) {
        String text = s.path("text").asString("");
        if (text.contains("pg_sleep")) {
          sentinelSampled = true;
          assertThat(text).doesNotContainIgnoringCase(SENTINEL);
        }
        if (s.path("blocked_by").size() > 0) {
          lockWait = true;
          assertThat(s.path("wait_group").asString()).isEqualTo("lock");
          assertThat(s.path("user").asString()).isEqualTo(APP_USER);
        }
      }
      assertThat(lockWait).isTrue();
      JsonNode root = activity.path("blocking_tree").get(0);
      assertThat(root.path("children").size()).isPositive();
      if (!sentinelSampled) {
        // The slow statement runs back to back; at least one snapshot of the range has it.
        JsonNode samples = data(base() + "/activity/snapshots?" + range());
        assertThat(samples.size()).isPositive();
      }

      JsonNode blocking =
          await(base() + "/blocking?" + range(), d -> d.path("root_blockers").size() > 0);
      assertThat(blocking.path("root_blockers").get(0).path("user").asString()).isEqualTo(APP_USER);
      assertThat(blocking.path("blocked_sessions").size()).isPositive();
    } finally {
      holder.rollback();
      holder.close();
      waiter.get(30, TimeUnit.SECONDS);
    }
    JsonNode waits = data(base() + "/waits?" + range());
    List<String> groups = new ArrayList<>();
    for (JsonNode g : waits.path("groups")) {
      groups.add(g.path("wait_group").asString());
    }
    assertThat(groups).contains("lock");
  }

  @Test
  @Order(5)
  @DisplayName(
      "T-SV-168e settings, overview and the database list: the settings item's values with the"
          + " ones changed from the default (track_io_timing on); the overview series and totals;"
          + " the list columns (load, calls per second, collection status) and the replication role"
          + " the metrics item read (primary, the first reading is the baseline: no change, C-323)")
  void settingsOverviewSummary() {
    JsonNode changed = await(base() + "/settings?changed=true", d -> d.size() > 0);
    JsonNode io = null;
    for (JsonNode s : changed) {
      if ("track_io_timing".equals(s.path("name").asString())) {
        io = s;
      }
    }
    assertThat(io).isNotNull();
    assertThat(io.path("value").asString()).isEqualTo("on");
    assertThat(io.path("changed_from_default").asBoolean()).isTrue();

    JsonNode overview = data(base() + "/overview?" + range());
    assertThat(overview.path("buckets").size()).isPositive();
    assertThat(overview.path("totals").path("calls").asLong()).isPositive();
    boolean anyLoad = false;
    for (JsonNode values : overview.path("load_by_wait_group")) {
      for (JsonNode x : values) {
        anyLoad |= x.isNumber() && x.asDouble() > 0;
      }
    }
    assertThat(anyLoad).isTrue();

    JsonNode summary =
        await(
            "/api/v1/databases/dbm/summary?entity_ids=" + entityId + "&" + range(),
            d ->
                d.size() == 1
                    && d.get(0).path("calls_per_second").isNumber()
                    && d.get(0).path("replication_role").isString());
    JsonNode s = summary.get(0);
    assertThat(s.path("entity_id").asString()).isEqualTo(entityId);
    assertThat(s.path("load").isNumber()).isTrue();
    assertThat(s.path("collection_status").asString()).isIn("ok", "warning");
    assertThat(s.path("connections_used").isNumber()).isTrue();
    assertThat(s.path("replication_role").asString()).isEqualTo("primary");
    assertThat(s.path("role_changed_at").isNull()).isTrue();
  }

  @Test
  @Order(20)
  @DisplayName(
      "T-SV-168f privacy: the workload's literal sentinel is in no DBM API response of this"
          + " class, no String column of the ClickHouse dbm tables, no PostgreSQL dbm row and no"
          + " server log line; the monitoring password is in no log line")
  void privacy() throws Exception {
    assertThat(BODIES).hasSizeGreaterThan(10);
    for (String b : BODIES) {
      assertThat(b).doesNotContainIgnoringCase(SENTINEL).doesNotContain(monitorPassword);
    }
    ClickHouseHttp ch = env.clickHouse(Account.MIGRATOR);
    List<List<String>> columns =
        ch.rows(
            "SELECT table, name FROM system.columns WHERE database = 'argos' AND table LIKE 'dbm%'"
                + " AND type LIKE '%String%'");
    assertThat(columns).isNotEmpty();
    for (List<String> c : columns) {
      long hits =
          ch.scalarLong(
              "SELECT count() FROM argos."
                  + c.get(0)
                  + " WHERE positionCaseInsensitive(toString("
                  + c.get(1)
                  + "), '"
                  + SENTINEL
                  + "') > 0");
      assertThat(hits).as(c.get(0) + "." + c.get(1)).isZero();
    }
    try (Connection conn = env.connect(ServerTestEnvironment.PgAccount.OWNER);
        Statement st = conn.createStatement()) {
      for (String table :
          List.of(
              "dbm_query_text",
              "dbm_settings",
              "dbm_settings_history",
              "dbm_indexes",
              "dbm_missing_indexes")) {
        try (ResultSet rs =
            st.executeQuery(
                "SELECT count(*) FROM argos."
                    + table
                    + " t WHERE row_to_json(t)::text ILIKE '%"
                    + SENTINEL
                    + "%'")) {
          rs.next();
          assertThat(rs.getLong(1)).as(table).isZero();
        }
      }
    }
    String log = IntegrationLogs.since(logOffset);
    assertThat(log).doesNotContainIgnoringCase(SENTINEL).doesNotContain(monitorPassword);
  }
}
