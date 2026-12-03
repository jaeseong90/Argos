/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import io.argos.server.api.transactions.TxApiFixture;
import io.argos.server.auth.Role;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.querydata.Anchors;
import io.argos.server.testing.querydata.HandMadeRows;
import io.argos.server.testing.querydata.HandMadeRows.XlogRow;
import io.argos.server.testing.querydata.QueryTestData;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * {@code GET /api/v1/apps/{appId}/map} and {@code GET /api/v1/map} (14 §4.8 map, 15 §9.15, F-U11;
 * T-API-016b..d) on real ClickHouse and PostgreSQL: hand-made applications 990..996 in their own
 * environments, so that the shared generator data never enters these maps.
 *
 * <pre>
 *   env map-it:        front(990) --trace, span id--> order(991) --trace, caller_app_id--> pay(992)
 *                      front --host http://map-pay-1:8080 (instance name)--> pay   (client)
 *                      batch(994) --host http://map-order:7070 (app name)--> order (client)
 *                      order --> postgresql://db-x (DB X), order --> https://psp.example (external)
 *                      front --> mysql://db-y (DB Y); idle(993) without traffic
 *   env map-it-other:  elsewhere(995) --host http://map-order-1:8080--> external (order is not in env)
 *   env map-it-many:   many(996) --> 205 databases (the 200-node cap)
 * </pre>
 */
@Tag("integration")
@Tag("req:F-U11")
@Tag("req:DSN-14-06")
class MapIT {

  private static final String ENV = "map-it";
  private static final String ENV_OTHER = "map-it-other";
  private static final String ENV_MANY = "map-it-many";

  private static final int FRONT = 990;
  private static final int ORDER = 991;
  private static final int PAY = 992;
  private static final int IDLE = 993;
  private static final int BATCH = 994;
  private static final int ELSEWHERE = 995;
  private static final int MANY = 996;

  private static final long DB_X = 0xF990_0000_0000_0001L; // above 2^63: an unsigned key
  private static final long DB_Y = 0x7990_0000_0000_0002L;
  private static final long HOST_PAY = 0x7990_0000_0000_0011L;
  private static final long HOST_PSP = 0xF990_0000_0000_0012L;
  private static final long HOST_ORDER_NAME = 0x7990_0000_0000_0013L;
  private static final long HOST_ORDER_INSTANCE = 0x7990_0000_0000_0014L;
  private static final long MANY_DB_BASE = 0x7996_0000_0000_0000L;
  private static final int MANY_DBS = 205;

  private static final DateTimeFormatter CH_S =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT).withZone(ZoneOffset.UTC);
  private static final SecureRandom RANDOM = new SecureRandom();

  private static ApiTestClient viewer;
  private static Instant base;

  @BeforeAll
  static void seed() throws Exception {
    TxApiFixture.shared();
    ServerTestEnvironment env = TxApiFixture.env();
    HandMadeRows rows = QueryTestData.rows();
    viewer = TxApiFixture.client(Role.VIEWER);
    base = Anchors.thisMinute();

    app(env, FRONT, "map-front", ENV, 9900);
    app(env, ORDER, "map-order", ENV, 9910);
    app(env, PAY, "map-pay", ENV, 9920);
    app(env, IDLE, "map-idle", ENV, 9930);
    app(env, BATCH, "map-batch", ENV, 9940);
    app(env, ELSEWHERE, "map-elsewhere", ENV_OTHER, 9950);
    app(env, MANY, "map-many", ENV_MANY, 9960);
    TxApiFixture.dictionary(FRONT, "host", Map.of(HOST_PAY, "http://map-pay-1:8080"));
    TxApiFixture.dictionary(FRONT, "db_target", Map.of(DB_Y, "mysql://db-y:3306/front"));
    TxApiFixture.dictionary(ORDER, "host", Map.of(HOST_PSP, "https://psp.example:443"));
    TxApiFixture.dictionary(ORDER, "db_target", Map.of(DB_X, "postgresql://db-x:5432/orders"));
    TxApiFixture.dictionary(BATCH, "host", Map.of(HOST_ORDER_NAME, "http://map-order:7070"));
    TxApiFixture.dictionary(
        ELSEWHERE, "host", Map.of(HOST_ORDER_INSTANCE, "http://map-order-1:8080"));

    // Transactions 15 to 5 minutes ago.
    Instant t0 = base.minus(Duration.ofMinutes(15));
    List<XlogRow> tx = new ArrayList<>();
    List<XlogRow> fronts = new ArrayList<>();
    for (int i = 0; i < 20; i++) {
      // front -> order: the default configuration (no Argos tracestate entry, caller_app_id 0),
      // the callee's incoming parent span id is the caller's own span id.
      Instant at = t0.plusSeconds(i * 25L);
      String trace = trace();
      long span = RANDOM.nextLong() | 1;
      XlogRow front =
          XlogRow.at(FRONT, 9900, at)
              .set("env", ENV)
              .traceIdHex(trace)
              .set("span_id", Long.toUnsignedString(span))
              .elapsedMs(300);
      fronts.add(front);
      tx.add(front);
      tx.add(
          XlogRow.at(ORDER, 9910, at.plusMillis(20))
              .set("env", ENV)
              .traceIdHex(trace)
              .set("span_id", Long.toUnsignedString(RANDOM.nextLong() | 1))
              .set("parent_span_id", Long.toUnsignedString(span))
              .set("incoming_trace", 1)
              .elapsedMs(100)
              .error(i < 2));
    }
    // An order transaction naming a front span id of another trace: not a child of it.
    tx.add(
        XlogRow.at(ORDER, 9910, t0.plusSeconds(3))
            .set("env", ENV)
            .traceIdHex(trace())
            .set("parent_span_id", fronts.get(0).columns().get("span_id"))
            .set("incoming_trace", 1)
            .elapsedMs(100));
    for (int i = 0; i < 10; i++) {
      // order -> pay: the Argos tracestate entry names the caller application.
      tx.add(
          XlogRow.at(PAY, 9920, t0.plusSeconds(30 + i * 40L))
              .set("env", ENV)
              .traceIdHex(trace())
              .set("parent_span_id", Long.toUnsignedString(RANDOM.nextLong() | 1))
              .set("incoming_trace", 1)
              .set("caller_app_id", ORDER)
              .elapsedMs(50));
    }
    // A pay transaction whose caller was never collected (no caller_app_id, unknown span).
    tx.add(
        XlogRow.at(PAY, 9920, t0.plusSeconds(7))
            .set("env", ENV)
            .traceIdHex(trace())
            .set("parent_span_id", Long.toUnsignedString(RANDOM.nextLong() | 1))
            .set("incoming_trace", 1)
            .elapsedMs(50));
    for (int i = 0; i < 5; i++) {
      tx.add(XlogRow.at(BATCH, 9940, t0.plusSeconds(11 + i * 60L)).set("env", ENV).elapsedMs(10));
    }
    rows.xlog(tx);

    // Statistics windows from 15 minutes ago.
    List<Map<String, Object>> sql = new ArrayList<>();
    for (int i = 0; i < 10; i++) {
      sql.add(sqlStat(ORDER, 9910, ENV, t0.plusSeconds(i * 10L), DB_X, 30, i < 3 ? 1 : 0, 150));
    }
    for (int i = 0; i < 2; i++) {
      sql.add(sqlStat(FRONT, 9900, ENV, t0.plusSeconds(i * 10L), DB_Y, 50, 0, 100));
    }
    for (int i = 0; i < MANY_DBS; i++) {
      sql.add(sqlStat(MANY, 9960, ENV_MANY, t0, MANY_DB_BASE + i, i + 1, 0, i + 1));
    }
    rows.insert("sql_stat_raw", sql);
    List<Map<String, Object>> ext = new ArrayList<>();
    // front -> pay through its instance name: 12 calls, 1 timeout, 240 ms.
    ext.add(extStat(FRONT, 9900, ENV, t0, HOST_PAY, 6, 0, 1, 120, 30));
    ext.add(extStat(FRONT, 9900, ENV, t0.plusSeconds(10), HOST_PAY, 6, 0, 0, 120, 30));
    // batch -> order through the application name in the same environment.
    ext.add(extStat(BATCH, 9940, ENV, t0, HOST_ORDER_NAME, 8, 0, 0, 80, 20));
    // order -> the payment provider: 40 calls, 2 errors, 4 timeouts.
    for (int i = 0; i < 4; i++) {
      ext.add(
          extStat(
              ORDER, 9910, ENV, t0.plusSeconds(i * 10L), HOST_PSP, 10, i < 2 ? 1 : 0, 1, 400, 90));
    }
    // elsewhere -> order's instance name, but order is not in its environment.
    ext.add(extStat(ELSEWHERE, 9950, ENV_OTHER, t0, HOST_ORDER_INSTANCE, 3, 0, 0, 30, 10));
    rows.insert("ext_stat_raw", ext);
  }

  private static String trace() {
    byte[] b = new byte[16];
    RANDOM.nextBytes(b);
    return HexFormat.of().formatHex(b);
  }

  private static Map<String, Object> sqlStat(
      int app, int instance, String env, Instant ts, long db, long count, long errors, long sumMs) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("app_id", app);
    m.put("env", env);
    m.put("instance_id", instance);
    m.put("ts", CH_S.format(ts));
    m.put("kind", "HTTP");
    m.put("sql_id", Long.toUnsignedString(0x7A00_0000_0000_0001L));
    m.put("db_id", Long.toUnsignedString(db));
    m.put("count", count);
    m.put("error_count", errors);
    m.put("sum_ms", sumMs);
    m.put("sum_exec_ms", sumMs);
    m.put("sum_fetch_ms", 0);
    m.put("max_ms", 9);
    m.put("fetch_rows", count);
    m.put("buckets", buckets(3, count)); // (5, 10] ms
    return m;
  }

  private static Map<String, Object> extStat(
      int app,
      int instance,
      String env,
      Instant ts,
      long host,
      long count,
      long errors,
      long timeouts,
      long sumMs,
      long maxMs) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("app_id", app);
    m.put("env", env);
    m.put("instance_id", instance);
    m.put("ts", CH_S.format(ts));
    m.put("kind", "HTTP");
    m.put("host_id", Long.toUnsignedString(host));
    m.put("count", count);
    m.put("error_count", errors);
    m.put("timeout_count", timeouts);
    m.put("connect_fail_count", 0);
    m.put("sum_ms", sumMs);
    m.put("max_ms", maxMs);
    m.put("buckets", buckets(5, count)); // (20, 50] ms
    return m;
  }

  private static List<Long> buckets(int index, long count) {
    List<Long> b = new ArrayList<>(Collections.nCopies(15, 0L));
    b.set(index, count);
    return b;
  }

  private static void app(ServerTestEnvironment env, int id, String name, String appEnv, int inst)
      throws SQLException {
    try (Connection c = env.connect(PgAccount.APP)) {
      try (PreparedStatement ps =
          c.prepareStatement(
              "INSERT INTO argos.apps (id, name, env, auto_register) VALUES (?, ?, ?, TRUE)"
                  + " ON CONFLICT DO NOTHING")) {
        ps.setInt(1, id);
        ps.setString(2, name);
        ps.setString(3, appEnv);
        ps.executeUpdate();
      }
      try (PreparedStatement ps =
          c.prepareStatement(
              "INSERT INTO argos.instances (id, app_id, name, host, pid) VALUES (?, ?, ?, ?, 1)"
                  + " ON CONFLICT DO NOTHING")) {
        ps.setInt(1, inst);
        ps.setInt(2, id);
        ps.setString(3, name + "-1:8080");
        ps.setString(4, name + "-1");
        ps.executeUpdate();
      }
    }
  }

  private static String range() {
    return "from=" + base.minus(Duration.ofMinutes(20)) + "&to=" + base;
  }

  private static JsonNode get(String path) {
    ApiResponse r = viewer.get(path);
    assertThat(r.status()).as(path + " " + r.body()).isEqualTo(200);
    return r.json();
  }

  private static Map<String, JsonNode> nodes(JsonNode body) {
    Map<String, JsonNode> out = new LinkedHashMap<>();
    for (JsonNode n : body.path("data").path("nodes")) {
      out.put(n.path("id").asString(), n);
    }
    return out;
  }

  private static Map<String, JsonNode> edges(JsonNode body) {
    Map<String, JsonNode> out = new LinkedHashMap<>();
    for (JsonNode e : body.path("data").path("edges")) {
      out.put(e.path("from").asString() + ">" + e.path("to").asString(), e);
    }
    return out;
  }

  private static String app(int id) {
    return "app:" + id;
  }

  private static String db(long key) {
    return "db:" + Long.toUnsignedString(key);
  }

  private static String ext(long key) {
    return "ext:" + Long.toUnsignedString(key);
  }

  private static void assertConsistent(JsonNode body) {
    Set<String> ids = new HashSet<>(nodes(body).keySet());
    assertThat(ids).hasSize(body.path("data").path("nodes").size());
    for (JsonNode e : body.path("data").path("edges")) {
      assertThat(ids).contains(e.path("from").asString(), e.path("to").asString());
    }
  }

  // ------------------------------------------------------------------------------ T-API-016b

  @Test
  @DisplayName(
      "T-API-016b application map depth 1: the centre, its callers and callees, its databases;"
          + " application edges from the trace relation by span id (default configuration) and by"
          + " caller_app_id, a host that is an instance name is the callee application (client)")
  void appMapDepthOne() {
    JsonNode body = get("/api/v1/apps/" + FRONT + "/map?" + range());
    assertConsistent(body);
    JsonNode data = body.path("data");
    assertThat(data.path("center_app_id").asInt()).isEqualTo(FRONT);
    assertThat(data.path("depth").asInt()).isEqualTo(1);
    assertThat(data.path("env").asString()).isEqualTo(ENV);
    assertThat(data.path("range_minutes").asDouble()).isEqualTo(20.0);
    assertThat(Instant.parse(data.path("trace_window").path("from").asString()))
        .isEqualTo(base.minus(Duration.ofMinutes(20)));
    assertThat(Instant.parse(data.path("trace_window").path("to").asString())).isEqualTo(base);
    assertThat(body.path("meta").path("source").asString()).isEqualTo("raw");
    assertThat(body.path("meta").path("truncated").asBoolean()).isFalse();

    Map<String, JsonNode> nodes = nodes(body);
    assertThat(nodes.keySet()).first().isEqualTo(app(FRONT));
    assertThat(nodes.keySet())
        .containsExactlyInAnyOrder(app(FRONT), app(ORDER), app(PAY), db(DB_Y));
    assertThat(data.path("nodes_total").asInt()).isEqualTo(4);

    JsonNode front = nodes.get(app(FRONT));
    assertThat(front.path("type").asString()).isEqualTo("app");
    assertThat(front.path("name").asString()).isEqualTo("map-front");
    assertThat(front.path("env").asString()).isEqualTo(ENV);
    assertThat(front.path("status").asString()).isIn("UP", "WARN", "STALE", "DOWN");
    assertThat(front.path("instrumented").asBoolean()).isTrue();
    assertThat(front.path("calls").asLong()).isEqualTo(20);
    assertThat(front.path("calls_per_min").asDouble()).isEqualTo(1.0);
    assertThat(front.path("tps").asDouble()).isEqualTo(0.016667);
    assertThat(front.path("error_rate").asDouble()).isEqualTo(0.0);
    assertThat(front.path("p95_ms").asDouble()).isCloseTo(300.0, within(3.0));
    JsonNode order = nodes.get(app(ORDER));
    assertThat(order.path("calls").asLong()).isEqualTo(21);
    assertThat(order.path("error_rate").asDouble()).isEqualTo(0.095238);
    JsonNode pay = nodes.get(app(PAY));
    assertThat(pay.path("hosts").toString()).isEqualTo("[\"http://map-pay-1:8080\"]");
    JsonNode dbY = nodes.get(db(DB_Y));
    assertThat(dbY.path("type").asString()).isEqualTo("db");
    assertThat(dbY.path("name").asString()).isEqualTo("mysql://db-y:3306/front");
    assertThat(dbY.path("vendor").asString()).isEqualTo("mysql");
    assertThat(dbY.path("db_id").asString()).isEqualTo(Long.toUnsignedString(DB_Y));
    assertThat(dbY.path("calls").asLong()).isEqualTo(100);
    assertThat(dbY.path("sql_time_ms").asLong()).isEqualTo(200);
    assertThat(dbY.path("instrumented").asBoolean()).isFalse();
    assertThat(dbY.path("app_id").isNull()).isTrue();

    Map<String, JsonNode> edges = edges(body);
    assertThat(edges.keySet())
        .containsExactlyInAnyOrder(
            app(FRONT) + ">" + app(ORDER),
            app(ORDER) + ">" + app(PAY),
            app(FRONT) + ">" + app(PAY),
            app(FRONT) + ">" + db(DB_Y));
    JsonNode spanLinked = edges.get(app(FRONT) + ">" + app(ORDER));
    assertThat(spanLinked.path("basis").asString()).isEqualTo("trace");
    assertThat(spanLinked.path("calls").asLong())
        .as("20 children; the order transaction of another trace is not one")
        .isEqualTo(20);
    assertThat(spanLinked.path("calls_per_min").asDouble()).isEqualTo(1.0);
    assertThat(spanLinked.path("error_rate").asDouble()).isEqualTo(0.1);
    assertThat(spanLinked.path("avg_ms").asDouble()).isEqualTo(100.0);
    assertThat(spanLinked.path("p95_ms").asDouble()).isCloseTo(100.0, within(1.0));
    assertThat(spanLinked.path("timeout_rate").isNull()).isTrue();
    assertThat(spanLinked.path("estimated").asBoolean()).isFalse();
    JsonNode tracestate = edges.get(app(ORDER) + ">" + app(PAY));
    assertThat(tracestate.path("basis").asString()).isEqualTo("trace");
    assertThat(tracestate.path("calls").asLong())
        .as("10 children named by caller_app_id; the orphan pay transaction is no edge")
        .isEqualTo(10);
    assertThat(tracestate.path("calls_per_min").asDouble()).isEqualTo(0.5);
    assertThat(tracestate.path("p95_ms").asDouble()).isCloseTo(50.0, within(0.5));
    JsonNode client = edges.get(app(FRONT) + ">" + app(PAY));
    assertThat(client.path("basis").asString()).isEqualTo("client");
    assertThat(client.path("calls").asLong()).isEqualTo(12);
    assertThat(client.path("calls_per_min").asDouble()).isEqualTo(0.6);
    assertThat(client.path("timeout_rate").asDouble()).isEqualTo(0.083333);
    assertThat(client.path("error_rate").asDouble()).isEqualTo(0.0);
    assertThat(client.path("avg_ms").asDouble()).isEqualTo(20.0);
    assertThat(client.path("p95_ms").asDouble()).isEqualTo(30.0); // capped at the maximum
    assertThat(client.path("time_share").asDouble()).isEqualTo(0.04); // 240 / 6000
    assertThat(client.path("estimated").asBoolean()).isTrue();
    JsonNode toDb = edges.get(app(FRONT) + ">" + db(DB_Y));
    assertThat(toDb.path("calls").asLong()).isEqualTo(100);
    assertThat(toDb.path("calls_per_min").asDouble()).isEqualTo(5.0);
    assertThat(toDb.path("timeout_rate").isNull()).isTrue();
  }

  @Test
  @DisplayName(
      "T-API-016b application map depth 2 adds the next hop (a host named after the application"
          + " in the environment) and the first hop's databases and external hosts; an"
          + " application without calls is only itself")
  void appMapDepthTwo() {
    JsonNode body = get("/api/v1/apps/" + FRONT + "/map?depth=2&" + range());
    assertConsistent(body);
    Map<String, JsonNode> nodes = nodes(body);
    assertThat(nodes.keySet())
        .containsExactlyInAnyOrder(
            app(FRONT), app(ORDER), app(PAY), app(BATCH), db(DB_X), db(DB_Y), ext(HOST_PSP));
    JsonNode psp = nodes.get(ext(HOST_PSP));
    assertThat(psp.path("type").asString()).isEqualTo("external");
    assertThat(psp.path("name").asString()).isEqualTo("https://psp.example:443");
    assertThat(psp.path("host_id").asString()).isEqualTo(Long.toUnsignedString(HOST_PSP));
    assertThat(psp.path("instrumented").asBoolean()).isFalse();
    assertThat(psp.path("calls").asLong()).isEqualTo(40);
    assertThat(psp.path("error_rate").asDouble()).isEqualTo(0.05);
    assertThat(psp.path("timeout_rate").asDouble()).isEqualTo(0.1);
    assertThat(psp.path("estimated").asBoolean()).isTrue();
    assertThat(nodes.get(app(ORDER)).path("hosts").toString())
        .isEqualTo("[\"http://map-order:7070\"]");
    Map<String, JsonNode> edges = edges(body);
    assertThat(edges).hasSize(7);
    JsonNode byName = edges.get(app(BATCH) + ">" + app(ORDER));
    assertThat(byName.path("basis").asString()).isEqualTo("client");
    assertThat(byName.path("calls").asLong()).isEqualTo(8);
    JsonNode orders = edges.get(app(ORDER) + ">" + db(DB_X));
    assertThat(orders.path("calls").asLong()).isEqualTo(300);
    assertThat(orders.path("error_rate").asDouble()).isEqualTo(0.01);
    assertThat(orders.path("time_share").asDouble()).isEqualTo(0.7143); // 1500 / 2100
    assertThat(nodes.get(db(DB_X)).path("p95_ms").asDouble()).isEqualTo(9.0); // capped

    JsonNode idle = get("/api/v1/apps/" + IDLE + "/map?depth=2&" + range());
    assertThat(nodes(idle).keySet()).containsExactly(app(IDLE));
    assertThat(idle.path("data").path("edges")).isEmpty();
    JsonNode idleNode = nodes(idle).get(app(IDLE));
    assertThat(idleNode.path("calls").asLong()).isZero();
    assertThat(idleNode.path("p95_ms").isNull()).isTrue();
    assertThat(idleNode.path("error_rate").isNull()).isTrue();
  }

  // ------------------------------------------------------------------------------ T-API-016c

  @Test
  @DisplayName(
      "T-API-016c environment map: every application of env (the idle one too), every database"
          + " and host; another environment's application is not a candidate, so its call to an"
          + " instance name stays external; kind filters every source")
  void environmentMap() {
    JsonNode body = get("/api/v1/map?env=" + ENV + "&" + range());
    assertConsistent(body);
    JsonNode data = body.path("data");
    assertThat(data.path("center_app_id").isNull()).isTrue();
    assertThat(data.path("depth").isNull()).isTrue();
    assertThat(data.path("env").asString()).isEqualTo(ENV);
    Map<String, JsonNode> nodes = nodes(body);
    assertThat(nodes.keySet())
        .containsExactlyInAnyOrder(
            app(FRONT),
            app(ORDER),
            app(PAY),
            app(IDLE),
            app(BATCH),
            db(DB_X),
            db(DB_Y),
            ext(HOST_PSP));
    assertThat(nodes.keySet()).first().as("busiest first").isEqualTo(db(DB_X));
    assertThat(edges(body)).hasSize(7);

    JsonNode other = get("/api/v1/map?env=" + ENV_OTHER + "&" + range());
    assertThat(nodes(other).keySet())
        .containsExactlyInAnyOrder(app(ELSEWHERE), ext(HOST_ORDER_INSTANCE));
    assertThat(edges(other).keySet())
        .containsExactly(app(ELSEWHERE) + ">" + ext(HOST_ORDER_INSTANCE));

    JsonNode batch = get("/api/v1/apps/" + FRONT + "/map?kind=BATCH&depth=2&" + range());
    assertThat(batch.path("data").path("edges")).as("every row is HTTP").isEmpty();
    assertThat(nodes(batch).keySet()).containsExactly(app(FRONT));
    assertThat(nodes(batch).get(app(FRONT)).path("calls").asLong()).isZero();
  }

  @Test
  @DisplayName(
      "T-API-016c the map is aggregated in ClickHouse: one request runs four reader statements"
          + " (trace edges, hosts, databases, applications), whatever the number of rows")
  void aggregatedInClickHouse() throws Exception {
    ApiResponse r = viewer.get("/api/v1/apps/" + FRONT + "/map?depth=2&" + range());
    assertThat(r.status()).isEqualTo(200);
    String requestId = r.json().path("meta").path("request_id").asString();
    List<List<String>> log = TxApiFixture.queryLog(requestId, 4);
    assertThat(log).hasSize(4);
    for (List<String> row : log) {
      assertThat(row.get(1)).isEqualTo("argos_reader");
      assertThat(row.get(2)).contains("max_rows_to_read");
    }
  }

  // ------------------------------------------------------------------------------ T-API-016d

  @Test
  @DisplayName(
      "T-API-016d at most 200 nodes: 1 application and 205 databases give the 200 busiest,"
          + " meta.truncated and nodes_total 206, no edge to a dropped node; the centre always"
          + " stays")
  void nodeCap() {
    JsonNode body = get("/api/v1/map?env=" + ENV_MANY + "&" + range());
    assertConsistent(body);
    assertThat(body.path("data").path("nodes")).hasSize(200);
    assertThat(body.path("data").path("nodes_total").asInt()).isEqualTo(206);
    assertThat(body.path("meta").path("truncated").asBoolean()).isTrue();
    assertThat(nodes(body).keySet()).first().isEqualTo(db(MANY_DB_BASE + MANY_DBS - 1));

    JsonNode centred = get("/api/v1/apps/" + MANY + "/map?" + range());
    assertConsistent(centred);
    assertThat(centred.path("data").path("nodes")).hasSize(200);
    assertThat(nodes(centred).keySet()).first().isEqualTo(app(MANY));
    assertThat(centred.path("data").path("edges")).hasSize(199);
    assertThat(centred.path("meta").path("truncated").asBoolean()).isTrue();
  }

  @Test
  @DisplayName(
      "T-API-016d limits: depth other than 1 or 2 and a range ending before it starts are 400, an"
          + " unknown application 404")
  void limits() {
    ApiResponse depth = viewer.get("/api/v1/apps/" + FRONT + "/map?depth=3&" + range());
    assertThat(depth.status()).isEqualTo(400);
    assertThat(depth.errorCode()).contains("invalid_request");
    ApiResponse backwards =
        viewer.get("/api/v1/map?from=" + base + "&to=" + base.minus(Duration.ofMinutes(5)));
    assertThat(backwards.status()).isEqualTo(400);
    assertThat(backwards.errorCode()).contains("range_invalid");
    assertThat(viewer.get("/api/v1/apps/999999/map?" + range()).status()).isEqualTo(404);
  }
}
