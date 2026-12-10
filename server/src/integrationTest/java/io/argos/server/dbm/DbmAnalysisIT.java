/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.dbm;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.proto.v1.AckStatus;
import io.argos.proto.v1.ActiveState;
import io.argos.proto.v1.ActiveTransaction;
import io.argos.proto.v1.ActiveTransactionSnapshot;
import io.argos.proto.v1.TransactionKind;
import io.argos.server.api.databases.DbmRecommendationMonitor;
import io.argos.server.auth.Role;
import io.argos.server.config.ArgosProperties;
import io.argos.server.config.IntegrationLogs;
import io.argos.server.dbm.text.SqlSignatures;
import io.argos.server.entity.EntityDiscovery;
import io.argos.server.entity.api.DatabaseIdentity;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityUpsert;
import io.argos.server.integrations.spi.TargetInfo;
import io.argos.server.integrations.spi.dbm.ActivitySnapshot;
import io.argos.server.integrations.spi.dbm.DbmSink;
import io.argos.server.integrations.spi.dbm.DeadlockReport;
import io.argos.server.integrations.spi.dbm.IndexSnapshot;
import io.argos.server.integrations.spi.dbm.PlanFormat;
import io.argos.server.integrations.spi.dbm.PlanSample;
import io.argos.server.integrations.spi.dbm.QueryStatPoll;
import io.argos.server.integrations.spi.dbm.QueryStatRow;
import io.argos.server.integrations.spi.dbm.SessionSample;
import io.argos.server.integrations.spi.dbm.SessionState;
import io.argos.server.integrations.spi.dbm.TableStat;
import io.argos.server.integrations.spi.dbm.WaitGroup;
import io.argos.server.ops.dbm.DbmRecommendationCleanupJob;
import io.argos.server.storage.postgres.dbm.DbmRecommendationStore;
import io.argos.server.storage.postgres.ops.AdminCommandDatabase;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.fakeagent.AgentChannels;
import io.argos.server.testing.fakeagent.AgentClock;
import io.argos.server.testing.fakeagent.AgentTokens;
import io.argos.server.testing.fakeagent.FakeAgent;
import io.argos.server.testing.fakeagent.HelloResult;
import io.argos.server.testing.fakeagent.Records;
import io.argos.storage.clickhouse.Account;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.assertj.core.data.Offset;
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
 * The database analysis reads and the stored recommendations on the real ClickHouse and PostgreSQL
 * (ADR-0011 C-326, docs/26 sections 2.1.4 to 2.1.6, 2.2 to 2.4 and 2.6): the recommendation store
 * (first and last seen, resolve, reopen, the 90-day clean-up), the fleet changes, recommendations,
 * day summary, period comparison and plan change history, the database detail additions (previous
 * period, most blocked snapshot, a query's blocking history, a session around a time, the calling
 * applications' pools), the database sessions of a running transaction in SQL and the database rows
 * of an incident timeline. Its own server and databases.
 */
@Tag("integration")
@Tag("req:C-326")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DbmAnalysisIT {

  private static final SecureRandom RANDOM = new SecureRandom();

  /** The PII sentinel of this run: never in a response. */
  private static final String SENTINEL = "ARGOSSEED" + HexFormat.of().toHexDigits(RANDOM.nextInt());

  private static final int APP = 9_631;
  private static final int EVENTS_APP = 9_632;

  private static final DateTimeFormatter CH_TS =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC);

  private static final String TEXT_A = "SELECT * FROM orders WHERE customer_id = 7";
  private static final String TEXT_B = "UPDATE stock SET qty = qty - 1 WHERE sku = 'x'";
  private static final String TEXT_C = "DELETE FROM carts WHERE created < now()";

  private static final String PLAN_SCAN =
      "[{\"Plan\": {\"Node Type\": \"Seq Scan\", \"Relation Name\": \"orders\", \"Filter\":"
          + " \"(customer_id = 7)\", \"Total Cost\": 50, \"Plan Rows\": 3}}]";
  private static final String PLAN_INDEX =
      "[{\"Plan\": {\"Node Type\": \"Index Scan\", \"Relation Name\": \"orders\", \"Index Name\":"
          + " \"orders_customer\", \"Total Cost\": 500, \"Plan Rows\": 3}}]";

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ApiTestClient viewer;
  private static ApiTestClient operator;
  private static DbmSink sink;
  private static EntityRegistry entities;
  private static Instant now;

  @BeforeAll
  static void start() throws Exception {
    IntegrationLogs.ensureLogPath();
    env = ServerTestEnvironment.start();
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    p.put("argos.ratelimit.login-per-ip-per-minute", "100000");
    server = ArgosTestServer.start(env, p);
    TestUsers users = new TestUsers(env);
    viewer = login(users.create(Role.VIEWER, o -> o.mustChangePassword(false)));
    operator = login(users.create(Role.OPERATOR, o -> o.mustChangePassword(false)));
    sink = server.bean(DbmSink.class);
    entities = server.bean(EntityRegistry.class);
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps =
            c.prepareStatement(
                "INSERT INTO argos.apps (id, name, env, auto_register) VALUES (?, ?, 'prod', TRUE)"
                    + " ON CONFLICT DO NOTHING")) {
      for (int id : new int[] {APP, EVENTS_APP}) {
        ps.setInt(1, id);
        ps.setString(2, "dbm-analysis-" + id);
        ps.executeUpdate();
      }
    }
    for (int id : new int[] {APP, EVENTS_APP}) {
      entities.upsert(
          new EntityUpsert(
              EntityKind.SERVICE,
              EntityDiscovery.serviceKey(id),
              "dbm-analysis-" + id,
              "prod",
              Map.of(),
              "agent"));
    }
    now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
  }

  @AfterAll
  static void stop() {
    if (server != null) {
      server.close();
    }
    if (env != null) {
      env.close();
    }
  }

  // --- helpers -------------------------------------------------------------------------------

  private static ApiTestClient login(TestUsers.TestUser user) {
    ApiTestClient client = server.client();
    ApiResponse r = client.login(user.username(), user.password());
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    return client;
  }

  private static TargetInfo database(String host, DatabaseIdentity.Vendor vendor) {
    String key = DatabaseIdentity.key(vendor, host, vendor.defaultPort(), null);
    long id =
        entities.upsert(
            new EntityUpsert(EntityKind.DATABASE, key, host, "prod", Map.of(), "integration"));
    return new TargetInfo(UUID.randomUUID(), host, vendor, id, key, "shop");
  }

  private static String id(TargetInfo t) {
    return Long.toUnsignedString(t.entityId());
  }

  private static JsonNode body(ApiTestClient client, String path) {
    ApiResponse r = client.get(path);
    assertThat(r.status()).as(path + " " + r.body()).isEqualTo(200);
    assertThat(r.body()).doesNotContain(SENTINEL);
    return r.json();
  }

  private static JsonNode data(String path) {
    return body(viewer, path).path("data");
  }

  private static JsonNode await(String path, Predicate<JsonNode> ready) {
    JsonNode[] last = new JsonNode[1];
    Awaitility.await()
        .atMost(60, TimeUnit.SECONDS)
        .pollInterval(500, TimeUnit.MILLISECONDS)
        .until(
            () -> {
              last[0] = body(viewer, path);
              return ready.test(last[0]);
            });
    return last[0];
  }

  private static void refused(String path, int status, String code) {
    ApiResponse r = viewer.get(path);
    assertThat(r.status()).as(path + " " + r.body()).isEqualTo(status);
    assertThat(r.body()).contains(code);
  }

  private static String range(Instant from, Instant to) {
    return "from=" + from + "&to=" + to;
  }

  private static String base(TargetInfo t) {
    return "/api/v1/databases/" + id(t) + "/dbm";
  }

  private static long sig(String text) {
    return SqlSignatures.sign(
            text, SqlSignatures.dialect(DatabaseIdentity.Vendor.POSTGRESQL), false, "x")
        .signature();
  }

  private static QueryStatRow stat(String id, String text, long calls, double time) {
    return new QueryStatRow(
        id, "shop", "app", text, false, null, calls, time, calls, 0L, Map.of(), null);
  }

  private static void sql(String statement, Object... args) throws Exception {
    try (Connection c = env.connect(PgAccount.OWNER);
        PreparedStatement ps = c.prepareStatement(statement)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      ps.executeUpdate();
    }
  }

  private static List<List<Object>> pg(String statement, Object... args) throws Exception {
    List<List<Object>> out = new ArrayList<>();
    try (Connection c = env.connect(PgAccount.OWNER);
        PreparedStatement ps = c.prepareStatement(statement)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        int n = rs.getMetaData().getColumnCount();
        while (rs.next()) {
          List<Object> row = new ArrayList<>();
          for (int i = 1; i <= n; i++) {
            Object v = rs.getObject(i);
            row.add(v instanceof Timestamp t ? t.toInstant() : v);
          }
          out.add(row);
        }
      }
    }
    return out;
  }

  private static void link(int app, long sqlId, TargetInfo db, long signature) throws Exception {
    sql(
        "INSERT INTO argos.dbm_apm_links (app_id, sql_id, entity_id, query_signature, last_seen)"
            + " VALUES (?, ?, ?, ?, ?) ON CONFLICT DO NOTHING",
        app,
        sqlId,
        db.entityId(),
        signature,
        Timestamp.from(now));
  }

  private static void awaitPostgres() throws InterruptedException {
    assertThat(server.bean(DbmCore.class).awaitPostgres(Duration.ofSeconds(30))).isTrue();
  }

  private static DbmRecommendationStore.Current rec(
      String kind, String severity, String identity, String table, Long signature) {
    return new DbmRecommendationStore.Current(
        kind,
        severity,
        identity,
        "shop",
        table == null ? null : "public",
        table,
        null,
        signature,
        null,
        Map.of("live_rows", 300_000L));
  }

  private static SessionSample session(
      String id,
      SessionState state,
      WaitGroup wait,
      Instant at,
      long statementSeconds,
      String text,
      String application,
      List<String> blockedBy) {
    return new SessionSample(
        id,
        "shop",
        "app",
        application,
        "10.20.30.40:5555",
        state,
        false,
        wait,
        wait == null ? null : "Event:" + wait.name(),
        at.minusSeconds(statementSeconds + 5),
        at.minusSeconds(statementSeconds),
        at.minusSeconds(statementSeconds),
        "src-" + id,
        text,
        false,
        blockedBy);
  }

  private static List<String> strings(JsonNode list, String field) {
    List<String> out = new ArrayList<>();
    list.forEach(n -> out.add(n.path(field).asString()));
    return out;
  }

  // --- the recommendation store (2.6) ------------------------------------------------------

  @Test
  @Order(1)
  @DisplayName(
      "T-SV-485 recommendation store on real PostgreSQL (V043): a new finding is stored with first"
          + " and last seen; a later run moves last seen only; a finding no longer found is"
          + " resolved at that run; found again it reopens with a new first seen; an older run"
          + " never moves last seen back; a detail over 4 KiB keeps its numbers and truncated;"
          + " the run marker keeps the newest evaluation and the open count")
  void storeLifecycle() throws Exception {
    DbmRecommendationStore store = server.bean(DbmRecommendationStore.class);
    TargetInfo db = database("store.dbm-analysis.test", DatabaseIdentity.Vendor.POSTGRESQL);
    long e = db.entityId();
    Instant t0 = now.minus(Duration.ofMinutes(40));
    Map<String, Object> big = new LinkedHashMap<>();
    big.put("calls", 12L);
    big.put("blob", "x".repeat(5_000));
    big.put("ratio", 2.5);
    DbmRecommendationStore.Current missing =
        rec("missing_index", "warning", "missing_index|shop|public|orders", "orders", null);
    DbmRecommendationStore.Current longRunning =
        new DbmRecommendationStore.Current(
            "long_running",
            "critical",
            "long_running|123",
            "shop",
            null,
            null,
            null,
            123L,
            null,
            big);

    assertThat(store.apply(e, List.of(missing, longRunning), t0))
        .isEqualTo(new DbmRecommendationStore.Applied(2, 0, 0));
    assertThat(store.apply(e, List.of(missing, longRunning), t0.plus(Duration.ofMinutes(5))))
        .isEqualTo(new DbmRecommendationStore.Applied(0, 2, 0));
    List<List<Object>> rows =
        pg(
            "SELECT kind, first_seen, last_seen, resolved_at, detail::text, target_key,"
                + " query_signature FROM argos.dbm_recommendations WHERE entity_id = ? ORDER BY"
                + " kind",
            e);
    assertThat(rows).hasSize(2);
    assertThat(rows.get(0).get(0)).isEqualTo("long_running");
    assertThat(rows.get(0).get(1)).isEqualTo(t0);
    assertThat(rows.get(0).get(2)).isEqualTo(t0.plus(Duration.ofMinutes(5)));
    assertThat(rows.get(0).get(3)).isNull();
    String detail = (String) rows.get(0).get(4);
    assertThat(detail).contains("\"truncated\": true").contains("\"calls\": 12");
    assertThat(detail).doesNotContain("xxxx");
    assertThat(rows.get(0).get(5)).isEqualTo(DbmRecommendationStore.targetKey("long_running|123"));
    assertThat(rows.get(0).get(6)).isEqualTo(123L);
    assertThat(rows.get(1).get(0)).isEqualTo("missing_index");

    // Not found any more: resolved at that run; the other is kept.
    Instant t10 = t0.plus(Duration.ofMinutes(10));
    assertThat(store.apply(e, List.of(missing), t10))
        .isEqualTo(new DbmRecommendationStore.Applied(0, 1, 1));
    assertThat(
            pg(
                "SELECT resolved_at FROM argos.dbm_recommendations WHERE entity_id = ? AND kind ="
                    + " 'long_running'",
                e))
        .containsExactly(List.of(t10));
    assertThat(
            pg(
                "SELECT evaluated_at, open_count FROM argos.dbm_recommendation_runs WHERE entity_id = ?",
                e))
        .containsExactly(List.of(t10, 1));

    // Found again: reopened with a new first seen.
    Instant t15 = t0.plus(Duration.ofMinutes(15));
    assertThat(store.apply(e, List.of(missing, longRunning), t15))
        .isEqualTo(new DbmRecommendationStore.Applied(1, 1, 0));
    assertThat(
            pg(
                "SELECT first_seen, last_seen, resolved_at FROM argos.dbm_recommendations WHERE"
                    + " entity_id = ? AND kind = 'long_running'",
                e))
        .containsExactly(java.util.Arrays.asList(t15, t15, null));
    assertThat(
            pg(
                "SELECT first_seen, last_seen FROM argos.dbm_recommendations WHERE entity_id = ?"
                    + " AND kind = 'missing_index'",
                e))
        .containsExactly(List.of(t0, t15));

    // An older run (a late writer) does not move last seen back; the marker keeps the newest.
    store.apply(e, List.of(missing, longRunning), t10);
    assertThat(
            pg(
                "SELECT last_seen FROM argos.dbm_recommendations WHERE entity_id = ? AND kind ="
                    + " 'missing_index'",
                e))
        .containsExactly(List.of(t15));
    assertThat(pg("SELECT evaluated_at FROM argos.dbm_recommendation_runs WHERE entity_id = ?", e))
        .containsExactly(List.of(t15));
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SV-486 nightly clean-up of resolved recommendations: rows resolved more than 90 days"
          + " before the run are deleted, open rows and recently resolved ones stay, the open rows"
          + " of a database not evaluated for 90 days are deleted, a run marker without rows that"
          + " was not evaluated since is dropped; a second run deletes nothing;"
          + " the schedule is the argos.ops.dbm-recommendation-cleanup.cron default")
  void cleanup() throws Exception {
    DbmRecommendationStore store = server.bean(DbmRecommendationStore.class);
    TargetInfo db = database("cleanup.dbm-analysis.test", DatabaseIdentity.Vendor.POSTGRESQL);
    TargetInfo gone = database("cleanup-gone.dbm-analysis.test", DatabaseIdentity.Vendor.MYSQL);
    TargetInfo stale = database("cleanup-stale.dbm-analysis.test", DatabaseIdentity.Vendor.MYSQL);
    long e = db.entityId();
    Instant old = now.minus(Duration.ofDays(120));
    store.apply(
        e,
        List.of(
            rec("missing_index", "warning", "a", "a", null),
            rec("unused_index", "info", "b", "b", null),
            rec("many_rows", "warning", "c", "c", null)),
        old);
    // b resolved 100 days ago, c resolved 30 days ago, a still open.
    store.apply(
        e,
        List.of(
            rec("missing_index", "warning", "a", "a", null),
            rec("many_rows", "warning", "c", "c", null)),
        now.minus(Duration.ofDays(100)));
    store.apply(
        e,
        List.of(rec("missing_index", "warning", "a", "a", null)),
        now.minus(Duration.ofDays(30)));
    store.apply(gone.entityId(), List.of(rec("unused_index", "info", "z", "z", null)), old);
    store.apply(gone.entityId(), List.of(), now.minus(Duration.ofDays(95)));
    // Evaluated last 120 days ago with an open row: nothing will resolve it any more.
    store.apply(stale.entityId(), List.of(rec("unused_index", "info", "s", "s", null)), old);

    DbmRecommendationCleanupJob job = server.bean(DbmRecommendationCleanupJob.class);
    assertThat(job.isScheduled()).isTrue();
    assertThat(server.bean(ArgosProperties.class).ops().dbmRecommendationCleanup().cron())
        .isEqualTo("0 20 4 * * *");
    DbmRecommendationCleanupJob.Result result = job.run().orElseThrow();
    assertThat(result.cutoff())
        .isBetween(now.minus(Duration.ofDays(90)), now.minus(Duration.ofDays(90)).plusSeconds(600));
    assertThat(result.deleted()).isGreaterThanOrEqualTo(2);
    assertThat(
            pg(
                "SELECT kind, resolved_at IS NULL FROM argos.dbm_recommendations WHERE entity_id = ?"
                    + " ORDER BY kind",
                e))
        .containsExactly(List.of("many_rows", false), List.of("missing_index", true));
    assertThat(
            pg(
                "SELECT count(*) FROM argos.dbm_recommendations WHERE entity_id = ?",
                gone.entityId()))
        .containsExactly(List.of(0L));
    assertThat(
            pg(
                "SELECT count(*) FROM argos.dbm_recommendation_runs WHERE entity_id = ?",
                gone.entityId()))
        .containsExactly(List.of(0L));
    assertThat(pg("SELECT count(*) FROM argos.dbm_recommendation_runs WHERE entity_id = ?", e))
        .containsExactly(List.of(1L));
    assertThat(
            pg(
                "SELECT (SELECT count(*) FROM argos.dbm_recommendations WHERE entity_id = ?),"
                    + " (SELECT count(*) FROM argos.dbm_recommendation_runs WHERE entity_id = ?)",
                stale.entityId(),
                stale.entityId()))
        .containsExactly(List.of(0L, 0L));
    assertThat(result.deleted()).isGreaterThanOrEqualTo(3);
    assertThat(job.run().orElseThrow().deleted()).isZero();
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SV-487 the monitor stores what it finds: after a run the database's missing index"
          + " finding (sequential scan) is a stored open row; the database recommendations API"
          + " shows it with the stored first_seen, last_seen and state open; a stored row the"
          + " database no longer shows is listed by state=resolved with resolved_at and by"
          + " state=all; an unknown state is 400 filter_invalid; the diagnostic counts carry kinds"
          + " and numbers only")
  void monitorStores() throws Exception {
    TargetInfo db = database("monitor.dbm-analysis.test", DatabaseIdentity.Vendor.POSTGRESQL);
    Instant t0 = now.minusSeconds(300);
    sink.queryStats(db, new QueryStatPoll(t0, null, List.of(stat("q1", TEXT_A, 1, 1.0)), false));
    sink.indexes(
        db,
        new IndexSnapshot(
            t0,
            List.of(),
            false,
            List.of(),
            List.of(
                new TableStat(
                    "shop", "public", "orders", 300_000L, 900L, 270_000_000L, 100L, 64_000_000L))));
    sink.plan(
        db,
        new PlanSample(t0, "q1", TEXT_A, PlanFormat.POSTGRESQL_JSON, PLAN_SCAN, null, 50.0, 3.0));
    awaitPostgres();
    await(
        base(db) + "/recommendations",
        n -> strings(n.path("data"), "kind").contains("missing_index"));

    DbmRecommendationMonitor monitor = server.bean(DbmRecommendationMonitor.class);
    monitor.run();
    List<List<Object>> stored =
        pg(
            "SELECT kind, table_name, first_seen, last_seen, resolved_at FROM"
                + " argos.dbm_recommendations WHERE entity_id = ? AND kind = 'missing_index'",
            db.entityId());
    assertThat(stored).hasSize(1);
    assertThat(stored.get(0).get(1)).isEqualTo("orders");
    assertThat(stored.get(0).get(4)).isNull();
    Instant firstSeen = (Instant) stored.get(0).get(2);

    JsonNode open = data(base(db) + "/recommendations");
    JsonNode missing = null;
    for (JsonNode r : open) {
      if ("missing_index".equals(r.path("kind").asString())) {
        missing = r;
      }
    }
    assertThat(missing).isNotNull();
    assertThat(missing.path("state").asString()).isEqualTo("open");
    assertThat(Instant.parse(missing.path("first_seen").asString())).isEqualTo(firstSeen);
    assertThat(missing.path("last_seen").isNull()).isFalse();
    assertThat(missing.path("resolved_at").isNull()).isTrue();

    // A stored finding the database no longer shows (here: one the store holds, resolved).
    DbmRecommendationStore store = server.bean(DbmRecommendationStore.class);
    List<DbmRecommendationStore.Current> current = new ArrayList<>();
    current.add(rec("missing_index", "warning", "seed-elsewhere", "orders", null));
    current.add(rec("unused_index", "info", "unused|shop|public|old_idx", "old", null));
    Instant tr = now.minus(Duration.ofHours(2));
    store.apply(db.entityId(), current, tr.minus(Duration.ofMinutes(5)));
    store.apply(db.entityId(), List.of(), tr);
    JsonNode resolved = data(base(db) + "/recommendations?state=resolved");
    assertThat(strings(resolved, "state")).containsOnly("resolved");
    assertThat(strings(resolved, "kind")).contains("unused_index");
    for (JsonNode r : resolved) {
      assertThat(r.path("resolved_at").isNull()).as(r.toString()).isFalse();
    }
    JsonNode all = data(base(db) + "/recommendations?state=all");
    assertThat(all.size()).isGreaterThanOrEqualTo(open.size() + 1);
    refused(base(db) + "/recommendations?state=closed", 400, "filter_invalid");

    // The diagnostic bundle's counts: kinds, severities, states and numbers only.
    try (AdminCommandDatabase admin =
        AdminCommandDatabase.open(server.bean(ArgosProperties.class).postgres())) {
      List<Map<String, Object>> counts = admin.dbmRecommendationCounts();
      assertThat(counts).isNotEmpty();
      for (Map<String, Object> row : counts) {
        assertThat(row.keySet())
            .containsExactly("kind", "severity", "state", "recommendations", "databases");
      }
      assertThat(counts.toString()).doesNotContain("orders").doesNotContain("old_idx");
    }
  }

  // --- the fleet screens (2.1.4 to 2.1.6) --------------------------------------------------

  @Test
  @Order(4)
  @DisplayName(
      "T-SV-488 fleet recommendations: the stored rows of the scope's databases, open first,"
          + " incident-related kinds (long_running, high_impact_blocker) before the others, then"
          + " severity; open_by_kind, evaluated and not yet evaluated databases; kind, severity"
          + " and state filters; resolved rows with resolved_at; unknown kind 400")
  void fleetRecommendations() throws Exception {
    DbmRecommendationStore store = server.bean(DbmRecommendationStore.class);
    TargetInfo r1 = database("rec-one.dbm-analysis.test", DatabaseIdentity.Vendor.POSTGRESQL);
    TargetInfo r2 = database("rec-two.dbm-analysis.test", DatabaseIdentity.Vendor.MYSQL);
    TargetInfo r3 = database("rec-three.dbm-analysis.test", DatabaseIdentity.Vendor.POSTGRESQL);
    Instant t = now.minus(Duration.ofMinutes(20));
    store.apply(
        r1.entityId(),
        List.of(
            rec("missing_index", "warning", "r1-missing", "orders", null),
            rec("long_running", "critical", "r1-long", null, sig(TEXT_A))),
        t);
    store.apply(
        r2.entityId(),
        List.of(
            rec("unused_index", "info", "r2-unused", "old", null),
            rec("high_impact_blocker", "warning", "r2-blocker", null, null)),
        t);
    store.apply(
        r2.entityId(),
        List.of(rec("high_impact_blocker", "warning", "r2-blocker", null, null)),
        t.plus(Duration.ofMinutes(5)));
    String scope = "db=" + id(r1) + "," + id(r2) + "," + id(r3);
    String path = "/api/v1/databases/dbm/fleet/recommendations?" + scope;

    JsonNode d = data(path);
    JsonNode items = d.path("items");
    assertThat(strings(items, "kind"))
        .containsExactly("long_running", "high_impact_blocker", "missing_index");
    assertThat(items.get(0).path("entity_id").asString()).isEqualTo(id(r1));
    assertThat(items.get(0).path("entity_name").asString()).isEqualTo("rec-one.dbm-analysis.test");
    assertThat(items.get(0).path("engine").asString()).isEqualTo("postgresql");
    assertThat(items.get(0).path("incident_related").asBoolean()).isTrue();
    assertThat(items.get(0).path("signature").asString())
        .isEqualTo(SqlSignatures.format(sig(TEXT_A)));
    assertThat(items.get(0).path("state").asString()).isEqualTo("open");
    assertThat(Instant.parse(items.get(0).path("first_seen").asString())).isEqualTo(t);
    assertThat(items.get(1).path("engine").asString()).isEqualTo("mysql");
    assertThat(items.get(2).path("incident_related").asBoolean()).isFalse();
    assertThat(items.get(2).path("table").asString()).isEqualTo("orders");
    assertThat(d.path("open_by_kind").path("long_running").asLong()).isEqualTo(1);
    assertThat(d.path("open_by_kind").path("missing_index").asLong()).isEqualTo(1);
    assertThat(d.path("open_by_kind").has("unused_index")).isFalse();
    assertThat(d.path("evaluated").asInt()).isEqualTo(2);
    assertThat(d.path("unevaluated").asInt()).isEqualTo(1);
    assertThat(d.path("databases").asInt()).isEqualTo(3);

    JsonNode resolved = data(path + "&state=resolved").path("items");
    assertThat(strings(resolved, "kind")).containsExactly("unused_index");
    assertThat(resolved.get(0).path("state").asString()).isEqualTo("resolved");
    assertThat(Instant.parse(resolved.get(0).path("resolved_at").asString()))
        .isEqualTo(t.plus(Duration.ofMinutes(5)));
    assertThat(data(path + "&state=all").path("items")).hasSize(4);
    assertThat(strings(data(path + "&kind=missing_index,unused_index").path("items"), "kind"))
        .containsExactly("missing_index");
    assertThat(strings(data(path + "&severity=critical").path("items"), "kind"))
        .containsExactly("long_running");
    JsonNode limited = body(viewer, path + "&limit=1");
    assertThat(limited.path("data").path("items")).hasSize(1);
    assertThat(limited.path("meta").path("truncated").asBoolean()).isTrue();
    refused(path + "&kind=bogus", 400, "filter_invalid");
    refused(path + "&state=bogus", 400, "filter_invalid");
  }

  @Test
  @Order(5)
  @DisplayName(
      "T-SV-489 fleet changes and events: role change, RDS failover, setting change, deadlock,"
          + " collection status change, a deploy of a calling application and a database alert's"
          + " firing and resolution on one list, latest first, each with its severity (critical,"
          + " warning, info); type and severity filters; the density band adds up to the total;"
          + " a row limit keeps the total; a range over 30 days or an unknown type is 400")
  void fleetEvents() throws Exception {
    TargetInfo db = database("events.dbm-analysis.test", DatabaseIdentity.Vendor.POSTGRESQL);
    long e = db.entityId();
    sql(
        "INSERT INTO argos.dbm_events (entity_id, ts, type, from_role, to_role) VALUES (?, ?,"
            + " 'role_change', 'primary', 'replica')",
        e,
        Timestamp.from(now.minus(Duration.ofMinutes(50))));
    sql(
        "INSERT INTO argos.dbm_events (entity_id, ts, type, aws_category, aws_message) VALUES (?,"
            + " ?, 'aws_event', 'failover', 'Multi-AZ instance failover started')",
        e,
        Timestamp.from(now.minus(Duration.ofMinutes(40))));
    sql(
        "INSERT INTO argos.dbm_settings_history (entity_id, name, old_value, new_value,"
            + " changed_at) VALUES (?, 'work_mem', '4MB', '64MB', ?)",
        e,
        Timestamp.from(now.minus(Duration.ofMinutes(45))));
    sink.deadlocks(
        db,
        List.of(
            new DeadlockReport(
                now.minus(Duration.ofMinutes(35)),
                "dl-1",
                "s1",
                List.of(
                    new DeadlockReport.Participant(
                        "s1", true, "shop", "app", null, null, null, TEXT_B),
                    new DeadlockReport.Participant(
                        "s2", false, "shop", "app", null, null, null, TEXT_B)),
                null)));
    // Collection status: ok at minute -30, critical at -29 (the change), as the poller writes it.
    StringBuilder points = new StringBuilder();
    points
        .append(e)
        .append("\targos_integration_status\t1\t")
        .append(CH_TS.format(now.minus(Duration.ofMinutes(30)).truncatedTo(ChronoUnit.MINUTES)))
        .append("\t0\n");
    points
        .append(e)
        .append("\targos_integration_status\t1\t")
        .append(CH_TS.format(now.minus(Duration.ofMinutes(29)).truncatedTo(ChronoUnit.MINUTES)))
        .append("\t2\n");
    env.clickHouse(Account.WRITER)
        .insert(
            "INSERT INTO argos.metric_point (entity_id, name, series_id, ts, value) FORMAT"
                + " TabSeparated",
            points.toString(),
            Map.of());
    link(EVENTS_APP, 77L, db, sig(TEXT_A));
    sql(
        "INSERT INTO argos.events (id, app_id, env, instance_id, type, title, detail, version, ts)"
            + " VALUES (?, ?, 'prod', NULL, 'deploy', 'Deploy 2.0.1', NULL, '2.0.1', ?)",
        UUID.randomUUID(),
        EVENTS_APP,
        Timestamp.from(now.minus(Duration.ofMinutes(25))));
    UUID rule = UUID.randomUUID();
    sql(
        "INSERT INTO argos.alert_rules (id, app_id, env, name, enabled, spec) VALUES (?, ?, 'prod',"
            + " 'DB connections', TRUE, CAST('{}' AS jsonb))",
        rule,
        EVENTS_APP);
    String group = "{\"db_entity\":\"" + id(db) + "\"}";
    for (Object[] t :
        new Object[][] {
          {"OK", "FIRING", now.minus(Duration.ofMinutes(20))},
          {"FIRING", "RESOLVED", now.minus(Duration.ofMinutes(15))}
        }) {
      sql(
          "INSERT INTO argos.alert_events (id, rule_id, from_state, to_state, severity, ts,"
              + " group_values) VALUES (?, ?, ?, ?, 'critical', ?, CAST(? AS jsonb))",
          UUID.randomUUID(),
          rule,
          t[0],
          t[1],
          Timestamp.from((Instant) t[2]),
          group);
    }
    awaitPostgres();
    String path =
        "/api/v1/databases/dbm/fleet/events?db="
            + id(db)
            + "&"
            + range(now.minus(Duration.ofHours(1)), now.plusSeconds(60));

    JsonNode env1 = await(path, n -> n.path("data").path("total").asInt() >= 8);
    JsonNode d = env1.path("data");
    assertThat(d.path("total").asInt()).isEqualTo(8);
    JsonNode items = d.path("items");
    assertThat(strings(items, "type"))
        .containsExactly(
            "alert",
            "alert",
            "deploy",
            "collection_status",
            "deadlock",
            "aws_event",
            "setting_change",
            "role_change");
    assertThat(strings(items, "severity"))
        .containsExactly(
            "info", "critical", "info", "warning", "warning", "critical", "info", "critical");
    JsonNode role = items.get(7);
    assertThat(role.path("from_state").asString()).isEqualTo("primary");
    assertThat(role.path("to_state").asString()).isEqualTo("replica");
    assertThat(role.path("entity_name").asString()).isEqualTo("events.dbm-analysis.test");
    assertThat(items.get(5).path("category").asString()).isEqualTo("failover");
    assertThat(items.get(6).path("setting").asString()).isEqualTo("work_mem");
    assertThat(items.get(6).path("new_value").asString()).isEqualTo("64MB");
    assertThat(items.get(4).path("deadlock_id").asString()).isEqualTo("dl-1");
    assertThat(items.get(3).path("from_state").asString()).isEqualTo("ok");
    assertThat(items.get(3).path("to_state").asString()).isEqualTo("critical");
    assertThat(items.get(2).path("app_id").asInt()).isEqualTo(EVENTS_APP);
    assertThat(items.get(2).path("version").asString()).isEqualTo("2.0.1");
    assertThat(items.get(1).path("rule_name").asString()).isEqualTo("DB connections");
    assertThat(items.get(1).path("to_state").asString()).isEqualTo("FIRING");
    assertThat(d.path("step_s").asLong()).isEqualTo(60);
    int sum = 0;
    int critical = 0;
    for (JsonNode b : d.path("density")) {
      sum += b.path("total").asInt();
      critical += b.path("critical").asInt();
      assertThat(b.path("total").asInt())
          .isEqualTo(
              b.path("critical").asInt() + b.path("warning").asInt() + b.path("info").asInt());
    }
    assertThat(sum).isEqualTo(8);
    assertThat(critical).isEqualTo(3);

    assertThat(strings(data(path + "&type=deadlock,setting_change").path("items"), "type"))
        .containsExactly("deadlock", "setting_change");
    JsonNode crit = data(path + "&severity=critical");
    assertThat(crit.path("total").asInt()).isEqualTo(3);
    JsonNode two = data(path + "&limit=2");
    assertThat(two.path("items")).hasSize(2);
    assertThat(two.path("total").asInt()).isEqualTo(8);
    refused(path + "&type=reboot", 400, "filter_invalid");
    refused(
        "/api/v1/databases/dbm/fleet/events?" + range(now.minus(Duration.ofDays(31)), now),
        400,
        "range");
  }

  @Test
  @Order(6)
  @DisplayName(
      "T-SV-490 day summary and most blocked snapshot: per hour of the range the average active"
          + " sessions per wait group, the blocked sessions and the database time and calls of"
          + " the statistics; the peak hour; null hours without snapshots; most-blocked of a"
          + " minute picks the snapshot with the most blocked sessions; a range over 25 hours is"
          + " 400")
  void daySummaryAndMostBlocked() throws Exception {
    TargetInfo db = database("day.dbm-analysis.test", DatabaseIdentity.Vendor.POSTGRESQL);
    seedStatsAndActivity(db);
    Instant from = now.truncatedTo(ChronoUnit.HOURS).minus(Duration.ofHours(2));
    Instant to = from.plus(Duration.ofHours(3));
    Instant snap = now.minus(Duration.ofMinutes(10));
    Instant snap2 = snap.plusSeconds(60);
    int hour = (int) (Duration.between(from, snap).toSeconds() / 3600);
    int hour2 = (int) (Duration.between(from, snap2).toSeconds() / 3600);
    String path = "/api/v1/databases/dbm/fleet/analysis/day?db=" + id(db) + "&" + range(from, to);
    JsonNode d =
        await(
                path,
                n -> {
                  JsonNode s = n.path("data").path("series");
                  return s.size() == 1
                      && !s.get(0).path("load").path("lock").get(hour).isNull()
                      && sumDbTime(s.get(0)) >= 1_570.0;
                })
            .path("data");
    assertThat(d.path("hours")).hasSize(3);
    assertThat(Instant.parse(d.path("hours").get(0).asString())).isEqualTo(from);
    JsonNode s = d.path("series").get(0);
    // Snapshot 1: 3 lock waits (all blocked) and 1 on CPU; snapshot 2 a minute later: 1 on CPU.
    // Both in one hour unless the hour turns between them.
    double lock = hour == hour2 ? 1.5 : 3.0;
    double peakLoad = hour == hour2 ? 2.5 : 4.0;
    assertThat(s.path("load").path("lock").get(hour).asDouble())
        .isCloseTo(lock, Offset.offset(1e-9));
    assertThat(s.path("load").path("cpu").get(hour).asDouble()).isCloseTo(1.0, Offset.offset(1e-9));
    assertThat(s.path("blocked").get(hour).asDouble()).isCloseTo(lock, Offset.offset(1e-9));
    for (int i = 0; i < 3; i++) {
      if (i != hour && i != hour2) {
        assertThat(s.path("load").path("lock").get(i).isNull()).isTrue();
        assertThat(s.path("blocked").get(i).isNull()).isTrue();
      }
    }
    // Database time: base delta 600 ms at -80 min, current delta 970 ms at -20 min.
    assertThat(sumDbTime(s)).isCloseTo(1_570.0, Offset.offset(1e-6));
    long calls = 0;
    for (JsonNode c : s.path("calls")) {
      calls += c.isNull() ? 0 : c.asLong();
    }
    assertThat(calls).isEqualTo(52);
    assertThat(d.path("peak").path("entity_id").asString()).isEqualTo(id(db));
    assertThat(d.path("peak").path("ts").asString())
        .isEqualTo(d.path("hours").get(hour).asString());
    assertThat(d.path("peak").path("load").asDouble()).isCloseTo(peakLoad, Offset.offset(1e-9));
    refused(
        "/api/v1/databases/dbm/fleet/analysis/day?" + range(now.minus(Duration.ofHours(26)), now),
        400,
        "range");

    JsonNode most =
        data(
            base(db)
                + "/activity/most-blocked?"
                + range(snap.minusSeconds(30), snap.plusSeconds(90)));
    assertThat(Instant.parse(most.path("snapshot").path("ts").asString())).isEqualTo(snap);
    assertThat(most.path("snapshot").path("blocked").asInt()).isEqualTo(3);
    JsonNode none =
        data(
            base(db)
                + "/activity/most-blocked?"
                + range(now.minusSeconds(120), now.minusSeconds(100)));
    assertThat(none.path("snapshot").isNull()).isTrue();
    refused(
        base(db) + "/activity/most-blocked?" + range(now.minus(Duration.ofDays(2)), now),
        400,
        "range");
  }

  private static double sumDbTime(JsonNode series) {
    double t = 0;
    for (JsonNode v : series.path("db_time_ms")) {
      if (!v.isNull()) {
        t += v.asDouble();
      }
    }
    return t;
  }

  /**
   * Statistics: base [-85, -80] min A 10 calls 100 ms, B 5 calls 500 ms; current [-25, -20] min A
   * 30 calls 900 ms, C 7 calls 70 ms, B none. Activity at -10 min: session 10 runs B and blocks 11
   * and 12 (both running A); 14 waits for 11; 13 runs C on CPU; at -9 min only 10 on CPU.
   */
  private static void seedStatsAndActivity(TargetInfo db) throws Exception {
    sink.queryStats(
        db,
        new QueryStatPoll(
            now.minus(Duration.ofMinutes(85)),
            null,
            List.of(stat("a", TEXT_A, 0, 0), stat("b", TEXT_B, 0, 0)),
            false));
    sink.queryStats(
        db,
        new QueryStatPoll(
            now.minus(Duration.ofMinutes(80)),
            null,
            List.of(stat("a", TEXT_A, 10, 100), stat("b", TEXT_B, 5, 500)),
            false));
    sink.queryStats(
        db,
        new QueryStatPoll(
            now.minus(Duration.ofMinutes(25)),
            null,
            List.of(stat("a", TEXT_A, 10, 100), stat("b", TEXT_B, 5, 500), stat("c", TEXT_C, 0, 0)),
            false));
    sink.queryStats(
        db,
        new QueryStatPoll(
            now.minus(Duration.ofMinutes(20)),
            null,
            List.of(
                stat("a", TEXT_A, 40, 1_000), stat("b", TEXT_B, 5, 500), stat("c", TEXT_C, 7, 70)),
            false));
    Instant at1 = now.minus(Duration.ofMinutes(10));
    Instant at2 = at1.plusSeconds(60);
    String app = "dbm-analysis-" + APP;
    sink.activity(
        db,
        new ActivitySnapshot(
            at1,
            List.of(
                session("10", SessionState.ACTIVE, WaitGroup.CPU, at1, 40, TEXT_B, app, List.of()),
                session(
                    "11", SessionState.ACTIVE, WaitGroup.LOCK, at1, 30, TEXT_A, app, List.of("10")),
                session(
                    "12",
                    SessionState.ACTIVE,
                    WaitGroup.LOCK,
                    at1,
                    20,
                    TEXT_A,
                    "batch",
                    List.of("10")),
                session(
                    "14",
                    SessionState.ACTIVE,
                    WaitGroup.LOCK,
                    at1,
                    5,
                    TEXT_C,
                    "batch",
                    List.of("11"))),
            false));
    sink.activity(
        db,
        new ActivitySnapshot(
            at2,
            List.of(
                session(
                    "10", SessionState.ACTIVE, WaitGroup.CPU, at2, 100, TEXT_B, app, List.of())),
            false));
    awaitPostgres();
  }

  @Test
  @Order(7)
  @DisplayName(
      "T-SV-491 period comparison: per database the load and database time of both periods; the"
          + " top queries of either period with their rank, calls, time and average in each and"
          + " the change (up with rank delta and ratios, new, gone); the calling applications;"
          + " previous-period endpoint for the queries tab returns the same numbers")
  void compareAndPrevious() throws Exception {
    TargetInfo db = database("compare.dbm-analysis.test", DatabaseIdentity.Vendor.POSTGRESQL);
    seedStatsAndActivity(db);
    Instant from = now.minus(Duration.ofMinutes(30));
    Instant to = now.minus(Duration.ofMinutes(10));
    Instant baseFrom = now.minus(Duration.ofMinutes(90));
    Instant baseTo = now.minus(Duration.ofMinutes(60));
    String path =
        "/api/v1/databases/dbm/fleet/analysis/compare?db="
            + id(db)
            + "&"
            + range(from, to)
            + "&base_from="
            + baseFrom
            + "&base_to="
            + baseTo;
    JsonNode d = await(path, n -> n.path("data").path("queries").size() >= 3).path("data");
    JsonNode load = d.path("load").get(0);
    assertThat(load.path("current_db_time_ms").asDouble()).isCloseTo(970.0, Offset.offset(1e-6));
    assertThat(load.path("base_db_time_ms").asDouble()).isCloseTo(600.0, Offset.offset(1e-6));
    assertThat(load.path("current_calls").asLong()).isEqualTo(37);
    assertThat(load.path("base_calls").asLong()).isEqualTo(15);
    JsonNode q = d.path("queries");
    assertThat(strings(q, "signature"))
        .containsExactly(
            SqlSignatures.format(sig(TEXT_A)),
            SqlSignatures.format(sig(TEXT_C)),
            SqlSignatures.format(sig(TEXT_B)));
    JsonNode a = q.get(0);
    assertThat(a.path("change").asString()).isEqualTo("up");
    assertThat(a.path("rank_delta").asInt()).isEqualTo(1);
    assertThat(a.path("current").path("rank").asInt()).isEqualTo(1);
    assertThat(a.path("base").path("rank").asInt()).isEqualTo(2);
    assertThat(a.path("total_time_ratio").asDouble()).isCloseTo(9.0, Offset.offset(1e-9));
    assertThat(a.path("calls_ratio").asDouble()).isCloseTo(3.0, Offset.offset(1e-9));
    assertThat(a.path("avg_ratio").asDouble()).isCloseTo(3.0, Offset.offset(1e-9));
    assertThat(a.path("text").asString()).startsWith("SELECT * FROM orders");
    assertThat(q.get(1).path("change").asString()).isEqualTo("new");
    assertThat(q.get(1).path("base").isNull()).isTrue();
    assertThat(q.get(2).path("change").asString()).isEqualTo("gone");
    assertThat(q.get(2).path("base").path("total_time_ms").asDouble()).isEqualTo(500.0);

    JsonNode prev =
        data(
            base(db)
                + "/queries/previous?"
                + range(now.minus(Duration.ofMinutes(60)), now)
                + "&signature="
                + SqlSignatures.format(sig(TEXT_A))
                + ","
                + SqlSignatures.format(sig(TEXT_B))
                + ","
                + SqlSignatures.format(sig(TEXT_C)));
    assertThat(Instant.parse(prev.path("from").asString()))
        .isEqualTo(now.minus(Duration.ofHours(2)));
    assertThat(prev.path("total_time_ms").asDouble()).isCloseTo(600.0, Offset.offset(1e-6));
    assertThat(prev.path("calls").asLong()).isEqualTo(15);
    Map<String, Double> times = new LinkedHashMap<>();
    prev.path("queries")
        .forEach(
            r -> times.put(r.path("signature").asString(), r.path("total_time_ms").asDouble()));
    assertThat(times)
        .containsEntry(SqlSignatures.format(sig(TEXT_A)), 100.0)
        .containsEntry(SqlSignatures.format(sig(TEXT_B)), 500.0)
        .doesNotContainKey(SqlSignatures.format(sig(TEXT_C)));
    refused(
        base(db) + "/queries/previous?" + range(from, to) + "&signature=xyz",
        400,
        "invalid_request");
  }

  @Test
  @Order(8)
  @DisplayName(
      "T-SV-492 plan change history: a query whose plan changed has the change time, both plan"
          + " signatures, both costs and the statistics of the 24 hours before and after (calls,"
          + " average latency, ratio); a range without a change is empty")
  void planChanges() throws Exception {
    TargetInfo db = database("plans.dbm-analysis.test", DatabaseIdentity.Vendor.POSTGRESQL);
    seedStatsAndActivity(db);
    Instant p1 = now.minus(Duration.ofMinutes(84));
    Instant p2 = now.minus(Duration.ofMinutes(22));
    sink.plan(
        db,
        new PlanSample(p1, "a", TEXT_A, PlanFormat.POSTGRESQL_JSON, PLAN_SCAN, null, 50.0, 3.0));
    sink.plan(
        db,
        new PlanSample(p2, "a", TEXT_A, PlanFormat.POSTGRESQL_JSON, PLAN_INDEX, null, 500.0, 3.0));
    awaitPostgres();
    String path =
        "/api/v1/databases/dbm/fleet/analysis/plan-changes?db="
            + id(db)
            + "&"
            + range(now.minus(Duration.ofMinutes(60)), now.plusSeconds(60));
    JsonNode items =
        await(path, n -> n.path("data").path("items").size() == 1).path("data").path("items");
    JsonNode c = items.get(0);
    assertThat(c.path("signature").asString()).isEqualTo(SqlSignatures.format(sig(TEXT_A)));
    assertThat(Instant.parse(c.path("changed_at").asString())).isEqualTo(p2);
    assertThat(c.path("plan_signature").asString())
        .isNotEqualTo(c.path("previous_plan_signature").asString());
    assertThat(c.path("before").path("cost").asDouble()).isEqualTo(50.0);
    assertThat(c.path("after").path("cost").asDouble()).isEqualTo(500.0);
    assertThat(c.path("cost_ratio").asDouble()).isCloseTo(10.0, Offset.offset(1e-9));
    assertThat(c.path("before").path("calls").asLong()).isEqualTo(10);
    assertThat(c.path("before").path("avg_ms").asDouble()).isCloseTo(10.0, Offset.offset(1e-9));
    assertThat(c.path("after").path("calls").asLong()).isEqualTo(30);
    assertThat(c.path("after").path("avg_ms").asDouble()).isCloseTo(30.0, Offset.offset(1e-9));
    assertThat(c.path("avg_ratio").asDouble()).isCloseTo(3.0, Offset.offset(1e-9));
    assertThat(
            data("/api/v1/databases/dbm/fleet/analysis/plan-changes?db="
                    + id(db)
                    + "&"
                    + range(now.minus(Duration.ofHours(3)), now.minus(Duration.ofHours(2))))
                .path("items"))
        .isEmpty();
  }

  @Test
  @Order(9)
  @DisplayName(
      "T-SV-493 a query's blocking history and a session around a time: the blocked query has"
          + " the samples it waited, the longest wait and its blocker's query; the blocking query"
          + " has the most sessions it held and the queries it blocked; a session's rows within"
          + " one minute, its chain of blockers up to the root and the sessions waiting for it"
          + " with their depth")
  void blockingAndSessions() throws Exception {
    TargetInfo db = database("blocking.dbm-analysis.test", DatabaseIdentity.Vendor.POSTGRESQL);
    seedStatsAndActivity(db);
    Instant at1 = now.minus(Duration.ofMinutes(10));
    String r = range(now.minus(Duration.ofMinutes(30)), now.plusSeconds(60));
    String a = SqlSignatures.format(sig(TEXT_A));
    String b = SqlSignatures.format(sig(TEXT_B));
    JsonNode blocked =
        await(
                base(db) + "/queries/" + a + "/blocking?" + r,
                n -> n.path("data").path("blocked").path("samples").asLong() == 2)
            .path("data");
    assertThat(blocked.path("blocked").path("minutes").asLong()).isEqualTo(1);
    assertThat(blocked.path("blocked").path("max_ms").asLong()).isGreaterThanOrEqualTo(30_000L);
    assertThat(blocked.path("blocking").path("samples").asLong()).isEqualTo(1);
    assertThat(blocked.path("blocking").path("max_blocked").asInt()).isEqualTo(1);
    JsonNode counter = blocked.path("counterparts");
    assertThat(counter.get(0).path("signature").asString()).isEqualTo(b);
    assertThat(counter.get(0).path("role").asString()).isEqualTo("blocker");
    assertThat(counter.get(0).path("samples").asLong()).isEqualTo(2);
    assertThat(strings(blocked.path("episodes"), "role")).contains("blocked", "blocking");

    JsonNode blocker = data(base(db) + "/queries/" + b + "/blocking?" + r);
    assertThat(blocker.path("blocking").path("samples").asLong()).isEqualTo(1);
    assertThat(blocker.path("blocking").path("max_blocked").asInt()).isEqualTo(2);
    assertThat(blocker.path("blocked").path("samples").asLong()).isZero();
    assertThat(blocker.path("counterparts").get(0).path("role").asString()).isEqualTo("blocked");
    assertThat(blocker.path("counterparts").get(0).path("signature").asString()).isEqualTo(a);
    assertThat(blocker.path("counterparts").get(0).path("samples").asLong()).isEqualTo(2);

    JsonNode root = data(base(db) + "/sessions/10/around?at=" + at1);
    assertThat(root.path("samples")).hasSize(2);
    assertThat(Instant.parse(root.path("snapshot_ts").asString())).isEqualTo(at1);
    assertThat(root.path("blockers")).isEmpty();
    Map<String, Integer> depth = new LinkedHashMap<>();
    root.path("blocked")
        .forEach(
            x ->
                depth.put(
                    x.path("session").path("session_id").asString(), x.path("depth").asInt()));
    assertThat(depth)
        .containsEntry("11", 1)
        .containsEntry("12", 1)
        .containsEntry("14", 2)
        .hasSize(3);
    JsonNode leaf = data(base(db) + "/sessions/14/around?at=" + at1);
    assertThat(strings(leaf.path("blockers"), "session_id")).containsExactly("11", "10");
    assertThat(leaf.path("samples")).hasSize(1);
    refused(base(db) + "/sessions/10/around", 400, "range_invalid");
  }

  @Test
  @Order(10)
  @DisplayName(
      "T-SV-494 calling applications' pools: an application linked to the database lists each of"
          + " its pools with reporting instances, average and peak active, maximum, peak usage,"
          + " waiting threads and waits from the minute rollup, and its JDBC issue counts")
  void callingPools() throws Exception {
    TargetInfo db = database("pools.dbm-analysis.test", DatabaseIdentity.Vendor.POSTGRESQL);
    link(APP, 501L, db, sig(TEXT_A));
    StringBuilder rows = new StringBuilder();
    Instant m = now.minus(Duration.ofMinutes(15)).truncatedTo(ChronoUnit.MINUTES);
    for (int i = 0; i < 4; i++) {
      String ts = CH_TS.format(m.plusSeconds(5L * i));
      rows.append(APP)
          .append("\tprod\t1\tjdbc_pool_active{pool=\"main\"}\tgauge\t")
          .append(ts)
          .append('\t')
          .append(4 + 2 * i)
          .append("\t0\n");
      rows.append(APP)
          .append("\tprod\t1\tjdbc_pool_max{pool=\"main\"}\tgauge\t")
          .append(ts)
          .append("\t20\t0\n");
      rows.append(APP)
          .append("\tprod\t1\tjdbc_pool_idle{pool=\"main\"}\tgauge\t")
          .append(ts)
          .append("\t6\t0\n");
      rows.append(APP)
          .append("\tprod\t1\tjdbc_pool_waiting{pool=\"main\"}\tgauge\t")
          .append(ts)
          .append('\t')
          .append(i)
          .append("\t0\n");
      rows.append(APP)
          .append("\tprod\t1\tjdbc_pool_wait_count_total{pool=\"main\"}\tcounter\t")
          .append(ts)
          .append('\t')
          .append(10 * (i + 1))
          .append("\t10\n");
    }
    env.clickHouse(Account.WRITER)
        .insert(
            "INSERT INTO argos.metric (app_id, env, instance_id, name, kind, ts, value, delta)"
                + " FORMAT TabSeparated",
            rows.toString(),
            Map.of());
    String path =
        base(db) + "/services/jdbc?" + range(now.minus(Duration.ofHours(1)), now.plusSeconds(60));
    JsonNode apps =
        await(
                path,
                n -> n.path("data").size() == 1 && n.path("data").get(0).path("pools").size() == 1)
            .path("data");
    JsonNode app = apps.get(0);
    assertThat(app.path("app_id").asInt()).isEqualTo(APP);
    assertThat(app.path("app_name").asString()).isEqualTo("dbm-analysis-" + APP);
    JsonNode pool = app.path("pools").get(0);
    assertThat(pool.path("pool").asString()).isEqualTo("main");
    assertThat(pool.path("instances").asInt()).isEqualTo(1);
    assertThat(pool.path("active_avg").asDouble()).isCloseTo(7.0, Offset.offset(1e-9));
    assertThat(pool.path("active_max").asDouble()).isEqualTo(10.0);
    assertThat(pool.path("max").asDouble()).isEqualTo(20.0);
    assertThat(pool.path("usage_max").asDouble()).isCloseTo(0.5, Offset.offset(1e-9));
    assertThat(pool.path("idle_avg").asDouble()).isCloseTo(6.0, Offset.offset(1e-9));
    assertThat(pool.path("waiting_max").asDouble()).isEqualTo(3.0);
    assertThat(pool.path("wait_count").asDouble()).isEqualTo(40.0);
    JsonNode issues = app.path("issues");
    assertThat(issues.path("total").asLong()).isZero();
    assertThat(issues.path("by_kind").size()).isEqualTo(6);
    refused(
        base(db) + "/services/jdbc?" + range(now.minus(Duration.ofDays(91)), now), 400, "range");
  }

  // --- APM to DB and incidents (2.4) -------------------------------------------------------

  @Test
  @Order(11)
  @DisplayName(
      "T-SV-495 database sessions of a running transaction in SQL: a FakeAgent transaction whose"
          + " SQL links to a monitored database finds the sessions of its latest snapshot that"
          + " run the linked statement or carry the application's name, best match first; a"
          + " transaction in a method is not_sql, one whose SQL links nowhere no_database, an"
          + " unknown transaction 404")
  void activeDbSessions() throws Exception {
    TargetInfo db = database("active.dbm-analysis.test", DatabaseIdentity.Vendor.POSTGRESQL);
    String appName = "dbm-analysis-active-" + Long.toHexString(System.nanoTime());
    int appId;
    AgentTokens.IssuedToken token;
    try (Connection c = env.connect(PgAccount.APP)) {
      appId = AgentTokens.ensureApp(c, appName, "prod");
      token = AgentTokens.issue(c, appId);
    }
    long sqlId = 4_242L;
    link(appId, sqlId, db, sig(TEXT_A));
    try (FakeAgent agent =
        FakeAgent.builder(
                AgentChannels.tls("localhost", env.collectorPort(), env.collectorCaCertificate()))
            .ownsChannel(true)
            .token(token.token())
            .appName(appName)
            .instanceName(appName + "-a:8080")
            .records(new Records(AgentClock.system(), 31, 331))
            .agentEpoch(331)
            .callDeadline(Duration.ofSeconds(30))
            .build()) {
      HelloResult hello = agent.connect();
      assertThat(hello.accepted()).as(hello.toString()).isTrue();
      // The database's latest snapshot (at most 60 s old when read).
      Instant at = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(2);
      sink.activity(
          db,
          new ActivitySnapshot(
              at,
              List.of(
                  session(
                      "21", SessionState.ACTIVE, WaitGroup.IO, at, 2, TEXT_A, appName, List.of()),
                  session(
                      "22", SessionState.ACTIVE, WaitGroup.IO, at, 9, TEXT_A, "other", List.of()),
                  session(
                      "23", SessionState.ACTIVE, WaitGroup.CPU, at, 1, TEXT_C, appName, List.of()),
                  session(
                      "24", SessionState.ACTIVE, WaitGroup.CPU, at, 1, TEXT_C, "other", List.of())),
              false));
      awaitPostgres();
      long nowMs = System.currentTimeMillis();
      ActiveTransaction inSql =
          ActiveTransaction.newBuilder()
              .setTxId(9_001L)
              .setKind(TransactionKind.HTTP)
              .setStartTsMs(nowMs - 3_000)
              .setElapsedMs(3_000)
              .setState(ActiveState.IN_SQL)
              .setStateNameId(sqlId)
              .setStepElapsedMs(2_000)
              .build();
      ActiveTransaction inMethod =
          ActiveTransaction.newBuilder()
              .setTxId(9_002L)
              .setKind(TransactionKind.HTTP)
              .setStartTsMs(nowMs - 1_000)
              .setElapsedMs(1_000)
              .setState(ActiveState.IN_METHOD)
              .build();
      ActiveTransaction unlinked =
          ActiveTransaction.newBuilder()
              .setTxId(9_003L)
              .setKind(TransactionKind.HTTP)
              .setStartTsMs(nowMs - 1_000)
              .setElapsedMs(1_000)
              .setState(ActiveState.IN_SQL)
              .setStateNameId(99_999L)
              .build();
      ActiveTransactionSnapshot snapshot =
          agent.batches().active(List.of(inSql, inMethod, unlinked), 3);
      assertThat(agent.sendActive(snapshot).ackStatus()).isEqualTo(AckStatus.ACK_OK);
      String base = "/api/v1/apps/" + appId + "/active/";
      String q = "/db-sessions?instance=" + agent.instanceId();
      JsonNode found =
          await(base + "9001" + q, n -> "ok".equals(n.path("data").path("status").asString()))
              .path("data");
      assertThat(found.path("entity_id").asString()).isEqualTo(id(db));
      assertThat(found.path("engine").asString()).isEqualTo("postgresql");
      assertThat(found.path("signature").asString()).isEqualTo(SqlSignatures.format(sig(TEXT_A)));
      JsonNode sessions = found.path("sessions");
      assertThat(strings(sessions, "match")).containsExactly("both", "signature", "application");
      List<String> ids = new ArrayList<>();
      sessions.forEach(s -> ids.add(s.path("session").path("session_id").asString()));
      assertThat(ids).containsExactly("21", "22", "23");
      assertThat(data(base + "9002" + q).path("status").asString()).isEqualTo("not_sql");
      assertThat(data(base + "9003" + q).path("status").asString()).isEqualTo("no_database");
      refused(base + "9999" + q, 404, "not_found");
      refused(base + "abc" + q, 400, "invalid_request");
    }
  }

  @Test
  @Order(12)
  @DisplayName(
      "T-SV-496 incident timeline database rows: an incident of an application gets, as type"
          + " database, the role change, setting change and deadlock of the database it calls"
          + " and the database alert's transitions, with the database name as title and the"
          + " entity id in detail; a database the application does not call adds nothing")
  void incidentTimeline() throws Exception {
    TargetInfo db = database("incident.dbm-analysis.test", DatabaseIdentity.Vendor.POSTGRESQL);
    TargetInfo other =
        database("incident-other.dbm-analysis.test", DatabaseIdentity.Vendor.POSTGRESQL);
    link(APP, 901L, db, sig(TEXT_A));
    long e = db.entityId();
    sql(
        "INSERT INTO argos.dbm_events (entity_id, ts, type, from_role, to_role) VALUES (?, ?,"
            + " 'role_change', 'primary', 'replica')",
        e,
        Timestamp.from(now.minus(Duration.ofMinutes(5))));
    sql(
        "INSERT INTO argos.dbm_events (entity_id, ts, type, from_role, to_role) VALUES (?, ?,"
            + " 'role_change', 'primary', 'replica')",
        other.entityId(),
        Timestamp.from(now.minus(Duration.ofMinutes(5))));
    sql(
        "INSERT INTO argos.dbm_settings_history (entity_id, name, old_value, new_value,"
            + " changed_at) VALUES (?, 'max_connections', '100', '200', ?)",
        e,
        Timestamp.from(now.minus(Duration.ofMinutes(4))));
    sink.deadlocks(
        db,
        List.of(
            new DeadlockReport(
                now.minus(Duration.ofMinutes(3)),
                "dl-incident",
                "s1",
                List.of(
                    new DeadlockReport.Participant(
                        "s1", true, "shop", "app", null, null, null, TEXT_B),
                    new DeadlockReport.Participant(
                        "s2", false, "shop", "app", null, null, null, TEXT_B)),
                null)));
    UUID rule = UUID.randomUUID();
    sql(
        "INSERT INTO argos.alert_rules (id, app_id, env, name, enabled, spec) VALUES (?, ?, 'prod',"
            + " 'DB replication lag', TRUE, CAST('{}' AS jsonb))",
        rule,
        APP);
    sql(
        "INSERT INTO argos.alert_events (id, rule_id, from_state, to_state, severity, ts,"
            + " group_values) VALUES (?, ?, 'OK', 'FIRING', 'critical', ?, CAST(? AS jsonb))",
        UUID.randomUUID(),
        rule,
        Timestamp.from(now.minus(Duration.ofMinutes(2))),
        "{\"db_entity\":\"" + id(db) + "\"}");
    awaitPostgres();
    Map<String, Object> declare = new LinkedHashMap<>();
    declare.put("title", "Checkout slow " + UUID.randomUUID().toString().substring(0, 8));
    declare.put("severity", "SEV3");
    declare.put("app_ids", List.of(APP));
    ApiResponse created = operator.post("/api/v1/incidents", declare);
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    String incident = created.json().path("data").path("incident_id").asString();

    JsonNode timeline =
        await(
                "/api/v1/incidents/" + incident + "/timeline",
                n -> {
                  int dbRows = 0;
                  for (JsonNode x : n.path("data")) {
                    if ("database".equals(x.path("type").asString())) {
                      dbRows++;
                    }
                  }
                  return dbRows >= 4;
                })
            .path("data");
    List<JsonNode> rows = new ArrayList<>();
    timeline.forEach(
        x -> {
          if ("database".equals(x.path("type").asString())) {
            rows.add(x);
          }
        });
    assertThat(rows)
        .extracting(x -> x.path("kind").asString())
        .containsExactly("role_change", "setting_change", "deadlock", "alert");
    for (JsonNode x : rows) {
      assertThat(x.path("title").asString()).isEqualTo("incident.dbm-analysis.test");
      assertThat(x.path("detail").path("entity_id").asString()).isEqualTo(id(db));
    }
    assertThat(rows.get(0).path("detail").path("to").asString()).isEqualTo("replica");
    assertThat(rows.get(3).path("rule_name").asString()).isEqualTo("DB replication lag");
    assertThat(rows.get(3).path("to_state").asString()).isEqualTo("firing");
    assertThat(rows.get(3).path("severity").asString()).isEqualTo("critical");
    assertThat(timeline.toString()).doesNotContain("incident-other.dbm-analysis.test");
  }
}
