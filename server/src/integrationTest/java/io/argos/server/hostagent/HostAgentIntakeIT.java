/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent;

import static io.argos.server.testing.hostagent.OtlpRequests.gauge;
import static io.argos.server.testing.hostagent.OtlpRequests.host;
import static io.argos.server.testing.hostagent.OtlpRequests.hostScrape;
import static io.argos.server.testing.hostagent.OtlpRequests.nginx;
import static io.argos.server.testing.hostagent.OtlpRequests.point;
import static io.argos.server.testing.hostagent.OtlpRequests.process;
import static io.argos.server.testing.hostagent.OtlpRequests.request;
import static io.argos.server.testing.hostagent.OtlpRequests.resource;
import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.auth.Role;
import io.argos.server.hostagent.otlp.HostIntake;
import io.argos.server.hostagent.otlp.HostMetricsConverter;
import io.argos.server.integrations.collectors.DbmCollectorHarness;
import io.argos.server.otlp.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.argos.server.otlp.proto.metrics.v1.Metric;
import io.argos.server.otlp.proto.metrics.v1.NumberDataPoint;
import io.argos.server.otlp.proto.metrics.v1.ResourceMetrics;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.AuditLog;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.fakeagent.AgentTokens;
import io.argos.server.testing.hostagent.OtlpClient;
import io.argos.server.testing.hostagent.OtlpClient.Result;
import io.argos.storage.clickhouse.Account;
import io.grpc.Status;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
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
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.JsonNode;

/**
 * The OTLP metrics intake of the host agent on the real server with PostgreSQL and ClickHouse
 * (ADR-0011 C-336, docs/27 sections 3.3 and 4, SEC-142, SEC-143): host tokens over the collector's
 * TLS port, the host entity and its {@code host_*} series, the hosts API, the administration API
 * with its audit rows, the limits (data points, decompressed size, rate, hosts per token), {@code
 * host_agent_up} and {@code nginx_up}, and process command lines, owners and pids stored nowhere.
 *
 * <p>The server runs on {@link OffsetClock}: real time plus an offset the liveness test raises to
 * skip the 60 s report window (the real-time wait is {@code HostAgentCollectorE2eIT}).
 */
@Tag("integration")
@Tag("req:C-336")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class HostAgentIntakeIT {

  static final String SENTINEL = "ARGOS_SEED_HOSTPROC_9c41e7";
  static final OffsetClock CLOCK = new OffsetClock();

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ApiTestClient admin;
  private static ApiTestClient operator;
  private static OtlpClient otlp;
  private static String token;
  private static String tokenId;
  private static DbmCollectorHarness.LogCapture log;

  @BeforeAll
  static void start() throws Exception {
    env = ServerTestEnvironment.start();
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    // the test clock jumps over more than the 15-minute access token lifetime
    p.put("argos.auth.access-ttl", "6h");
    log = DbmCollectorHarness.captureLog();
    server = ArgosTestServer.start(env, p, CLOCK.installer());
    TestUsers users = new TestUsers(env);
    admin = login(users.create(Role.ADMIN, o -> o.mustChangePassword(false)));
    operator = login(users.create(Role.OPERATOR, o -> o.mustChangePassword(false)));
    otlp = OtlpClient.tls(server.collectorPort(), env.collectorCaCertificate());
    ApiResponse r =
        admin.post(
            "/api/v1/admin/host-agents/tokens", Map.of("name", "it-hosts", "expires_in_days", 30));
    assertThat(r.status()).as(r.toString()).isEqualTo(201);
    token = r.json().path("data").path("token").asString();
    tokenId = r.json().path("data").path("token_id").asString();
  }

  private static ApiTestClient login(TestUsers.TestUser user) {
    ApiTestClient c = server.client();
    assertThat(c.login(user.username(), user.password()).status()).isEqualTo(200);
    return c;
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

  private static Map<String, Double> cpu(double busy, double idle) {
    Map<String, Double> m = new LinkedHashMap<>();
    m.put("user", busy);
    m.put("system", 0.0);
    m.put("idle", idle);
    return m;
  }

  /** One host pipeline request and one process pipeline request of {@code hostName}. */
  private static void report(
      String hostName, Instant start, Instant at, double busy, double idle, String... extra) {
    Map<String, String> attrs = host(hostName, extra);
    Result h =
        otlp.export(token, request(resource(attrs, hostScrape(start, at, cpu(busy, idle), busy))));
    assertThat(h.accepted()).as(h.toString()).isTrue();
  }

  private static JsonNode hostRow(String name) {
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

  /** The names (and label JSON) of an entity's series. */
  private static List<String> series(long entity) throws SQLException {
    List<String> out = new ArrayList<>();
    for (List<Object> r :
        rows(
            "SELECT name, labels::text FROM argos.metric_series WHERE entity_id = ? ORDER BY name",
            entity)) {
      out.add(r.get(0) + " " + r.get(1));
    }
    return out;
  }

  /** The last value of a series in ClickHouse (labels as JSON), or null. */
  private static @Nullable Double last(long entity, String name, String labelsJson)
      throws SQLException {
    List<List<Object>> id =
        rows(
            "SELECT series_id FROM argos.metric_series WHERE entity_id = ? AND name = ?"
                + " AND labels = ?::jsonb",
            entity,
            name,
            labelsJson);
    if (id.isEmpty()) {
      return null;
    }
    List<List<String>> r =
        env.clickHouse(Account.READER)
            .rows(
                "SELECT argMax(value, ts) FROM argos.metric_point WHERE entity_id = "
                    + Long.toUnsignedString(entity)
                    + " AND name = '"
                    + name
                    + "' AND series_id = "
                    + Long.toUnsignedString(((Number) id.get(0).get(0)).longValue()));
    return r.isEmpty() || r.get(0).get(0).isEmpty() ? null : Double.parseDouble(r.get(0).get(0));
  }

  private static Double awaitValue(long entity, String name, String labels, double expected) {
    Double[] seen = {null};
    Awaitility.await()
        .atMost(Duration.ofSeconds(45))
        .pollInterval(Duration.ofMillis(500))
        .until(
            () -> {
              seen[0] = last(entity, name, labels);
              return seen[0] != null && Math.abs(seen[0] - expected) < 1e-6;
            });
    return seen[0];
  }

  // --- tests ------------------------------------------------------------------------------------

  @Test
  @Order(1)
  @DisplayName(
      "T-SV-685a: a host token export over TLS creates the host entity, its tags and host_* series")
  void exportCreatesHostAndSeries() throws Exception {
    Instant start = Instant.now().minusSeconds(3600);
    Instant t0 = Instant.now().minusSeconds(20);
    report("web-it-1", start, t0, 100, 900, "argos.env", "prod");
    report("web-it-1", start, t0.plusSeconds(15), 130, 915, "argos.env", "prod");
    long entity = entityOf("web-it-1");
    Awaitility.await()
        .atMost(Duration.ofSeconds(30))
        .until(() -> series(entity).stream().anyMatch(s -> s.startsWith("host_cpu_utilization ")));
    List<String> names = series(entity);
    assertThat(names)
        .anyMatch(s -> s.startsWith("host_memory_utilization "))
        .anyMatch(
            s ->
                s.startsWith("host_filesystem_utilization ") && s.contains("\"mountpoint\": \"/\""))
        .anyMatch(s -> s.startsWith("host_network_receive_bytes ") && s.contains("net_interface"))
        .anyMatch(s -> s.startsWith("host_load_5m_per_cpu "));
    // 30 busy of 45 CPU seconds in 15 s
    assertThat(awaitValue(entity, "host_cpu_utilization", "{}", 100.0 * 30 / 45)).isNotNull();
    JsonNode row = hostRow("web-it-1");
    assertThat(row.path("status").asString()).isEqualTo("up");
    assertThat(row.path("env").asString()).isEqualTo("prod");
    assertThat(row.path("sources").toString()).contains("host_agent");
    // ADR-0011 C-341 (5): the distribution's name and version, not the uname (host, kernel)
    assertThat(row.path("tags").path("os").asString()).isEqualTo("Rocky Linux 9.4");
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SV-685b: the host detail has the facts, the root filesystem, the watched processes"
          + " (0 for a missing one) and the host agent")
  void hostDetail() throws Exception {
    Instant start = Instant.now().minusSeconds(3600);
    Instant at = Instant.now().minusSeconds(5);
    Map<String, String> attrs =
        host("web-it-1", HostMetricsConverter.WATCH_ATTRIBUTE, "java,redis");
    Result r =
        otlp.export(
            token,
            request(
                process(attrs, "java", SENTINEL, start, at, 0.2, 512e6),
                process(attrs, "java", SENTINEL, start, at, 0.1, 256e6)));
    assertThat(r.accepted()).as(r.toString()).isTrue();
    long entity = entityOf("web-it-1");
    awaitValue(entity, "host_process_count", "{\"process\": \"redis\"}", 0);
    awaitValue(entity, "host_process_count", "{\"process\": \"java\"}", 2);
    JsonNode d = admin.get("/api/v1/hosts/" + Long.toUnsignedString(entity)).json().path("data");
    assertThat(d.path("agent").path("state").asString()).isEqualTo("active");
    assertThat(d.path("agent").path("up").asBoolean()).isTrue();
    assertThat(d.path("agent").path("agent_version").asString()).isEqualTo("0.166.0");
    assertThat(d.path("cpu_count").asDouble()).isEqualTo(4);
    assertThat(d.path("filesystems").toString()).contains("\"mountpoint\":\"/\"");
    assertThat(d.path("processes").toString())
        .contains("\"process\":\"java\"")
        .contains("\"process\":\"redis\"");
    assertThat(admin.get("/api/v1/hosts/123").status()).isEqualTo(404);
    assertThat(admin.get("/api/v1/hosts/not-a-number").status()).isEqualTo(400);
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SV-685c: an EC2 host gets the ec2:<instance id> alias and the cloud tags on one entity")
  void ec2Alias() throws Exception {
    Instant start = Instant.now().minusSeconds(3600);
    report(
        "ip-10-0-1-23.ap-northeast-2.compute.internal",
        start,
        Instant.now().minusSeconds(3),
        1,
        1,
        "host.id",
        "i-0abc1234def567890",
        "cloud.provider",
        "aws",
        "cloud.region",
        "ap-northeast-2",
        "cloud.availability_zone",
        "ap-northeast-2a",
        "host.type",
        "m6i.large");
    long entity = entityOf("ip-10-0-1-23.ap-northeast-2.compute.internal");
    JsonNode d = admin.get("/api/v1/hosts/" + Long.toUnsignedString(entity)).json().path("data");
    assertThat(d.path("aliases").toString()).contains("ec2:i-0abc1234def567890");
    JsonNode tags = d.path("host").path("tags");
    assertThat(tags.path("aws_instance_id").asString()).isEqualTo("i-0abc1234def567890");
    assertThat(tags.path("cloud_region").asString()).isEqualTo("ap-northeast-2");
    assertThat(tags.path("availability_zone").asString()).isEqualTo("ap-northeast-2a");
    assertThat(tags.path("instance_type").asString()).isEqualTo("m6i.large");
    assertThat(d.path("host").path("sources").toString()).contains("host_agent").contains("ec2");
    JsonNode filtered =
        admin.get("/api/v1/hosts?tag=instance_type:m6i.large").json().path("data").path("hosts");
    assertThat(filtered).hasSize(1);
  }

  @Test
  @Order(4)
  @Tag("req:SEC-142")
  @DisplayName(
      "T-SEC-142a: no token, an application token, an unknown or malformed host token are"
          + " UNAUTHENTICATED and store nothing")
  void refusedTokens() throws Exception {
    ExportMetricsServiceRequest req =
        request(
            resource(
                host("refused-it"),
                List.of(gauge("system.uptime", point(Instant.now(), Instant.now(), 1)))));
    AgentTokens.IssuedToken app;
    try (Connection c = env.connect(PgAccount.APP)) {
      app = AgentTokens.issue(c, AgentTokens.ensureApp(c, "host-it-app", "prod"));
    }
    assertThat(otlp.export(null, req).code()).isEqualTo(Status.Code.UNAUTHENTICATED);
    assertThat(otlp.export(app.token(), req).code()).isEqualTo(Status.Code.UNAUTHENTICATED);
    assertThat(otlp.export("argos_h_" + "A".repeat(43), req).code())
        .isEqualTo(Status.Code.UNAUTHENTICATED);
    assertThat(otlp.export("argos_h_short", req).code()).isEqualTo(Status.Code.UNAUTHENTICATED);
    Thread.sleep(3000);
    assertThat(hostRow("refused-it")).isNull();
    assertThat(rows("SELECT 1 FROM argos.host_agents WHERE host_name = 'refused-it'")).isEmpty();
  }

  @Test
  @Order(5)
  @Tag("req:SEC-142")
  @DisplayName(
      "T-SEC-142b: token list has no token or hash; a revoked host token is refused within 5 s;"
          + " HOST_TOKEN_ISSUED and HOST_TOKEN_REVOKED audit rows")
  void revocation() throws Exception {
    ApiResponse issued =
        admin.post("/api/v1/admin/host-agents/tokens", Map.of("name", "it-revoke"));
    assertThat(issued.status()).isEqualTo(201);
    String t = issued.json().path("data").path("token").asString();
    String id = issued.json().path("data").path("token_id").asString();
    assertThat(t).startsWith("argos_h_").hasSize(51);
    ApiResponse list = admin.get("/api/v1/admin/host-agents/tokens");
    assertThat(list.status()).isEqualTo(200);
    assertThat(list.body()).doesNotContain(t).doesNotContain(t.substring(8)).contains(id);
    assertThat(rows("SELECT token_hash FROM argos.host_tokens WHERE id = ?::uuid", id).toString())
        .doesNotContain(t);
    ExportMetricsServiceRequest req =
        request(
            resource(
                host("revoke-it"),
                List.of(gauge("system.uptime", point(Instant.now(), Instant.now(), 1)))));
    assertThat(otlp.export(t, req).accepted()).isTrue();
    assertThat(operator.delete("/api/v1/admin/host-agents/tokens/" + id).status()).isEqualTo(403);
    ApiResponse revoked = admin.delete("/api/v1/admin/host-agents/tokens/" + id + "?reason=it");
    assertThat(revoked.status()).as(revoked.toString()).isEqualTo(204);
    long revokedAt = System.nanoTime();
    Awaitility.await()
        .atMost(Duration.ofSeconds(5))
        .pollInterval(Duration.ofMillis(200))
        .until(() -> otlp.export(t, req).code() == Status.Code.UNAUTHENTICATED);
    assertThat(Duration.ofNanos(System.nanoTime() - revokedAt))
        .isLessThanOrEqualTo(Duration.ofSeconds(5));
    assertThat(admin.delete("/api/v1/admin/host-agents/tokens/" + id).status()).isEqualTo(409);
    assertThat(AuditLog.rows(env, "HOST_TOKEN_ISSUED"))
        .anyMatch(r -> id.equals(r.targetId()) && r.after() != null && !r.after().contains(t));
    assertThat(AuditLog.rows(env, "HOST_TOKEN_REVOKED")).anyMatch(r -> id.equals(r.targetId()));
    assertThat(AuditLog.all(env).toString()).doesNotContain(t);
  }

  @Test
  @Order(6)
  @Tag("req:SEC-142")
  @DisplayName(
      "T-SEC-142c: more than 20,000 data points or more than 4 MiB decompressed (a gzip bomb) are"
          + " RESOURCE_EXHAUSTED; the server keeps taking other requests")
  void sizeLimits() {
    Instant now = Instant.now();
    List<NumberDataPoint> many = new ArrayList<>();
    for (int i = 0; i <= HostIntake.MAX_DATA_POINTS; i++) {
      many.add(point(now, now, i, "state", "s" + i));
    }
    Metric big =
        Metric.newBuilder()
            .setName("system.processes.count")
            .setGauge(
                io.argos.server.otlp.proto.metrics.v1.Gauge.newBuilder().addAllDataPoints(many))
            .build();
    assertThat(otlp.export(token, request(resource(host("limit-it"), List.of(big)))).code())
        .isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
    // 6 MiB of one character: about 6 KiB on the wire with gzip
    Map<String, String> bomb = host("limit-it", "padding", "a".repeat(6 * 1024 * 1024));
    Result r =
        otlp.export(
            token, request(resource(bomb, List.of(gauge("system.uptime", point(now, now, 1))))));
    assertThat(r.code()).as(r.toString()).isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
    Result ok =
        otlp.export(
            token,
            request(
                resource(host("limit-it"), List.of(gauge("system.uptime", point(now, now, 1))))));
    assertThat(ok.accepted()).as(ok.toString()).isTrue();
  }

  @Test
  @Order(7)
  @DisplayName(
      "T-SV-687a: more than 5 requests per second of a host (10 s average) are rejected as partial"
          + " success; another host of the same token is not")
  void rateLimit() {
    Instant now = Instant.now();
    ExportMetricsServiceRequest req =
        request(resource(host("rate-it"), List.of(gauge("system.uptime", point(now, now, 1)))));
    long rejected = 0;
    String message = null;
    for (int i = 0;
        i < HostIntake.MAX_REQUESTS_PER_SECOND * HostIntake.RATE_WINDOW_SECONDS + 5;
        i++) {
      Result r = otlp.export(token, req);
      assertThat(r.code()).isEqualTo(Status.Code.OK);
      rejected += r.rejectedDataPoints();
      message = r.errorMessage() == null || r.errorMessage().isEmpty() ? message : r.errorMessage();
    }
    assertThat(rejected).isGreaterThanOrEqualTo(5);
    assertThat(message).contains("requests per second");
    Result other =
        otlp.export(
            token,
            request(
                resource(host("rate-it-2"), List.of(gauge("system.uptime", point(now, now, 1))))));
    assertThat(other.accepted()).isTrue();
  }

  @Test
  @Order(8)
  @DisplayName(
      "T-SV-688a: host agent administration: list, configuration generator (no token, 400 for"
          + " remote nginx URLs), OPERATOR 403")
  void administration() {
    ApiResponse list = admin.get("/api/v1/admin/host-agents");
    assertThat(list.status()).isEqualTo(200);
    assertThat(list.body()).contains("web-it-1").contains("\"agent_version\":\"0.166.0\"");
    assertThat(operator.get("/api/v1/admin/host-agents").status()).isEqualTo(403);
    JsonNode used = null;
    for (JsonNode t : admin.get("/api/v1/admin/host-agents/tokens").json().path("data")) {
      if (t.path("token_id").asString().equals(tokenId)) {
        used = t;
      }
    }
    assertThat(used).isNotNull();
    assertThat(used.path("state").asString()).isEqualTo("active");
    assertThat(used.path("last_used_at").isNull()).isFalse();
    assertThat(used.path("prefix").asString()).startsWith("argos_h_").hasSize(16);
    assertThat(operator.get("/api/v1/admin/host-agents/tokens").status()).isEqualTo(403);
    assertThat(operator.post("/api/v1/admin/host-agents/tokens", Map.of("name", "x")).status())
        .isEqualTo(403);
    ApiResponse cfg =
        admin.get(
            "/api/v1/admin/host-agents/config?server=argos.example.internal:9100&env=prod"
                + "&process=java&process=nginx&nginx_status_url=http://127.0.0.1:8080/nginx_status"
                + "&ec2=true&ca_file=/etc/argos-host-agent/ca.pem");
    assertThat(cfg.status()).as(cfg.toString()).isEqualTo(200);
    String yaml = cfg.json().path("data").path("config").asString();
    assertThat(yaml)
        .contains("endpoint: 'argos.example.internal:9100'")
        .contains("- '^java$'")
        .contains("endpoint: 'http://127.0.0.1:8080/nginx_status'")
        .contains("value: '127.0.0.1:8080'")
        .contains("detectors: [system, ec2]")
        .contains("ca_file: '/etc/argos-host-agent/ca.pem'")
        .contains("${env:ARGOS_HOST_TOKEN}")
        .doesNotContain("argos_h_")
        .doesNotContain("#@");
    assertThat(cfg.json().path("data").path("collector_version").asString()).isEqualTo("0.166.0");
    assertThat(cfg.json().path("data").path("install_command").asString())
        .contains("--nginx-status-url http://127.0.0.1:8080/nginx_status")
        .doesNotContain("argos_h_");
    ApiResponse remote =
        admin.get(
            "/api/v1/admin/host-agents/config?server=a:9100&nginx_status_url=http://10.0.0.5/status");
    assertThat(remote.status()).isEqualTo(400);
    assertThat(remote.body()).contains("nginx_status_url").doesNotContain("10.0.0.5");
    assertThat(admin.get("/api/v1/admin/host-agents/config?server=a:9100&process=a%20b").status())
        .isEqualTo(400);
    assertThat(admin.get("/api/v1/admin/host-agents/config?server=bad").status()).isEqualTo(400);
  }

  @Test
  @Order(9)
  @DisplayName(
      "T-SV-689a: host_agent_up is 1 while the host reports and 0 once its last report is older"
          + " than 60 s; nginx_up is 1 for a reporting endpoint and 0 for a configured silent one")
  void liveness() throws Exception {
    Instant start = Instant.now().minusSeconds(3600);
    Instant at = CLOCK.instant().minusSeconds(2);
    Map<String, String> attrs =
        host("edge-it-1", "argos.nginx.watch", "127.0.0.1:8080,localhost:9090");
    Result r =
        otlp.export(
            token,
            request(
                resource(attrs, hostScrape(start, at, cpu(1, 1), 1)),
                nginx(host("edge-it-1"), "127.0.0.1:8080", start, at, 10, 10, 50, 4)));
    assertThat(r.accepted()).as(r.toString()).isTrue();
    long entity = entityOf("edge-it-1");
    HostAgentTracker tracker = server.bean(HostAgentTracker.class);
    tracker.tick();
    assertThat(awaitValue(entity, "host_agent_up", "{}", 1)).isEqualTo(1);
    awaitValue(entity, "nginx_up", "{\"nginx\": \"127.0.0.1:8080\"}", 1);
    awaitValue(entity, "nginx_connections_active", "{\"nginx\": \"127.0.0.1:8080\"}", 4);
    // the configured endpoint that never sends points is 0 once its first scrape time is over
    CLOCK.jumpTo(CLOCK.instant().plusSeconds(HostAgentTracker.NGINX_FIRST_SCRAPE_SECONDS + 5));
    tracker.tick();
    awaitValue(entity, "nginx_up", "{\"nginx\": \"localhost:9090\"}", 0);
    awaitValue(entity, "nginx_up", "{\"nginx\": \"127.0.0.1:8080\"}", 1);
    assertThat(hostRow("edge-it-1").path("status").asString()).isEqualTo("up");
    CLOCK.jumpTo(CLOCK.instant().plusSeconds(HostAgentTracker.UP_SECONDS + 10));
    tracker.tick();
    assertThat(awaitValue(entity, "host_agent_up", "{}", 0)).isZero();
    JsonNode row = hostRow("edge-it-1");
    assertThat(row.path("status").asString()).isEqualTo("down");
  }

  @Test
  @Order(10)
  @DisplayName(
      "T-SV-688b: retiring a host stops host_agent_up, audits HOST_AGENT_RETIRED; a report through"
          + " another host token is refused and the host stays retired; a report through its bound"
          + " token makes it active again")
  void retire() throws Exception {
    long entity = entityOf("edge-it-1");
    String id = Long.toUnsignedString(entity);
    assertThat(operator.put("/api/v1/admin/host-agents/" + id, Map.of("state", "retired")).status())
        .isEqualTo(403);
    assertThat(admin.put("/api/v1/admin/host-agents/" + id, Map.of("state", "gone")).status())
        .isEqualTo(400);
    assertThat(admin.put("/api/v1/admin/host-agents/123", Map.of("state", "retired")).status())
        .isEqualTo(404);
    ApiResponse r = admin.put("/api/v1/admin/host-agents/" + id, Map.of("state", "retired"));
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    assertThat(r.json().path("data").path("state").asString()).isEqualTo("retired");
    assertThat(AuditLog.rows(env, "HOST_AGENT_RETIRED")).anyMatch(a -> id.equals(a.targetId()));
    HostAgentTracker tracker = server.bean(HostAgentTracker.class);
    long before = pointCount(entity, "host_agent_up");
    tracker.tick();
    Thread.sleep(3000);
    assertThat(pointCount(entity, "host_agent_up")).isEqualTo(before);
    assertThat(hostRow("edge-it-1").path("status").asString()).isEqualTo("retired");
    // ADR-0011 C-339 (2): a retired host comes back only through the token it is bound to
    String other =
        admin
            .post("/api/v1/admin/host-agents/tokens", Map.of("name", "it-retire-other"))
            .json()
            .path("data")
            .path("token")
            .asString();
    Result refused =
        otlp.export(
            other,
            request(
                resource(
                    host("edge-it-1"),
                    hostScrape(
                        Instant.now().minusSeconds(3600),
                        CLOCK.instant().minusSeconds(1),
                        cpu(2, 2),
                        2))));
    assertThat(refused.code()).isEqualTo(Status.Code.OK);
    assertThat(refused.rejectedDataPoints()).isPositive();
    assertThat(refused.errorMessage()).contains("bound to another host token");
    assertThat(hostRow("edge-it-1").path("status").asString()).isEqualTo("retired");
    report("edge-it-1", Instant.now().minusSeconds(3600), CLOCK.instant().minusSeconds(1), 2, 2);
    assertThat(hostRow("edge-it-1").path("status").asString()).isEqualTo("up");
  }

  private static long pointCount(long entity, String name) {
    String v =
        env.clickHouse(Account.READER)
            .scalar(
                "SELECT count() FROM argos.metric_point WHERE entity_id = "
                    + Long.toUnsignedString(entity)
                    + " AND name = '"
                    + name
                    + "'")
            .strip();
    return v.isEmpty() ? 0 : Long.parseLong(v);
  }

  @Test
  @Order(11)
  @Tag("req:SEC-143")
  @DisplayName(
      "T-SEC-143a: the process sentinel (command line, arguments, owner, executable path) is in no"
          + " PostgreSQL row, no ClickHouse string column and no server log line")
  void processSentinelStoredNowhere() throws Exception {
    Thread.sleep(3000);
    for (List<Object> t :
        rows(
            "SELECT table_name FROM information_schema.tables WHERE table_schema = 'argos'"
                + " AND table_type = 'BASE TABLE'")) {
      String table = (String) t.get(0);
      List<List<Object>> hit =
          rows(
              "SELECT count(*) FROM argos.\"" + table + "\" x WHERE x::text LIKE ?",
              "%" + SENTINEL + "%");
      assertThat(((Number) hit.get(0).get(0)).longValue()).as("PostgreSQL " + table).isZero();
    }
    for (List<String> c :
        env.clickHouse(Account.READER)
            .rows(
                "SELECT table, name FROM system.columns WHERE database = 'argos'"
                    + " AND type LIKE '%String%' AND table NOT LIKE '.inner%'")) {
      String n =
          env.clickHouse(Account.READER)
              .scalar(
                  "SELECT count() FROM argos.`"
                      + c.get(0)
                      + "` WHERE position(toString(`"
                      + c.get(1)
                      + "`), '"
                      + SENTINEL
                      + "') > 0")
              .strip();
      assertThat(n).as("ClickHouse " + c).isIn("0", "");
    }
    assertThat(log.text()).doesNotContain(SENTINEL).doesNotContain("-Dpassword=");
    assertThat(log.text()).doesNotContain(token);
  }

  /** One request with an uptime point of each named host. */
  private static Result uptime(String t, List<String> hosts) {
    Instant now = Instant.now();
    List<ResourceMetrics> resources = new ArrayList<>();
    for (int i = 0; i < hosts.size(); i++) {
      resources.add(
          resource(host(hosts.get(i)), List.of(gauge("system.uptime", point(now, now, i)))));
    }
    return otlp.export(
        t, ExportMetricsServiceRequest.newBuilder().addAllResourceMetrics(resources).build());
  }

  @Test
  @Order(12)
  @DisplayName(
      "T-SV-687b: one host token adds at most 60 new hosts a minute and serves at most 1,000"
          + " hosts; the next host's points are rejected as partial success (ADR-0011 C-339 (3))")
  void hostsPerToken() {
    ApiResponse issued = admin.post("/api/v1/admin/host-agents/tokens", Map.of("name", "it-many"));
    String t = issued.json().path("data").path("token").asString();
    List<String> names = new ArrayList<>();
    for (int i = 0; i <= 1000; i++) {
      names.add(String.format("many-%04d", i));
    }
    Result first = uptime(t, names.subList(0, 61));
    assertThat(first.code()).as(first.toString()).isEqualTo(Status.Code.OK);
    assertThat(first.rejectedDataPoints()).isEqualTo(1);
    assertThat(first.errorMessage()).contains("more than 60 new hosts per minute");
    int next = 60;
    long rejected = 0;
    String message = null;
    while (next < names.size()) {
      CLOCK.jumpTo(CLOCK.instant().plusSeconds(61));
      List<String> chunk = names.subList(next, Math.min(names.size(), next + 60));
      Result r = uptime(t, chunk);
      assertThat(r.code()).as(r.toString()).isEqualTo(Status.Code.OK);
      rejected += r.rejectedDataPoints();
      message = r.errorMessage() == null || r.errorMessage().isEmpty() ? message : r.errorMessage();
      next += chunk.size();
    }
    assertThat(rejected).isEqualTo(1);
    assertThat(message).contains("more than 1000 hosts for one host token");
    // the host place of a retired host is free again
    long many0 = entityOf("many-0000");
    assertThat(
            admin
                .put(
                    "/api/v1/admin/host-agents/" + Long.toUnsignedString(many0),
                    Map.of("state", "retired"))
                .status())
        .isEqualTo(200);
    CLOCK.jumpTo(CLOCK.instant().plusSeconds(61));
    assertThat(uptime(t, List.of("many-1000")).accepted()).isTrue();
    Result reactivate = uptime(t, List.of("many-0000"));
    assertThat(reactivate.rejectedDataPoints()).isEqualTo(1);
    assertThat(reactivate.errorMessage()).contains("more than 1000 hosts for one host token");
  }

  @Test
  @Order(13)
  @Tag("req:SEC-142")
  @DisplayName(
      "T-SV-704: a host bound to one host token: reports through another token are rejected as"
          + " partial success (host_bound_to_other_token) with one HOST_AGENT_BINDING_REFUSED"
          + " record an hour; T-SV-705: the rebind API unbinds (the next token binds) or binds to"
          + " a given token, HOST_AGENT_REBOUND, 400/403/404")
  void binding() throws Exception {
    Instant start = Instant.now().minusSeconds(3600);
    report("bind-it-1", start, CLOCK.instant().minusSeconds(1), 1, 1);
    long entity = entityOf("bind-it-1");
    String id = Long.toUnsignedString(entity);
    JsonNode b =
        admin
            .post("/api/v1/admin/host-agents/tokens", Map.of("name", "it-bind-b"))
            .json()
            .path("data");
    String tokenB = b.path("token").asString();
    String idB = b.path("token_id").asString();
    String prefixB = b.path("prefix").asString();
    ExportMetricsServiceRequest req =
        request(
            resource(
                host("bind-it-1"),
                List.of(gauge("system.uptime", point(Instant.now(), Instant.now(), 7)))));
    for (int i = 0; i < 3; i++) {
      Result r = otlp.export(tokenB, req);
      assertThat(r.code()).isEqualTo(Status.Code.OK);
      assertThat(r.rejectedDataPoints()).isEqualTo(1);
      assertThat(r.errorMessage()).contains("bound to another host token");
    }
    Awaitility.await()
        .atMost(Duration.ofSeconds(30))
        .until(
            () ->
                AuditLog.rows(env, "HOST_AGENT_BINDING_REFUSED").stream()
                    .anyMatch(a -> "bind-it-1".equals(a.targetId())));
    Thread.sleep(2000);
    List<AuditLog.Row> refusals =
        AuditLog.rows(env, "HOST_AGENT_BINDING_REFUSED").stream()
            .filter(a -> "bind-it-1".equals(a.targetId()))
            .toList();
    assertThat(refusals).hasSize(1);
    assertThat(refusals.get(0).actorName()).isEqualTo(prefixB);
    assertThat(refusals.get(0).reason()).isEqualTo("host_bound_to_other_token");
    assertThat(refusals.get(0).after()).contains(tokenId).doesNotContain(tokenB);
    JsonNode row = agentRow("bind-it-1");
    assertThat(row.path("token_id").asString()).isEqualTo(tokenId);
    assertThat(row.path("bound_at").isNull()).isFalse();

    String rebind = "/api/v1/admin/host-agents/" + id + "/rebind";
    assertThat(operator.post(rebind, Map.of()).status()).isEqualTo(403);
    assertThat(admin.post("/api/v1/admin/host-agents/123/rebind", Map.of()).status())
        .isEqualTo(404);
    assertThat(admin.post(rebind, Map.of("token_id", "not-a-uuid")).status()).isEqualTo(400);
    ApiResponse unknown = admin.post(rebind, Map.of("token_id", UUID.randomUUID().toString()));
    assertThat(unknown.status()).isEqualTo(400);
    assertThat(unknown.body()).contains("not_found");
    JsonNode c =
        admin
            .post("/api/v1/admin/host-agents/tokens", Map.of("name", "it-bind-c"))
            .json()
            .path("data");
    assertThat(
            admin
                .delete("/api/v1/admin/host-agents/tokens/" + c.path("token_id").asString())
                .status())
        .isEqualTo(204);
    ApiResponse revoked = admin.post(rebind, Map.of("token_id", c.path("token_id").asString()));
    assertThat(revoked.status()).isEqualTo(400);
    assertThat(revoked.body()).contains("not_active");

    // unbind: the next accepted report binds the host to its token
    ApiResponse unbound = admin.post(rebind, Map.of());
    assertThat(unbound.status()).as(unbound.toString()).isEqualTo(200);
    assertThat(unbound.json().path("data").path("token_id").isNull()).isTrue();
    assertThat(otlp.export(tokenB, req).accepted()).isTrue();
    assertThat(agentRow("bind-it-1").path("token_id").asString()).isEqualTo(idB);
    Result a = otlp.export(token, req);
    assertThat(a.rejectedDataPoints()).isEqualTo(1);
    // bind to a given token now
    ApiResponse bound = admin.post(rebind, Map.of("token_id", tokenId));
    assertThat(bound.status()).as(bound.toString()).isEqualTo(200);
    assertThat(bound.json().path("data").path("token_id").asString()).isEqualTo(tokenId);
    assertThat(otlp.export(token, req).accepted()).isTrue();
    assertThat(otlp.export(tokenB, req).rejectedDataPoints()).isEqualTo(1);
    List<AuditLog.Row> rebound =
        AuditLog.rows(env, "HOST_AGENT_REBOUND").stream()
            .filter(r -> id.equals(r.targetId()))
            .toList();
    assertThat(rebound).hasSize(2);
    assertThat(rebound.get(0).after()).contains("unbound");
    assertThat(rebound.get(1).after()).contains("argos_h_");
    assertThat(AuditLog.all(env).toString()).doesNotContain(tokenB).doesNotContain(token);
  }

  private static JsonNode agentRow(String host) {
    for (JsonNode r : admin.get("/api/v1/admin/host-agents").json().path("data")) {
      if (r.path("host").asString().equals(host)) {
        return r;
      }
    }
    throw new AssertionError("no host agent row " + host);
  }

  @Test
  @Order(14)
  @Tag("req:SEC-142")
  @DisplayName(
      "T-SV-717: a host token expires after 365 days unless 1 to 3650 days or no_expiry is chosen"
          + " (both: 400); the token expiry gauge includes host tokens (ADR-0011 C-339 (5))")
  void tokenExpiry() {
    Instant now = CLOCK.instant();
    JsonNode d =
        admin
            .post("/api/v1/admin/host-agents/tokens", Map.of("name", "it-default-expiry"))
            .json()
            .path("data");
    Instant expires = Instant.parse(d.path("expires_at").asString());
    assertThat(Duration.between(now.plus(Duration.ofDays(365)), expires).abs())
        .isLessThan(Duration.ofMinutes(5));
    ApiResponse never =
        admin.post(
            "/api/v1/admin/host-agents/tokens", Map.of("name", "it-never", "no_expiry", true));
    assertThat(never.status()).isEqualTo(201);
    assertThat(never.json().path("data").path("expires_at").isNull()).isTrue();
    ApiResponse both =
        admin.post(
            "/api/v1/admin/host-agents/tokens",
            Map.of("name", "it-both", "no_expiry", true, "expires_in_days", 10));
    assertThat(both.status()).isEqualTo(400);
    assertThat(both.body()).contains("conflict");
    for (int days : new int[] {0, 3651}) {
      assertThat(
              admin
                  .post(
                      "/api/v1/admin/host-agents/tokens",
                      Map.of("name", "it-range", "expires_in_days", days))
                  .status())
          .isEqualTo(400);
    }
    io.argos.server.admin.token.TokenExpiryJob job =
        server.bean(io.argos.server.admin.token.TokenExpiryJob.class);
    job.refreshGauges();
    io.micrometer.core.instrument.MeterRegistry meters =
        server.bean(io.micrometer.core.instrument.MeterRegistry.class);
    io.micrometer.core.instrument.Gauge g =
        meters
            .find(io.argos.server.admin.token.TokenExpiryJob.SECONDS_GAUGE)
            .tag("token_prefix", d.path("prefix").asString())
            .gauge();
    assertThat(g).isNotNull();
    assertThat(g.value()).isGreaterThan(364 * 86_400.0).isLessThan(366 * 86_400.0);
  }

  /**
   * A clock at the real time plus an offset that only grows: time keeps running, and {@link
   * #jumpTo} skips idle time.
   */
  static final class OffsetClock extends Clock {
    private final AtomicLong offsetMillis = new AtomicLong();

    /** Moves the clock forward to {@code target} (never back). */
    void jumpTo(Instant target) {
      long ahead = target.toEpochMilli() - millis();
      if (ahead > 0) {
        offsetMillis.addAndGet(ahead);
      }
    }

    /** Registers this clock as the server's {@code Clock} bean. */
    Consumer<SpringApplication> installer() {
      return app ->
          app.addInitializers(
              (ConfigurableApplicationContext context) ->
                  context.getBeanFactory().registerSingleton("testClock", this));
    }

    @Override
    public long millis() {
      return System.currentTimeMillis() + offsetMillis.get();
    }

    @Override
    public Instant instant() {
      return Instant.ofEpochMilli(millis());
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }
  }
}
