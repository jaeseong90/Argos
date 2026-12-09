/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.jdbc;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.proto.v1.AckStatus;
import io.argos.proto.v1.AgentEvent;
import io.argos.proto.v1.AgentEventType;
import io.argos.proto.v1.MetricKind;
import io.argos.proto.v1.ProfileStep;
import io.argos.proto.v1.TransactionRecord;
import io.argos.server.auth.Role;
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
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import tools.jackson.databind.JsonNode;

/**
 * T-SV-363a~d (ADR-0011 C-310, 14 §4.8): {@code GET /apps/{id}/jdbc-issues}, the {@code jdbc_issue}
 * filter of the XLog and the transaction search, the {@code JDBC_ISSUE} steps of the transaction
 * detail and {@code retention_exceeded}, on the whole server with a protocol-level fake agent and
 * real PostgreSQL and ClickHouse. T-SEC-128 (API side): no response carries a bind value or raw SQL
 * text beyond the normalized statement.
 */
@Tag("integration")
@Tag("req:C-310")
@Tag("req:SEC-128")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class JdbcIssuesApiIT {

  private static final String POOL = "HikariPool-1";
  private static final String DB = "postgresql://db1:5432/shop";
  private static final String SQL = "SELECT * FROM orders WHERE id = ?";
  private static final String LEAK = "GET /api/jdbc/leak";
  private static final String STMT = "GET /api/jdbc/stmt";
  private static final List<String> FRAMES =
      List.of(
          "com.zaxxer.hikari.HikariDataSource.getConnection(HikariDataSource.java)",
          "com.shop.OrderRepository.load(OrderRepository.java)");

  private ServerTestEnvironment env;
  private ArgosTestServer server;
  private ApiTestClient viewer;
  private int appId;
  private final Map<String, TransactionRecord> txs = new HashMap<>();
  private Instant from;
  private Instant to;

  @BeforeAll
  void start() throws Exception {
    env = ServerTestEnvironment.start();
    server = ArgosTestServer.start(env);
    TestUsers users = new TestUsers(env);
    TestUsers.TestUser user = users.create(Role.VIEWER);
    viewer = server.client();
    ApiResponse login = viewer.login(user.username(), user.password());
    assertThat(login.status()).as(login.body()).isEqualTo(200);
    AgentTokens.IssuedToken token;
    try (Connection c = env.connect(PgAccount.APP)) {
      token = AgentTokens.issue(c, AgentTokens.ensureApp(c, "it-jdbc-api", "prod"));
    }
    appId = token.appId();
    seed(token);
  }

  @AfterAll
  void stop() {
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

  private void seed(AgentTokens.IssuedToken token) throws Exception {
    try (FakeAgent agent =
        FakeAgent.builder(
                AgentChannels.tls(
                    "localhost", server.collectorPort(), env.collectorCaCertificate()))
            .ownsChannel(true)
            .token(token.token())
            .appName("it-jdbc-api")
            .instanceName("it-jdbc-api-1:8080")
            .records(new Records(AgentClock.system(), 63, 63))
            .agentEpoch(1_063)
            .callDeadline(Duration.ofSeconds(30))
            .build()) {
      HelloResult hello = agent.connect();
      assertThat(hello.accepted()).as(hello.toString()).isTrue();
      Records r = agent.records();
      long now = r.clock().nowMs();
      from = Instant.ofEpochMilli(now).minus(Duration.ofMinutes(10));
      to = Instant.ofEpochMilli(now).plus(Duration.ofMinutes(1));
      // Two leaks (connection not closed + held long); the newer one carries the acquisition stack.
      send(
          agent,
          "leak1",
          tx(r, now, LEAK, 0x01 | 0x20, true, 1),
          List.of(
              r.dbcStep(1, 0, 2_000, POOL, DB),
              r.jdbcIssueStep(2, 1, 0, 1, POOL, DB, 1, 3_500_000, List.of()),
              r.jdbcIssueStep(3, 1, 0, 6, POOL, DB, 1, 3_500_000, List.of())));
      send(
          agent,
          "leak2",
          tx(r, now, LEAK, 0x01 | 0x20, true, 2),
          List.of(
              r.dbcStep(1, 0, 2_000, POOL, DB),
              r.jdbcIssueStep(2, 1, 0, 1, POOL, DB, 1, 5_000_000, FRAMES),
              r.jdbcIssueStep(3, 1, 0, 6, POOL, DB, 1, 5_000_000, List.of())));
      // A statement not closed and an excessive fetch.
      send(
          agent,
          "stmt",
          tx(r, now, STMT, 0x02 | 0x10, true, 3),
          List.of(
              r.sqlStep(1, 0, 1_000, 9_000, 4_000, SQL, DB, 20_000),
              r.jdbcIssueStep(2, 1, 1_000, 2, SQL, DB, 3, 0, List.of()),
              r.jdbcIssueStep(3, 1, 1_000, 5, SQL, DB, 20_000, 0, List.of())));
      // A missing commit without a profile (counted in totals, no group) and a clean one.
      send(agent, "commit", tx(r, now, "POST /api/jdbc/commit", 0x08, false, 4), List.of());
      send(agent, "clean", tx(r, now, "GET /api/jdbc/clean", 0, false, 5), List.of());
      // A connection held outside a transaction and the gauge of connections held long now.
      agent.sendEvent(
          AgentEvent.newBuilder()
              .setType(AgentEventType.JDBC_LEAK_SUSPECTED)
              .setModule("jdbc")
              .setDetail(POOL + " held=75s count=2")
              .setAtMs(now)
              .build());
      long grid = Records.grid5s(now);
      CallResult metrics =
          agent.sendMetrics(
              agent
                  .batches()
                  .metrics(
                      List.of(
                          Records.series(
                              1,
                              "jdbc_connections_held_long{pool=\"" + POOL + "\"}",
                              MetricKind.GAUGE)),
                      List.of(Records.sample(1, grid, 2, 0))));
      assertThat(metrics.ackStatus()).as(metrics.toString()).isEqualTo(AckStatus.ACK_OK);

      ClickHouseHttp reader = env.clickHouse(Account.READER);
      await(reader, "SELECT count() FROM argos.xlog WHERE app_id = " + appId, 5);
      await(
          reader,
          "SELECT count() FROM argos.profile_step WHERE type = 'JDBC_ISSUE' AND app_id = " + appId,
          6);
      await(reader, "SELECT count() FROM argos.metric WHERE app_id = " + appId, 1);
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
      while (System.nanoTime() < deadline
          && issues("").path("data").path("outside_tx").size() == 0) {
        TimeUnit.MILLISECONDS.sleep(250);
      }
    }
  }

  /** Transaction {@code n} of the seed, one second after {@code n - 1} (the newest is the last). */
  private static TransactionRecord tx(
      Records r, long now, String service, int flags, boolean captured, int n) {
    return r.http(service, now - 60_000 + n * 1_000L, 40_000 + n * 1_000)
        .setJdbcIssueFlags(flags)
        .setProfileCaptured(captured)
        .build();
  }

  private void send(FakeAgent agent, String name, TransactionRecord tx, List<ProfileStep> steps) {
    txs.put(name, tx);
    agent.sendNewDictionaryEntries();
    CallResult t = agent.sendTransactions(agent.batches().transactions(List.of(tx)));
    assertThat(t.ackStatus()).as(t.toString()).isEqualTo(AckStatus.ACK_OK);
    if (!steps.isEmpty()) {
      CallResult p =
          agent.sendProfiles(
              agent.batches().profiles(List.of(agent.records().profile(tx, steps).build())));
      assertThat(p.ackStatus()).as(p.toString()).isEqualTo(AckStatus.ACK_OK);
    }
  }

  private static void await(ClickHouseHttp reader, String sql, long expected) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
    long last = -1;
    while (System.nanoTime() < deadline) {
      last = reader.scalarLong(sql);
      if (last >= expected) {
        return;
      }
      TimeUnit.MILLISECONDS.sleep(250);
    }
    assertThat(last).as(sql).isGreaterThanOrEqualTo(expected);
  }

  private String id(String name) {
    return Long.toUnsignedString(txs.get(name).getTxId());
  }

  private String range() {
    return "from=" + from + "&to=" + to;
  }

  private JsonNode issues(String query) {
    ApiResponse r = viewer.get("/api/v1/apps/" + appId + "/jdbc-issues?" + range() + query);
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    return r.json();
  }

  /** The groups of a response by {@code kind|<label>}. */
  private static Map<String, JsonNode> groups(JsonNode body, String label) {
    Map<String, JsonNode> out = new HashMap<>();
    for (JsonNode g : body.path("data").path("groups")) {
      out.put(g.path("kind").asString() + "|" + g.path(label).asString(""), g);
    }
    return out;
  }

  @Test
  @DisplayName(
      "T-SV-363a totals per kind (every transaction), groups by kind with counts, transactions,"
          + " held time, rows and the newest example; held_long_now and outside_tx;"
          + " meta.sampling.applied")
  void byKind() {
    JsonNode body = issues("");
    JsonNode totals = body.path("data").path("totals");
    assertThat(totals.path("connection_not_closed").asLong()).isEqualTo(2);
    assertThat(totals.path("statement_not_closed").asLong()).isEqualTo(1);
    assertThat(totals.path("resultset_not_closed").asLong()).isZero();
    assertThat(totals.path("commit_missing").asLong()).isEqualTo(1);
    assertThat(totals.path("fetch_excess").asLong()).isEqualTo(1);
    assertThat(totals.path("connection_held_long").asLong()).isEqualTo(2);
    assertThat(body.path("meta").path("sampling").path("applied").asBoolean()).isTrue();

    Map<String, JsonNode> g = groups(body, "none");
    assertThat(g.keySet())
        .containsExactlyInAnyOrder(
            "connection_not_closed|",
            "connection_held_long|",
            "statement_not_closed|",
            "fetch_excess|");
    JsonNode notClosed = g.get("connection_not_closed|");
    assertThat(notClosed.path("count").asLong()).isEqualTo(2);
    assertThat(notClosed.path("transactions").asLong()).isEqualTo(2);
    assertThat(notClosed.path("max_held_ms").asLong()).isEqualTo(5_000);
    assertThat(notClosed.has("max_rows")).isFalse();
    assertThat(notClosed.path("example_tx_id").asString()).isEqualTo(id("leak2"));
    JsonNode fetch = g.get("fetch_excess|");
    assertThat(fetch.path("max_rows").asLong()).isEqualTo(20_000);
    assertThat(fetch.has("max_held_ms")).isFalse();
    assertThat(fetch.path("example_tx_id").asString()).isEqualTo(id("stmt"));

    JsonNode held = body.path("data").path("held_long_now");
    assertThat(held.size()).isEqualTo(1);
    assertThat(held.get(0).path("pool").asString()).isEqualTo(POOL);
    assertThat(held.get(0).path("count").asLong()).isEqualTo(2);
    JsonNode outside = body.path("data").path("outside_tx");
    assertThat(outside.size()).isEqualTo(1);
    assertThat(outside.get(0).path("pool").asString()).isEqualTo(POOL);
    assertThat(outside.get(0).path("held_s").asLong()).isEqualTo(75);
    assertThat(outside.get(0).path("count").asLong()).isEqualTo(2);

    // The kind filter narrows the groups only.
    JsonNode only = issues("&kind=fetch_excess");
    assertThat(groups(only, "none").keySet()).containsExactly("fetch_excess|");
    assertThat(only.path("data").path("totals").path("connection_not_closed").asLong())
        .isEqualTo(2);
  }

  @Test
  @DisplayName(
      "T-SV-363a group_by sql (statement for statement issues, pool for connection issues, with"
          + " the target), pool and service; has_stack; T-SEC-128 no bind value in the response")
  void bySqlPoolService() {
    JsonNode bySql = issues("&group_by=sql");
    Map<String, JsonNode> s = groups(bySql, "sql_normalized");
    assertThat(s.get("statement_not_closed|" + SQL).path("db").asString()).isEqualTo(DB);
    assertThat(s.get("statement_not_closed|" + SQL).path("max_rows").asLong()).isEqualTo(3);
    assertThat(s.get("statement_not_closed|" + SQL).path("sql_id").asString()).isNotEmpty();
    Map<String, JsonNode> pools = groups(bySql, "pool");
    assertThat(pools.get("connection_not_closed|" + POOL).path("has_stack").asBoolean()).isTrue();
    assertThat(pools.get("connection_held_long|" + POOL).path("has_stack").asBoolean()).isFalse();

    JsonNode byPool = issues("&group_by=pool");
    assertThat(groups(byPool, "pool")).containsKeys("connection_not_closed|" + POOL);

    JsonNode byService = issues("&group_by=service");
    Map<String, JsonNode> sv = groups(byService, "service");
    assertThat(sv.get("connection_not_closed|" + LEAK).path("transactions").asLong()).isEqualTo(2);
    assertThat(sv.get("fetch_excess|" + STMT).path("service_id").asString()).isNotEmpty();

    for (JsonNode b : List.of(bySql, byPool, byService)) {
      assertThat(b.toString()).doesNotContain("[Long]").doesNotContain("orders WHERE id = 4");
    }
  }

  @Test
  @DisplayName(
      "T-SV-363b jdbc_issue filter: XLog points and the transaction search keep the transactions"
          + " with the kind (true = any kind); an unknown kind is 400 filter_invalid")
  void filters() {
    assertThat(xlogIds("&kind=ALL&jdbc_issue=connection_not_closed"))
        .containsExactlyInAnyOrder(id("leak1"), id("leak2"));
    assertThat(xlogIds("&kind=ALL&jdbc_issue=true"))
        .containsExactlyInAnyOrder(id("leak1"), id("leak2"), id("stmt"), id("commit"));
    assertThat(xlogIds("&kind=ALL")).hasSize(5);
    ApiResponse bad =
        viewer.get("/api/v1/apps/" + appId + "/xlog?" + range() + "&jdbc_issue=connection_leaked");
    assertThat(bad.status()).as(bad.toString()).isEqualTo(400);
    assertThat(bad.json().path("error").path("code").asString()).isEqualTo("filter_invalid");

    assertThat(searchIds("commit_missing")).containsExactly(id("commit"));
    assertThat(searchIds("true")).hasSize(4);
    ApiResponse badSearch =
        viewer.post(
            "/api/v1/apps/" + appId + "/transactions/search",
            Map.of(
                "from",
                from.toString(),
                "to",
                to.toString(),
                "filters",
                Map.of("jdbc_issue", "false")));
    assertThat(badSearch.status()).as(badSearch.toString()).isEqualTo(400);

    ApiResponse badKind =
        viewer.get("/api/v1/apps/" + appId + "/jdbc-issues?" + range() + "&kind=leak");
    assertThat(badKind.status()).as(badKind.toString()).isEqualTo(400);
    ApiResponse badGroup =
        viewer.get("/api/v1/apps/" + appId + "/jdbc-issues?" + range() + "&group_by=table");
    assertThat(badGroup.status()).as(badGroup.toString()).isEqualTo(400);
    ApiResponse tooLong =
        viewer.get(
            "/api/v1/apps/"
                + appId
                + "/jdbc-issues?from="
                + to.minus(Duration.ofDays(8))
                + "&to="
                + to);
    assertThat(tooLong.status()).as(tooLong.toString()).isEqualTo(400);
  }

  private List<String> xlogIds(String query) {
    ApiResponse r = viewer.get("/api/v1/apps/" + appId + "/xlog?" + range() + query);
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    List<String> out = new ArrayList<>();
    r.json().path("data").path("tx_id").forEach(n -> out.add(n.asString()));
    return out;
  }

  private List<String> searchIds(String jdbcIssue) {
    ApiResponse r =
        viewer.post(
            "/api/v1/apps/" + appId + "/transactions/search",
            Map.of(
                "from",
                from.toString(),
                "to",
                to.toString(),
                "kind",
                "ALL",
                "filters",
                Map.of("jdbc_issue", jdbcIssue)));
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    List<String> out = new ArrayList<>();
    r.json().path("data").forEach(n -> out.add(n.path("tx_id").asString()));
    return out;
  }

  @Test
  @DisplayName(
      "T-SV-363c transaction detail: flags.jdbc_issues and the JDBC_ISSUE steps with the kind, the"
          + " pool or statement name, the count, the held time and the acquisition stack")
  void detail() {
    ApiResponse r = viewer.get("/api/v1/transactions/" + id("leak2"));
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    JsonNode d = r.json().path("data");
    List<String> kinds = new ArrayList<>();
    d.path("flags").path("jdbc_issues").forEach(n -> kinds.add(n.asString()));
    assertThat(kinds).containsExactly("connection_not_closed", "connection_held_long");
    List<JsonNode> issues = new ArrayList<>();
    for (JsonNode s : d.path("profile").path("steps")) {
      if (s.path("type").asString().equals("JDBC_ISSUE")) {
        issues.add(s);
      }
    }
    assertThat(issues).hasSize(2);
    JsonNode first = issues.get(0);
    assertThat(first.path("jdbc_issue").asString()).isEqualTo("connection_not_closed");
    assertThat(first.path("name").asString()).isEqualTo(POOL);
    assertThat(first.path("rows").asLong()).isEqualTo(1);
    assertThat(first.path("elapsed_ms").asLong()).isEqualTo(5_000);
    List<String> frames = new ArrayList<>();
    first.path("frames").forEach(n -> frames.add(n.asString()));
    assertThat(frames).containsExactlyElementsOf(FRAMES);
    assertThat(issues.get(1).path("jdbc_issue").asString()).isEqualTo("connection_held_long");

    ApiResponse st = viewer.get("/api/v1/transactions/" + id("stmt"));
    assertThat(st.status()).as(st.toString()).isEqualTo(200);
    JsonNode stmtIssue = null;
    for (JsonNode s : st.json().path("data").path("profile").path("steps")) {
      if (s.path("jdbc_issue").asString("").equals("statement_not_closed")) {
        stmtIssue = s;
      }
    }
    assertThat(stmtIssue).isNotNull();
    assertThat(stmtIssue.path("sql").asString()).isEqualTo(SQL);
    assertThat(stmtIssue.path("rows").asLong()).isEqualTo(3);
    assertThat(stmtIssue.has("params")).isFalse();

    ApiResponse clean = viewer.get("/api/v1/transactions/" + id("clean"));
    assertThat(clean.status()).as(clean.toString()).isEqualTo(200);
    assertThat(clean.json().path("data").path("flags").path("jdbc_issues").size()).isZero();
  }

  @Test
  @DisplayName("T-SV-363d a range that starts before the profile retention: retention_exceeded")
  void retention() {
    Instant end = Instant.now().minus(Duration.ofMinutes(5));
    ApiResponse r =
        viewer.get(
            "/api/v1/apps/"
                + appId
                + "/jdbc-issues?from="
                + end.minus(Duration.ofDays(7))
                + "&to="
                + end);
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    assertThat(r.json().path("meta").path("retention_exceeded").asBoolean()).isTrue();
    assertThat(issues("").path("meta").path("retention_exceeded").asBoolean()).isFalse();
  }
}
