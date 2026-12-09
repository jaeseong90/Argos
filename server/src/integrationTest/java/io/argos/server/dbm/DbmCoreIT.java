/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.dbm;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.api.databases.DbmRecommendationMonitor;
import io.argos.server.auth.Role;
import io.argos.server.config.IntegrationLogs;
import io.argos.server.dbm.text.PlanDocuments;
import io.argos.server.dbm.text.SqlSignatures;
import io.argos.server.entity.EntityDiscovery;
import io.argos.server.entity.api.DatabaseIdentity;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityUpsert;
import io.argos.server.entity.api.RelationKind;
import io.argos.server.integrations.spi.TargetInfo;
import io.argos.server.integrations.spi.dbm.ActivitySnapshot;
import io.argos.server.integrations.spi.dbm.DbmSink;
import io.argos.server.integrations.spi.dbm.DeadlockReport;
import io.argos.server.integrations.spi.dbm.IndexInfo;
import io.argos.server.integrations.spi.dbm.IndexSnapshot;
import io.argos.server.integrations.spi.dbm.MissingIndex;
import io.argos.server.integrations.spi.dbm.PlanFormat;
import io.argos.server.integrations.spi.dbm.PlanSample;
import io.argos.server.integrations.spi.dbm.QueryStatColumn;
import io.argos.server.integrations.spi.dbm.QueryStatPoll;
import io.argos.server.integrations.spi.dbm.QueryStatRow;
import io.argos.server.integrations.spi.dbm.ServerSetting;
import io.argos.server.integrations.spi.dbm.SessionSample;
import io.argos.server.integrations.spi.dbm.SessionState;
import io.argos.server.integrations.spi.dbm.SettingsSnapshot;
import io.argos.server.integrations.spi.dbm.WaitGroup;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.TestUsers;
import io.argos.storage.clickhouse.Account;
import io.argos.storage.clickhouse.ClickHouseHttp;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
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
 * The Database Monitoring core end to end (ADR-0011 C-306, docs/21): what a collector hands to
 * {@link DbmSink} (the server's own bean) is stored in the real ClickHouse and PostgreSQL and read
 * back through the API by a viewer; the APM link and cleanup jobs; and the privacy checks: a PII
 * sentinel put into SQL literals, plans, deadlock reports and secret settings appears in no stored
 * column, API response or server log line.
 */
@Tag("integration")
@Tag("req:C-306")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DbmCoreIT {

  private static final SecureRandom RANDOM = new SecureRandom();

  /** The PII sentinel of this run: letters and digits, never an identifier we store. */
  private static final String SENTINEL = "ARGOSSEED" + HexFormat.of().toHexDigits(RANDOM.nextInt());

  private static final int APP = 9_601;
  private static final int OTHER_APP = 9_602;

  private static final List<String> BODIES = new CopyOnWriteArrayList<>();

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ApiTestClient viewer;
  private static DbmSink sink;
  private static EntityRegistry entities;
  private static long logOffset;
  private static Instant now;

  @BeforeAll
  static void start() throws Exception {
    IntegrationLogs.ensureLogPath();
    logOffset = IntegrationLogs.offset();
    env = ServerTestEnvironment.start();
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    server = ArgosTestServer.start(env, p);
    TestUsers.TestUser user =
        new TestUsers(env).create(Role.VIEWER, o -> o.mustChangePassword(false));
    viewer = server.client();
    assertThat(viewer.login(user.username(), user.password()).status()).isEqualTo(200);
    sink = server.bean(DbmSink.class);
    entities = server.bean(EntityRegistry.class);
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps =
            c.prepareStatement(
                "INSERT INTO argos.apps (id, name, env, auto_register) VALUES (?, ?, 'prod', TRUE)"
                    + " ON CONFLICT DO NOTHING")) {
      for (int id : new int[] {APP, OTHER_APP}) {
        ps.setInt(1, id);
        ps.setString(2, "dbm-it-" + id);
        ps.executeUpdate();
      }
    }
    entities.upsert(
        new EntityUpsert(
            EntityKind.SERVICE,
            EntityDiscovery.serviceKey(APP),
            "dbm-it-" + APP,
            "prod",
            Map.of(),
            "agent"));
    now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
  }

  @AfterAll
  static void stop() throws Exception {
    if (server != null) {
      server.close();
    }
    if (env != null) {
      env.close();
    }
  }

  // --- helpers -------------------------------------------------------------------------------

  /** A new DATABASE entity and the target of a collector on it. */
  private static TargetInfo database(String host) {
    String key = DatabaseIdentity.key(DatabaseIdentity.Vendor.POSTGRESQL, host, 5432, null);
    long id =
        entities.upsert(
            new EntityUpsert(EntityKind.DATABASE, key, host, "prod", Map.of(), "integration"));
    return new TargetInfo(
        UUID.randomUUID(), host, DatabaseIdentity.Vendor.POSTGRESQL, id, key, "shop");
  }

  private static ApiResponse get(String path) {
    ApiResponse r = viewer.get(path);
    BODIES.add(r.body());
    return r;
  }

  private static JsonNode data(String path) {
    ApiResponse r = get(path);
    assertThat(r.status()).as(path + " " + r.body()).isEqualTo(200);
    return r.json().path("data");
  }

  private static String range(Instant from, Instant to) {
    return "from=" + from + "&to=" + to;
  }

  private static String base(TargetInfo t) {
    return "/api/v1/databases/" + Long.toUnsignedString(t.entityId()) + "/dbm";
  }

  private static JsonNode await(String path, java.util.function.Predicate<JsonNode> ready) {
    JsonNode[] last = new JsonNode[1];
    Awaitility.await()
        .atMost(60, TimeUnit.SECONDS)
        .pollInterval(500, TimeUnit.MILLISECONDS)
        .until(
            () -> {
              last[0] = data(path);
              return ready.test(last[0]);
            });
    return last[0];
  }

  private static QueryStatRow stat(String id, String text, long calls, double time, long hits) {
    return new QueryStatRow(
        id,
        "shop",
        "app",
        text,
        false,
        null,
        calls,
        time,
        calls * 2,
        0L,
        Map.of(QueryStatColumn.SHARED_BLKS_HIT, (double) hits));
  }

  private static void awaitPostgres() throws InterruptedException {
    assertThat(server.bean(DbmCore.class).awaitPostgres(Duration.ofSeconds(30))).isTrue();
  }

  private static ClickHouseHttp ch() {
    return env.clickHouse(Account.MIGRATOR);
  }

  // --- statistics ----------------------------------------------------------------------------

  private static TargetInfo statsDb;
  private static String statsSignature;

  @Test
  @Order(1)
  @DisplayName(
      "T-SV-160 statistics end to end: two polls through the sink become one window of"
          + " increases; the top queries, the query detail (series, split by user) and the"
          + " overview read the same sums from raw and, for a range over 6 h, from the 1-minute"
          + " rollup; texts are masked and stored once in PostgreSQL")
  void statistics() throws Exception {
    statsDb = database("stats.dbm-it.test");
    Instant t1 = now.minusSeconds(300);
    String q1 = "SELECT * FROM orders WHERE id = 42 AND email = '" + SENTINEL + "'";
    String q2 = "UPDATE stock SET qty = qty - 1 WHERE sku = 'X-1'";
    sink.queryStats(
        statsDb,
        new QueryStatPoll(
            t1, null, List.of(stat("1", q1, 100, 1_000, 500), stat("2", q2, 10, 50, 20)), false));
    sink.queryStats(
        statsDb,
        new QueryStatPoll(
            t1.plusSeconds(60),
            null,
            List.of(stat("1", null, 130, 1_600, 800), stat("2", null, 12, 70, 25)),
            false));
    awaitPostgres();
    String path = base(statsDb) + "/queries?" + range(now.minusSeconds(3600), now.plusSeconds(60));
    JsonNode rows = await(path, n -> n.size() == 2);
    long calls = 0;
    double time = 0;
    for (JsonNode r : rows) {
      calls += r.path("calls").asLong();
      time += r.path("total_time_ms").asDouble();
      assertThat(r.path("other").asBoolean()).isFalse();
      assertThat(r.path("text").asString()).doesNotContain(SENTINEL).doesNotContain("42");
    }
    assertThat(calls).isEqualTo(32);
    assertThat(time).isEqualTo(620.0);
    JsonNode top = rows.get(0);
    assertThat(top.path("calls").asLong()).isEqualTo(30);
    assertThat(top.path("total_time_ms").asDouble()).isEqualTo(600.0);
    assertThat(top.path("columns").path("shared_blks_hit").asDouble()).isEqualTo(300.0);
    assertThat(top.path("share").asDouble())
        .isCloseTo(600.0 / 620.0, org.assertj.core.data.Offset.offset(1e-9));
    assertThat(top.path("text").asString()).startsWith("SELECT * FROM orders WHERE");
    statsSignature = top.path("signature").asString();

    // A range over 6 hours reads the rollups: the same sums.
    JsonNode rolled =
        await(
            base(statsDb)
                + "/queries?"
                + range(now.minus(Duration.ofHours(8)), now.plusSeconds(60)),
            n -> n.size() == 2);
    long rolledCalls = 0;
    for (JsonNode r : rolled) {
      rolledCalls += r.path("calls").asLong();
    }
    assertThat(rolledCalls).isEqualTo(32);

    JsonNode detail =
        data(
            base(statsDb)
                + "/queries/"
                + statsSignature
                + "?"
                + range(now.minusSeconds(3600), now.plusSeconds(60)));
    assertThat(detail.path("totals").path("calls").asLong()).isEqualTo(30);
    double seriesCalls = 0;
    for (JsonNode v : detail.path("series").path("calls")) {
      seriesCalls += v.isNull() ? 0 : v.asDouble();
    }
    assertThat(seriesCalls).isEqualTo(30.0);
    assertThat(detail.path("breakdown")).hasSize(1);
    assertThat(detail.path("breakdown").get(0).path("user").asString()).isEqualTo("app");
    assertThat(detail.path("text").asString()).doesNotContain(SENTINEL);

    JsonNode overview =
        data(base(statsDb) + "/overview?" + range(now.minusSeconds(3600), now.plusSeconds(60)));
    assertThat(overview.path("totals").path("calls").asLong()).isEqualTo(32);
    assertThat(overview.path("buckets").size()).isEqualTo(overview.path("calls_per_second").size());

    // Sorting and the 404 of an unknown query.
    JsonNode byCalls = data(path + "&sort=calls:asc");
    assertThat(byCalls.get(0).path("calls").asLong()).isEqualTo(2);
    assertThat(get(base(statsDb) + "/queries/123?" + range(now.minusSeconds(60), now)).status())
        .isEqualTo(404);
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps =
            c.prepareStatement("SELECT count(*) FROM argos.dbm_query_text WHERE entity_id = ?")) {
      ps.setLong(1, statsDb.entityId());
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        assertThat(rs.getLong(1)).isEqualTo(2);
      }
    }
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SV-161 top 200 and other: 230 queries in one window keep 200 rows and the other row"
          + " (signature 0, last), whose calls make the totals whole; meta.truncated is false"
          + " because no query is lost")
  void topAndOther() {
    TargetInfo db = database("top.dbm-it.test");
    Instant t1 = now.minusSeconds(240);
    List<QueryStatRow> first = new ArrayList<>();
    List<QueryStatRow> second = new ArrayList<>();
    for (int i = 0; i < 230; i++) {
      String text = "SELECT c" + i + " FROM t" + i + " WHERE id = 1";
      first.add(stat("s" + i, text, 0, 0, 0));
      second.add(stat("s" + i, null, 1, i + 1.0, 0));
    }
    sink.queryStats(db, new QueryStatPoll(t1, null, first, false));
    sink.queryStats(db, new QueryStatPoll(t1.plusSeconds(60), null, second, false));
    JsonNode rows =
        await(
            base(db) + "/queries?limit=200&" + range(now.minusSeconds(3600), now.plusSeconds(60)),
            n -> n.size() == 201);
    JsonNode other = rows.get(200);
    assertThat(other.path("other").asBoolean()).isTrue();
    assertThat(other.path("signature").asString()).isEqualTo("0");
    assertThat(other.path("calls").asLong()).isEqualTo(30);
    long calls = 0;
    for (JsonNode r : rows) {
      calls += r.path("calls").asLong();
    }
    assertThat(calls).isEqualTo(230);
  }

  // --- activity ------------------------------------------------------------------------------

  private static TargetInfo activityDb;

  private static SessionSample session(
      String id, SessionState state, WaitGroup wait, long secondsAgo, String text, String... by) {
    Instant at = now.minusSeconds(120);
    return new SessionSample(
        id,
        "shop",
        "app",
        "dbm-it-" + APP,
        "10.20.30.40:5555",
        state,
        false,
        wait,
        wait == null ? null : "Lock:transactionid",
        at.minusSeconds(secondsAgo + 5),
        at.minusSeconds(secondsAgo),
        at.minusSeconds(secondsAgo),
        "src-" + id,
        text,
        false,
        List.of(by));
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SV-162 activity end to end: a snapshot with a blocking chain is stored and read back"
          + " (counts, sessions with masked text and client address, the blocking tree, the"
          + " application of a session by its program name); blocking, waits, snapshots and the"
          + " query samples agree; the db_* metrics are written")
  void activity() throws Exception {
    activityDb = database("activity.dbm-it.test");
    entities.relate(
        EntityDiscovery.serviceId(APP), RelationKind.USES, activityDb.entityId(), "agent");
    String update = "UPDATE accounts SET balance = 0 WHERE owner = '" + SENTINEL + "'";
    List<SessionSample> sessions =
        List.of(
            session("100", SessionState.IDLE_IN_TRANSACTION, null, 400, null),
            session("101", SessionState.ACTIVE, WaitGroup.LOCK, 30, update, "100"),
            session("102", SessionState.ACTIVE, WaitGroup.LOCK, 10, update, "101"),
            session("103", SessionState.ACTIVE, null, 5, "SELECT 1"));
    sink.activity(activityDb, new ActivitySnapshot(now.minusSeconds(120), sessions, false));
    JsonNode a =
        await(
            base(activityDb) + "/activity",
            n -> !n.path("snapshot").isNull() && n.path("snapshot").isObject());
    assertThat(a.path("snapshot").path("sessions").asInt()).isEqualTo(4);
    assertThat(a.path("snapshot").path("blocked").asInt()).isEqualTo(2);
    assertThat(a.path("snapshot").path("idle_in_transaction").asInt()).isEqualTo(1);
    assertThat(a.path("sessions")).hasSize(4);
    String updateSignature = null;
    for (JsonNode s : a.path("sessions")) {
      assertThat(s.path("client_addr").asString()).isEqualTo("10.20.30.0");
      assertThat(s.path("text").asString()).doesNotContain(SENTINEL);
      if (s.path("session_id").asString().equals("101")) {
        updateSignature = s.path("signature").asString();
        assertThat(s.path("blocked_by").get(0).asString()).isEqualTo("100");
        assertThat(s.path("wait_group").asString()).isEqualTo("lock");
      }
      // The program name is the application's name: the session shows the application.
      assertThat(s.path("matched_app").path("app_id").asInt()).isEqualTo(APP);
    }
    assertThat(a.path("blocking_tree")).hasSize(1);
    JsonNode root = a.path("blocking_tree").get(0);
    assertThat(root.path("session_id").asString()).isEqualTo("100");
    assertThat(root.path("children").get(0).path("session_id").asString()).isEqualTo("101");
    assertThat(root.path("children").get(0).path("children").get(0).path("session_id").asString())
        .isEqualTo("102");

    String r = range(now.minusSeconds(600), now.plusSeconds(60));
    JsonNode blocking = data(base(activityDb) + "/blocking?" + r);
    assertThat(blocking.path("root_blockers").get(0).path("session_id").asString())
        .isEqualTo("100");
    assertThat(blocking.path("blocked_executions").asLong()).isEqualTo(2);
    JsonNode waits = data(base(activityDb) + "/waits?" + r);
    double lock = 0;
    for (JsonNode g : waits.path("groups")) {
      if (g.path("wait_group").asString().equals("lock")) {
        lock = g.path("load").asDouble();
      }
    }
    assertThat(lock).isEqualTo(2.0);
    assertThat(data(base(activityDb) + "/activity/snapshots?" + r)).hasSize(1);
    assertThat(updateSignature).isNotNull();
    JsonNode samples = data(base(activityDb) + "/queries/" + updateSignature + "/samples?" + r);
    assertThat(samples).hasSize(2);
    Awaitility.await()
        .atMost(60, TimeUnit.SECONDS)
        .until(
            () ->
                ch().scalarLong(
                            "SELECT count() FROM argos.metric_point WHERE entity_id = "
                                + Long.toUnsignedString(activityDb.entityId())
                                + " AND name = 'db_blocked_sessions' AND value = 2")
                    > 0);
  }

  // --- plans ---------------------------------------------------------------------------------

  private static final String PLAN =
      "[{\"Plan\": {\"Node Type\": \"Hash Join\", \"Total Cost\": 210.5, \"Plan Rows\": 40,"
          + " \"Plans\": [{\"Node Type\": \"Seq Scan\", \"Relation Name\": \"customers\","
          + " \"Filter\": \"((email)::text = 'SENTINEL'::text)\", \"Total Cost\": 120.5, \"Plan"
          + " Rows\": 3}, {\"Node Type\": \"Index Scan\", \"Relation Name\": \"orders\", \"Index"
          + " Name\": \"orders_customer_idx\", \"Total Cost\": 8.3, \"Plan Rows\": 10}]}}]";

  @Test
  @Order(4)
  @DisplayName(
      "T-SV-163 plans end to end: wantsPlan allows 60 per query and hour; 20 samples of one plan"
          + " keep 15 sample rows and one document; the plan view has the masked document and"
          + " its nodes, the query detail lists the plan")
  void plans() throws Exception {
    TargetInfo db = database("plans.dbm-it.test");
    String text =
        "SELECT * FROM orders o JOIN customers c ON c.id = o.customer_id WHERE c.email = '"
            + SENTINEL
            + "'";
    int allowed = 0;
    for (int i = 0; i < 65; i++) {
      if (sink.wantsPlan(db, text)) {
        allowed++;
      }
    }
    assertThat(allowed).isEqualTo(60);
    String plan = PLAN.replace("SENTINEL", SENTINEL);
    for (int i = 0; i < 20; i++) {
      sink.plan(
          db,
          new PlanSample(
              now.minusSeconds(100 - i),
              null,
              text,
              PlanFormat.POSTGRESQL_JSON,
              plan,
              null,
              210.5,
              40.0));
    }
    awaitPostgres();
    int dialect = SqlSignatures.dialect(DatabaseIdentity.Vendor.POSTGRESQL);
    long ps =
        PlanDocuments.signature(
            PlanFormat.POSTGRESQL_JSON,
            PlanDocuments.mask(PlanFormat.POSTGRESQL_JSON, plan, dialect),
            null);
    String sig = SqlSignatures.format(SqlSignatures.sign(text, dialect, false, "x").signature());
    String entity = Long.toUnsignedString(db.entityId());
    Awaitility.await()
        .atMost(60, TimeUnit.SECONDS)
        .until(
            () ->
                ch().scalarLong(
                            "SELECT count() FROM argos.dbm_plan_sample WHERE entity_id = " + entity)
                    == 15);
    JsonNode doc =
        await(
            base(db) + "/plans/" + SqlSignatures.format(ps) + "?signature=" + sig,
            n -> n.isObject());
    assertThat(doc.path("format").asString()).isEqualTo("postgresql_json");
    assertThat(doc.path("plan").asString())
        .doesNotContain(SENTINEL)
        .contains("orders_customer_idx");
    assertThat(doc.path("nodes")).hasSize(3);
    assertThat(doc.path("total_cost").asDouble()).isEqualTo(210.5);
    JsonNode detail =
        data(
            base(db)
                + "/queries/"
                + sig
                + "?"
                + range(now.minusSeconds(3600), now.plusSeconds(60)));
    assertThat(detail.path("plans")).hasSize(1);
    assertThat(detail.path("plans").get(0).path("samples").asLong()).isEqualTo(15);
    assertThat(detail.path("plans").get(0).path("relative_cost").asDouble()).isEqualTo(1.0);
    assertThat(
            ch().scalarLong("SELECT count() FROM argos.dbm_plan FINAL WHERE entity_id = " + entity))
        .isEqualTo(1);
  }

  // --- settings, indexes, deadlocks ----------------------------------------------------------

  private static TargetInfo settingsDb;

  @Test
  @Order(5)
  @DisplayName(
      "T-SV-164 settings and indexes: the first snapshot keeps no history, a change is recorded"
          + " with old and new values, a secret setting shows ****; unused and duplicate indexes"
          + " and the optimizer's missing index suggestion are recommended, an expression column"
          + " is masked")
  void settingsAndIndexes() throws Exception {
    settingsDb = database("settings.dbm-it.test");
    Instant at = now.minusSeconds(200);
    List<ServerSetting> before =
        List.of(
            new ServerSetting("work_mem", "4MB", "kB", "4MB", "default", false),
            new ServerSetting("shared_buffers", "1GB", "8kB", "128MB", "configuration file", true),
            new ServerSetting(
                "ssl_passphrase_command", "echo " + SENTINEL, null, "", "file", false));
    sink.settings(settingsDb, new SettingsSnapshot(at, before));
    List<ServerSetting> after =
        List.of(
            new ServerSetting("work_mem", "64MB", "kB", "4MB", "session", false),
            new ServerSetting("shared_buffers", "1GB", "8kB", "128MB", "configuration file", true),
            new ServerSetting(
                "ssl_passphrase_command", "echo " + SENTINEL + "2", null, "", "file", false));
    sink.settings(settingsDb, new SettingsSnapshot(at.plusSeconds(60), after));
    sink.indexes(
        settingsDb,
        new IndexSnapshot(
            at,
            List.of(
                new IndexInfo(
                    "shop",
                    "public",
                    "orders",
                    "orders_pkey",
                    List.of("id"),
                    true,
                    true,
                    900L,
                    1L << 20),
                new IndexInfo(
                    "shop",
                    "public",
                    "orders",
                    "orders_status_idx",
                    List.of("status"),
                    false,
                    false,
                    0L,
                    1L << 20),
                new IndexInfo(
                    "shop",
                    "public",
                    "orders",
                    "orders_customer_idx",
                    List.of("customer_id"),
                    false,
                    false,
                    10L,
                    1L << 20),
                new IndexInfo(
                    "shop",
                    "public",
                    "orders",
                    "orders_customer_created_idx",
                    List.of("customer_id", "created_at"),
                    false,
                    false,
                    50L,
                    1L << 20),
                new IndexInfo(
                    "shop",
                    "public",
                    "users",
                    "users_email_lower_idx",
                    List.of("lower((email)::text) WHERE email <> '" + SENTINEL + "'"),
                    false,
                    false,
                    5L,
                    1L << 20)),
            false,
            List.of(
                new MissingIndex(
                    "shop",
                    "public",
                    "lines",
                    List.of("order_id"),
                    List.of("created_at"),
                    List.of("amount"),
                    800,
                    200,
                    300.0,
                    90.0))));
    awaitPostgres();
    JsonNode changed = data(base(settingsDb) + "/settings?changed=true");
    List<String> names = new ArrayList<>();
    for (JsonNode s : changed) {
      names.add(s.path("name").asString());
    }
    assertThat(names).contains("work_mem", "shared_buffers");
    JsonNode all = data(base(settingsDb) + "/settings");
    for (JsonNode s : all) {
      if (s.path("name").asString().equals("ssl_passphrase_command")) {
        assertThat(s.path("value").asString()).isEqualTo("****");
      }
    }
    JsonNode history =
        data(
            base(settingsDb)
                + "/settings/history?"
                + range(now.minusSeconds(3600), now.plusSeconds(60)));
    assertThat(history).hasSize(1);
    assertThat(history.get(0).path("name").asString()).isEqualTo("work_mem");
    assertThat(history.get(0).path("old_value").asString()).isEqualTo("4MB");
    assertThat(history.get(0).path("new_value").asString()).isEqualTo("64MB");
    JsonNode recommendations = data(base(settingsDb) + "/recommendations");
    List<String> found = new ArrayList<>();
    for (JsonNode r : recommendations) {
      found.add(r.path("kind").asString() + ":" + r.path("index").asString());
    }
    assertThat(found)
        .contains("unused_index:orders_status_idx", "duplicate_index:orders_customer_idx");
    JsonNode suggestion = null;
    for (JsonNode r : recommendations) {
      if (r.path("kind").asString().equals("missing_index")
          && r.path("detail").path("source").asString("").equals("optimizer")) {
        suggestion = r;
      }
    }
    assertThat(suggestion).as("missing index suggestion").isNotNull();
    assertThat(suggestion.path("table").asString()).isEqualTo("lines");
    assertThat(suggestion.path("severity").asString()).isEqualTo("warning");
    assertThat(suggestion.path("detail").path("equality_columns").get(0).asString())
        .isEqualTo("order_id");
    assertThat(suggestion.path("detail").path("improvement_measure").asDouble())
        .isEqualTo(300.0 * 0.9 * 1000);
  }

  @Test
  @Order(6)
  @DisplayName(
      "T-SV-165 deadlocks: a report given twice is stored once (30 days), the participants' SQL"
          + " is masked and signed, the single deadlock carries the masked report")
  void deadlocks() {
    TargetInfo db = database("deadlocks.dbm-it.test");
    String id = "xe:" + now.toEpochMilli() + ":abc";
    String stmt = "UPDATE accounts SET balance = 1 WHERE owner = N'" + SENTINEL + "'";
    DeadlockReport report =
        new DeadlockReport(
            now.minusSeconds(90),
            id,
            "55",
            List.of(
                new DeadlockReport.Participant(
                    "55",
                    true,
                    "shop",
                    "app",
                    "order-api",
                    "KEY: 5:72057594043039744 (1a2b)",
                    "X",
                    stmt),
                new DeadlockReport.Participant(
                    "56",
                    false,
                    "shop",
                    "app",
                    "order-api",
                    "KEY: 5:72057594043039744 (3c4d)",
                    "U",
                    stmt)),
            "<deadlock><process-list><process id=\"p55\"><inputbuf>"
                + stmt
                + "</inputbuf></process></process-list></deadlock>");
    sink.deadlocks(db, List.of(report));
    sink.deadlocks(db, List.of(report));
    String r = range(now.minusSeconds(3600), now.plusSeconds(60));
    JsonNode list = await(base(db) + "/deadlocks?" + r, n -> n.size() >= 1);
    assertThat(list).hasSize(1);
    JsonNode d = list.get(0);
    assertThat(d.path("deadlock_id").asString()).isEqualTo(id);
    assertThat(d.path("processes")).hasSize(2);
    assertThat(d.path("processes").get(0).path("victim").asBoolean()).isTrue();
    assertThat(d.path("processes").get(0).path("text").asString()).doesNotContain(SENTINEL);
    JsonNode one = data(base(db) + "/deadlocks/" + id);
    assertThat(one.path("report").asString()).contains("deadlock").doesNotContain(SENTINEL);
    assertThat(get(base(db) + "/deadlocks/nope").status()).isEqualTo(404);
  }

  // --- APM link and cleanup ------------------------------------------------------------------

  @Test
  @Order(7)
  @DisplayName(
      "T-SV-166 APM link: an agent statement of an application whose service uses the database"
          + " links to the query of the same signature; an application without the relation"
          + " does not; the links and calling services APIs show it")
  void apmLink() throws Exception {
    TargetInfo db = database("link.dbm-it.test");
    entities.relate(EntityDiscovery.serviceId(APP), RelationKind.USES, db.entityId(), "agent");
    Instant t1 = now.minusSeconds(180);
    String dbText = "SELECT o.id, o.total FROM orders o WHERE o.customer_id = $1";
    sink.queryStats(db, new QueryStatPoll(t1, null, List.of(stat("pg1", dbText, 5, 5, 0)), false));
    sink.queryStats(
        db,
        new QueryStatPoll(t1.plusSeconds(60), null, List.of(stat("pg1", null, 9, 9, 0)), false));
    awaitPostgres();
    long sqlId = 0x5151_5151_5151L;
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps =
            c.prepareStatement(
                "INSERT INTO argos.dictionary (app_id, kind, hash64, text) VALUES (?, 'sql', ?, ?)")) {
      for (int app : new int[] {APP, OTHER_APP}) {
        ps.setInt(1, app);
        ps.setLong(2, sqlId);
        ps.setString(3, "SELECT o.id, o.total FROM orders o WHERE o.customer_id = ?");
        ps.executeUpdate();
      }
    }
    DbmJobs.Linked linked = server.bean(DbmJobs.class).link();
    assertThat(linked.links()).isGreaterThanOrEqualTo(1);
    JsonNode links =
        data("/api/v1/apps/" + APP + "/sql/dbm-links?sql_ids=" + Long.toUnsignedString(sqlId));
    assertThat(links).hasSize(1);
    assertThat(links.get(0).path("entity_id").asString())
        .isEqualTo(Long.toUnsignedString(db.entityId()));
    JsonNode none =
        data(
            "/api/v1/apps/" + OTHER_APP + "/sql/dbm-links?sql_ids=" + Long.toUnsignedString(sqlId));
    assertThat(none).isEmpty();
    JsonNode services =
        data(base(db) + "/services?" + range(now.minusSeconds(3600), now.plusSeconds(60)));
    assertThat(services).isNotEmpty();
    assertThat(services.get(0).path("app_id").asInt()).isEqualTo(APP);
    assertThat(services.get(0).path("queries").asInt()).isEqualTo(1);
    String signature = links.get(0).path("signature").asString();
    JsonNode detail =
        await(
            base(db)
                + "/queries/"
                + signature
                + "?"
                + range(now.minusSeconds(3600), now.plusSeconds(60)),
            n -> n.path("services").size() == 1);
    assertThat(detail.path("services").get(0).path("app_id").asInt()).isEqualTo(APP);
  }

  @Test
  @Order(8)
  @DisplayName(
      "T-SV-167 cleanup and retention: texts unused for 90 days, setting changes older than 400"
          + " days and links not confirmed for 7 days are deleted; the raw tables keep 15 or 30"
          + " days (TTL)")
  void cleanupAndTtl() throws Exception {
    try (Connection c = env.connect(PgAccount.OWNER);
        Statement st = c.createStatement()) {
      st.executeUpdate(
          "UPDATE argos.dbm_query_text SET last_seen = now() - interval '91 days' WHERE entity_id = "
              + statsDb.entityId());
      st.executeUpdate(
          "UPDATE argos.dbm_settings_history SET changed_at = now() - interval '401 days' WHERE"
              + " entity_id = "
              + settingsDb.entityId());
      st.executeUpdate("UPDATE argos.dbm_apm_links SET last_seen = now() - interval '8 days'");
    }
    DbmJobs.Cleanup result = server.bean(DbmJobs.class).cleanup();
    assertThat(result.texts()).isGreaterThanOrEqualTo(2);
    assertThat(result.history()).isGreaterThanOrEqualTo(1);
    assertThat(result.links()).isGreaterThanOrEqualTo(1);
    Map<String, String> ttl =
        Map.of(
            "dbm_query_stat", "15",
            "dbm_activity", "15",
            "dbm_procedure_stat", "15",
            "dbm_plan", "30",
            "dbm_plan_sample", "30",
            "dbm_deadlock", "30");
    for (Map.Entry<String, String> e : ttl.entrySet()) {
      String engine =
          ch().scalar(
                  "SELECT engine_full FROM system.tables WHERE database = 'argos' AND name = '"
                      + e.getKey()
                      + "'");
      assertThat(engine)
          .as(e.getKey())
          .contains("TTL")
          .contains("toIntervalDay(" + e.getValue() + ")");
    }
  }

  // --- ADR-0011 C-323: roles, events, plan baselines, table statistics ------------------------

  /** A time a few minutes ago: the events of these tests are in the past of every range. */
  private static Instant recent() {
    return Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(300);
  }

  private static List<List<Object>> pg(String sql) throws Exception {
    List<List<Object>> out = new ArrayList<>();
    try (Connection c = env.connect(PgAccount.OWNER);
        Statement st = c.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      int n = rs.getMetaData().getColumnCount();
      while (rs.next()) {
        List<Object> row = new ArrayList<>();
        for (int i = 1; i <= n; i++) {
          row.add(rs.getObject(i));
        }
        out.add(row);
      }
    }
    return out;
  }

  private static void awaitMetric(long entity, String name, String condition) {
    Awaitility.await()
        .atMost(60, TimeUnit.SECONDS)
        .until(
            () ->
                ch().scalarLong(
                            "SELECT count() FROM argos.metric_point WHERE entity_id = "
                                + Long.toUnsignedString(entity)
                                + " AND name = '"
                                + name
                                + "' AND "
                                + condition)
                    > 0);
  }

  @Test
  @Order(9)
  @DisplayName(
      "T-SV-428 replication roles on real PostgreSQL (V041): the first roles are the baseline;"
          + " after the core forgets the targets (a restart) the roles are read back from"
          + " dbm_roles, so a failover between the two reads is one role_change event per member"
          + " with the cluster, db_role_changes 1; the events, cluster and summary APIs show the"
          + " roles and the changes of both members")
  void roles() throws Exception {
    TargetInfo cluster = database("cluster.dbm-it.test");
    TargetInfo writer = database("writer.dbm-it.test");
    TargetInfo reader = database("reader.dbm-it.test");
    long cid = cluster.entityId();
    entities.relate(writer.entityId(), RelationKind.MEMBER_OF, cid, "integration");
    entities.relate(reader.entityId(), RelationKind.MEMBER_OF, cid, "integration");
    Instant t0 = recent();
    sink.role(writer, "writer", cid, t0);
    sink.role(reader, "reader", cid, t0);
    awaitPostgres();
    assertThat(
            pg(
                "SELECT count(*) FROM argos.dbm_events WHERE entity_id IN ("
                    + writer.entityId()
                    + ", "
                    + reader.entityId()
                    + ")"))
        .containsExactly(List.of(0L));
    sink.forget(writer.id());
    sink.forget(reader.id());
    sink.role(writer, "reader", cid, t0.plusSeconds(60));
    sink.role(reader, "writer", cid, t0.plusSeconds(60));
    awaitPostgres();
    assertThat(
            pg(
                "SELECT entity_id, cluster_entity_id, from_role, to_role FROM argos.dbm_events"
                    + " WHERE type = 'role_change' AND cluster_entity_id = "
                    + cid
                    + " ORDER BY entity_id"))
        .containsExactly(
            List.of(writer.entityId(), cid, "writer", "reader"),
            List.of(reader.entityId(), cid, "reader", "writer"));
    assertThat(pg("SELECT role FROM argos.dbm_roles WHERE entity_id = " + writer.entityId()))
        .containsExactly(List.of("reader"));
    awaitMetric(writer.entityId(), "db_role_changes", "value = 1");

    String r = range(t0.minusSeconds(3600), t0.plusSeconds(3600));
    JsonNode events = data(base(writer) + "/events?type=role_change&" + r);
    assertThat(events).hasSize(2);
    List<String> moves = new ArrayList<>();
    for (JsonNode e : events) {
      assertThat(e.path("type").asString()).isEqualTo("role_change");
      assertThat(e.path("cluster_entity_id").asString()).isEqualTo(Long.toUnsignedString(cid));
      moves.add(
          e.path("entity_name").asString()
              + ":"
              + e.path("from_role").asString()
              + ">"
              + e.path("to_role").asString());
    }
    assertThat(moves)
        .containsExactlyInAnyOrder(
            "writer.dbm-it.test:writer>reader", "reader.dbm-it.test:reader>writer");

    JsonNode c = data(base(reader) + "/cluster");
    assertThat(c.path("cluster_entity_id").asString()).isEqualTo(Long.toUnsignedString(cid));
    assertThat(c.path("cluster_name").asString()).isEqualTo("cluster.dbm-it.test");
    Map<String, String> roles = new LinkedHashMap<>();
    for (JsonNode m : c.path("members")) {
      roles.put(m.path("name").asString(), m.path("replication_role").asString());
      assertThat(m.path("role_changed_at").isNull()).isFalse();
    }
    assertThat(roles)
        .containsExactlyInAnyOrderEntriesOf(
            Map.of("writer.dbm-it.test", "reader", "reader.dbm-it.test", "writer"));
    assertThat(c.path("role_changes")).hasSize(2);
    // The cluster entity itself lists the same members.
    assertThat(data(base(cluster) + "/cluster").path("members")).hasSize(2);

    JsonNode summary =
        data(
            "/api/v1/databases/dbm/summary?entity_ids="
                + Long.toUnsignedString(writer.entityId())
                + ","
                + Long.toUnsignedString(cid)
                + "&"
                + r);
    Map<String, JsonNode> byId = new LinkedHashMap<>();
    for (JsonNode s : summary) {
      byId.put(s.path("entity_id").asString(), s);
    }
    JsonNode w = byId.get(Long.toUnsignedString(writer.entityId()));
    assertThat(w.path("replication_role").asString()).isEqualTo("reader");
    assertThat(w.path("cluster_entity_id").asString()).isEqualTo(Long.toUnsignedString(cid));
    assertThat(w.path("role_changed_at").isNull()).isFalse();
    assertThat(byId.get(Long.toUnsignedString(cid)).path("replication_role").isNull()).isTrue();
    // Unknown type: 400.
    assertThat(get(base(writer) + "/events?type=failover").status()).isEqualTo(400);
  }

  private static final String CHEAP =
      "[{\"Plan\": {\"Node Type\": \"Index Scan\", \"Relation Name\": \"orders\", \"Index"
          + " Name\": \"orders_customer_idx\", \"Index Cond\": \"(customer_id = 7)\", \"Total"
          + " Cost\": 10, \"Plan Rows\": 3}}]";

  private static final String SCAN =
      "[{\"Plan\": {\"Node Type\": \"Seq Scan\", \"Relation Name\": \"orders\", \"Filter\":"
          + " \"(customer_id = 7)\", \"Total Cost\": 50, \"Plan Rows\": 3}}]";

  @Test
  @Order(10)
  @DisplayName(
      "T-SV-428 plan cost baseline on real PostgreSQL (V041): the cheapest plan of a query is"
          + " kept in dbm_plan_baselines, so a plan five times as costly after a restart is a"
          + " plan_cost_change event (query, both plan signatures, costs, ratio) and the tagged"
          + " db_plan_cost_change_ratio; the events API lists it")
  void planBaseline() throws Exception {
    TargetInfo db = database("baseline.dbm-it.test");
    String text = "SELECT * FROM orders WHERE customer_id = 7";
    Instant t0 = recent();
    sink.plan(
        db, new PlanSample(t0, null, text, PlanFormat.POSTGRESQL_JSON, CHEAP, null, 10.0, 3.0));
    awaitPostgres();
    int dialect = SqlSignatures.dialect(DatabaseIdentity.Vendor.POSTGRESQL);
    long sig = SqlSignatures.sign(text, dialect, false, "x").signature();
    assertThat(
            pg(
                "SELECT cheapest_cost, cardinality(plan_signatures) FROM argos.dbm_plan_baselines"
                    + " WHERE entity_id = "
                    + db.entityId()))
        .containsExactly(List.of(10.0, 1));
    sink.forget(db.id());
    sink.plan(
        db,
        new PlanSample(
            t0.plusSeconds(60), null, text, PlanFormat.POSTGRESQL_JSON, SCAN, null, 50.0, 3.0));
    awaitPostgres();
    long cheap =
        PlanDocuments.signature(
            PlanFormat.POSTGRESQL_JSON,
            PlanDocuments.mask(PlanFormat.POSTGRESQL_JSON, CHEAP, dialect),
            null);
    long scan =
        PlanDocuments.signature(
            PlanFormat.POSTGRESQL_JSON,
            PlanDocuments.mask(PlanFormat.POSTGRESQL_JSON, SCAN, dialect),
            null);
    assertThat(
            pg(
                "SELECT query_signature, plan_signature, previous_plan_signature, cost,"
                    + " previous_cost, cost_ratio FROM argos.dbm_events WHERE type ="
                    + " 'plan_cost_change' AND entity_id = "
                    + db.entityId()))
        .containsExactly(List.of(sig, scan, cheap, 50.0, 10.0, 5.0));
    awaitMetric(db.entityId(), "db_plan_cost_change_ratio", "value = 5");
    JsonNode events =
        data(
            base(db)
                + "/events?type=plan_cost_change&"
                + range(t0.minusSeconds(3600), t0.plusSeconds(3600)));
    assertThat(events).hasSize(1);
    JsonNode e = events.get(0);
    assertThat(e.path("signature").asString()).isEqualTo(SqlSignatures.format(sig));
    assertThat(e.path("plan_signature").asString()).isEqualTo(SqlSignatures.format(scan));
    assertThat(e.path("previous_plan_signature").asString()).isEqualTo(SqlSignatures.format(cheap));
    assertThat(e.path("cost_ratio").asDouble()).isEqualTo(5.0);
    assertThat(e.path("from_role").isNull()).isTrue();
  }

  @Test
  @Order(11)
  @DisplayName(
      "T-SV-428 sequential scan missing index on real PostgreSQL and ClickHouse (V041): the"
          + " table statistics of the index read are kept in dbm_table_stats; a stored plan with"
          + " a filtered Seq Scan on the large table is a missing_index recommendation (source"
          + " seq_scan); the recommendation monitor writes db_recommendations and, for every"
          + " kind, db_recommendations_new")
  void seqScanRecommendation() throws Exception {
    TargetInfo db = database("seqscan.dbm-it.test");
    String text = "SELECT * FROM orders WHERE customer_id = 7";
    Instant t0 = recent();
    sink.queryStats(db, new QueryStatPoll(t0, null, List.of(stat("q1", text, 1, 1.0, 1)), false));
    sink.indexes(
        db,
        new IndexSnapshot(
            t0,
            List.of(),
            false,
            List.of(),
            List.of(
                new io.argos.server.integrations.spi.dbm.TableStat(
                    "shop", "public", "orders", 300_000L, 900L, 270_000_000L, 100L, 64_000_000L),
                new io.argos.server.integrations.spi.dbm.TableStat(
                    "shop", "public", "tiny", 40L, 5_000L, 200_000L, 0L, 8_192L))));
    sink.plan(
        db, new PlanSample(t0, "q1", text, PlanFormat.POSTGRESQL_JSON, SCAN, null, 50.0, 3.0));
    awaitPostgres();
    assertThat(
            pg(
                "SELECT table_name, live_rows FROM argos.dbm_table_stats WHERE entity_id = "
                    + db.entityId()
                    + " ORDER BY table_name"))
        .containsExactly(List.of("orders", 300_000L), List.of("tiny", 40L));
    JsonNode recs =
        await(
            base(db) + "/recommendations",
            n -> {
              for (JsonNode x : n) {
                if (x.path("detail").path("source").asString().equals("seq_scan")) {
                  return true;
                }
              }
              return false;
            });
    JsonNode rec = null;
    for (JsonNode x : recs) {
      if (x.path("detail").path("source").asString().equals("seq_scan")) {
        rec = x;
      }
    }
    assertThat(rec).isNotNull();
    assertThat(rec.path("kind").asString()).isEqualTo("missing_index");
    assertThat(rec.path("severity").asString()).isEqualTo("warning");
    assertThat(rec.path("table").asString()).isEqualTo("orders");
    assertThat(rec.path("detail").path("equality_columns").get(0).asString())
        .isEqualTo("customer_id");
    assertThat(rec.path("detail").path("live_rows").asLong()).isEqualTo(300_000L);

    DbmRecommendationMonitor monitor = server.bean(DbmRecommendationMonitor.class);
    DbmRecommendationMonitor.Run run = monitor.run();
    assertThat(run.databases()).isGreaterThanOrEqualTo(1);
    awaitMetric(db.entityId(), "db_recommendations", "value >= 1");
    Awaitility.await()
        .atMost(60, TimeUnit.SECONDS)
        .until(
            () ->
                ch().scalarLong(
                            "SELECT count() FROM argos.metric_point WHERE entity_id = "
                                + Long.toUnsignedString(db.entityId())
                                + " AND name = 'db_recommendations_new'")
                    // The scheduled run (every 5 minutes) may have written one more set.
                    >= DbmRecommendationMonitor.KINDS.size());
  }

  @Test
  @Order(12)
  @DisplayName(
      "T-SV-429 recommended database alert rules: an administrator lists the db_* templates and"
          + " applies the recommended ones (one server rule per part, the plan cost change and"
          + " new recommendation templates left out), a second apply creates nothing; a viewer"
          + " gets 403")
  void recommendedRules() throws Exception {
    TestUsers.TestUser admin =
        new TestUsers(env).create(Role.ADMIN, o -> o.mustChangePassword(false));
    ApiTestClient a = server.client();
    assertThat(a.login(admin.username(), admin.password()).status()).isEqualTo(200);
    String path = "/api/v1/admin/databases/recommended-rules";
    assertThat(viewer.get(path).status()).isEqualTo(403);
    ApiResponse before = a.get(path);
    assertThat(before.status()).as(before.body()).isEqualTo(200);
    JsonNode templates = before.json().path("data").path("templates");
    Map<String, Boolean> recommended = new LinkedHashMap<>();
    for (JsonNode t : templates) {
      assertThat(t.path("key").asString()).startsWith("db_");
      assertThat(t.path("created").asBoolean()).isFalse();
      recommended.put(t.path("key").asString(), t.path("recommended").asBoolean());
    }
    assertThat(recommended)
        .containsEntry("db_replication_stopped", true)
        .containsEntry("db_role_change", true)
        .containsEntry("db_sqlserver_availability_group", true)
        .containsEntry("db_plan_regression", false)
        .containsEntry("db_recommendations", false);
    assertThat(before.json().path("data").path("missing").asInt())
        .isEqualTo(recommended.values().stream().filter(v -> v).count());

    ApiResponse applied = a.post(path + "/apply", Map.of());
    assertThat(applied.status()).as(applied.body()).isEqualTo(200);
    assertThat(applied.json().path("data").path("created").size()).isGreaterThan(12);
    assertThat(
            pg(
                "SELECT count(*) FROM argos.alert_rules WHERE app_id IS NULL AND template_key ="
                    + " 'db_replication_stopped'"))
        .containsExactly(List.of(5L));
    assertThat(
            pg(
                "SELECT count(*) FROM argos.alert_rules WHERE template_key IN"
                    + " ('db_plan_regression', 'db_recommendations')"))
        .containsExactly(List.of(0L));
    JsonNode after = a.get(path).json().path("data");
    assertThat(after.path("missing").asInt()).isZero();
    for (JsonNode t : after.path("templates")) {
      assertThat(t.path("created").asBoolean())
          .as(t.path("key").asString())
          .isEqualTo(t.path("recommended").asBoolean());
    }
    ApiResponse again = a.post(path + "/apply", Map.of());
    assertThat(again.json().path("data").path("created")).isEmpty();
  }

  // --- privacy --------------------------------------------------------------------------------

  @Test
  @Order(20)
  @DisplayName(
      "T-SEC-101 storage: the PII sentinel given to the sink in SQL literals, plan filters,"
          + " deadlock statements and reports, index expressions and secret settings is in no"
          + " String column of the ClickHouse dbm tables and in no PostgreSQL dbm row")
  void sentinelNotStored() throws Exception {
    List<List<String>> columns =
        ch().rows(
                "SELECT table, name FROM system.columns WHERE database = 'argos' AND table LIKE 'dbm%'"
                    + " AND type LIKE '%String%'");
    assertThat(columns).isNotEmpty();
    for (List<String> c : columns) {
      long hits =
          ch().scalarLong(
                  "SELECT count() FROM argos."
                      + c.get(0)
                      + " WHERE positionCaseInsensitive(toString("
                      + c.get(1)
                      + "), '"
                      + SENTINEL
                      + "') > 0");
      assertThat(hits).as(c.get(0) + "." + c.get(1)).isZero();
    }
    try (Connection conn = env.connect(PgAccount.OWNER);
        Statement st = conn.createStatement()) {
      for (String table :
          List.of(
              "dbm_query_text",
              "dbm_settings",
              "dbm_settings_history",
              "dbm_indexes",
              "dbm_missing_indexes",
              "dbm_apm_links")) {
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
  }

  @Test
  @Order(21)
  @DisplayName("T-SEC-102 API: no response of the DBM API read in this class holds the sentinel")
  void sentinelNotInApi() {
    assertThat(BODIES).hasSizeGreaterThan(10);
    for (String body : BODIES) {
      assertThat(body).doesNotContainIgnoringCase(SENTINEL);
    }
  }

  @Test
  @Order(22)
  @DisplayName("T-SEC-103 log: the server log of this run does not hold the sentinel")
  void sentinelNotLogged() throws Exception {
    assertThat(IntegrationLogs.since(logOffset)).doesNotContainIgnoringCase(SENTINEL);
  }

  @Test
  @Order(23)
  @DisplayName(
      "T-SEC-104 operational identifiers: the stored client address follows the IP collection"
          + " mode (masked by default: last octet zeroed, no port), a secret setting is stored as"
          + " **** only, an index expression keeps no literal")
  void operationalIdentifiers() throws Exception {
    String entity = Long.toUnsignedString(activityDb.entityId());
    assertThat(
            ch().rows(
                    "SELECT DISTINCT client_addr FROM argos.dbm_activity WHERE entity_id = "
                        + entity
                        + " AND kind = 'session'"))
        .containsExactly(List.of("10.20.30.0"));
    try (Connection c = env.connect(PgAccount.OWNER);
        PreparedStatement ps =
            c.prepareStatement(
                "SELECT value FROM argos.dbm_settings WHERE entity_id = ? AND name ="
                    + " 'ssl_passphrase_command'")) {
      ps.setLong(1, settingsDb.entityId());
      try (ResultSet rs = ps.executeQuery()) {
        assertThat(rs.next()).isTrue();
        assertThat(rs.getString(1)).isEqualTo("****");
      }
    }
  }
}
