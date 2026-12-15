/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.metricstore;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.proto.v1.AckStatus;
import io.argos.proto.v1.MetricKind;
import io.argos.proto.v1.MetricSample;
import io.argos.proto.v1.MetricSeries;
import io.argos.server.auth.Role;
import io.argos.server.cli.AdminCli;
import io.argos.server.config.IntegrationLogs;
import io.argos.server.entity.api.DatabaseIdentity;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityUpsert;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.metricstore.api.MetricSink;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.fakeagent.AgentChannels;
import io.argos.server.testing.fakeagent.AgentClock;
import io.argos.server.testing.fakeagent.AgentTokens;
import io.argos.server.testing.fakeagent.CallResult;
import io.argos.server.testing.fakeagent.FakeAgent;
import io.argos.server.testing.fakeagent.HelloResult;
import io.argos.server.testing.fakeagent.Records;
import io.argos.storage.clickhouse.Account;
import io.argos.storage.clickhouse.ClickHouseHttp;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import tools.jackson.databind.JsonNode;

/**
 * The generic metric store on the real server (ADR-0011 C-290, C-291, C-295 (2); real PostgreSQL
 * and ClickHouse, the real entity catalog): points written through {@link MetricSink} come back
 * through {@code POST /api/v1/metrics/query} from every storage level with the values computed from
 * what was written (T-SV-121, T-SV-122 including the rollup rebuild digest), counters and gauges
 * aggregate as documented (T-SV-123), filters on reserved tags and labels and group-by work
 * (T-SV-124), the read adapter answers the same values as {@code GET /instances/{id}/metrics} for
 * the agents' metrics (T-SV-125), only entities the caller may see count (T-SV-126), the per-query
 * limits answer their own errors (T-SV-127), a capped series is dropped and shown (T-SV-128h), and
 * the picker lists are filtered the same way (T-SV-129).
 */
@Tag("integration")
@Tag("req:C-290")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class MetricStoreIT {

  private static final Duration WAIT = Duration.ofSeconds(60);
  private static final String DEBUG = "X-Argos-Debug-Source";
  private static final String HEAP = "jvm_memory_used_bytes{area=\"heap\"}";
  private static final String NONHEAP = "jvm_memory_used_bytes{area=\"nonheap\"}";
  private static final String GC = "jvm_gc_pause_seconds_total{gc=\"G1 Young Generation\"}";

  private ServerTestEnvironment env;
  private ArgosTestServer server;
  private ApiTestClient admin;
  private ApiTestClient viewer;
  private ApiTestClient listed;
  private final List<FakeAgent> agents = new ArrayList<>();
  private long dbA;
  private long dbB;
  private String dbAInstance;
  private String dbBInstance;
  private Instant hour0;
  private int pointsWritten;
  private String appA;
  private String appB;
  private int instanceA;

  /** One written generic point (for the expected values). */
  private record Written(String series, String name, long entity, Instant ts, double value) {}

  private final List<Written> written = new ArrayList<>();

  @BeforeAll
  void start() throws Exception {
    env = ServerTestEnvironment.start();
    server = ArgosTestServer.start(env);
    TestUsers users = new TestUsers(env);
    admin = login(users.create(Role.ADMIN));
    viewer = login(users.create(Role.VIEWER));
    EntityRegistry registry = server.bean(EntityRegistry.class);
    String keyA = DatabaseIdentity.key(DatabaseIdentity.Vendor.POSTGRESQL, "db-a.test", 5432, null);
    String keyB = DatabaseIdentity.key(DatabaseIdentity.Vendor.MYSQL, "db-b.test", 3306, null);
    dbA =
        registry.upsert(
            new EntityUpsert(EntityKind.DATABASE, keyA, "db-a", "prod", Map.of(), "integration"));
    dbB =
        registry.upsert(
            new EntityUpsert(
                EntityKind.DATABASE, keyB, "db-b", "staging", Map.of(), "integration"));
    dbAInstance = registry.find(dbA).orElseThrow().tags().get("db_instance");
    dbBInstance = registry.find(dbB).orElseThrow().tags().get("db_instance");
    assertThat(dbAInstance).isEqualTo("db-a.test:5432");

    writeGenericPoints(server.bean(MetricSink.class));

    // Two applications with one agent each for the read adapter; a viewer of application B only.
    String suffix = Long.toHexString(System.nanoTime());
    appA = "mstore-a-" + suffix;
    appB = "mstore-b-" + suffix;
    int appIdB;
    try (Connection c = env.connect(PgAccount.APP)) {
      int appIdA = AgentTokens.ensureApp(c, appA, "prod");
      appIdB = AgentTokens.ensureApp(c, appB, "prod");
      agents.add(agent(appA, AgentTokens.issue(c, appIdA).token()));
      agents.add(agent(appB, AgentTokens.issue(c, appIdB).token()));
    }
    TestUsers.TestUser listedUser = users.create(Role.VIEWER);
    sql("UPDATE argos.users SET app_scope = 'listed' WHERE id = ?", listedUser.id());
    sql(
        "INSERT INTO argos.user_app_grants (user_id, kind, app_id) VALUES (?, 'app', ?)",
        listedUser.id(),
        appIdB);
    listed = login(listedUser);
    sendAgentMetrics();
    // The adapter's catalog may have been read before the agents' metrics arrived (the writer
    // refreshes it 30 s after the start, then every 5 minutes): read it again at the next use.
    server.bean(ApmMetricCatalog.class).invalidate();
    instanceA = instanceOf(appA);
    await(
        "instance entities of both applications",
        () ->
            !registry.matching(EntityKind.INSTANCE, Map.of("service", List.of(appA))).isEmpty()
                && !registry
                    .matching(EntityKind.INSTANCE, Map.of("service", List.of(appB)))
                    .isEmpty());
  }

  @AfterAll
  void stop() {
    try {
      for (FakeAgent a : agents) {
        a.close();
      }
    } finally {
      try {
        if (server != null) {
          server.close();
        }
      } finally {
        if (env != null) {
          env.close();
        }
      }
    }
  }

  // --- set-up helpers ----------------------------------------------------------------------

  private ApiTestClient login(TestUsers.TestUser user) {
    ApiTestClient c = server.client();
    ApiResponse r = c.login(user.username(), user.password());
    assertThat(r.status()).as(r.body()).isEqualTo(200);
    return c;
  }

  private void sql(String statement, Object... args) throws Exception {
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps = c.prepareStatement(statement)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      ps.executeUpdate();
    }
  }

  private int instanceOf(String app) throws Exception {
    long deadline = System.nanoTime() + WAIT.toNanos();
    while (System.nanoTime() < deadline) {
      try (Connection c = env.connect(PgAccount.APP);
          PreparedStatement ps =
              c.prepareStatement(
                  "SELECT i.id FROM argos.instances i JOIN argos.apps a ON a.id = i.app_id"
                      + " WHERE a.name = ?")) {
        ps.setString(1, app);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            return rs.getInt(1);
          }
        }
      }
      Thread.sleep(200);
    }
    throw new AssertionError("no instance of " + app);
  }

  private FakeAgent agent(String app, String token) throws Exception {
    FakeAgent a =
        FakeAgent.builder(
                AgentChannels.tls(
                    "localhost", server.collectorPort(), env.collectorCaCertificate()))
            .ownsChannel(true)
            .token(token)
            .appName(app)
            .instanceName(app + "-1:8080")
            .clock(AgentClock.system())
            .callDeadline(Duration.ofSeconds(30))
            .build();
    HelloResult hello = a.connect();
    assertThat(hello.accepted()).as(hello.toString()).isTrue();
    return a;
  }

  private static void await(String what, BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + WAIT.toNanos();
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("timed out waiting for " + what);
      }
      Thread.sleep(250);
    }
  }

  private static double gaugeA(int i) {
    return 10 + (i % 7);
  }

  private static double gaugeA2(int i) {
    return 20 + (i % 5);
  }

  private static double gaugeB(int i) {
    return 5 + (i % 3);
  }

  /**
   * Gauges pg_connections (db A: database shop with a second point per minute 30 s later, database
   * billing; db B: database shop) and the counter pg_xact_commit (db A, +3 per minute) every minute
   * from the start of the hour three hours ago until now.
   */
  private void writeGenericPoints(MetricSink sink) throws Exception {
    Instant now = Instant.now();
    hour0 = now.truncatedTo(ChronoUnit.HOURS).minus(Duration.ofHours(3));
    List<MetricPoint> batch = new ArrayList<>();
    for (int i = 0; ; i++) {
      Instant ts = hour0.plusSeconds(60L * i + 7);
      if (ts.plusSeconds(31).isAfter(now.minusSeconds(5))) {
        break;
      }
      add(batch, dbA, "pg_connections", Map.of("database", "shop"), "gauge", ts, gaugeA(i));
      add(
          batch,
          dbA,
          "pg_connections",
          Map.of("database", "shop"),
          "gauge",
          ts.plusSeconds(30),
          gaugeA(i) + 100);
      add(batch, dbA, "pg_connections", Map.of("database", "billing"), "gauge", ts, gaugeA2(i));
      add(batch, dbB, "pg_connections", Map.of("database", "shop"), "gauge", ts, gaugeB(i));
      add(batch, dbA, "pg_xact_commit", Map.of("database", "shop"), "counter", ts, 3);
    }
    for (int from = 0; from < batch.size(); from += 1_000) {
      MetricSink.WriteResult r =
          sink.write(batch.subList(from, Math.min(batch.size(), from + 1_000)));
      assertThat(r.droppedInvalid() + r.droppedByCap()).as(r.toString()).isZero();
      pointsWritten += r.accepted();
    }
    assertThat(pointsWritten).isEqualTo(batch.size());
    ClickHouseHttp reader = env.clickHouse(Account.MIGRATOR);
    await(
        "metric_point rows",
        () -> reader.scalarLong("SELECT count() FROM argos.metric_point") >= pointsWritten);
    // The dictionary rows follow at the next flush.
    await("metric_series rows", () -> seriesRows() >= 4);
  }

  private long seriesRows() {
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM argos.metric_series");
        ResultSet rs = ps.executeQuery()) {
      rs.next();
      return rs.getLong(1);
    } catch (Exception e) {
      return 0;
    }
  }

  private void add(
      List<MetricPoint> batch,
      long entity,
      String name,
      Map<String, String> labels,
      String kind,
      Instant ts,
      double value) {
    batch.add(
        new MetricPoint(
            entity,
            name,
            labels,
            "counter".equals(kind)
                ? io.argos.server.metricstore.api.MetricKind.COUNTER
                : io.argos.server.metricstore.api.MetricKind.GAUGE,
            "1",
            ts,
            value));
    written.add(new Written(entity + "|" + labels, name, entity, ts, value));
  }

  /** Heap, non-heap and GC samples of both agents on the 5 s grid of the last 12 minutes. */
  private void sendAgentMetrics() throws Exception {
    long now = System.currentTimeMillis();
    long first = Records.grid5s(now - Duration.ofMinutes(12).toMillis());
    List<MetricSeries> series =
        List.of(
            Records.series(0, HEAP, MetricKind.GAUGE),
            Records.series(1, NONHEAP, MetricKind.GAUGE),
            Records.series(2, GC, MetricKind.COUNTER));
    for (int a = 0; a < agents.size(); a++) {
      FakeAgent agent = agents.get(a);
      List<MetricSample> samples = new ArrayList<>();
      double cumulative = 0;
      int i = 0;
      for (long ts = first; ts < now - 5_000; ts += 5_000, i++) {
        double delta = 0.005 * (i % 4);
        cumulative += delta;
        samples.add(Records.sample(0, ts, 300_000_000 + 1_000_000 * a + 37_000 * (i % 11), 0));
        samples.add(Records.sample(1, ts, 50_000_000 + 7_000 * (i % 3), 0));
        samples.add(Records.sample(2, ts, cumulative, delta));
      }
      CallResult r = agent.sendMetrics(agent.batches().metrics(series, samples));
      assertThat(r.ackStatus()).as(r.toString()).isEqualTo(AckStatus.ACK_OK);
    }
    ClickHouseHttp reader = env.clickHouse(Account.MIGRATOR);
    await(
        "agent metric rows",
        () ->
            reader.scalarLong(
                    "SELECT uniqExact(instance_id) FROM argos.metric WHERE name = '"
                        + GC.replace("\"", "\\\"")
                        + "'")
                >= 2);
  }

  // --- query helpers -----------------------------------------------------------------------

  private static Map<String, Object> query(
      String id,
      String name,
      Map<String, List<String>> filters,
      String time,
      String space,
      List<String> groupBy) {
    Map<String, Object> q = new LinkedHashMap<>();
    q.put("id", id);
    q.put("name", name);
    q.put("filters", filters);
    q.put("time_aggregation", time);
    q.put("space_aggregation", space);
    q.put("group_by", groupBy);
    return q;
  }

  private JsonNode run(
      ApiTestClient client,
      Instant from,
      Instant to,
      String step,
      String source,
      List<Map<String, Object>> queries) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("from", from.toString());
    body.put("to", to.toString());
    if (step != null) {
      body.put("step", step);
    }
    body.put("queries", queries);
    Map<String, String> headers = source == null ? Map.of() : Map.of(DEBUG, source);
    ApiResponse r = client.send("POST", "/api/v1/metrics/query", body, headers);
    assertThat(r.status()).as(r.body()).isEqualTo(200);
    return r.json();
  }

  private static JsonNode result(JsonNode response, String id) {
    for (JsonNode r : response.path("data").path("results")) {
      if (r.path("id").asString().equals(id)) {
        return r;
      }
    }
    throw new AssertionError("no result " + id + " in " + response);
  }

  private static List<Double> values(JsonNode series) {
    List<Double> out = new ArrayList<>();
    for (JsonNode v : series.path("values")) {
      out.add(v.isNull() ? null : v.asDouble());
    }
    return out;
  }

  /** The expected per-hour value of the written generic points (time then space aggregation). */
  private List<Double> expected(
      String name,
      Map<String, String> labelFilter,
      Long entityFilter,
      String time,
      String space,
      int hours) {
    List<Double> out = new ArrayList<>();
    for (int h = 0; h < hours; h++) {
      Instant from = hour0.plus(Duration.ofHours(h));
      Instant to = from.plus(Duration.ofHours(1));
      Map<String, List<Written>> bySeries = new TreeMap<>();
      for (Written w : written) {
        if (!w.name().equals(name)
            || w.ts().isBefore(from)
            || !w.ts().isBefore(to)
            || (entityFilter != null && w.entity() != entityFilter)
            || !labelFilter.entrySet().stream()
                .allMatch(e -> w.series().contains(e.getKey() + "=" + e.getValue()))) {
          continue;
        }
        bySeries.computeIfAbsent(w.series(), k -> new ArrayList<>()).add(w);
      }
      List<Double> perSeries = new ArrayList<>();
      for (List<Written> points : bySeries.values()) {
        double v =
            switch (time) {
              case "sum" -> points.stream().mapToDouble(Written::value).sum();
              case "max" -> points.stream().mapToDouble(Written::value).max().orElseThrow();
              case "min" -> points.stream().mapToDouble(Written::value).min().orElseThrow();
              case "last" ->
                  points.stream()
                      .max(java.util.Comparator.comparing(Written::ts))
                      .orElseThrow()
                      .value();
              default -> points.stream().mapToDouble(Written::value).average().orElseThrow();
            };
        perSeries.add(v);
      }
      if (perSeries.isEmpty()) {
        out.add(null);
        continue;
      }
      double v =
          switch (space) {
            case "sum" -> perSeries.stream().mapToDouble(Double::doubleValue).sum();
            case "max" -> perSeries.stream().mapToDouble(Double::doubleValue).max().orElseThrow();
            case "min" -> perSeries.stream().mapToDouble(Double::doubleValue).min().orElseThrow();
            case "count" -> perSeries.size();
            default -> perSeries.stream().mapToDouble(Double::doubleValue).average().orElseThrow();
          };
      out.add(Math.round(v * 1e6) / 1e6);
    }
    return out;
  }

  private static void assertValues(List<Double> actual, List<Double> expected, String what) {
    assertThat(actual).as(what).hasSameSizeAs(expected);
    for (int i = 0; i < expected.size(); i++) {
      if (expected.get(i) == null) {
        assertThat(actual.get(i)).as(what + " [" + i + "]").isNull();
      } else {
        assertThat(actual.get(i))
            .as(what + " [" + i + "]")
            .isCloseTo(expected.get(i), org.assertj.core.data.Offset.offset(1e-6));
      }
    }
  }

  // --- tests -------------------------------------------------------------------------------

  @Test
  @Order(1)
  @Tag("req:D-14")
  @DisplayName(
      "T-SV-121 T-SV-122 T-SV-123 write -> query: two complete hours read from raw, 1m and 1h"
          + " (forced) equal the values computed from the written points, for avg/avg, max/sum,"
          + " last/max, min/count and the counter sum; counters refuse max")
  void roundTripEveryLevel() {
    assertRoundTrip();
  }

  /** The round trip of T-SV-121 to T-SV-123 (also after the rebuild of T-SV-122). */
  private void assertRoundTrip() {
    Instant from = hour0;
    Instant to = hour0.plus(Duration.ofHours(2));
    for (String source : List.of("raw", "1m", "1h")) {
      JsonNode response =
          run(
              admin,
              from,
              to,
              "1h",
              source,
              List.of(
                  query("avg", "pg_connections", Map.of(), "avg", "avg", List.of()),
                  query("maxsum", "pg_connections", Map.of(), "max", "sum", List.of()),
                  query("last", "pg_connections", Map.of(), "last", "max", List.of()),
                  query("mincount", "pg_connections", Map.of(), "min", "count", List.of()),
                  query("commits", "pg_xact_commit", Map.of(), "sum", "sum", List.of()),
                  query("bad", "pg_xact_commit", Map.of(), "max", "sum", List.of())));
      assertThat(response.path("meta").path("source").asString()).isEqualTo(source);
      for (String[] c :
          new String[][] {
            {"avg", "pg_connections", "avg", "avg"},
            {"maxsum", "pg_connections", "max", "sum"},
            {"last", "pg_connections", "last", "max"},
            {"mincount", "pg_connections", "min", "count"},
            {"commits", "pg_xact_commit", "sum", "sum"}
          }) {
        JsonNode r = result(response, c[0]);
        assertThat(r.path("error").isNull()).as(r.toString()).isTrue();
        assertThat(r.path("timestamps")).hasSize(2);
        assertThat(r.path("source").asString()).isEqualTo(source);
        assertThat(r.path("series")).hasSize(1);
        assertValues(
            values(r.path("series").get(0)),
            expected(c[1], Map.of(), null, c[2], c[3], 2),
            source + " " + c[0]);
      }
      assertThat(result(response, "commits").path("kind").asString()).isEqualTo("counter");
      assertThat(result(response, "avg").path("kind").asString()).isEqualTo("gauge");
      // 60 increases of 3 per complete hour.
      assertThat(values(result(response, "commits").path("series").get(0)))
          .containsExactly(180.0, 180.0);
      JsonNode bad = result(response, "bad").path("error");
      assertThat(bad.path("reason").asString()).isEqualTo("gauge_only");
      assertThat(bad.path("field").asString()).isEqualTo("queries[5].time_aggregation");
    }
  }

  @Test
  @Order(2)
  @Tag("req:D-14")
  @DisplayName(
      "T-SV-122 argos-admin rollup rebuild of metric_point_1m (and its 1h cascade) for today: the"
          + " digests before and after are identical, the queries answer the same values")
  void rebuildKeepsDigests() {
    Map<String, Object> properties = new LinkedHashMap<>(env.springProperties());
    properties.put("argos.web.public-url", "http://127.0.0.1:8080");
    String today = LocalDate.now(ZoneOffset.UTC).toString();
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    int code =
        AdminCli.run(
            new String[] {
              "rollup", "rebuild", "--date", today, "--table", "metric_point_1m", "--json"
            },
            properties,
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8));
    IntegrationLogs.restoreServerLogging();
    assertThat(code).as(err.toString(StandardCharsets.UTF_8)).isZero();
    JsonNode root =
        tools.jackson.databind.json.JsonMapper.builder()
            .build()
            .readTree(out.toString(StandardCharsets.UTF_8));
    List<String> tables = new ArrayList<>();
    for (JsonNode t : root.path("tables")) {
      tables.add(t.path("table").asString());
      assertThat(t.path("identical").asBoolean()).as(t.toString()).isTrue();
      assertThat(t.path("before").path("keys").asLong()).as(t.toString()).isPositive();
      assertThat(t.path("excluded_columns")).as("the argMax state is in the digest").isEmpty();
    }
    assertThat(tables).containsExactly("metric_point_1m", "metric_point_1h");
    assertRoundTrip();
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SV-124 filters on a reserved tag (db_vendor) and a label (database), group-by a reserved"
          + " tag and a label, ranking by the last value")
  void filtersAndGroups() {
    Instant from = hour0;
    Instant to = hour0.plus(Duration.ofHours(2));
    JsonNode response =
        run(
            admin,
            from,
            to,
            "1h",
            null,
            List.of(
                query(
                    "vendor",
                    "pg_connections",
                    Map.of("db_vendor", List.of("mysql")),
                    "avg",
                    "avg",
                    List.of()),
                query(
                    "label",
                    "pg_connections",
                    Map.of("database", List.of("billing")),
                    "avg",
                    "avg",
                    List.of()),
                query(
                    "byinstance", "pg_connections", Map.of(), "avg", "sum", List.of("db_instance")),
                query(
                    "bydb",
                    "pg_connections",
                    Map.of("db_instance", List.of(dbAInstance)),
                    "max",
                    "max",
                    List.of("database")),
                query(
                    "none",
                    "pg_connections",
                    Map.of("database", List.of("nope")),
                    "avg",
                    "avg",
                    List.of())));
    assertValues(
        values(result(response, "vendor").path("series").get(0)),
        expected("pg_connections", Map.of(), dbB, "avg", "avg", 2),
        "db_vendor = mysql is db B");
    assertValues(
        values(result(response, "label").path("series").get(0)),
        expected("pg_connections", Map.of("database", "billing"), null, "avg", "avg", 2),
        "database = billing");
    JsonNode groups = result(response, "byinstance").path("series");
    assertThat(groups).hasSize(2);
    // db A (shop with the +100 half-minute points and billing) ranks first by its last value.
    assertThat(groups.get(0).path("group").path("db_instance").asString()).isEqualTo(dbAInstance);
    assertThat(groups.get(1).path("group").path("db_instance").asString()).isEqualTo(dbBInstance);
    assertValues(
        values(groups.get(0)), expected("pg_connections", Map.of(), dbA, "avg", "sum", 2), "db A");
    assertValues(
        values(groups.get(1)), expected("pg_connections", Map.of(), dbB, "avg", "sum", 2), "db B");
    JsonNode byDb = result(response, "bydb").path("series");
    assertThat(byDb).hasSize(2);
    assertThat(byDb.get(0).path("group").path("database").asString()).isEqualTo("shop");
    assertThat(byDb.get(1).path("group").path("database").asString()).isEqualTo("billing");
    assertThat(result(response, "byinstance").path("series_read").asInt()).isEqualTo(3);
    assertThat(result(response, "none").path("series")).isEmpty();
    assertThat(result(response, "none").path("kind").asString()).isEqualTo("gauge");
  }

  @Test
  @Order(4)
  @DisplayName(
      "T-SV-125 the read adapter: an agent's heap gauge and GC counter through POST"
          + " /metrics/query equal GET /instances/{id}/metrics for the same instance, range and"
          + " step, read from raw, 1m and 1h (forced)")
  void adapterEqualsInstanceMetrics() {
    Instant now = Instant.now();
    Instant from = now.truncatedTo(ChronoUnit.MINUTES).minus(Duration.ofMinutes(12));
    Instant to = now.truncatedTo(ChronoUnit.MINUTES).plus(Duration.ofMinutes(1));
    for (String[] level : new String[][] {{"raw", "1m"}, {"1m", "1m"}, {"1h", "1h"}}) {
      Instant f = level[0].equals("1h") ? from.truncatedTo(ChronoUnit.HOURS) : from;
      Instant t = level[0].equals("1h") ? f.plus(Duration.ofHours(1)) : to;
      if (level[0].equals("1h") && t.isBefore(now)) {
        t = now.truncatedTo(ChronoUnit.HOURS).plus(Duration.ofHours(1));
        f = t.minus(Duration.ofHours(2));
      }
      String path =
          "/api/v1/instances/"
              + instanceA
              + "/metrics?names="
              + java.net.URLEncoder.encode(HEAP, StandardCharsets.UTF_8)
              + "&names="
              + java.net.URLEncoder.encode(GC, StandardCharsets.UTF_8)
              + "&from="
              + f
              + "&to="
              + t
              + "&step="
              + level[1];
      ApiResponse old = admin.send("GET", path, null, Map.of(DEBUG, level[0]));
      assertThat(old.status()).as(old.body()).isEqualTo(200);
      JsonNode oldSeries = old.json().path("data").path("series");
      JsonNode response =
          run(
              admin,
              f,
              t,
              level[1],
              level[0],
              List.of(
                  query(
                      "heap",
                      "jvm_memory_used_bytes",
                      Map.of("service", List.of(appA), "area", List.of("heap")),
                      "avg",
                      "avg",
                      List.of()),
                  query(
                      "gc",
                      "jvm_gc_pause_seconds_total",
                      Map.of("service", List.of(appA)),
                      "sum",
                      "sum",
                      List.of())));
      JsonNode heap = result(response, "heap");
      JsonNode gc = result(response, "gc");
      assertThat(heap.path("kind").asString()).isEqualTo("gauge");
      assertThat(gc.path("kind").asString()).isEqualTo("counter");
      assertThat(heap.path("timestamps").toString())
          .isEqualTo(old.json().path("data").path("ts").toString());
      assertThat(values(heap.path("series").get(0)))
          .as(level[0] + " heap")
          .isEqualTo(valuesOf(oldSeries.get(0).path("value")));
      assertThat(values(gc.path("series").get(0)))
          .as(level[0] + " gc")
          .isEqualTo(valuesOf(oldSeries.get(1).path("value")));
      assertThat(values(heap.path("series").get(0))).anyMatch(v -> v != null);
    }
  }

  private static List<Double> valuesOf(JsonNode array) {
    List<Double> out = new ArrayList<>();
    for (JsonNode v : array) {
      out.add(v.isNull() ? null : v.asDouble());
    }
    return out;
  }

  @Test
  @Order(5)
  @Tag("req:C-289")
  @DisplayName(
      "T-SV-126 T-SV-129 visibility: a viewer of application B sees only B's instance series"
          + " (query groups, names, tag values) and no database that none of its services uses;"
          + " administrators and the all-applications scope see every series")
  void visibility() {
    Instant now = Instant.now();
    Instant from = now.minus(Duration.ofMinutes(15));
    List<Map<String, Object>> q =
        List.of(
            query(
                "heap",
                "jvm_memory_used_bytes",
                Map.of("area", List.of("heap")),
                "avg",
                "avg",
                List.of("service")),
            query("pg", "pg_connections", Map.of(), "avg", "avg", List.of()));
    JsonNode asAdmin = run(admin, from, now, null, null, q);
    assertThat(result(asAdmin, "heap").path("series")).hasSize(2);
    assertThat(result(asAdmin, "pg").path("series")).hasSize(1);
    JsonNode asListed = run(listed, from, now, null, null, q);
    JsonNode heap = result(asListed, "heap").path("series");
    assertThat(heap).hasSize(1);
    assertThat(heap.get(0).path("group").path("service").asString()).isEqualTo(appB);
    assertThat(result(asListed, "pg").path("series")).isEmpty();
    JsonNode asViewer = run(viewer, from, now, null, null, q);
    assertThat(result(asViewer, "heap").path("series")).hasSize(2);
    // An "all" application scope sees every entity (ENTITY lane, C-289); a listed one sees a
    // database only through a service that uses it or a team it is assigned to.
    assertThat(result(asViewer, "pg").path("series")).hasSize(1);

    // Pickers.
    Map<String, Long> adminNames = names(admin);
    assertThat(adminNames)
        .containsKeys("pg_connections", "pg_xact_commit", "jvm_memory_used_bytes");
    assertThat(adminNames.get("pg_connections")).isEqualTo(3);
    Map<String, Long> listedNames = names(listed);
    assertThat(listedNames).doesNotContainKey("pg_connections");
    assertThat(listedNames.get("jvm_memory_used_bytes")).as("B's heap and non-heap").isEqualTo(2);
    assertThat(tagValues(listed, "jvm_memory_used_bytes", "service")).containsExactly(appB);
    assertThat(tagValues(admin, "jvm_memory_used_bytes", "service"))
        .containsExactlyInAnyOrder(appA, appB);
    assertThat(tagValues(admin, "pg_connections", "database")).containsExactly("billing", "shop");
    assertThat(tagValues(admin, "pg_connections", "db_vendor"))
        .containsExactly("mysql", "postgresql");
    ApiResponse keys = admin.get("/api/v1/metrics/tag-keys?name=pg_connections");
    assertThat(keys.status()).as(keys.body()).isEqualTo(200);
    List<String> keyNames = new ArrayList<>();
    for (JsonNode k : keys.json().path("data")) {
      keyNames.add(k.path("key").asString() + (k.path("reserved").asBoolean() ? "*" : ""));
    }
    assertThat(keyNames).contains("db_instance*", "db_vendor*", "env*", "database");
    ApiResponse none = listed.get("/api/v1/metrics/tag-keys?name=pg_connections");
    assertThat(none.json().path("data")).isEmpty();
  }

  private Map<String, Long> names(ApiTestClient client) {
    ApiResponse r = client.get("/api/v1/metrics/names?limit=1000");
    assertThat(r.status()).as(r.body()).isEqualTo(200);
    Map<String, Long> out = new HashMap<>();
    for (JsonNode n : r.json().path("data")) {
      out.put(n.path("name").asString(), n.path("series_count").asLong());
    }
    return out;
  }

  private List<String> tagValues(ApiTestClient client, String name, String key) {
    ApiResponse r = client.get("/api/v1/metrics/tag-values?name=" + name + "&key=" + key);
    assertThat(r.status()).as(r.body()).isEqualTo(200);
    List<String> out = new ArrayList<>();
    r.json().path("data").forEach(v -> out.add(v.asString()));
    return out;
  }

  @Test
  @Order(6)
  @DisplayName(
      "T-SV-127 request limits: more than 10 queries, an invalid range or step are 400 for the"
          + " request; an invalid name or filter is the error of that query only; a viewer may"
          + " query, an anonymous caller may not")
  void limits() {
    Instant now = Instant.now();
    Instant from = now.minus(Duration.ofHours(1));
    List<Map<String, Object>> eleven = new ArrayList<>();
    for (int i = 0; i < 11; i++) {
      eleven.add(query("q" + i, "pg_connections", Map.of(), "avg", "avg", List.of()));
    }
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("from", from.toString());
    body.put("to", now.toString());
    body.put("queries", eleven);
    ApiResponse tooMany = admin.post("/api/v1/metrics/query", body);
    assertThat(tooMany.status()).isEqualTo(400);
    assertThat(tooMany.json().path("error").path("code").asString()).isEqualTo("limit_exceeded");
    body.put("queries", List.of(query("a", "pg_connections", Map.of(), "avg", "avg", List.of())));
    body.put("step", "7s");
    ApiResponse badStep = admin.post("/api/v1/metrics/query", body);
    assertThat(badStep.status()).as(badStep.body()).isEqualTo(400);
    body.remove("step");
    body.put("to", from.toString());
    assertThat(admin.post("/api/v1/metrics/query", body).status()).isEqualTo(400);
    JsonNode mixed =
        run(
            viewer,
            from,
            now,
            null,
            null,
            List.of(
                query("ok", "pg_connections", Map.of(), "avg", "avg", List.of()),
                query("badname", "Bad Name", Map.of(), "avg", "avg", List.of()),
                query(
                    "badkey",
                    "pg_connections",
                    Map.of("Bad", List.of("x")),
                    "avg",
                    "avg",
                    List.of())));
    assertThat(result(mixed, "ok").path("error").isNull()).isTrue();
    assertThat(result(mixed, "badname").path("error").path("field").asString())
        .isEqualTo("queries[1].name");
    assertThat(result(mixed, "badkey").path("error").path("reason").asString())
        .isEqualTo("invalid_key");
    ApiResponse anonymous = server.client().post("/api/v1/metrics/query", body);
    assertThat(anonymous.status()).isIn(401, 403);
  }

  @Test
  @Order(7)
  @DisplayName(
      "T-SV-128h a new series beyond 2,000 per entity is dropped and counted, and the query and"
          + " the name list show the drops")
  void capIsVisible() throws Exception {
    MetricSink sink = server.bean(MetricSink.class);
    EntityRegistry registry = server.bean(EntityRegistry.class);
    long db =
        registry.upsert(
            new EntityUpsert(
                EntityKind.DATABASE,
                DatabaseIdentity.key(DatabaseIdentity.Vendor.SQLSERVER, "db-c.test", 1433, null),
                "db-c",
                "prod",
                Map.of(),
                "integration"));
    Instant ts = Instant.now().minusSeconds(30);
    List<MetricPoint> batch = new ArrayList<>();
    for (int i = 0; i < MetricStoreLimits.MAX_SERIES_PER_ENTITY + 3; i++) {
      batch.add(
          new MetricPoint(
              db,
              "mssql_table_rows",
              Map.of("table", "t" + i),
              io.argos.server.metricstore.api.MetricKind.GAUGE,
              "1",
              ts,
              i));
    }
    MetricSink.WriteResult r = sink.write(batch);
    assertThat(r.accepted()).isEqualTo(MetricStoreLimits.MAX_SERIES_PER_ENTITY);
    assertThat(r.droppedByCap()).isEqualTo(3);
    // The dictionary rows of the new series follow at the writer's next flush.
    await(
        "mssql_table_rows in the name list",
        () ->
            admin
                    .get("/api/v1/metrics/names?prefix=mssql_")
                    .json()
                    .path("data")
                    .path(0)
                    .path("series_count")
                    .asLong()
                == MetricStoreLimits.MAX_SERIES_PER_ENTITY);
    JsonNode response =
        run(
            admin,
            Instant.now().minus(Duration.ofMinutes(10)),
            Instant.now(),
            null,
            null,
            List.of(query("rows", "mssql_table_rows", Map.of(), "avg", "count", List.of())));
    JsonNode warnings = result(response, "rows").path("warnings");
    assertThat(result(response, "rows").path("series").get(0).path("values"))
        .anyMatch(v -> v.asDouble() == MetricStoreLimits.MAX_SERIES_PER_ENTITY);
    assertThat(warnings).hasSize(1);
    assertThat(warnings.get(0).path("reason").asString()).isEqualTo("cap_entity");
    assertThat(warnings.get(0).path("points").asLong()).isEqualTo(3);
    ApiResponse names = admin.get("/api/v1/metrics/names?prefix=mssql_");
    assertThat(names.json().path("data").get(0).path("dropped_points_24h").asLong()).isEqualTo(3);
    assertThat(names.json().path("data").get(0).path("series_count").asLong())
        .isEqualTo(MetricStoreLimits.MAX_SERIES_PER_ENTITY);
    io.micrometer.core.instrument.MeterRegistry meters =
        server.bean(io.micrometer.core.instrument.MeterRegistry.class);
    assertThat(meters.counter("argos.metricstore.dropped", "reason", "cap_entity").count())
        .isEqualTo(3);
  }

  @Test
  @Order(8)
  @Tag("req:C-345")
  @DisplayName(
      "T-SV-850 the automatic step follows the collection interval (ADR-0011 C-345 (2)): host"
          + " points every 15 s and check points every 30 s over the last 5 minutes come back with"
          + " 30 s buckets and no empty bucket (a 10 s step left every third bucket empty: a dashed"
          + " line); an explicit 10 s step is kept and shows the empty buckets")
  void stepFollowsCollectionInterval() throws Exception {
    MetricSink sink = server.bean(MetricSink.class);
    long host =
        server
            .bean(EntityRegistry.class)
            .upsert(
                new EntityUpsert(
                    EntityKind.HOST, "c345-host", "c345-host", "prod", Map.of(), "integration"));
    Instant to = Instant.ofEpochSecond(Math.floorDiv(Instant.now().getEpochSecond(), 30) * 30);
    Instant from = to.minus(Duration.ofMinutes(5));
    List<MetricPoint> batch = new ArrayList<>();
    for (int k = 1; k <= 40; k++) {
      batch.add(
          new MetricPoint(
              host,
              "host_memory_utilization",
              Map.of(),
              io.argos.server.metricstore.api.MetricKind.GAUGE,
              "percent",
              to.minusSeconds(15L * k),
              30 + (k % 3)));
    }
    for (int k = 1; k <= 20; k++) {
      batch.add(
          new MetricPoint(
              host,
              "host_http_check_up",
              Map.of("check", "web"),
              io.argos.server.metricstore.api.MetricKind.GAUGE,
              "1",
              to.minusSeconds(30L * k),
              1));
    }
    MetricSink.WriteResult w = sink.write(batch);
    assertThat(w.accepted()).as(w.toString()).isEqualTo(batch.size());
    List<Map<String, Object>> queries =
        List.of(
            query("mem", "host_memory_utilization", Map.of(), "avg", "avg", List.of()),
            query("check", "host_http_check_up", Map.of(), "last", "min", List.of()));
    await(
        "the points of c345-host",
        () -> {
          JsonNode r = run(admin, from, to, null, null, queries);
          return result(r, "mem").path("series").size() == 1
              && result(r, "check").path("series").size() == 1
              && !values(result(r, "mem").path("series").get(0)).contains(null)
              && !values(result(r, "check").path("series").get(0)).contains(null);
        });
    JsonNode auto = run(admin, from, to, null, null, queries);
    for (String id : List.of("mem", "check")) {
      JsonNode r = result(auto, id);
      assertThat(r.path("step_seconds").asLong()).as(id).isEqualTo(30);
      assertThat(r.path("timestamps")).as(id).hasSize(10);
      assertThat(values(r.path("series").get(0))).as(id + ": no empty bucket").doesNotContainNull();
    }
    assertThat(values(result(auto, "mem").path("series").get(0)))
        .as("two points per bucket, averaged")
        .allMatch(v -> v >= 30 && v <= 32);

    JsonNode fine = run(admin, from, to, "10s", null, queries);
    JsonNode mem = result(fine, "mem");
    assertThat(mem.path("step_seconds").asLong()).isEqualTo(10);
    assertThat(values(mem.path("series").get(0)))
        .as("10 s buckets over 15 s points: every third is empty")
        .hasSize(30)
        .containsNull();
  }
}
