/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.dbm;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.auth.Role;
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
import io.argos.server.integrations.spi.dbm.PlanFormat;
import io.argos.server.integrations.spi.dbm.PlanSample;
import io.argos.server.integrations.spi.dbm.QueryStatPoll;
import io.argos.server.integrations.spi.dbm.QueryStatRow;
import io.argos.server.integrations.spi.dbm.SessionSample;
import io.argos.server.integrations.spi.dbm.SessionState;
import io.argos.server.integrations.spi.dbm.WaitGroup;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.TestUsers;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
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
 * The reads of the Database Monitoring area over several databases on the real ClickHouse and
 * PostgreSQL (docs/26 sections 2.1 to 2.3, ADR-0011 C-326): the status band and the recent changes,
 * the scope filters, the live sessions of every database (elapsed buckets, root blockers, long
 * running, idle in transaction), the load of the most loaded databases, the queries across the
 * databases (flat, per database, grouped, filtered, the other-queries row), the samples view, one
 * database's plan changes and alert intervals, and the area columns of the database list. Its own
 * server and databases.
 *
 * <p>Seed: monitored PostgreSQL databases {@link #a} (four sessions: a 45 s statement blocking a 12
 * s one, a 2 s one and an idle transaction of 100 s; a critical alert) and {@link #b} (one short
 * session; a warning alert), a monitored MySQL database {@link #m} without data and an unmonitored
 * PostgreSQL database {@link #c} (seen by an agent only).
 */
@Tag("integration")
@Tag("req:C-326")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DbmFleetIT {

  private static final SecureRandom RANDOM = new SecureRandom();
  private static final String SUFFIX = HexFormat.of().toHexDigits(RANDOM.nextInt());
  private static final String FLEET = "/api/v1/databases/dbm/fleet";
  private static final int APP = 9_641;

  private static final String UPDATE = "UPDATE accounts SET balance = balance - 1 WHERE id = 42";
  private static final String SELECT = "SELECT id, name FROM customers WHERE region = 'north'";
  private static final String DELETE = "DELETE FROM sessions WHERE expires_at < now()";
  // The API answers the stored text: normalized, literals replaced (docs/21 section 6; the raw
  // statement is never kept).
  private static final String UPDATE_TEXT = stored(UPDATE);
  private static final String SELECT_TEXT = stored(SELECT);
  private static final String DELETE_TEXT = stored(DELETE);

  private static final String PLAN_SCAN =
      "[{\"Plan\": {\"Node Type\": \"Seq Scan\", \"Relation Name\": \"accounts\", \"Filter\":"
          + " \"(id = 42)\", \"Total Cost\": 50, \"Plan Rows\": 1}}]";
  private static final String PLAN_INDEX =
      "[{\"Plan\": {\"Node Type\": \"Index Scan\", \"Relation Name\": \"accounts\", \"Index Name\":"
          + " \"accounts_pkey\", \"Total Cost\": 500, \"Plan Rows\": 1}}]";

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ApiTestClient viewer;
  private static DbmSink sink;
  private static EntityRegistry entities;
  private static Instant now;

  /** The time of the seeded snapshots (the live reads ask for {@code snap + 5 s}). */
  private static Instant snap;

  private static TargetInfo a;
  private static TargetInfo b;
  private static TargetInfo m;
  private static String c;
  private static UUID criticalRule;
  private static UUID criticalEvent;

  @BeforeAll
  static void start() throws Exception {
    IntegrationLogs.ensureLogPath();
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
    sql(
        "INSERT INTO argos.apps (id, name, env, auto_register) VALUES (?, ?, 'prod', TRUE)"
            + " ON CONFLICT DO NOTHING",
        APP,
        "dbm-fleet-" + APP);
    entities.upsert(
        new EntityUpsert(
            EntityKind.SERVICE,
            EntityDiscovery.serviceKey(APP),
            "dbm-fleet-" + APP,
            "prod",
            Map.of(),
            "agent"));
    now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    snap = now.minusSeconds(60);

    a = database("fleet-a-" + SUFFIX, DatabaseIdentity.Vendor.POSTGRESQL, "integration");
    b = database("fleet-b-" + SUFFIX, DatabaseIdentity.Vendor.POSTGRESQL, "integration");
    m = database("fleet-m-" + SUFFIX, DatabaseIdentity.Vendor.MYSQL, "integration");
    c = id(database("fleet-c-" + SUFFIX, DatabaseIdentity.Vendor.POSTGRESQL, "agent"));

    activity(snap);
    Instant t1 = now.minusSeconds(600);
    sink.queryStats(
        a,
        new QueryStatPoll(
            t1,
            null,
            List.of(
                stat("q1", "shop", "app", UPDATE, 0, 0), stat("q2", "shop", "app", SELECT, 0, 0)),
            false));
    sink.queryStats(
        a,
        new QueryStatPoll(
            t1.plusSeconds(60),
            null,
            List.of(
                stat("q1", "shop", "app", null, 10, 900), stat("q2", "shop", "app", null, 5, 50)),
            false));
    sink.queryStats(
        b,
        new QueryStatPoll(
            t1,
            null,
            List.of(
                stat("q1", "shop", "app", UPDATE, 0, 0),
                stat("q3", "billing", "batch", DELETE, 0, 0)),
            false));
    sink.queryStats(
        b,
        new QueryStatPoll(
            t1.plusSeconds(60),
            null,
            List.of(
                stat("q1", "shop", "app", null, 4, 100),
                stat("q3", "billing", "batch", null, 2, 400)),
            false));

    // Alerts: a critical one firing on a, a warning one on b (rules disabled: the engine leaves
    // their states alone).
    criticalRule = rule("db load critical");
    UUID warnRule = rule("db connections warn");
    criticalEvent = UUID.randomUUID();
    firing(criticalRule, a, "critical", now.minus(Duration.ofMinutes(10)), criticalEvent);
    firing(warnRule, b, "warn", now.minus(Duration.ofMinutes(5)), UUID.randomUUID());
    transition(criticalRule, a, "OK", "FIRING", now.minus(Duration.ofMinutes(50)));
    transition(criticalRule, a, "FIRING", "RESOLVED", now.minus(Duration.ofMinutes(40)));
    transition(criticalRule, a, "OK", "FIRING", now.minus(Duration.ofMinutes(10)));
    transition(warnRule, b, "OK", "FIRING", now.minus(Duration.ofMinutes(5)));

    // Recent changes: a role change on a, a setting change on b; a link from the application to a.
    sql(
        "INSERT INTO argos.dbm_events (entity_id, ts, type, from_role, to_role)"
            + " VALUES (?, ?, 'role_change', 'replica', 'primary')",
        a.entityId(),
        Timestamp.from(now.minus(Duration.ofHours(1))));
    sql(
        "INSERT INTO argos.dbm_settings_history (entity_id, name, old_value, new_value,"
            + " changed_at) VALUES (?, 'work_mem', '4MB', '64MB', ?)",
        b.entityId(),
        Timestamp.from(now.minus(Duration.ofHours(2))));
    sql(
        "INSERT INTO argos.dbm_apm_links (app_id, sql_id, entity_id, query_signature, last_seen)"
            + " VALUES (?, ?, ?, ?, ?) ON CONFLICT DO NOTHING",
        APP,
        71L,
        a.entityId(),
        sig(UPDATE),
        Timestamp.from(now));
    awaitPostgres();
    await(
        FLEET + "/live?at=" + snap.plusSeconds(5) + "&db=" + scope(),
        n -> n.path("data").path("databases").size() == 3 && sessions(n, a) == 4);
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

  private static TargetInfo database(String host, DatabaseIdentity.Vendor vendor, String source) {
    String key = DatabaseIdentity.key(vendor, host, vendor.defaultPort(), null);
    long id =
        entities.upsert(new EntityUpsert(EntityKind.DATABASE, key, host, "prod", Map.of(), source));
    return new TargetInfo(UUID.randomUUID(), host, vendor, id, key, "shop");
  }

  private static String id(TargetInfo t) {
    return Long.toUnsignedString(t.entityId());
  }

  /** The four seeded databases as a db filter. */
  private static String scope() {
    return id(a) + "," + id(b) + "," + id(m) + "," + c;
  }

  private static QueryStatRow stat(
      String id, String database, String user, String text, long calls, double time) {
    return new QueryStatRow(
        id, database, user, text, false, null, calls, time, calls, 0L, Map.of(), null);
  }

  private static String stored(String text) {
    return SqlSignatures.sign(
            text, SqlSignatures.dialect(DatabaseIdentity.Vendor.POSTGRESQL), false, "x")
        .text();
  }

  private static long sig(String text) {
    return SqlSignatures.sign(
            text, SqlSignatures.dialect(DatabaseIdentity.Vendor.POSTGRESQL), false, "x")
        .signature();
  }

  private static SessionSample session(
      String id,
      SessionState state,
      WaitGroup wait,
      Instant at,
      long statementSeconds,
      List<String> blockedBy,
      String text) {
    return new SessionSample(
        id,
        "shop",
        "app",
        "dbm-fleet-" + APP,
        "10.0.0.7",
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

  /** One snapshot of a and of b at {@code at}. */
  private static void activity(Instant at) {
    SessionSample idle =
        new SessionSample(
            "4",
            "shop",
            "app",
            "dbm-fleet-" + APP,
            "10.0.0.7",
            SessionState.IDLE_IN_TRANSACTION,
            false,
            null,
            null,
            at.minusSeconds(100),
            null,
            at.minusSeconds(80),
            null,
            null,
            false,
            List.of());
    sink.activity(
        a,
        new ActivitySnapshot(
            at,
            List.of(
                session("1", SessionState.ACTIVE, WaitGroup.CPU, at, 45, List.of(), UPDATE),
                session("2", SessionState.ACTIVE, WaitGroup.LOCK, at, 12, List.of("1"), UPDATE),
                session("3", SessionState.ACTIVE, WaitGroup.CPU, at, 2, List.of(), SELECT),
                idle),
            false));
    sink.activity(
        b,
        new ActivitySnapshot(
            at,
            List.of(session("1", SessionState.ACTIVE, WaitGroup.IO, at, 0, List.of(), DELETE)),
            false));
  }

  private static int sessions(JsonNode envelope, TargetInfo db) {
    for (JsonNode d : envelope.path("data").path("databases")) {
      if (id(db).equals(d.path("entity_id").asString())) {
        return d.path("sessions").asInt();
      }
    }
    return -1;
  }

  private static JsonNode row(JsonNode list, String field, String value) {
    for (JsonNode n : list) {
      if (value.equals(n.path(field).asString())) {
        return n;
      }
    }
    throw new AssertionError("no " + field + " = " + value + " in " + list);
  }

  private static UUID rule(String name) throws Exception {
    UUID id = UUID.randomUUID();
    sql(
        "INSERT INTO argos.alert_rules (id, env, name, enabled, spec) VALUES (?, 'prod', ?,"
            + " FALSE, CAST('{}' AS jsonb))",
        id,
        name);
    return id;
  }

  private static String group(TargetInfo db) {
    return "{\"db_entity\":\"" + id(db) + "\"}";
  }

  private static void firing(UUID rule, TargetInfo db, String severity, Instant since, UUID event)
      throws Exception {
    sql(
        "INSERT INTO argos.alert_states (rule_id, unit_key, env, target_kind, state, severity,"
            + " state_since, firing_since, event_id, event_ts, group_values) VALUES (?, ?, 'prod',"
            + " 'metric', 'FIRING', ?, ?, ?, ?, ?, CAST(? AS jsonb))",
        rule,
        "db-" + id(db),
        severity,
        Timestamp.from(since),
        Timestamp.from(since),
        event,
        Timestamp.from(since),
        group(db));
  }

  private static void transition(UUID rule, TargetInfo db, String from, String to, Instant at)
      throws Exception {
    sql(
        "INSERT INTO argos.alert_events (id, rule_id, from_state, to_state, severity, ts,"
            + " group_values) VALUES (?, ?, ?, ?, ?, ?, CAST(? AS jsonb))",
        UUID.randomUUID(),
        rule,
        from,
        to,
        rule.equals(criticalRule) ? "critical" : "warn",
        Timestamp.from(at),
        group(db));
  }

  private static void sql(String statement, Object... args) throws Exception {
    try (Connection conn = env.connect(PgAccount.OWNER);
        PreparedStatement ps = conn.prepareStatement(statement)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      ps.executeUpdate();
    }
  }

  private static void awaitPostgres() throws InterruptedException {
    assertThat(server.bean(DbmCore.class).awaitPostgres(Duration.ofSeconds(30))).isTrue();
  }

  private static JsonNode body(String path) {
    ApiResponse r = viewer.get(path);
    assertThat(r.status()).as(path + " " + r.body()).isEqualTo(200);
    return r.json();
  }

  private static JsonNode data(String path) {
    return body(path).path("data");
  }

  private static JsonNode await(String path, Predicate<JsonNode> ready) {
    JsonNode[] last = new JsonNode[1];
    Awaitility.await()
        .atMost(90, TimeUnit.SECONDS)
        .pollInterval(500, TimeUnit.MILLISECONDS)
        .until(
            () -> {
              last[0] = body(path);
              return ready.test(last[0]);
            });
    return last[0];
  }

  private static void refused(String path, int status, String reason) {
    ApiResponse r = viewer.get(path);
    assertThat(r.status()).as(path + " " + r.body()).isEqualTo(status);
    assertThat(r.body()).as(path).contains(reason);
  }

  private static String range(Instant from, Instant to) {
    return "from=" + from + "&to=" + to;
  }

  private static String hour() {
    Instant t = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    return range(t.minus(Duration.ofHours(1)), t.plusSeconds(60));
  }

  private static List<String> strings(JsonNode list, String field) {
    List<String> out = new ArrayList<>();
    list.forEach(n -> out.add(n.path(field).asString()));
    return out;
  }

  // --- tests ---------------------------------------------------------------------------------

  @Test
  @Order(1)
  @DisplayName(
      "T-SV-470 status band: monitored databases per status (critical and warning from firing"
          + " alerts, ok), the unmonitored count, the longest blocking now and its database, the"
          + " changes of 24 hours (role, setting); engine, application and id filters narrow it,"
          + " bad filters are 400")
  void status() throws Exception {
    activity(Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(1));
    JsonNode s =
        await(
                FLEET + "/status?db=" + scope(),
                n -> !n.path("data").path("longest_blocking_seconds").isNull())
            .path("data");
    assertThat(s.path("monitored").asInt()).isEqualTo(3);
    assertThat(s.path("unmonitored").asInt()).isEqualTo(1);
    assertThat(s.path("truncated").asBoolean()).isFalse();
    assertThat(s.path("statuses").path("critical").asInt()).isEqualTo(1);
    assertThat(s.path("statuses").path("warning").asInt()).isEqualTo(1);
    assertThat(s.path("statuses").path("ok").asInt()).isEqualTo(1);
    assertThat(s.path("statuses").path("collection_failed").asInt()).isZero();
    assertThat(s.path("longest_blocking_seconds").asDouble()).isCloseTo(12.0, Offset.offset(1.0));
    assertThat(s.path("longest_blocking_entity_id").asString()).isEqualTo(id(a));
    assertThat(s.path("longest_blocking_name").asString()).isEqualTo("fleet-a-" + SUFFIX);
    JsonNode ch = s.path("changes");
    assertThat(ch.path("role_changes").asLong()).isEqualTo(1);
    assertThat(ch.path("setting_changes").asLong()).isEqualTo(1);
    assertThat(ch.path("plan_cost_changes").asLong()).isZero();

    JsonNode mysql = data(FLEET + "/status?engine=mysql&db=" + scope());
    assertThat(mysql.path("monitored").asInt()).isEqualTo(1);
    assertThat(mysql.path("unmonitored").asInt()).isZero();
    assertThat(mysql.path("statuses").path("ok").asInt()).isEqualTo(1);
    JsonNode pg = data(FLEET + "/status?engine=postgresql&db=" + scope());
    assertThat(pg.path("monitored").asInt()).isEqualTo(2);
    assertThat(pg.path("unmonitored").asInt()).isEqualTo(1);
    JsonNode caller = data(FLEET + "/status?caller=" + APP + "&db=" + scope());
    assertThat(caller.path("monitored").asInt()).isEqualTo(1);
    assertThat(caller.path("statuses").path("critical").asInt()).isEqualTo(1);
    JsonNode one = data(FLEET + "/status?db=" + id(b));
    assertThat(one.path("monitored").asInt()).isEqualTo(1);
    assertThat(one.path("statuses").path("warning").asInt()).isEqualTo(1);
    assertThat(one.path("changes").path("role_changes").asLong()).isZero();

    refused(FLEET + "/status?engine=db2", 400, "engine");
    refused(FLEET + "/status?db=abc", 400, "db");
    refused(FLEET + "/status?tag=nocolon", 400, "tag");
    refused(FLEET + "/status?team=not-a-team", 400, "team");
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SV-471 live sessions of every database: per database the snapshot, sessions, active"
          + " sessions by elapsed bucket (default and given thresholds), lock waits, the longest"
          + " statement and idle transaction; the root blockers with the sessions they block, the"
          + " statements over 30 s and the idle transactions; at older than 15 days and bad"
          + " thresholds are 400")
  void live() {
    String at = "at=" + snap.plusSeconds(5);
    JsonNode live = data(FLEET + "/live?" + at + "&db=" + scope());
    assertThat(live.path("thresholds_ms").toString()).isEqualTo("[1000,3000,8000]");
    assertThat(live.path("long_running_seconds").asInt()).isEqualTo(30);
    assertThat(strings(live.path("databases"), "entity_id"))
        .containsExactlyInAnyOrder(id(a), id(b), id(m));
    JsonNode da = row(live.path("databases"), "entity_id", id(a));
    assertThat(Instant.parse(da.path("snapshot_at").asString())).isEqualTo(snap);
    assertThat(da.path("gap_seconds").asLong()).isEqualTo(5);
    assertThat(da.path("sessions").asInt()).isEqualTo(4);
    assertThat(da.path("active").asInt()).isEqualTo(3);
    assertThat(da.path("buckets").toString()).isEqualTo("[0,1,0,2]");
    assertThat(da.path("lock_waits").asInt()).isEqualTo(1);
    assertThat(da.path("longest_running_seconds").asDouble()).isCloseTo(45.0, Offset.offset(0.5));
    assertThat(da.path("idle_in_transaction").asInt()).isEqualTo(1);
    assertThat(da.path("idle_in_transaction_seconds").asDouble())
        .isCloseTo(100.0, Offset.offset(0.5));
    JsonNode db = row(live.path("databases"), "entity_id", id(b));
    assertThat(db.path("buckets").toString()).isEqualTo("[1,0,0,0]");
    JsonNode dm = row(live.path("databases"), "entity_id", id(m));
    assertThat(dm.path("snapshot_at").isNull()).isTrue();
    assertThat(dm.path("sessions").asInt()).isZero();

    JsonNode blockers = live.path("root_blockers");
    assertThat(blockers).hasSize(1);
    JsonNode root = blockers.get(0);
    assertThat(root.path("entity_id").asString()).isEqualTo(id(a));
    assertThat(root.path("entity_name").asString()).isEqualTo("fleet-a-" + SUFFIX);
    assertThat(root.path("session_id").asString()).isEqualTo("1");
    assertThat(root.path("blocked").asInt()).isEqualTo(1);
    assertThat(root.path("longest_wait_seconds").asDouble()).isCloseTo(12.0, Offset.offset(0.5));
    assertThat(root.path("signature").asString()).isEqualTo(SqlSignatures.format(sig(UPDATE)));
    assertThat(strings(live.path("long_running"), "session_id")).containsExactly("1");
    assertThat(strings(live.path("idle_in_transaction"), "session_id")).containsExactly("4");
    assertThat(live.path("idle_in_transaction").get(0).path("transaction_seconds").asDouble())
        .isCloseTo(100.0, Offset.offset(0.5));

    JsonNode custom = data(FLEET + "/live?" + at + "&thresholds=500,1500,3000&db=" + id(a));
    assertThat(custom.path("thresholds_ms").toString()).isEqualTo("[500,1500,3000]");
    assertThat(custom.path("databases").get(0).path("buckets").toString()).isEqualTo("[0,0,1,2]");

    refused(FLEET + "/live?at=" + Instant.now().minus(Duration.ofDays(16)), 400, "too_old");
    refused(FLEET + "/live?thresholds=3000,2000,1000", 400, "thresholds");
    refused(FLEET + "/live?thresholds=1,2", 400, "thresholds");
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SV-472 load of the most loaded databases: ranked by average active sessions with their"
          + " per-bucket values and alert intervals, the load per wait group summed over them;"
          + " the unmonitored database is not ranked")
  void load() {
    String path = FLEET + "/load?db=" + scope() + "&" + hour();
    JsonNode load = await(path, n -> n.path("data").path("databases").size() == 2).path("data");
    assertThat(strings(load.path("databases"), "entity_id")).containsExactly(id(a), id(b));
    assertThat(load.path("ranked").asInt()).isEqualTo(2);
    JsonNode first = load.path("databases").get(0);
    assertThat(first.path("peak").asDouble()).isCloseTo(3.0, Offset.offset(1e-9));
    assertThat(load.path("databases").get(1).path("peak").asDouble())
        .isCloseTo(1.0, Offset.offset(1e-9));
    assertThat(first.path("values").size()).isEqualTo(load.path("buckets").size());
    assertThat(first.path("alert_bands").size()).isGreaterThanOrEqualTo(1);
    assertThat(
            first.path("alert_bands").get(first.path("alert_bands").size() - 1).path("to").isNull())
        .isTrue();
    double lockPeak = 0;
    for (JsonNode v : load.path("load_by_wait_group").path("lock")) {
      lockPeak = Math.max(lockPeak, v.asDouble(0));
    }
    assertThat(lockPeak).isCloseTo(1.0, Offset.offset(1e-9));
    assertThat(load.path("load_by_wait_group").has("io")).isTrue();
    refused(
        FLEET + "/load?db=" + scope() + "&from=2026-01-01T00:00:00Z&to=2027-06-01T00:00:00Z",
        400,
        "too_long");
  }

  @Test
  @Order(4)
  @DisplayName(
      "T-SV-473 queries across databases: one row per signature with the databases it ran on,"
          + " totals and shares of the whole scope, the other-queries row past the limit, a row per"
          + " signature and database with split=db, filters by logical database, user, signature"
          + " and text, sort; group=db answers the groups with their queries; bad split, group and"
          + " sort are 400")
  void queries() {
    String scope = "db=" + scope() + "&" + hour();
    JsonNode q =
        await(FLEET + "/queries?" + scope, n -> n.path("data").path("rows").size() == 3)
            .path("data");
    assertThat(q.path("total_time_ms").asDouble()).isCloseTo(1450.0, Offset.offset(1e-6));
    assertThat(q.path("calls").asLong()).isEqualTo(21);
    assertThat(q.path("signatures").asLong()).isEqualTo(3);
    assertThat(q.path("databases").asInt()).isEqualTo(3);
    JsonNode top = q.path("rows").get(0);
    assertThat(top.path("signature").asString()).isEqualTo(SqlSignatures.format(sig(UPDATE)));
    assertThat(top.path("text").asString()).isEqualTo(UPDATE_TEXT);
    assertThat(top.path("databases").asInt()).isEqualTo(2);
    assertThat(top.path("calls").asLong()).isEqualTo(14);
    assertThat(top.path("total_time_ms").asDouble()).isCloseTo(1000.0, Offset.offset(1e-6));
    assertThat(top.path("share").asDouble()).isCloseTo(1000.0 / 1450.0, Offset.offset(1e-6));
    assertThat(top.path("entity_id").isNull()).isTrue();
    assertThat(strings(q.path("rows"), "text"))
        .containsExactly(UPDATE_TEXT, DELETE_TEXT, SELECT_TEXT);
    JsonNode del = q.path("rows").get(1);
    assertThat(del.path("databases").asInt()).isEqualTo(1);
    assertThat(del.path("first_entity_id").asString()).isEqualTo(id(b));

    JsonNode limited = body(FLEET + "/queries?limit=1&" + scope);
    JsonNode rows = limited.path("data").path("rows");
    assertThat(rows).hasSize(2);
    assertThat(rows.get(1).path("other").asBoolean()).isTrue();
    assertThat(rows.get(1).path("total_time_ms").asDouble()).isCloseTo(450.0, Offset.offset(1e-6));
    assertThat(rows.get(1).path("calls").asLong()).isEqualTo(7);
    assertThat(limited.path("meta").path("truncated").asBoolean()).isTrue();

    JsonNode split = data(FLEET + "/queries?split=db&" + scope);
    assertThat(split.path("rows")).hasSize(4);
    List<String> pairs = new ArrayList<>();
    split
        .path("rows")
        .forEach(
            r ->
                pairs.add(
                    r.path("text").asString().substring(0, 6)
                        + "@"
                        + r.path("entity_id").asString()));
    assertThat(pairs)
        .containsExactly(
            "UPDATE@" + id(a), "DELETE@" + id(b), "UPDATE@" + id(b), "SELECT@" + id(a));
    assertThat(split.path("rows").get(0).path("entity_name").asString())
        .isEqualTo("fleet-a-" + SUFFIX);

    assertThat(strings(data(FLEET + "/queries?database=billing&" + scope).path("rows"), "text"))
        .containsExactly(DELETE_TEXT);
    assertThat(strings(data(FLEET + "/queries?user=app&" + scope).path("rows"), "text"))
        .containsExactly(UPDATE_TEXT, SELECT_TEXT);
    assertThat(strings(data(FLEET + "/queries?q=customers&" + scope).path("rows"), "text"))
        .containsExactly(SELECT_TEXT);
    assertThat(
            strings(
                data(FLEET + "/queries?sig=" + SqlSignatures.format(sig(DELETE)) + "&" + scope)
                    .path("rows"),
                "text"))
        .containsExactly(DELETE_TEXT);
    assertThat(strings(data(FLEET + "/queries?sort=calls:asc&" + scope).path("rows"), "text"))
        .containsExactly(DELETE_TEXT, SELECT_TEXT, UPDATE_TEXT);

    JsonNode grouped = data(FLEET + "/queries?group=db&" + scope);
    JsonNode groups = grouped.path("groups");
    assertThat(groups).hasSize(2);
    assertThat(groups.get(0).path("key").path("db").asString()).isEqualTo(id(a));
    assertThat(groups.get(0).path("entity_name").asString()).isEqualTo("fleet-a-" + SUFFIX);
    assertThat(groups.get(0).path("total_time_ms").asDouble())
        .isCloseTo(950.0, Offset.offset(1e-6));
    assertThat(strings(groups.get(0).path("queries"), "text"))
        .containsExactly(UPDATE_TEXT, SELECT_TEXT);
    assertThat(groups.get(1).path("key").path("db").asString()).isEqualTo(id(b));
    assertThat(groups.get(1).path("more").asInt()).isZero();
    JsonNode byUser = data(FLEET + "/queries?group=engine,user&" + scope).path("groups");
    assertThat(byUser).hasSize(2);
    assertThat(byUser.get(0).path("key").path("user").asString()).isEqualTo("app");
    assertThat(byUser.get(0).path("key").path("engine").asString()).isEqualTo("postgresql");

    refused(FLEET + "/queries?split=user&" + scope, 400, "split");
    refused(FLEET + "/queries?group=table&" + scope, 400, "group");
    refused(FLEET + "/queries?group=engine,db,database,user&" + scope, 400, "group");
    refused(FLEET + "/queries?sort=nonsense&" + scope, 400, "sort");
  }

  @Test
  @Order(5)
  @DisplayName(
      "T-SV-474 samples across databases: the rows of every database in scope newest first or"
          + " by elapsed time, the totals and elapsed percentiles, the facets with a database facet"
          + " labelled by name; facet filters; a range over 24 hours and a limit over 200 are 400")
  void samples() {
    String r = range(snap.minusSeconds(60), snap.plusSeconds(30));
    JsonNode s = data(FLEET + "/samples?db=" + scope() + "&" + r);
    assertThat(s.path("total").asLong()).isEqualTo(5);
    assertThat(s.path("databases").asInt()).isEqualTo(2);
    assertThat(s.path("samples")).hasSize(5);
    JsonNode dbFacet = s.path("facets").path("db");
    assertThat(row(dbFacet, "value", id(a)).path("count").asLong()).isEqualTo(4);
    assertThat(row(dbFacet, "value", id(a)).path("label").asString())
        .isEqualTo("fleet-a-" + SUFFIX);
    assertThat(row(dbFacet, "value", id(b)).path("count").asLong()).isEqualTo(1);
    assertThat(row(s.path("facets").path("wait_group"), "value", "lock").path("count").asLong())
        .isEqualTo(1);
    assertThat(s.path("elapsed").path("max").asDouble()).isCloseTo(45_000.0, Offset.offset(1.0));

    JsonNode byElapsed = data(FLEET + "/samples?sort=elapsed&db=" + scope() + "&" + r);
    JsonNode first = byElapsed.path("samples").get(0);
    assertThat(first.path("entity_id").asString()).isEqualTo(id(a));
    assertThat(first.path("entity_name").asString()).isEqualTo("fleet-a-" + SUFFIX);
    assertThat(first.path("sample").path("session_id").asString()).isEqualTo("1");
    assertThat(first.path("sample").path("text").asString()).isEqualTo(UPDATE_TEXT);

    JsonNode lock = data(FLEET + "/samples?wait_group=lock&db=" + scope() + "&" + r);
    assertThat(lock.path("total").asLong()).isEqualTo(1);
    assertThat(lock.path("samples").get(0).path("sample").path("session_id").asString())
        .isEqualTo("2");
    JsonNode onlyB = data(FLEET + "/samples?db=" + id(b) + "&" + r);
    assertThat(onlyB.path("total").asLong()).isEqualTo(1);
    assertThat(strings(onlyB.path("samples"), "entity_id")).containsOnly(id(b));
    JsonNode limited = body(FLEET + "/samples?limit=2&db=" + scope() + "&" + r);
    assertThat(limited.path("data").path("samples")).hasSize(2);
    assertThat(limited.path("meta").path("truncated").asBoolean()).isTrue();

    refused(
        FLEET + "/samples?" + range(snap.minus(Duration.ofHours(25)), snap.plusSeconds(30)),
        400,
        "too_long");
    refused(FLEET + "/samples?limit=500&" + r, 400, "limit");
    refused(FLEET + "/samples?sort=cost&" + r, 400, "sort");
  }

  @Test
  @Order(6)
  @DisplayName(
      "T-SV-475 plan changes of one database: a query whose plan changed in the range has the"
          + " change time, the plans before and after with their costs and the ratio, and the"
          + " plans newest first; a range without a change is empty; an unknown database is 404"
          + " and a range over 30 days 400")
  void planChanges() throws Exception {
    Instant p1 = now.minus(Duration.ofMinutes(84));
    Instant p2 = now.minus(Duration.ofMinutes(22));
    sink.plan(
        a,
        new PlanSample(p1, "q1", UPDATE, PlanFormat.POSTGRESQL_JSON, PLAN_SCAN, null, 50.0, 1.0));
    sink.plan(
        a,
        new PlanSample(p2, "q1", UPDATE, PlanFormat.POSTGRESQL_JSON, PLAN_INDEX, null, 500.0, 1.0));
    awaitPostgres();
    String base = "/api/v1/databases/" + id(a) + "/dbm/plan-changes?";
    Instant end = now.plusSeconds(60);
    String r = range(now.minus(Duration.ofHours(1)), end);
    JsonNode rows = await(base + r, n -> n.path("data").size() == 1).path("data");
    JsonNode c0 = rows.get(0);
    assertThat(c0.path("signature").asString()).isEqualTo(SqlSignatures.format(sig(UPDATE)));
    assertThat(c0.path("text").asString()).isEqualTo(UPDATE_TEXT);
    assertThat(Instant.parse(c0.path("changed_at").asString())).isEqualTo(p2);
    assertThat(c0.path("before_plan").path("cost").asDouble()).isEqualTo(50.0);
    assertThat(c0.path("after_plan").path("cost").asDouble()).isEqualTo(500.0);
    assertThat(c0.path("before_plan").path("plan_signature").asString())
        .isNotEqualTo(c0.path("after_plan").path("plan_signature").asString());
    assertThat(c0.path("cost_ratio").asDouble()).isCloseTo(10.0, Offset.offset(1e-9));
    assertThat(c0.path("plans")).hasSize(2);
    assertThat(Instant.parse(c0.path("plans").get(0).path("first_seen").asString())).isEqualTo(p2);
    // The same length before and after the change, the after one up to the range's end (docs/14:
    // latency before and after over equal windows of at most 24 hours).
    assertThat(c0.path("window_seconds").asLong()).isEqualTo(Duration.between(p2, end).toSeconds());
    assertThat(data(base + range(now.minus(Duration.ofHours(3)), now.minus(Duration.ofHours(2)))))
        .isEmpty();
    assertThat(data("/api/v1/databases/" + id(b) + "/dbm/plan-changes?" + hour())).isEmpty();
    refused("/api/v1/databases/9223372036854770001/dbm/plan-changes?" + hour(), 404, "not_found");
    refused(base + range(now.minus(Duration.ofDays(40)), now), 400, "too_long");
  }

  @Test
  @Order(7)
  @DisplayName(
      "T-SV-476 alert intervals of one database: a fired and resolved interval, and one still"
          + " firing without an end when the range reaches now, cut at the range's end otherwise;"
          + " an interval firing before the range starts at the range start; other databases'"
          + " alerts are not in it")
  void alertBands() {
    String base = "/api/v1/databases/" + id(a) + "/dbm/alert-bands?";
    JsonNode bands = data(base + hour());
    assertThat(bands).hasSize(2);
    assertThat(Instant.parse(bands.get(0).path("from").asString()))
        .isEqualTo(now.minus(Duration.ofMinutes(50)));
    assertThat(Instant.parse(bands.get(0).path("to").asString()))
        .isEqualTo(now.minus(Duration.ofMinutes(40)));
    assertThat(bands.get(0).path("severity").asString()).isEqualTo("critical");
    assertThat(bands.get(0).path("rule_id").asString()).isEqualTo(criticalRule.toString());
    assertThat(Instant.parse(bands.get(1).path("from").asString()))
        .isEqualTo(now.minus(Duration.ofMinutes(10)));
    assertThat(bands.get(1).path("to").isNull()).isTrue();

    Instant end = now.minus(Duration.ofMinutes(5));
    JsonNode past = data(base + range(now.minus(Duration.ofHours(1)), end));
    assertThat(Instant.parse(past.get(1).path("to").asString())).isEqualTo(end);

    Instant start = now.minus(Duration.ofMinutes(45));
    JsonNode inside = data(base + range(start, now.plusSeconds(60)));
    assertThat(Instant.parse(inside.get(0).path("from").asString())).isEqualTo(start);
    assertThat(Instant.parse(inside.get(0).path("to").asString()))
        .isEqualTo(now.minus(Duration.ofMinutes(40)));

    JsonNode other = data("/api/v1/databases/" + id(b) + "/dbm/alert-bands?" + hour());
    assertThat(other).hasSize(1);
    assertThat(other.get(0).path("severity").asString()).isEqualTo("warn");
    refused("/api/v1/databases/9223372036854770001/dbm/alert-bands?" + hour(), 404, "not_found");
  }

  @Test
  @Order(8)
  @DisplayName(
      "T-SV-477 area columns of the database list: status and the highest alert severity, the"
          + " firing alerts and the event of the most severe one, the longest statement and blocking"
          + " now and 24 load trend points; the unmonitored database keeps empty columns")
  void summary() throws Exception {
    activity(Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(1));
    Instant t = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    String path =
        "/api/v1/databases/dbm/summary?entity_ids="
            + id(a)
            + ","
            + id(b)
            + "&"
            + range(t.minus(Duration.ofMinutes(15)), t.plusSeconds(60));
    JsonNode rows =
        await(
                path,
                n -> {
                  for (JsonNode r : n.path("data")) {
                    if (id(a).equals(r.path("entity_id").asString())
                        && !r.path("longest_blocking_seconds").isNull()) {
                      return true;
                    }
                  }
                  return false;
                })
            .path("data");
    JsonNode ra = row(rows, "entity_id", id(a));
    assertThat(ra.path("status").asString()).isEqualTo("critical");
    assertThat(ra.path("alert_severity").asString()).isEqualTo("critical");
    assertThat(ra.path("alerts_firing").asInt()).isEqualTo(1);
    assertThat(ra.path("alert_event_id").asString()).isEqualTo(criticalEvent.toString());
    assertThat(ra.path("longest_running_seconds").asDouble()).isCloseTo(45.0, Offset.offset(1.0));
    assertThat(ra.path("longest_blocking_seconds").asDouble()).isCloseTo(12.0, Offset.offset(1.0));
    assertThat(ra.path("load_trend")).hasSize(24);
    JsonNode rb = row(rows, "entity_id", id(b));
    assertThat(rb.path("status").asString()).isEqualTo("warning");
    assertThat(rb.path("alert_severity").asString()).isEqualTo("warn");
    assertThat(rb.path("replication_lag_seconds").isNull()).isTrue();
  }
}
