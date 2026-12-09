/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.dbm;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.auth.Role;
import io.argos.server.config.IntegrationLogs;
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
import io.argos.storage.clickhouse.Account;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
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
 * The exploration reads of Database Monitoring on the real ClickHouse and PostgreSQL (ADR-0011
 * C-306, docs/21 sections 1, 4 and 8): the top queries grouped by up to three keys, the sample
 * explorer (filters, facets, top list, elapsed percentiles, series), the calling services with
 * their APM side (transactions per second, error rate, latest deploy) and the SQL Server deadlock
 * graph. Its own server and databases, so that it runs beside DbmCoreIT without sharing state.
 */
@Tag("integration")
@Tag("req:C-306")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DbmExploreIT {

  private static final SecureRandom RANDOM = new SecureRandom();

  /** The PII sentinel of this run. */
  private static final String SENTINEL = "ARGOSSEED" + HexFormat.of().toHexDigits(RANDOM.nextInt());

  private static final int APP = 9_611;
  private static final int OTHER_APP = 9_612;

  private static final DateTimeFormatter CH_TS =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(ZoneOffset.UTC);

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ApiTestClient viewer;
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
        ps.setString(2, "dbm-explore-" + id);
        ps.executeUpdate();
      }
    }
    for (int id : new int[] {APP, OTHER_APP}) {
      entities.upsert(
          new EntityUpsert(
              EntityKind.SERVICE,
              EntityDiscovery.serviceKey(id),
              "dbm-explore-" + id,
              "prod",
              Map.of(),
              "agent"));
    }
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

  private static TargetInfo database(String host, DatabaseIdentity.Vendor vendor) {
    String key = DatabaseIdentity.key(vendor, host, vendor.defaultPort(), null);
    long id =
        entities.upsert(
            new EntityUpsert(EntityKind.DATABASE, key, host, "prod", Map.of(), "integration"));
    return new TargetInfo(UUID.randomUUID(), host, vendor, id, key, "shop");
  }

  private static ApiResponse get(String path) {
    return viewer.get(path);
  }

  private static JsonNode body(String path) {
    ApiResponse r = get(path);
    assertThat(r.status()).as(path + " " + r.body()).isEqualTo(200);
    assertThat(r.body()).doesNotContain(SENTINEL);
    return r.json();
  }

  private static JsonNode data(String path) {
    return body(path).path("data");
  }

  private static JsonNode await(String path, Predicate<JsonNode> ready) {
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

  private static void refused(String path, String code, String reason) {
    ApiResponse r = get(path);
    assertThat(r.status()).as(path + " " + r.body()).isEqualTo(400);
    assertThat(r.body()).contains(code).contains(reason);
  }

  private static String range(Instant from, Instant to) {
    return "from=" + from + "&to=" + to;
  }

  private static String base(TargetInfo t) {
    return "/api/v1/databases/" + Long.toUnsignedString(t.entityId()) + "/dbm";
  }

  private static QueryStatRow stat(
      String id, String database, String user, String text, long calls, double time) {
    return new QueryStatRow(
        id, database, user, text, false, null, calls, time, calls, 0L, Map.of(), null);
  }

  private static void awaitPostgres() throws InterruptedException {
    assertThat(server.bean(DbmCore.class).awaitPostgres(Duration.ofSeconds(30))).isTrue();
  }

  private static long seconds(JsonNode envelope) {
    return Duration.between(
            Instant.parse(envelope.path("meta").path("from").asString()),
            Instant.parse(envelope.path("meta").path("to").asString()))
        .toSeconds();
  }

  // --- query groups --------------------------------------------------------------------------

  @Test
  @Order(1)
  @DisplayName(
      "T-SV-445b query groups: the flat list grouped by database and user keeps one row per"
          + " query and group with both fields; dbm/query-groups returns each group's sums,"
          + " distinct queries, share and top queries (per_group) with more, sorted and limited"
          + " with meta.truncated; bad group_by values are 400 filter_invalid")
  void queryGroups() throws Exception {
    TargetInfo db = database("groups.dbm-explore.test", DatabaseIdentity.Vendor.POSTGRESQL);
    Instant t1 = now.minusSeconds(300);
    String a1 = "SELECT a FROM t WHERE id = 1 AND note = '" + SENTINEL + "'";
    String a2 = "SELECT a FROM t WHERE id = 2 AND note = 'x'";
    sink.queryStats(
        db,
        new QueryStatPoll(
            t1,
            null,
            List.of(
                stat("a", "shop", "app", a1, 0, 0),
                stat("b", "shop", "batch", "UPDATE b SET v = 1 WHERE k = 2", 0, 0),
                stat("c", "billing", "app", "DELETE FROM c WHERE id = 3", 0, 0),
                stat("d", "shop", "app", "SELECT d FROM big WHERE x > 4", 0, 0),
                stat("e", "shop", "batch", a2, 0, 0)),
            false));
    sink.queryStats(
        db,
        new QueryStatPoll(
            t1.plusSeconds(60),
            null,
            List.of(
                stat("a", "shop", "app", null, 10, 100),
                stat("b", "shop", "batch", null, 20, 400),
                stat("c", "billing", "app", null, 5, 50),
                stat("d", "shop", "app", null, 1, 1_000),
                stat("e", "shop", "batch", null, 4, 8)),
            false));
    awaitPostgres();
    String r = range(now.minusSeconds(3600), now.plusSeconds(60));

    JsonNode flat = await(base(db) + "/queries?group_by=database,user&" + r, n -> n.size() == 5);
    for (JsonNode row : flat) {
      assertThat(row.path("database").isString()).as(row.toString()).isTrue();
      assertThat(row.path("user").isString()).as(row.toString()).isTrue();
    }
    JsonNode byUser = data(base(db) + "/queries?group_by=user&" + r);
    assertThat(byUser).hasSize(5);
    assertThat(byUser.get(0).path("database").isNull()).isTrue();

    JsonNode env1 = body(base(db) + "/query-groups?group_by=database,user&per_group=1&" + r);
    JsonNode groups = env1.path("data");
    assertThat(groups).hasSize(3);
    assertThat(env1.path("meta").path("truncated").asBoolean()).isFalse();
    JsonNode g0 = groups.get(0);
    assertThat(g0.path("database").asString()).isEqualTo("shop");
    assertThat(g0.path("user").asString()).isEqualTo("app");
    assertThat(g0.path("calls").asLong()).isEqualTo(11);
    assertThat(g0.path("total_time_ms").asDouble()).isEqualTo(1_100.0);
    assertThat(g0.path("avg_ms").asDouble()).isEqualTo(100.0);
    assertThat(g0.path("queries").asInt()).isEqualTo(2);
    assertThat(g0.path("share").asDouble()).isCloseTo(1_100.0 / 1_558.0, Offset.offset(1e-9));
    assertThat(g0.path("top")).hasSize(1);
    assertThat(g0.path("top").get(0).path("text").asString()).startsWith("SELECT d FROM big");
    assertThat(g0.path("top").get(0).path("database").asString()).isEqualTo("shop");
    assertThat(g0.path("top").get(0).path("user").asString()).isEqualTo("app");
    assertThat(g0.path("more").asBoolean()).isTrue();
    assertThat(g0.path("other").asBoolean()).isFalse();
    JsonNode g1 = groups.get(1);
    assertThat(g1.path("user").asString()).isEqualTo("batch");
    assertThat(g1.path("calls").asLong()).isEqualTo(24);
    assertThat(g1.path("total_time_ms").asDouble()).isEqualTo(408.0);
    JsonNode g2 = groups.get(2);
    assertThat(g2.path("database").asString()).isEqualTo("billing");
    assertThat(g2.path("queries").asInt()).isEqualTo(1);
    assertThat(g2.path("more").asBoolean()).isFalse();

    // One key: the user groups; the same statement text under two users is one query in each.
    JsonNode users = data(base(db) + "/query-groups?group_by=user&per_group=5&" + r);
    assertThat(users).hasSize(2);
    assertThat(users.get(0).path("user").asString()).isEqualTo("app");
    assertThat(users.get(0).path("database").isNull()).isTrue();
    assertThat(users.get(0).path("calls").asLong()).isEqualTo(16);
    assertThat(users.get(0).path("queries").asInt()).isEqualTo(3);
    assertThat(users.get(0).path("top")).hasSize(3);
    assertThat(users.get(1).path("queries").asInt()).isEqualTo(2);
    assertThat(users.get(1).path("top")).hasSize(2);

    // Sort and limit: by calls ascending the billing group first; limit 1 is truncated.
    JsonNode asc = data(base(db) + "/query-groups?group_by=database,user&sort=calls:asc&" + r);
    assertThat(asc.get(0).path("database").asString()).isEqualTo("billing");
    JsonNode one = body(base(db) + "/query-groups?group_by=database&limit=1&" + r);
    assertThat(one.path("data")).hasSize(1);
    assertThat(one.path("data").get(0).path("database").asString()).isEqualTo("shop");
    assertThat(one.path("meta").path("truncated").asBoolean()).isTrue();
    // A text search narrows the groups to the matching queries.
    JsonNode searched =
        data(base(db) + "/query-groups?group_by=database,user&search=FROM%20big&" + r);
    assertThat(searched).hasSize(1);
    assertThat(searched.get(0).path("calls").asLong()).isEqualTo(1);

    refused(base(db) + "/queries?group_by=user,user&" + r, "filter_invalid", "duplicate_key");
    refused(base(db) + "/queries?group_by=host&" + r, "filter_invalid", "unsupported_value");
    refused(
        base(db) + "/queries?group_by=database,user,database,user&" + r,
        "filter_invalid",
        "too_many_keys");
    refused(base(db) + "/query-groups?" + r, "filter_invalid", "required");
    refused(
        base(db) + "/query-groups?group_by=user&per_group=21&" + r, "limit_exceeded", "above_max");
  }

  // --- sample explorer -----------------------------------------------------------------------

  private static SessionSample session(
      String id,
      String user,
      String client,
      SessionState state,
      WaitGroup wait,
      Instant at,
      long statementSeconds,
      String text) {
    return new SessionSample(
        id,
        "shop",
        user,
        "dbm-explore-" + APP,
        client,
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
        List.of());
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SV-446b sample explorer: the samples of two snapshots with their total, elapsed"
          + " percentiles p50 to p99 and max, the facets (counts per wait group, user, client"
          + " as stored, signature with masked text), a top list by count and by max elapsed,"
          + " the series whose counts add up to the total; filters narrow every part; a range"
          + " over 24 h and an unknown wait group are 400")
  void sampleExplorer() throws Exception {
    TargetInfo db = database("samples.dbm-explore.test", DatabaseIdentity.Vendor.POSTGRESQL);
    Instant at1 = now.minusSeconds(200);
    Instant at2 = now.minusSeconds(100);
    String update = "UPDATE accounts SET balance = 0 WHERE owner = '" + SENTINEL + "'";
    String select = "SELECT * FROM orders WHERE id = 7";
    sink.activity(
        db,
        new ActivitySnapshot(
            at1,
            List.of(
                session(
                    "1",
                    "app",
                    "10.20.30.40:5555",
                    SessionState.ACTIVE,
                    WaitGroup.LOCK,
                    at1,
                    30,
                    update),
                session(
                    "2",
                    "batch",
                    "10.9.8.7:6000",
                    SessionState.ACTIVE,
                    WaitGroup.IO,
                    at1,
                    2,
                    select),
                session(
                    "3",
                    "app",
                    "10.20.30.41:5556",
                    SessionState.ACTIVE,
                    WaitGroup.CPU,
                    at1,
                    5,
                    select)),
            false));
    sink.activity(
        db,
        new ActivitySnapshot(
            at2,
            List.of(
                session(
                    "1",
                    "app",
                    "10.20.30.40:5555",
                    SessionState.ACTIVE,
                    WaitGroup.LOCK,
                    at2,
                    130,
                    update),
                session(
                    "4",
                    "batch",
                    "10.9.8.7:6001",
                    SessionState.IDLE_IN_TRANSACTION,
                    null,
                    at2,
                    50,
                    select)),
            false));
    awaitPostgres();
    String r = range(now.minusSeconds(600), now.plusSeconds(60));
    String path = base(db) + "/samples?" + r;
    JsonNode all = await(path, n -> n.path("total").asLong() == 5);
    assertThat(all.path("samples")).hasSize(5);
    assertThat(all.path("samples").get(0).path("ts").asString()).isEqualTo(at2.toString());
    JsonNode elapsed = all.path("elapsed");
    assertThat(elapsed.path("count").asLong()).isEqualTo(5);
    // 2, 5, 30, 50 and 130 seconds.
    assertThat(elapsed.path("p50").asDouble()).isEqualTo(30_000.0);
    assertThat(elapsed.path("p75").asDouble()).isEqualTo(50_000.0);
    assertThat(elapsed.path("p90").asDouble()).isEqualTo(130_000.0);
    assertThat(elapsed.path("p99").asDouble()).isEqualTo(130_000.0);
    assertThat(elapsed.path("max").asDouble()).isEqualTo(130_000.0);
    assertThat(elapsed.path("avg").asDouble()).isEqualTo(43_400.0);

    JsonNode facets = all.path("facets");
    assertThat(counts(facets.path("wait_group")))
        .containsEntry("lock", 2L)
        .containsEntry("io", 1L)
        .containsEntry("cpu", 1L)
        .containsEntry("none", 1L);
    assertThat(counts(facets.path("user"))).containsEntry("app", 3L).containsEntry("batch", 2L);
    assertThat(counts(facets.path("state")))
        .containsEntry("active", 4L)
        .containsEntry("idle_in_transaction", 1L);
    // The client address as the default IP mode stored it (masked).
    assertThat(counts(facets.path("client")))
        .containsEntry("10.20.30.0", 3L)
        .containsEntry("10.9.8.0", 2L);
    JsonNode signatures = facets.path("signature");
    assertThat(signatures).hasSize(2);
    assertThat(signatures.get(0).path("count").asLong()).isEqualTo(3);
    assertThat(signatures.get(0).path("text").asString()).startsWith("SELECT * FROM orders");
    String updateSignature = signatures.get(1).path("value").asString();
    assertThat(signatures.get(1).path("text").asString()).startsWith("UPDATE accounts");

    long series = 0;
    for (JsonNode n : all.path("series").path("counts")) {
      series += n.asLong();
    }
    assertThat(series).isEqualTo(5);
    long lockSeries = 0;
    for (JsonNode n : all.path("series").path("by_wait_group").path("lock")) {
      lockSeries += n.asLong();
    }
    assertThat(lockSeries).isEqualTo(2);
    assertThat(all.path("series").path("buckets").size())
        .isEqualTo(all.path("series").path("counts").size());
    assertThat(all.path("top").isNull()).isTrue();

    // Top lists: by count the wait groups, by max elapsed the signatures.
    JsonNode top = data(path + "&top=wait_group&top_limit=2").path("top");
    assertThat(top.path("dimension").asString()).isEqualTo("wait_group");
    assertThat(top.path("values")).hasSize(2);
    assertThat(top.path("values").get(0).path("value").asString()).isEqualTo("lock");
    assertThat(top.path("values").get(0).path("share").asDouble()).isEqualTo(0.4);
    assertThat(top.path("values").get(0).path("avg_elapsed_ms").asDouble()).isEqualTo(80_000.0);
    JsonNode slow = data(path + "&top=signature&top_by=max_elapsed").path("top");
    assertThat(slow.path("values").get(0).path("value").asString()).isEqualTo(updateSignature);
    assertThat(slow.path("values").get(0).path("max_elapsed_ms").asDouble()).isEqualTo(130_000.0);
    assertThat(slow.path("values").get(0).path("text").asString()).startsWith("UPDATE accounts");

    // Filters: every part follows.
    JsonNode lock = data(path + "&wait_group=lock");
    assertThat(lock.path("total").asLong()).isEqualTo(2);
    assertThat(lock.path("samples")).hasSize(2);
    assertThat(counts(lock.path("facets").path("wait_group"))).containsOnlyKeys("lock");
    assertThat(lock.path("elapsed").path("max").asDouble()).isEqualTo(130_000.0);
    JsonNode batch = data(path + "&user=batch&client=10.9.8.0&state=idle_in_transaction");
    assertThat(batch.path("total").asLong()).isEqualTo(1);
    assertThat(batch.path("samples").get(0).path("session_id").asString()).isEqualTo("4");
    JsonNode bySignature = data(path + "&signature=" + updateSignature);
    assertThat(bySignature.path("total").asLong()).isEqualTo(2);
    JsonNode longest = body(path + "&sort=elapsed&limit=1");
    assertThat(longest.path("data").path("samples").get(0).path("session_id").asString())
        .isEqualTo("1");
    assertThat(longest.path("meta").path("truncated").asBoolean()).isTrue();

    refused(
        base(db) + "/samples?" + range(now.minus(Duration.ofHours(25)), now),
        "range_invalid",
        "too_long");
    refused(path + "&wait_group=disk", "filter_invalid", "unsupported_value");
    refused(path + "&top=host", "filter_invalid", "unsupported_value");
    assertThat(get(base(db) + "/samples?" + r + "&signature=x").status()).isEqualTo(400);
  }

  private static Map<String, Long> counts(JsonNode facet) {
    Map<String, Long> out = new HashMap<>();
    for (JsonNode v : facet) {
      out.put(v.path("value").asString(), v.path("count").asLong());
    }
    return out;
  }

  // --- calling services ----------------------------------------------------------------------

  @Test
  @Order(3)
  @DisplayName(
      "T-SV-447 calling services: a linked application shows its database-side calls per"
          + " second, its transactions per second, error rate and average time of the range"
          + " from the APM statistics and its latest deploy marker in the range; an application"
          + " related only by db_target without transactions or deploys has nulls")
  void callingServices() throws Exception {
    TargetInfo db = database("services.dbm-explore.test", DatabaseIdentity.Vendor.POSTGRESQL);
    entities.relate(EntityDiscovery.serviceId(APP), RelationKind.USES, db.entityId(), "agent");
    entities.relate(
        EntityDiscovery.serviceId(OTHER_APP), RelationKind.USES, db.entityId(), "agent");
    Instant t1 = now.minusSeconds(180);
    String dbText = "SELECT o.id FROM orders o WHERE o.customer_id = $1";
    sink.queryStats(
        db, new QueryStatPoll(t1, null, List.of(stat("pg1", "shop", "app", dbText, 5, 5)), false));
    sink.queryStats(
        db,
        new QueryStatPoll(
            t1.plusSeconds(60), null, List.of(stat("pg1", "shop", "app", null, 365, 365)), false));
    awaitPostgres();
    long sqlId = 0x6161_6161_6161L;
    try (Connection c = env.connect(PgAccount.APP)) {
      try (PreparedStatement ps =
          c.prepareStatement(
              "INSERT INTO argos.dictionary (app_id, kind, hash64, text) VALUES (?, 'sql', ?, ?)")) {
        ps.setInt(1, APP);
        ps.setLong(2, sqlId);
        ps.setString(3, "SELECT o.id FROM orders o WHERE o.customer_id = ?");
        ps.executeUpdate();
      }
      try (PreparedStatement ps =
          c.prepareStatement(
              "INSERT INTO argos.events (id, app_id, env, type, title, version, ts)"
                  + " VALUES (?, ?, 'prod', 'deploy', ?, ?, ?)")) {
        Object[][] deploys = {
          {"release 2.4.0", "2.4.0", now.minus(Duration.ofDays(2))},
          {"release 2.4.1", "2.4.1", now.minusSeconds(900)},
          {"release 2.4.2", "2.4.2", now.plusSeconds(3_600)}
        };
        for (Object[] d : deploys) {
          ps.setObject(1, UUID.randomUUID());
          ps.setInt(2, APP);
          ps.setString(3, (String) d[0]);
          ps.setString(4, (String) d[1]);
          ps.setTimestamp(5, Timestamp.from((Instant) d[2]));
          ps.executeUpdate();
        }
      }
    }
    StringBuilder rows = new StringBuilder();
    for (int i = 0; i < 100; i++) {
      rows.append(APP)
          .append("\tprod\t1\t")
          .append(CH_TS.format(now.minusSeconds(1_200).plusMillis(i * 50L)))
          .append('\t')
          .append(7_000_000 + i)
          .append("\tHTTP\t1\t200\t")
          .append(i % 10 == 0 ? 1 : 0)
          .append('\n');
    }
    env.clickHouse(Account.WRITER)
        .insert(
            "INSERT INTO argos.xlog (app_id, env, instance_id, ts, tx_id, kind, service_id,"
                + " elapsed_ms, error) FORMAT TabSeparated",
            rows.toString(),
            Map.of());
    DbmJobs.Linked linked = server.bean(DbmJobs.class).link();
    assertThat(linked.links()).isGreaterThanOrEqualTo(1);

    String path = base(db) + "/services?" + range(now.minusSeconds(3_600), now.plusSeconds(60));
    JsonNode[] last = new JsonNode[1];
    Awaitility.await()
        .atMost(60, TimeUnit.SECONDS)
        .pollInterval(500, TimeUnit.MILLISECONDS)
        .until(
            () -> {
              last[0] = body(path);
              JsonNode d = last[0].path("data");
              // The statistics rows reach ClickHouse through the DBM writer (1 s blocks) and the
              // xlog rows directly: wait for both before the exact values.
              return d.size() == 2
                  && !d.get(0).path("requests_per_second").isNull()
                  && d.get(0).path("calls").asLong() > 0;
            });
    JsonNode envelope = last[0];
    long seconds = seconds(envelope);
    JsonNode linkedApp = envelope.path("data").get(0);
    assertThat(linkedApp.path("app_id").asInt()).isEqualTo(APP);
    assertThat(linkedApp.path("queries").asInt()).isEqualTo(1);
    assertThat(linkedApp.path("calls").asLong()).isEqualTo(360);
    assertThat(linkedApp.path("calls_per_second").asDouble() * seconds)
        .isCloseTo(360.0, Offset.offset(1e-6));
    assertThat(linkedApp.path("requests_per_second").asDouble() * seconds)
        .isCloseTo(100.0, Offset.offset(1e-6));
    assertThat(linkedApp.path("error_rate").asDouble()).isCloseTo(0.1, Offset.offset(1e-9));
    assertThat(linkedApp.path("avg_latency_ms").asDouble()).isEqualTo(200.0);
    assertThat(linkedApp.path("last_deploy").path("version").asString()).isEqualTo("2.4.1");
    assertThat(linkedApp.path("last_deploy").path("title").asString()).isEqualTo("release 2.4.1");
    assertThat(linkedApp.path("last_deploy").path("ts").asString())
        .isEqualTo(now.minusSeconds(900).toString());
    JsonNode relationOnly = envelope.path("data").get(1);
    assertThat(relationOnly.path("app_id").asInt()).isEqualTo(OTHER_APP);
    assertThat(relationOnly.path("relation_only").asBoolean()).isTrue();
    assertThat(relationOnly.path("requests_per_second").isNull()).isTrue();
    assertThat(relationOnly.path("error_rate").isNull()).isTrue();
    assertThat(relationOnly.path("last_deploy").isNull()).isTrue();
  }

  // --- deadlock graph ------------------------------------------------------------------------

  @Test
  @Order(4)
  @DisplayName(
      "T-SV-448 deadlock graph end to end: a SQL Server xml_deadlock_report through the sink is"
          + " stored masked and the single deadlock carries its wait-for graph (victim, two"
          + " processes with login, application, wait resource, lock mode, isolation and the"
          + " participants' signatures, two key locks with owners and waiters, two edges); the"
          + " list carries none; a MySQL text report has no graph")
  void deadlockGraph() {
    TargetInfo db = database("deadlock.dbm-explore.test", DatabaseIdentity.Vendor.SQLSERVER);
    String id = "xe:" + now.toEpochMilli() + ":graph";
    String s55 = "UPDATE lock_a SET v = v + 1 WHERE id = N'" + SENTINEL + "'";
    String s56 = "UPDATE lock_a SET v = v - 1 WHERE id = 2";
    String xml =
        "<deadlock><victim-list><victimProcess id=\"process1\"/></victim-list><process-list>"
            + "<process id=\"process1\" waitresource=\"KEY: 5:72057594043695104 (8194443284a0)\""
            + " waittime=\"1834\" transactionname=\"user_transaction\" lockMode=\"U\""
            + " spid=\"55\" clientapp=\"order-api\" loginname=\"shop_app\""
            + " isolationlevel=\"read committed (2)\" currentdbname=\"shop\">"
            + "<executionStack><frame procname=\"adhoc\" line=\"1\">"
            + s55
            + "</frame></executionStack><inputbuf>"
            + s55
            + "</inputbuf></process>"
            + "<process id=\"process2\" waitresource=\"KEY: 5:72057594043695104 (61a06abd401c)\""
            + " waittime=\"2001\" transactionname=\"user_transaction\" lockMode=\"U\""
            + " spid=\"56\" clientapp=\"billing-batch\" loginname=\"shop_batch\""
            + " isolationlevel=\"read committed (2)\" currentdbname=\"shop\">"
            + "<inputbuf>"
            + s56
            + "</inputbuf></process></process-list><resource-list>"
            + "<keylock objectname=\"shop.dbo.lock_a\" indexname=\"PK_lock_a\" id=\"lock1\""
            + " mode=\"X\"><owner-list><owner id=\"process2\" mode=\"X\"/></owner-list>"
            + "<waiter-list><waiter id=\"process1\" mode=\"U\" requestType=\"wait\"/>"
            + "</waiter-list></keylock>"
            + "<keylock objectname=\"shop.dbo.lock_a\" indexname=\"PK_lock_a\" id=\"lock2\""
            + " mode=\"X\"><owner-list><owner id=\"process1\" mode=\"X\"/></owner-list>"
            + "<waiter-list><waiter id=\"process2\" mode=\"U\" requestType=\"wait\"/>"
            + "</waiter-list></keylock></resource-list></deadlock>";
    sink.deadlocks(
        db,
        List.of(
            new DeadlockReport(
                now.minusSeconds(90),
                id,
                "55",
                List.of(
                    new DeadlockReport.Participant(
                        "55",
                        true,
                        "shop",
                        "shop_app",
                        "order-api",
                        "KEY: 5:72057594043695104 (8194443284a0)",
                        "U",
                        s55),
                    new DeadlockReport.Participant(
                        "56",
                        false,
                        "shop",
                        "shop_batch",
                        "billing-batch",
                        "KEY: 5:72057594043695104 (61a06abd401c)",
                        "U",
                        s56)),
                xml)));
    String r = range(now.minusSeconds(3_600), now.plusSeconds(60));
    JsonNode list = await(base(db) + "/deadlocks?" + r, n -> n.size() == 1);
    assertThat(list.get(0).path("graph").isNull() || list.get(0).path("graph").isMissingNode())
        .isTrue();
    JsonNode one = data(base(db) + "/deadlocks/" + id);
    JsonNode graph = one.path("graph");
    assertThat(graph.isObject()).as(one.toString()).isTrue();
    assertThat(graph.path("victims").get(0).asString()).isEqualTo("process1");
    assertThat(graph.path("survivors").get(0).asString()).isEqualTo("process2");
    assertThat(graph.path("truncated").asBoolean()).isFalse();
    assertThat(graph.path("processes")).hasSize(2);
    JsonNode p1 = graph.path("processes").get(0);
    assertThat(p1.path("session_id").asString()).isEqualTo("55");
    assertThat(p1.path("victim").asBoolean()).isTrue();
    assertThat(p1.path("login").asString()).isEqualTo("shop_app");
    assertThat(p1.path("application").asString()).isEqualTo("order-api");
    assertThat(p1.path("database").asString()).isEqualTo("shop");
    assertThat(p1.path("lock_mode").asString()).isEqualTo("U");
    assertThat(p1.path("wait_time_ms").asLong()).isEqualTo(1834);
    assertThat(p1.path("isolation_level").asString()).isEqualTo("read committed (2)");
    assertThat(p1.path("signature").asString())
        .isEqualTo(one.path("processes").get(0).path("signature").asString())
        .isNotEmpty();
    assertThat(p1.path("text").asString()).startsWith("UPDATE lock_a SET");
    assertThat(graph.path("resources")).hasSize(2);
    JsonNode lock1 = graph.path("resources").get(0);
    assertThat(lock1.path("type").asString()).isEqualTo("keylock");
    assertThat(lock1.path("object").asString()).isEqualTo("shop.dbo.lock_a");
    assertThat(lock1.path("index").asString()).isEqualTo("PK_lock_a");
    assertThat(lock1.path("owners").get(0).path("process").asString()).isEqualTo("process2");
    assertThat(lock1.path("waiters").get(0).path("process").asString()).isEqualTo("process1");
    assertThat(graph.path("edges")).hasSize(2);
    JsonNode e1 = graph.path("edges").get(0);
    assertThat(e1.path("waiter").asString()).isEqualTo("process1");
    assertThat(e1.path("resource").asString()).isEqualTo("lock1");
    assertThat(e1.path("owner").asString()).isEqualTo("process2");

    // MySQL keeps the InnoDB text report: no graph.
    TargetInfo mysql = database("deadlock-my.dbm-explore.test", DatabaseIdentity.Vendor.MYSQL);
    String myId = "innodb:" + now.toEpochMilli();
    sink.deadlocks(
        mysql,
        List.of(
            new DeadlockReport(
                now.minusSeconds(60),
                myId,
                "2",
                List.of(
                    new DeadlockReport.Participant(
                        "1", false, "shop", "app", null, "RECORD LOCKS", "X", s56),
                    new DeadlockReport.Participant(
                        "2", true, "shop", "app", null, "RECORD LOCKS", "X", s56)),
                "LATEST DETECTED DEADLOCK\n------------------------\n*** (1) TRANSACTION:\n")));
    await(base(mysql) + "/deadlocks?" + r, n -> n.size() == 1);
    JsonNode my = data(base(mysql) + "/deadlocks/" + myId);
    assertThat(my.path("graph").isNull() || my.path("graph").isMissingNode()).isTrue();
  }
}
