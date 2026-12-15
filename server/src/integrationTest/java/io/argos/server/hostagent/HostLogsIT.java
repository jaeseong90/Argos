/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent;

import static io.argos.server.testing.hostagent.OtlpRequests.attr;
import static io.argos.server.testing.hostagent.OtlpRequests.host;
import static org.assertj.core.api.Assertions.assertThat;

import io.argos.proto.v1.AckStatus;
import io.argos.proto.v1.LogLevel;
import io.argos.server.auth.Role;
import io.argos.server.config.ArgosProperties;
import io.argos.server.config.CidrRange;
import io.argos.server.ops.migration.SchemaParameters;
import io.argos.server.otlp.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.argos.server.otlp.proto.common.v1.AnyValue;
import io.argos.server.otlp.proto.common.v1.KeyValueList;
import io.argos.server.otlp.proto.logs.v1.LogRecord;
import io.argos.server.otlp.proto.logs.v1.ResourceLogs;
import io.argos.server.otlp.proto.logs.v1.ScopeLogs;
import io.argos.server.otlp.proto.resource.v1.Resource;
import io.argos.server.privacy.deletion.DeletionQueries;
import io.argos.server.privacy.deletion.DeletionQueries.Ip;
import io.argos.server.privacy.deletion.DeletionQueries.UserId;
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
import io.argos.server.testing.hostagent.OtlpClient;
import io.argos.server.testing.hostagent.OtlpClient.LogResult;
import io.argos.storage.clickhouse.Account;
import io.grpc.Status;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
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
 * The host agent's logs on the real server with PostgreSQL and ClickHouse (ADR-0011 C-340, docs/23
 * sections 2.2 to 6, SEC-142, SEC-143): OTLP log records of a fake host agent over the collector's
 * TLS port with a host token reach the {@code logs} table with the host entity, source, file and
 * attributes and the {@code /logs} API; nginx access lines become the {@code nginx_} log metrics;
 * the server masks seeded secrets and addresses; host lines follow the host entity's teams and
 * application lines keep their application scope; the limits refuse and count.
 *
 * <p>The server runs with a host log budget of 2 lines a second (120 lines of burst) so that the
 * budget refusal can be reached with a small request.
 */
@Tag("integration")
@Tag("req:C-340")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class HostLogsIT {

  private static final Duration WAIT = Duration.ofSeconds(45);
  private static final DateTimeFormatter TIME_LOCAL =
      DateTimeFormatter.ofPattern("dd/MMM/yyyy:HH:mm:ss Z", Locale.ENGLISH)
          .withZone(ZoneOffset.UTC);
  private static final DateTimeFormatter ERROR_TIME =
      DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss", Locale.ENGLISH).withZone(ZoneOffset.UTC);

  /** Seeds that must never be stored (16 §6, SEC-143). */
  private static final List<String> SEEDS =
      List.of(
          "argos.seed.hostlog@example.com",
          "ARGOSSEEDPW1",
          "ARGOSSEEDBEARER1abcdef",
          "ARGOSSEEDUSER",
          "ARGOSSEEDQUERY",
          "ARGOSSEEDREF",
          "ARGOSSEEDJOURNALPW",
          "ARGOSSEEDCMDLINE",
          "4111 1111 1111 1111",
          "203.0.113.77");

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ApiTestClient admin;
  private static ApiTestClient member;
  private static ApiTestClient outsider;
  private static OtlpClient otlp;
  private static FakeAgent agent;
  private static int appId;
  private static String teamToken;
  private static String plainToken;
  private static long host1;
  private static Instant from;

  @BeforeAll
  static void start() throws Exception {
    env = ServerTestEnvironment.start();
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("argos.ratelimit.login-per-ip-per-minute", "100000");
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    p.put("argos.ratelimit.export-per-user-per-minute", "100000");
    p.put("argos.host-agent.log-lines-per-host-per-second", "2");
    server = ArgosTestServer.start(env, p);
    TestUsers users = new TestUsers(env);
    admin = login(users.create(Role.ADMIN, o -> o.mustChangePassword(false)));
    TestUsers.TestUser m = users.create(Role.VIEWER, o -> o.mustChangePassword(false));
    TestUsers.TestUser o = users.create(Role.VIEWER, x -> x.mustChangePassword(false));
    sql("UPDATE argos.users SET app_scope = 'listed' WHERE id = ?", m.id());
    sql("UPDATE argos.users SET app_scope = 'listed' WHERE id = ?", o.id());
    member = login(m);
    outsider = login(o);
    UUID team = UUID.randomUUID();
    sql("INSERT INTO argos.teams (id, name) VALUES (?, ?)", team, "c340-logs");
    sql("INSERT INTO argos.team_members (team_id, user_id) VALUES (?, ?)", team, m.id());
    teamToken = issue(Map.of("name", "it-logs-team", "teams", List.of(team.toString())));
    plainToken = issue(Map.of("name", "it-logs-plain"));
    otlp = OtlpClient.tls(server.collectorPort(), env.collectorCaCertificate());

    String app = "host-logs-it-app";
    AgentTokens.IssuedToken token;
    try (Connection c = env.connect(PgAccount.APP)) {
      token = AgentTokens.issue(c, AgentTokens.ensureApp(c, app, "prod"));
    }
    appId = token.appId();
    agent =
        FakeAgent.builder(
                AgentChannels.tls(
                    "localhost", server.collectorPort(), env.collectorCaCertificate()))
            .ownsChannel(true)
            .token(token.token())
            .appName(app)
            .instanceName(app + "-1:8080")
            .clock(AgentClock.system())
            .callDeadline(Duration.ofSeconds(30))
            .build();
    from = Instant.now().minus(Duration.ofMinutes(10));
  }

  @AfterAll
  static void stop() {
    if (agent != null) {
      agent.close();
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

  private static ApiTestClient login(TestUsers.TestUser user) {
    ApiTestClient c = server.client();
    ApiResponse r = c.login(user.username(), user.password());
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    return c;
  }

  private static String issue(Map<String, Object> body) {
    Map<String, Object> b = new HashMap<>(body);
    b.put("expires_in_days", 30);
    ApiResponse r = admin.post("/api/v1/admin/host-agents/tokens", b);
    assertThat(r.status()).as(r.toString()).isEqualTo(201);
    return r.json().path("data").path("token").asString();
  }

  private static void sql(String statement, Object... args) throws Exception {
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps = c.prepareStatement(statement)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      ps.executeUpdate();
    }
  }

  private static List<String> column(String statement, Object... args) throws Exception {
    try (Connection c = env.connect(PgAccount.OWNER);
        PreparedStatement ps = c.prepareStatement(statement)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      List<String> out = new ArrayList<>();
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(rs.getString(1));
        }
      }
      return out;
    }
  }

  private static long entityOf(String hostName) {
    Awaitility.await()
        .atMost(WAIT)
        .pollInterval(Duration.ofMillis(500))
        .until(
            () ->
                !column(
                        "SELECT entity_id::text FROM argos.host_agents WHERE host_name = ?",
                        hostName)
                    .isEmpty());
    try {
      return Long.parseLong(
          column("SELECT entity_id::text FROM argos.host_agents WHERE host_name = ?", hostName)
              .get(0));
    } catch (Exception e) {
      throw new AssertionError(e);
    }
  }

  private static long nanos(Instant at) {
    return TimeUnit.MILLISECONDS.toNanos(at.toEpochMilli());
  }

  private static LogRecord text(String source, String file, String body) {
    LogRecord.Builder r =
        LogRecord.newBuilder()
            .setObservedTimeUnixNano(nanos(Instant.now()))
            .setBody(AnyValue.newBuilder().setStringValue(body))
            .addAttributes(attr("argos.source", source));
    if (file != null) {
      r.addAttributes(attr("log.file.path", file));
    }
    return r.build();
  }

  private static LogRecord journal(Map<String, String> fields) {
    KeyValueList.Builder kv = KeyValueList.newBuilder();
    fields.forEach((k, v) -> kv.addValues(attr(k, v)));
    return LogRecord.newBuilder()
        .setObservedTimeUnixNano(nanos(Instant.now()))
        .setBody(AnyValue.newBuilder().setKvlistValue(kv))
        .addAttributes(attr("argos.source", "journald"))
        .build();
  }

  private static ResourceLogs resource(String hostName, List<LogRecord> records) {
    Resource.Builder r = Resource.newBuilder();
    host(hostName, "argos.env", "prod").forEach((k, v) -> r.addAttributes(attr(k, v)));
    return ResourceLogs.newBuilder()
        .setResource(r)
        .addScopeLogs(ScopeLogs.newBuilder().addAllLogRecords(records))
        .build();
  }

  private static ExportLogsServiceRequest request(ResourceLogs... resources) {
    return ExportLogsServiceRequest.newBuilder().addAllResourceLogs(List.of(resources)).build();
  }

  private static Map<String, Object> body(Map<String, Object> filters) {
    Map<String, Object> b = new HashMap<>();
    b.put("from", from.toString());
    b.put("to", Instant.now().plus(Duration.ofMinutes(2)).toString());
    b.put("filters", filters);
    b.put("limit", 500);
    return b;
  }

  private static List<JsonNode> search(ApiTestClient client, Map<String, Object> filters) {
    ApiResponse r = client.post("/api/v1/logs/search", body(filters));
    assertThat(r.status()).as(r.body()).isEqualTo(200);
    List<JsonNode> rows = new ArrayList<>();
    r.json().path("data").forEach(rows::add);
    return rows;
  }

  private static List<JsonNode> awaitRows(
      ApiTestClient client, Map<String, Object> filters, int count) {
    List<List<JsonNode>> seen = new ArrayList<>();
    Awaitility.await()
        .atMost(WAIT)
        .pollInterval(Duration.ofMillis(500))
        .until(
            () -> {
              seen.clear();
              seen.add(search(client, filters));
              return seen.get(0).size() >= count;
            });
    return seen.get(0);
  }

  private static JsonNode bySource(List<JsonNode> rows, String source) {
    return rows.stream()
        .filter(r -> r.path("source").asString().equals(source))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no " + source + " row in " + rows));
  }

  private static double counter(String name, String reason) {
    Counter c = server.bean(MeterRegistry.class).find(name).tag("reason", reason).counter();
    return c == null ? 0 : c.count();
  }

  private static String chText(String sql) {
    StringBuilder out = new StringBuilder();
    for (List<String> row : env.clickHouse(Account.READER).rows(sql)) {
      out.append(String.join("\t", row)).append('\n');
    }
    return out.toString();
  }

  // --- tests ------------------------------------------------------------------------------------

  @Test
  @Order(1)
  @DisplayName(
      "T-SV-766: OTLP logs of a host agent (a named --log file with a stack trace, an nginx"
          + " access and an nginx error line, a journal entry) reach the logs table with the host"
          + " entity, source, file and attributes, and the /logs API (search, filters, histogram,"
          + " facets, CSV) with the host name; nginx access lines become nginx_http_requests,"
          + " nginx_request_time and nginx_http_5xx_percent of the host")
  void hostLinesReachLogs() throws Exception {
    Instant now = Instant.now();
    List<LogRecord> records =
        List.of(
            text(
                "tomcat",
                "/opt/shop/logs/catalina.out",
                """
                SEVERE [main] Request failed
                java.lang.IllegalStateException: order is closed
                \tat com.shop.Orders.close(Orders.java:88)
                """),
            text(
                "nginx",
                "/var/log/nginx/access.log",
                "203.0.113.7 - - ["
                    + TIME_LOCAL.format(now)
                    + "] \"GET /api/orders?id=42 HTTP/1.1\" 502 157 \"-\" \"curl/8.5\""
                    + " rt=0.250 ua=\"10.0.1.5:8080\" us=\"502\""),
            text(
                "nginx_error",
                "/var/log/nginx/error.log",
                ERROR_TIME.format(now)
                    + " [error] 12#12: *34 connect() failed (111: Connection refused) while"
                    + " connecting to upstream, client: 203.0.113.7, server: shop, request: \"GET"
                    + " /api/orders HTTP/1.1\", upstream: \"http://10.0.1.5:8080/api/orders\""),
            journal(
                Map.of(
                    "MESSAGE", "Started nightly job",
                    "PRIORITY", "6",
                    "SYSLOG_IDENTIFIER", "systemd",
                    "_SYSTEMD_UNIT", "nightly.service")));
    LogResult r = otlp.exportLogs(teamToken, request(resource("logs-host-1", records)));
    assertThat(r.accepted()).as(r.toString()).isTrue();
    host1 = entityOf("logs-host-1");
    String hostId = Long.toUnsignedString(host1);

    List<JsonNode> rows = awaitRows(admin, Map.of("host_entity_id", List.of(hostId)), 4);
    assertThat(rows).hasSize(4);
    assertThat(rows).allMatch(x -> x.path("host_entity_id").asString().equals(hostId));
    assertThat(rows).allMatch(x -> x.path("host").asString().equals("logs-host-1"));
    assertThat(rows).allMatch(x -> x.path("app_id").asInt() == 0);
    JsonNode file = bySource(rows, "tomcat");
    assertThat(file.path("file").asString()).isEqualTo("/opt/shop/logs/catalina.out");
    assertThat(file.path("level").asString()).isEqualTo("ERROR");
    assertThat(file.path("message").asString()).isEqualTo("SEVERE [main] Request failed");
    assertThat(file.path("exception_class").asString())
        .isEqualTo("java.lang.IllegalStateException");
    JsonNode access = bySource(rows, "nginx");
    assertThat(access.path("level").asString()).isEqualTo("ERROR");
    assertThat(access.path("attributes").path("http.status").asString()).isEqualTo("502");
    assertThat(access.path("attributes").path("http.path").asString()).isEqualTo("/api/orders");
    assertThat(access.path("attributes").path("network.client.ip").asString())
        .isEqualTo("203.0.113.0");
    assertThat(access.path("attributes").path("nginx.request_time").asString()).isEqualTo("0.250");
    assertThat(access.path("attributes").path("nginx.upstream_addr").asString())
        .isEqualTo("10.0.1.0:8080");
    JsonNode error = bySource(rows, "nginx_error");
    assertThat(error.path("attributes").path("nginx.upstream_failure").asString())
        .isEqualTo("connection_refused");
    JsonNode journal = bySource(rows, "journald");
    assertThat(journal.path("logger").asString()).isEqualTo("systemd");
    assertThat(journal.path("level").asString()).isEqualTo("INFO");
    assertThat(journal.path("attributes").path("journald.unit").asString())
        .isEqualTo("nightly.service");

    // the ClickHouse rows themselves
    assertThat(
            chText(
                "SELECT source, file, app_id, instance_id FROM argos.logs WHERE entity_id = "
                    + hostId
                    + " ORDER BY source"))
        .isEqualTo(
            """
            journald\t\t0\t0
            nginx\t/var/log/nginx/access.log\t0\t0
            nginx_error\t/var/log/nginx/error.log\t0\t0
            tomcat\t/opt/shop/logs/catalina.out\t0\t0
            """);

    // filters
    Map<String, Object> host = Map.of("host_entity_id", List.of(hostId));
    Map<String, Object> nginxOnly = new HashMap<>(host);
    nginxOnly.put("source", List.of("nginx", "nginx_error"));
    assertThat(search(admin, nginxOnly)).hasSize(2);
    Map<String, Object> filePrefix = new HashMap<>(host);
    filePrefix.put("file", "/opt/shop/");
    assertThat(search(admin, filePrefix))
        .singleElement()
        .satisfies(x -> assertThat(x.path("source").asString()).isEqualTo("tomcat"));
    Map<String, Object> word = new HashMap<>(host);
    word.put("q", "nightly");
    assertThat(search(admin, word)).hasSize(1);

    ApiResponse histogram = admin.post("/api/v1/logs/histogram", body(host));
    assertThat(histogram.status()).as(histogram.body()).isEqualTo(200);
    long total = 0;
    for (JsonNode b : histogram.json().path("data").path("buckets")) {
      total += b.path("error").asLong() + b.path("warn").asLong() + b.path("info").asLong();
    }
    assertThat(total).isEqualTo(4);

    ApiResponse facets =
        admin.get(
            "/api/v1/logs/facets?from="
                + from
                + "&to="
                + Instant.now().plus(Duration.ofMinutes(2)));
    assertThat(facets.status()).as(facets.body()).isEqualTo(200);
    String f = facets.json().path("data").toString();
    assertThat(f)
        .contains("\"nginx_error\"")
        .contains("\"journald\"")
        .contains("/opt/shop/logs/catalina.out")
        .contains(hostId)
        .contains("logs-host-1");

    ApiResponse csv = admin.post("/api/v1/logs/export", body(host));
    assertThat(csv.status()).as(csv.body()).isEqualTo(200);
    assertThat(csv.body()).contains("logs-host-1").contains("nginx_error").contains("catalina.out");

    // log-based nginx metrics (bucket closes 15 s after its start, job every 10 s): a second host
    // sends ten access lines of one second, one of them a 503
    List<LogRecord> busy = new ArrayList<>();
    for (int i = 0; i < 10; i++) {
      busy.add(
          text(
              "nginx",
              "/var/log/nginx/access.log",
              "203.0.113.8 - - ["
                  + TIME_LOCAL.format(now)
                  + "] \"GET /api/items HTTP/1.1\" "
                  + (i == 0 ? 503 : 200)
                  + " 10 \"-\" \"curl/8.5\" rt=0.010"));
    }
    LogResult busyResult = otlp.exportLogs(teamToken, request(resource("logs-host-busy", busy)));
    assertThat(busyResult.accepted()).as(busyResult.toString()).isTrue();
    String busyId = Long.toUnsignedString(entityOf("logs-host-busy"));
    Awaitility.await()
        .atMost(Duration.ofSeconds(60))
        .pollInterval(Duration.ofSeconds(1))
        .until(
            () ->
                !chText(
                            "SELECT name FROM argos.metric_point WHERE entity_id = "
                                + busyId
                                + " AND name = 'nginx_http_5xx_percent'")
                        .isEmpty()
                    && !chText(
                            "SELECT name FROM argos.metric_point WHERE entity_id = "
                                + hostId
                                + " AND name = 'nginx_request_time'")
                        .isEmpty());
    assertThat(
            chText(
                "SELECT name, sum(value) FROM argos.metric_point WHERE entity_id = "
                    + busyId
                    + " AND name IN ('nginx_http_requests', 'nginx_http_5xx_percent')"
                    + " GROUP BY name ORDER BY name"))
        .isEqualTo("nginx_http_5xx_percent\t10\nnginx_http_requests\t10\n");
    // one response in ten seconds is counted but gets no 5xx share (a quiet host is not 100 %)
    assertThat(
            chText(
                "SELECT name, sum(value) FROM argos.metric_point WHERE entity_id = "
                    + hostId
                    + " AND name IN ('nginx_http_requests', 'nginx_http_5xx_percent')"
                    + " GROUP BY name ORDER BY name"))
        .isEqualTo("nginx_http_requests\t1\n");
    assertThat(
            chText(
                "SELECT count() FROM argos.metric_point WHERE entity_id = "
                    + hostId
                    + " AND name = 'nginx_request_time'"))
        .isEqualTo("3\n");
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SV-767 (SEC-143, 16 §6): seeded secrets, an e-mail address, a card number, the remote"
          + " user, query values, the client address and journal fields other than the message"
          + " are stored nowhere in the host's log rows")
  void masking() throws Exception {
    Instant now = Instant.now();
    List<LogRecord> records =
        List.of(
            text(
                "app",
                "/var/log/app/app.log",
                "ERROR login failed for argos.seed.hostlog@example.com password=ARGOSSEEDPW1"
                    + " Authorization: Bearer ARGOSSEEDBEARER1abcdef card 4111 1111 1111 1111"),
            text(
                "nginx",
                "/var/log/nginx/access.log",
                "203.0.113.77 - ARGOSSEEDUSER ["
                    + TIME_LOCAL.format(now)
                    + "] \"GET /search?q=ARGOSSEEDQUERY HTTP/1.1\" 200 10"
                    + " \"https://shop.example/?ref=ARGOSSEEDREF\" \"curl/8.5\""),
            journal(
                Map.of(
                    "MESSAGE", "token check password=ARGOSSEEDJOURNALPW",
                    "PRIORITY", "4",
                    "_SYSTEMD_UNIT", "app.service",
                    "_CMDLINE", "/usr/bin/app --secret ARGOSSEEDCMDLINE")));
    LogResult r = otlp.exportLogs(teamToken, request(resource("logs-host-2", records)));
    assertThat(r.accepted()).as(r.toString()).isTrue();
    long host2 = entityOf("logs-host-2");
    String hostId = Long.toUnsignedString(host2);
    awaitRows(admin, Map.of("host_entity_id", List.of(hostId)), 3);
    String stored = chText("SELECT * FROM argos.logs WHERE entity_id = " + hostId);
    assertThat(stored).contains("<email>").contains("password=****").contains("203.0.113.0");
    for (String seed : SEEDS) {
      assertThat(stored).as(seed).doesNotContain(seed);
    }
    String api = search(admin, Map.of("host_entity_id", List.of(hostId))).toString();
    for (String seed : SEEDS) {
      assertThat(api).as(seed).doesNotContain(seed);
    }
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SV-768: host lines follow the host entity's teams (a member of the token's team sees"
          + " them, a viewer outside it sees none, even naming the host) and application lines"
          + " keep their application scope (only a caller who sees the application reads them)")
  void visibility() throws Exception {
    // connected here: a session idle since the class started would be gone
    assertThat(agent.connect().accepted()).isTrue();
    long now = System.currentTimeMillis();
    CallResult sent =
        agent.sendLogs(
            agent
                .batches()
                .logs(
                    List.of(
                        io.argos.proto.v1.LogRecord.newBuilder()
                            .setTsMs(now - 1_000)
                            .setLevel(LogLevel.LOG_LEVEL_WARN)
                            .setLogger("com.shop.Cart")
                            .setThread("main")
                            .setMessage("java line of the app")
                            .build())));
    assertThat(sent.ackStatus()).as(sent.toString()).isEqualTo(AckStatus.ACK_OK);
    awaitRows(admin, Map.of("app_id", List.of(appId)), 1);

    String hostId = Long.toUnsignedString(host1);
    // the team binding is written by the tracker's writer
    List<JsonNode> seen = awaitRows(member, Map.of("host_entity_id", List.of(hostId)), 4);
    assertThat(seen).allMatch(x -> x.path("host_entity_id").asString().equals(hostId));
    List<JsonNode> memberAll = search(member, Map.of());
    assertThat(memberAll).isNotEmpty().allMatch(x -> x.path("app_id").asInt() == 0);
    assertThat(memberAll).noneMatch(x -> x.path("source").asString().equals("java"));
    assertThat(search(member, Map.of("app_id", List.of(appId)))).isEmpty();

    assertThat(search(outsider, Map.of())).isEmpty();
    assertThat(search(outsider, Map.of("host_entity_id", List.of(hostId)))).isEmpty();
    ApiResponse outsiderFacets =
        outsider.get(
            "/api/v1/logs/facets?from="
                + from
                + "&to="
                + Instant.now().plus(Duration.ofMinutes(2)));
    assertThat(outsiderFacets.status()).isEqualTo(200);
    assertThat(outsiderFacets.json().path("data").path("hosts")).isEmpty();
    assertThat(outsiderFacets.body()).doesNotContain("logs-host-1");

    List<JsonNode> adminAll = search(admin, Map.of());
    assertThat(adminAll).anyMatch(x -> x.path("source").asString().equals("java"));
    assertThat(adminAll).anyMatch(x -> x.path("host").asString().equals("logs-host-1"));
    JsonNode java =
        adminAll.stream()
            .filter(x -> x.path("source").asString().equals("java"))
            .findFirst()
            .orElseThrow();
    assertThat(java.path("app_id").asInt()).isEqualTo(appId);
    assertThat(java.path("host_entity_id").isNull() || java.path("host_entity_id").isMissingNode())
        .isTrue();

    // the application endpoint keeps the application scope
    int status = member.post("/api/v1/apps/" + appId + "/logs/search", body(Map.of())).status();
    assertThat(status).isIn(403, 404);
    ApiResponse hostFilterOnApp =
        admin.post(
            "/api/v1/apps/" + appId + "/logs/search",
            body(Map.of("host_entity_id", List.of(hostId))));
    assertThat(hostFilterOnApp.status()).isEqualTo(400);
  }

  @Test
  @Order(4)
  @DisplayName(
      "T-SV-769: limits: more than 10,000 records or more than a full host budget is refused"
          + " without retry; lines beyond the host's budget are refused with a retry delay and"
          + " nothing of the request is kept; no token is UNAUTHENTICATED; a host bound to another"
          + " token and a resource without host.name are rejected in the partial success; every"
          + " refusal is counted")
  void limits() throws Exception {
    double records = counter("argos.collector.rejected", "host_log_records");
    List<LogRecord> many = new ArrayList<>();
    for (int i = 0; i < 10_001; i++) {
      many.add(text("app", "/var/log/app/a.log", "line " + i));
    }
    LogResult tooMany = otlp.exportLogs(teamToken, request(resource("logs-host-4", many)));
    assertThat(tooMany.code()).isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
    assertThat(tooMany.retryDelaySeconds()).isEqualTo(-1);
    LogResult beyondBurst =
        otlp.exportLogs(teamToken, request(resource("logs-host-4", many.subList(0, 121))));
    assertThat(beyondBurst.code()).isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
    assertThat(beyondBurst.retryDelaySeconds()).isEqualTo(-1);
    assertThat(counter("argos.collector.rejected", "host_log_records")).isEqualTo(records + 2);

    double hostRate = counter("argos.collector.rejected", "host_log_host_rate");
    LogResult first =
        otlp.exportLogs(teamToken, request(resource("logs-host-4", many.subList(0, 100))));
    assertThat(first.accepted()).as(first.toString()).isTrue();
    LogResult second =
        otlp.exportLogs(teamToken, request(resource("logs-host-4", many.subList(100, 200))));
    assertThat(second.code()).as(second.toString()).isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
    assertThat(second.retryDelaySeconds()).isEqualTo(5);
    assertThat(counter("argos.collector.rejected", "host_log_host_rate")).isEqualTo(hostRate + 1);
    String host4 = Long.toUnsignedString(entityOf("logs-host-4"));
    awaitRows(admin, Map.of("host_entity_id", List.of(host4)), 100);
    Thread.sleep(2_000);
    assertThat(chText("SELECT count() FROM argos.logs WHERE entity_id = " + host4))
        .isEqualTo("100\n");

    LogResult anonymous =
        otlp.exportLogs(null, request(resource("logs-host-5", many.subList(0, 1))));
    assertThat(anonymous.code()).isEqualTo(Status.Code.UNAUTHENTICATED);

    double bound = counter("argos.collector.rejected", "host_bound_to_other_token");
    double noName = counter("argos.collector.rejected", "host_no_host_name");
    ResourceLogs nameless =
        ResourceLogs.newBuilder()
            .addScopeLogs(ScopeLogs.newBuilder().addLogRecords(many.get(0)))
            .build();
    LogResult other =
        otlp.exportLogs(plainToken, request(resource("logs-host-1", many.subList(0, 2)), nameless));
    assertThat(other.code()).isEqualTo(Status.Code.OK);
    assertThat(other.rejectedLogRecords()).isEqualTo(3);
    assertThat(other.errorMessage()).contains("bound to another host token").contains("host.name");
    assertThat(counter("argos.collector.rejected", "host_bound_to_other_token"))
        .isEqualTo(bound + 1);
    assertThat(counter("argos.collector.rejected", "host_no_host_name")).isEqualTo(noName + 1);
    assertThat(
            chText(
                "SELECT count() FROM argos.logs WHERE entity_id = " + Long.toUnsignedString(host1)))
        .isEqualTo("4\n");
  }

  @Test
  @Order(5)
  @DisplayName(
      "T-SV-760 (ClickHouse): the privacy deletion's logs condition reaches host lines by"
          + " attribute: an IPv6 client stored shortened and masked, an IPv4 address inside the"
          + " forwarded-for list, a user id as a whole attribute value; the subjects of other hosts'"
          + " lines match nothing")
  void privacyDeletionReachesAttributes() throws Exception {
    Instant now = Instant.now();
    List<LogRecord> records =
        List.of(
            text(
                "nginx",
                "/var/log/nginx/access.log",
                "2001:db8:77:1::5 - - ["
                    + TIME_LOCAL.format(now)
                    + "] \"GET /a HTTP/1.1\" 200 1 \"-\" \"curl/8.5\""),
            text(
                "nginx",
                "/var/log/nginx/access.log",
                "10.9.9.9 - - ["
                    + TIME_LOCAL.format(now)
                    + "] \"GET /b HTTP/1.1\" 200 1 \"-\" \"curl/8.5\" \"198.51.100.23\""),
            journal(
                Map.of(
                    "MESSAGE", "checkout done", "PRIORITY", "6", "SYSLOG_IDENTIFIER", "user4711")));
    LogResult r = otlp.exportLogs(teamToken, request(resource("logs-host-6", records)));
    assertThat(r.accepted()).as(r.toString()).isTrue();
    String host6 = Long.toUnsignedString(entityOf("logs-host-6"));
    awaitRows(admin, Map.of("host_entity_id", List.of(host6)), 3);

    SchemaParameters params = SchemaParameters.from(server.bean(ArgosProperties.class));
    LocalDate day = LocalDate.ofInstant(now, ZoneOffset.UTC);
    assertThat(
            count(params, day, new Ip(CidrRange.literal("2001:db8:77:1::5").orElseThrow()), host6))
        .isEqualTo(1);
    assertThat(count(params, day, new Ip(CidrRange.literal("198.51.100.23").orElseThrow()), host6))
        .isEqualTo(1);
    assertThat(count(params, day, new Ip(CidrRange.literal("192.0.2.99").orElseThrow()), host6))
        .isZero();
    // in the identifier attribute only, not in the message
    assertThat(count(params, day, new UserId("user4711", Map.of()), host6)).isEqualTo(1);
    assertThat(count(params, day, new UserId("nobody", Map.of()), host6)).isZero();
  }

  @Test
  @Order(6)
  @Tag("req:C-345")
  @DisplayName(
      "T-SV-848: the host_entity_id filter of /logs also reads the Java agent lines of the"
          + " instances that run on the host (runs_on, as the host page lists them, ADR-0011 C-345"
          + " (6)) in search, histogram and export; the lines keep their application scope (a"
          + " member who sees the host but not the application reads only the host lines, a"
          + " viewer outside both nothing); an instance on another host stays out")
  void javaLinesOfTheHostsInstances() throws Exception {
    String app = "host-logs-it-on-host";
    AgentTokens.IssuedToken token;
    try (Connection c = env.connect(PgAccount.APP)) {
      token = AgentTokens.issue(c, AgentTokens.ensureApp(c, app, "prod"));
    }
    String hostId = Long.toUnsignedString(host1);
    Map<String, Object> host = Map.of("host_entity_id", List.of(hostId));
    try (FakeAgent onHost =
        FakeAgent.builder(
                AgentChannels.tls(
                    "localhost", server.collectorPort(), env.collectorCaCertificate()))
            .ownsChannel(true)
            .token(token.token())
            .appName(app)
            .instanceName(app + "-1:8080")
            .hello(h -> h.setHost("logs-host-1"))
            .clock(AgentClock.system())
            .callDeadline(Duration.ofSeconds(30))
            .build()) {
      assertThat(onHost.connect().accepted()).isTrue();
      int instanceId = onHost.instanceId();
      Awaitility.await()
          .atMost(WAIT)
          .pollInterval(Duration.ofMillis(500))
          .until(
              () ->
                  admin
                      .get("/api/v1/hosts/" + hostId)
                      .json()
                      .path("data")
                      .path("instances")
                      .toString()
                      .contains(app + "-1:8080"));
      long now = System.currentTimeMillis();
      CallResult sent =
          onHost.sendLogs(
              onHost
                  .batches()
                  .logs(
                      List.of(
                          io.argos.proto.v1.LogRecord.newBuilder()
                              .setTsMs(now - 1_000)
                              .setLevel(LogLevel.LOG_LEVEL_ERROR)
                              .setLogger("com.shop.Stock")
                              .setThread("main")
                              .setMessage("java line on the host")
                              .build())));
      assertThat(sent.ackStatus()).as(sent.toString()).isEqualTo(AckStatus.ACK_OK);
      // the first application's line (T-SV-768) is in the range; its instance runs on fake-host
      assertThat(search(admin, Map.of("app_id", List.of(appId)))).isNotEmpty();

      List<List<JsonNode>> seen = new ArrayList<>();
      Awaitility.await()
          .atMost(WAIT)
          .pollInterval(Duration.ofMillis(500))
          .until(
              () -> {
                seen.clear();
                seen.add(search(admin, host));
                return seen.get(0).stream()
                    .anyMatch(x -> x.path("message").asString().equals("java line on the host"));
              });
      List<JsonNode> rows = seen.get(0);
      JsonNode java =
          rows.stream()
              .filter(x -> x.path("message").asString().equals("java line on the host"))
              .findFirst()
              .orElseThrow();
      assertThat(java.path("source").asString()).isEqualTo("java");
      assertThat(java.path("app_id").asInt()).isEqualTo(token.appId());
      assertThat(java.path("instance_id").asInt()).isEqualTo(instanceId);
      assertThat(rows)
          .as("host lines of the host are still there")
          .anyMatch(x -> x.path("app_id").asInt() == 0);
      assertThat(rows)
          .as("an instance on another host is not on this host")
          .noneMatch(x -> x.path("app_id").asInt() == appId);

      ApiResponse histogram = admin.post("/api/v1/logs/histogram", body(host));
      assertThat(histogram.status()).as(histogram.body()).isEqualTo(200);
      long total = 0;
      for (JsonNode b : histogram.json().path("data").path("buckets")) {
        total += b.path("error").asLong() + b.path("warn").asLong() + b.path("info").asLong();
      }
      assertThat(total).as("the histogram counts the same lines").isEqualTo(rows.size());
      ApiResponse csv = admin.post("/api/v1/logs/export", body(host));
      assertThat(csv.status()).as(csv.body()).isEqualTo(200);
      assertThat(csv.body())
          .contains("java line on the host")
          .doesNotContain("java line of the app");

      // the member sees the host (its team) but not the application: host lines only
      List<JsonNode> memberRows = search(member, host);
      assertThat(memberRows).isNotEmpty().allMatch(x -> x.path("app_id").asInt() == 0);
      assertThat(search(outsider, host)).isEmpty();
    }
  }

  private static long count(
      SchemaParameters params, LocalDate day, DeletionQueries.Subject subject, String entity) {
    String condition = DeletionQueries.logsCondition(params, day, subject, null, "0", "");
    return env.clickHouse(Account.READER)
        .scalarLong(
            DeletionQueries.countLogs(params, day, condition + " AND entity_id = " + entity));
  }
}
