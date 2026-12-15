/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent;

import static io.argos.server.testing.hostagent.HostPipelineRequests.SECRET_URL;
import static io.argos.server.testing.hostagent.HostPipelineRequests.check;
import static io.argos.server.testing.hostagent.HostPipelineRequests.checks;
import static io.argos.server.testing.hostagent.HostPipelineRequests.custom;
import static io.argos.server.testing.hostagent.HostPipelineRequests.gauge;
import static io.argos.server.testing.hostagent.HostPipelineRequests.hostAttributes;
import static io.argos.server.testing.hostagent.HostPipelineRequests.number;
import static io.argos.server.testing.hostagent.HostPipelineRequests.resource;
import static io.argos.server.testing.hostagent.HostPipelineRequests.self;
import static io.argos.server.testing.hostagent.HostPipelineRequests.topProcess;
import static io.argos.server.testing.hostagent.OtlpRequests.attr;
import static io.argos.server.testing.hostagent.OtlpRequests.nanos;
import static io.argos.server.testing.hostagent.OtlpRequests.request;
import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.auth.Role;
import io.argos.server.integrations.collectors.DbmCollectorHarness;
import io.argos.server.otlp.proto.metrics.v1.Metric;
import io.argos.server.otlp.proto.metrics.v1.Summary;
import io.argos.server.otlp.proto.metrics.v1.SummaryDataPoint;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.hostagent.OtlpClient;
import io.argos.server.testing.hostagent.OtlpClient.Result;
import io.argos.storage.clickhouse.Account;
import io.grpc.Status;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.awaitility.Awaitility;
import org.jspecify.annotations.Nullable;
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
 * The host agent's top, check, custom and self pipelines on the real server with PostgreSQL and
 * ClickHouse (docs/27 section 3.3.12, ADR-0011 C-342, C-343, SEC-143): the resources in the shapes
 * otelcol-contrib 0.166.0 sends them reach {@code host_processes} and the metric store, the APIs
 * answer from them, the custom series cap holds, the settings markers reach {@code
 * host_agent_sync}, and the pid, command line, owner and check URL are stored nowhere.
 */
@Tag("integration")
@Tag("req:C-343")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class HostAgentPipelinesIT {

  static final String HOST = "pipe-it-1";
  static final String SENTINEL = "ARGOS_SEED_TOPPROC_5b2d81";
  static final int CUSTOM_CAP = 10;

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ApiTestClient admin;
  private static OtlpClient otlp;
  private static String token;
  private static DbmCollectorHarness.LogCapture log;
  private static long entity;

  @BeforeAll
  static void start() throws Exception {
    env = ServerTestEnvironment.start();
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    p.put("argos.auth.access-ttl", "6h");
    p.put("argos.host-agent.max-custom-series-per-host", Integer.toString(CUSTOM_CAP));
    log = DbmCollectorHarness.captureLog();
    server = ArgosTestServer.start(env, p);
    TestUsers users = new TestUsers(env);
    TestUsers.TestUser a = users.create(Role.ADMIN, o -> o.mustChangePassword(false));
    admin = server.client();
    assertThat(admin.login(a.username(), a.password()).status()).isEqualTo(200);
    otlp = OtlpClient.tls(server.collectorPort(), env.collectorCaCertificate());
    ApiResponse r =
        admin.post(
            "/api/v1/admin/host-agents/tokens",
            Map.of("name", "it-pipelines", "expires_in_days", 30));
    assertThat(r.status()).as(r.toString()).isEqualTo(201);
    token = r.json().path("data").path("token").asString();
  }

  @AfterAll
  static void stop() {
    if (log != null) {
      log.close();
    }
    if (otlp != null) {
      otlp.close();
    }
    if (server != null) {
      server.close();
    }
    if (env != null) {
      env.close();
    }
  }

  // --- helpers ----------------------------------------------------------------------------------

  private static @Nullable JsonNode hostRow(String name) {
    JsonNode rows = admin.get("/api/v1/hosts?q=" + name).json().path("data").path("hosts");
    for (JsonNode r : rows) {
      if (r.path("name").asString().equals(name)) {
        return r;
      }
    }
    return null;
  }

  private static long entityOf(String name) {
    Awaitility.await()
        .atMost(Duration.ofSeconds(30))
        .pollInterval(Duration.ofMillis(500))
        .until(() -> hostRow(name) != null);
    return Long.parseUnsignedLong(hostRow(name).path("entity_id").asString());
  }

  static List<List<Object>> rows(String sql, Object... args) throws SQLException {
    try (Connection c = env.connect(PgAccount.OWNER);
        PreparedStatement ps = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      List<List<Object>> out = new ArrayList<>();
      try (ResultSet rs = ps.executeQuery()) {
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
  }

  private static List<String> seriesNames(long id) throws SQLException {
    List<String> out = new ArrayList<>();
    for (List<Object> r :
        rows("SELECT name FROM argos.metric_series WHERE entity_id = ? ORDER BY name", id)) {
      out.add((String) r.get(0));
    }
    return out;
  }

  /** The last value of a series in ClickHouse (labels as JSON), or null. */
  private static @Nullable Double last(long id, String name, String labelsJson)
      throws SQLException {
    List<List<Object>> series =
        rows(
            "SELECT series_id FROM argos.metric_series WHERE entity_id = ? AND name = ?"
                + " AND labels = ?::jsonb",
            id,
            name,
            labelsJson);
    if (series.isEmpty()) {
      return null;
    }
    List<List<String>> r =
        env.clickHouse(Account.READER)
            .rows(
                "SELECT argMax(value, ts) FROM argos.metric_point WHERE entity_id = "
                    + Long.toUnsignedString(id)
                    + " AND name = '"
                    + name
                    + "' AND series_id = "
                    + Long.toUnsignedString(((Number) series.get(0).get(0)).longValue()));
    return r.isEmpty() || r.get(0).get(0).isEmpty() ? null : Double.parseDouble(r.get(0).get(0));
  }

  private static void awaitValue(long id, String name, String labels, double expected) {
    Awaitility.await()
        .atMost(Duration.ofSeconds(45))
        .pollInterval(Duration.ofMillis(500))
        .untilAsserted(
            () -> {
              Double v = last(id, name, labels);
              assertThat(v).as(name + " " + labels).isNotNull();
              assertThat(v).as(name + " " + labels).isEqualTo(expected);
            });
  }

  private static String path(String suffix) {
    return "/api/v1/hosts/" + Long.toUnsignedString(entity) + suffix;
  }

  // --- tests ------------------------------------------------------------------------------------

  @Test
  @Order(1)
  @DisplayName(
      "T-SV-820: top-process resources reach host_processes (name, count, CPU, RSS per"
          + " executable name) and GET /hosts/{id}/processes answers the newest scrape at or"
          + " before at within 2 minutes, by cpu or memory; they never become watched-process"
          + " series")
  void topProcesses() throws Exception {
    Instant at = Instant.now().minusSeconds(5);
    Result r =
        otlp.export(
            token,
            request(
                topProcess(
                    HOST,
                    at,
                    101,
                    "java",
                    "java -D" + SENTINEL + " -jar app.jar",
                    0.5,
                    0.3,
                    500_000_000),
                topProcess(HOST, at, 102, "java", "java -jar other.jar", 0.2, 0.0, 300_000_000),
                topProcess(
                    HOST, at, 103, "postgres", "postgres: checkpointer", 0.05, 0, 900_000_000),
                topProcess(HOST, at, 104, "burner", "burner " + SENTINEL, 1.2, 0, 1_000)));
    assertThat(r.accepted()).as(r.toString()).isTrue();
    entity = entityOf(HOST);
    Awaitility.await()
        .atMost(Duration.ofSeconds(30))
        .pollInterval(Duration.ofMillis(500))
        .until(
            () ->
                env.clickHouse(Account.READER)
                    .scalar(
                        "SELECT count() FROM argos.host_processes WHERE entity_id = "
                            + Long.toUnsignedString(entity))
                    .strip()
                    .equals("3"));

    JsonNode cpu = admin.get(path("/processes")).json().path("data");
    assertThat(cpu.path("sort").asString()).isEqualTo("cpu");
    assertThat(cpu.path("snapshot_at").isNull()).isFalse();
    List<String> names = new ArrayList<>();
    cpu.path("processes").forEach(x -> names.add(x.path("name").asString()));
    assertThat(names).containsExactly("burner", "java", "postgres");
    JsonNode java = cpu.path("processes").get(1);
    assertThat(java.path("processes").asInt()).isEqualTo(2);
    assertThat(java.path("cpu_percent").asDouble()).isEqualTo(100.0);
    assertThat(java.path("rss_bytes").asLong()).isEqualTo(800_000_000L);

    JsonNode memory = admin.get(path("/processes?sort=memory")).json().path("data");
    List<String> byMemory = new ArrayList<>();
    memory.path("processes").forEach(x -> byMemory.add(x.path("name").asString()));
    assertThat(byMemory).containsExactly("postgres", "java", "burner");

    JsonNode before = admin.get(path("/processes?at=" + at.minusSeconds(300))).json().path("data");
    assertThat(before.path("snapshot_at").isNull()).isTrue();
    assertThat(before.path("processes")).isEmpty();
    assertThat(admin.get(path("/processes?sort=pid")).status()).isEqualTo(400);
    assertThat(admin.get("/api/v1/hosts/123/processes").status()).isEqualTo(404);
    assertThat(seriesNames(entity)).noneMatch(n -> n.startsWith("host_process_"));
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SV-821, T-SV-880: check resources give host_http_check_up, _status and _duration_ms per"
          + " check; points of an invalid check name are rejected as a partial success; GET"
          + " /hosts/{id}/checks answers up, status, duration, since and stale; a new check's"
          + " since is its first minute, not the 12-hour window start")
  void httpChecks() throws Exception {
    Instant at = Instant.now().minusSeconds(3);
    List<Metric> m = new ArrayList<>();
    m.addAll(check("api", at, 200, 12));
    m.addAll(check("db", at, 0, 10_000));
    m.addAll(check("Bad Name", at, 200, 1));
    Result r = otlp.export(token, request(checks(HOST, m)));
    assertThat(r.code()).isEqualTo(Status.Code.OK);
    assertThat(r.rejectedDataPoints()).isEqualTo(6);
    awaitValue(entity, "host_http_check_up", "{\"check\": \"api\"}", 1);
    awaitValue(entity, "host_http_check_up", "{\"check\": \"db\"}", 0);
    awaitValue(entity, "host_http_check_status", "{\"check\": \"db\"}", 0);
    awaitValue(entity, "host_http_check_duration_ms", "{\"check\": \"api\"}", 12);

    JsonNode list = admin.get(path("/checks")).json().path("data").path("checks");
    assertThat(list).hasSize(2);
    JsonNode api = list.get(0);
    assertThat(api.path("name").asString()).isEqualTo("api");
    assertThat(api.path("up").asBoolean()).isTrue();
    assertThat(api.path("status").asInt()).isEqualTo(200);
    assertThat(api.path("duration_ms").asDouble()).isEqualTo(12);
    assertThat(api.path("stale").asBoolean()).isFalse();
    assertThat(api.path("since").isNull()).isFalse();
    assertThat(Instant.parse(api.path("since").asString()))
        .isEqualTo(at.truncatedTo(ChronoUnit.MINUTES));
    assertThat(api.path("since_window_start").asBoolean()).isFalse();
    JsonNode db = list.get(1);
    assertThat(db.path("name").asString()).isEqualTo("db");
    assertThat(db.path("up").asBoolean()).isFalse();
    assertThat(db.path("status").asInt()).isZero();
    assertThat(Instant.parse(db.path("since").asString()))
        .isEqualTo(at.truncatedTo(ChronoUnit.MINUTES));
    assertThat(db.path("since_window_start").asBoolean()).isFalse();
    assertThat(list.toString()).doesNotContain("127.0.0.1:9");
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SV-822: custom resources become custom_<name> series on the host with sanitised labels"
          + " and service_name; at most argos.host-agent.max-custom-series-per-host series a"
          + " host; summaries are rejected as a partial success; the series answer metric"
          + " queries (the metric_query rules' source)")
  void customMetrics() throws Exception {
    Instant at = Instant.now().minusSeconds(3);
    List<Metric> m = new ArrayList<>();
    m.add(gauge("jobs.queue.depth", number(at, at, 7, attr("queue", "high"))));
    m.add(
        Metric.newBuilder()
            .setName("rpc.latency")
            .setSummary(
                Summary.newBuilder()
                    .addDataPoints(
                        SummaryDataPoint.newBuilder().setTimeUnixNano(nanos(at)).setCount(3)))
            .build());
    Result r = otlp.export(token, request(custom(HOST, Map.of("service.name", "billing"), m)));
    assertThat(r.code()).isEqualTo(Status.Code.OK);
    assertThat(r.rejectedDataPoints()).isEqualTo(1);
    awaitValue(
        entity,
        "custom_jobs_queue_depth",
        "{\"queue\": \"high\", \"service_name\": \"billing\"}",
        7);

    List<Metric> fanout = new ArrayList<>();
    for (int i = 0; i < CUSTOM_CAP + 5; i++) {
      fanout.add(gauge("fanout", number(at, at, i, attr("i", Integer.toString(i)))));
    }
    Result f = otlp.export(token, request(custom(HOST, Map.of("service.name", "billing"), fanout)));
    assertThat(f.code()).isEqualTo(Status.Code.OK);
    Awaitility.await()
        .atMost(Duration.ofSeconds(30))
        .until(
            () ->
                seriesNames(entity).stream().filter(n -> n.startsWith("custom_")).count()
                    == CUSTOM_CAP);
    Thread.sleep(2_000);
    assertThat(seriesNames(entity).stream().filter(n -> n.startsWith("custom_")).count())
        .as("the custom series cap of the host")
        .isEqualTo(CUSTOM_CAP);

    Map<String, Object> query = new LinkedHashMap<>();
    query.put("name", "custom_jobs_queue_depth");
    query.put("filters", Map.of("host", List.of(HOST)));
    query.put("time_aggregation", "last");
    query.put("space_aggregation", "max");
    ApiResponse q =
        admin.post(
            "/api/v1/metrics/query",
            Map.of(
                "from",
                Instant.now().minusSeconds(600).toString(),
                "to",
                Instant.now().plusSeconds(60).toString(),
                "queries",
                List.of(query)));
    assertThat(q.status()).as(q.toString()).isEqualTo(200);
    JsonNode result = q.json().path("data").path("results").get(0);
    assertThat(result.path("series")).as(q.toString()).isNotEmpty();
  }

  @Test
  @Order(4)
  @DisplayName(
      "T-SV-823: self resources (otelcol 0.166.0 internal telemetry) give host_agent_queue_*,"
          + " host_agent_send_failed (increases), host_agent_memory_bytes and"
          + " host_agent_uptime_seconds; GET /hosts/{id}/agent-health answers them")
  void selfTelemetry() throws Exception {
    Instant start = Instant.now().minusSeconds(3_600);
    Instant t0 = Instant.now().minusSeconds(40);
    Instant t1 = Instant.now().minusSeconds(10);
    assertThat(otlp.export(token, request(self(HOST, start, t0, 524_288, 10))).accepted()).isTrue();
    assertThat(otlp.export(token, request(self(HOST, start, t1, 524_288, 25))).accepted()).isTrue();
    awaitValue(
        entity,
        "host_agent_queue_percent",
        "{\"exporter\": \"otlp_grpc/logs\", \"signal\": \"logs\"}",
        50);
    awaitValue(entity, "host_agent_send_failed", "{\"signal\": \"metrics\"}", 15);
    awaitValue(entity, "host_agent_uptime_seconds", "{}", 3_600.5);

    JsonNode h = admin.get(path("/agent-health")).json().path("data");
    assertThat(h.path("reporting").asBoolean()).isTrue();
    assertThat(h.path("memory_bytes").asDouble()).isEqualTo(83_886_080);
    assertThat(h.path("uptime_seconds").asDouble()).isEqualTo(3_600.5);
    assertThat(h.path("send_failed_1h").path("metrics").asDouble()).isEqualTo(15);
    JsonNode logs = null;
    for (JsonNode q : h.path("queues")) {
      if (q.path("signal").asString().equals("logs")) {
        logs = q;
      }
    }
    assertThat(logs).as(h.toString()).isNotNull();
    assertThat(logs.path("exporter").asString()).isEqualTo("otlp_grpc/logs");
    assertThat(logs.path("percent").asDouble()).isEqualTo(50);
    assertThat(logs.path("capacity").asDouble()).isEqualTo(1_048_576);
    assertThat(h.toString()).doesNotContain("argos.example.internal");
  }

  @Test
  @Order(5)
  @Tag("req:C-342")
  @DisplayName(
      "T-SV-824: the settings markers of the exports reach host_agent_sync.reported_version and"
          + " reported_mode, and a change (local mode, version 0) replaces them")
  void settingsMarkers() throws Exception {
    Awaitility.await()
        .atMost(Duration.ofSeconds(45))
        .pollInterval(Duration.ofMillis(500))
        .until(
            () ->
                rows(
                        "SELECT reported_version, reported_mode FROM argos.host_agent_sync"
                            + " WHERE entity_id = ?",
                        entity)
                    .toString()
                    .equals("[[3, remote]]"));
    Instant at = Instant.now().minusSeconds(2);
    Result r =
        otlp.export(
            token,
            request(
                resource(
                    hostAttributes(HOST, null, 0, "local"),
                    List.of(gauge("system.uptime", number(at, at, 100))))));
    assertThat(r.accepted()).as(r.toString()).isTrue();
    Awaitility.await()
        .atMost(Duration.ofSeconds(45))
        .pollInterval(Duration.ofMillis(500))
        .until(
            () ->
                rows(
                        "SELECT reported_version, reported_mode, reported_at IS NOT NULL"
                            + " FROM argos.host_agent_sync WHERE entity_id = ?",
                        entity)
                    .toString()
                    .equals("[[0, local, true]]"));
  }

  @Test
  @Order(6)
  @DisplayName(
      "T-SV-825: resources of an unknown argos.pipeline are rejected as a partial success; a"
          + " host that only sent those gets no entity")
  void unknownPipeline() throws Exception {
    Instant at = Instant.now().minusSeconds(2);
    Result r =
        otlp.export(
            token,
            request(
                resource(
                    hostAttributes("pipe-unknown-it", "traces", 1, "remote"),
                    List.of(
                        gauge(
                            "anything",
                            number(at, at, 1),
                            number(at, at, 2),
                            number(at, at, 3))))));
    assertThat(r.code()).isEqualTo(Status.Code.OK);
    assertThat(r.rejectedDataPoints()).isEqualTo(3);
    Thread.sleep(2_000);
    assertThat(hostRow("pipe-unknown-it")).isNull();
    assertThat(rows("SELECT 1 FROM argos.host_agents WHERE host_name = 'pipe-unknown-it'"))
        .isEmpty();
  }

  @Test
  @Order(7)
  @Tag("req:SEC-143")
  @DisplayName(
      "T-SV-826: the process sentinel (command line, owner, path) and the check URL are in no"
          + " PostgreSQL row, no ClickHouse string column and no server log line")
  void storedNowhere() throws Exception {
    Thread.sleep(3_000);
    String[] needles = {SENTINEL, "argos-seed-check-url", "argos-seed-owner", "argos-seed-bin"};
    for (List<Object> t :
        rows(
            "SELECT table_name FROM information_schema.tables WHERE table_schema = 'argos'"
                + " AND table_type = 'BASE TABLE'")) {
      String table = (String) t.get(0);
      for (String needle : needles) {
        List<List<Object>> hit =
            rows(
                "SELECT count(*) FROM argos.\"" + table + "\" x WHERE x::text LIKE ?",
                "%" + needle + "%");
        assertThat(((Number) hit.get(0).get(0)).longValue())
            .as("PostgreSQL " + table + " " + needle)
            .isZero();
      }
    }
    for (List<String> c :
        env.clickHouse(Account.READER)
            .rows(
                "SELECT table, name FROM system.columns WHERE database = 'argos'"
                    + " AND type LIKE '%String%' AND table NOT LIKE '.inner%'")) {
      for (String needle : needles) {
        String n =
            env.clickHouse(Account.READER)
                .scalar(
                    "SELECT count() FROM argos.`"
                        + c.get(0)
                        + "` WHERE position(toString(`"
                        + c.get(1)
                        + "`), '"
                        + needle
                        + "') > 0")
                .strip();
        assertThat(n).as("ClickHouse " + c + " " + needle).isIn("0", "");
      }
    }
    assertThat(log.text())
        .doesNotContain(SENTINEL)
        .doesNotContain(SECRET_URL)
        .doesNotContain("argos-seed-check-url")
        .doesNotContain(token);
  }

  @Test
  @Order(8)
  @DisplayName(
      "T-SV-827: V053 puts http_check_down and the host agent health templates into the default"
          + " inhibition of a host that stopped reporting")
  void inhibition() throws Exception {
    String values =
        rows("SELECT spec #> '{target,0,values}' FROM argos.inhibition_rules WHERE id ="
                + " '686f7374-0000-4000-8000-000000000001'::uuid")
            .toString();
    assertThat(values)
        .contains("\"http_check_down\"")
        .contains("\"host_agent_log_queue_filling\"")
        .contains("\"host_agent_send_failing\"")
        .contains("\"nginx_5xx_rate\"");
  }
}
