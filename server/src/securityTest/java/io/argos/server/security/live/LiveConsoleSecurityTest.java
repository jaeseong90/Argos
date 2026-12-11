/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.security.live;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.ByteString;
import io.argos.proto.v1.AckStatus;
import io.argos.proto.v1.IpMode;
import io.argos.proto.v1.TransactionRecord;
import io.argos.proto.v1.UserIdMode;
import io.argos.server.auth.Role;
import io.argos.server.security.SecuritySuiteAccess;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.AuditLog;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.fakeagent.AgentChannels;
import io.argos.server.testing.fakeagent.AgentTokens;
import io.argos.server.testing.fakeagent.CallResult;
import io.argos.server.testing.fakeagent.FakeAgent;
import io.argos.server.testing.fakeagent.HelloResult;
import io.argos.server.testing.fakeagent.Records;
import io.argos.server.testing.ws.WsTestClient;
import io.argos.server.testing.ws.WsTestClient.Frame;
import java.net.InetAddress;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * The live console round's security requirements (ADR-0011 C-329, C-331, C-332; 06 SEC-137 to
 * SEC-139) on the suite's shared server with real login sessions, PostgreSQL, ClickHouse and fake
 * agents over TLS gRPC:
 *
 * <ul>
 *   <li>T-SEC-137a/b: a user limited to application A gets {@code forbidden} for a {@code pulse}
 *       subscription naming B (alone or with A) and 404 from {@code GET /live/pulse} and {@code GET
 *       /xlog/groups} for B; A works;
 *   <li>T-SEC-138a/b: {@code group_by=user|ip} groups only the rows their instance collected (plain
 *       or hashed user ids as stored, full addresses), never a masked address or a missing user id,
 *       and is 400 {@code not_collected} for an application without such an instance;
 *   <li>T-SEC-139a/b: {@code PUT /admin/ui/menu} is refused to viewers and operators (403, no audit
 *       row) and without the CSRF token; an administrator's change is audited {@code
 *       UI_MENU_CHANGED} with the actor; a hidden screen's API still answers the viewer (hiding is
 *       not a permission).
 * </ul>
 */
@Tag("req:SEC-137")
@Tag("req:SEC-138")
@Tag("req:SEC-139")
@Tag("req:C-329")
class LiveConsoleSecurityTest {

  private static final Duration WAIT = Duration.ofSeconds(60);

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static final List<FakeAgent> AGENTS = new ArrayList<>();
  private static AgentTokens.IssuedToken appA;
  private static AgentTokens.IssuedToken appB;
  private static AgentTokens.IssuedToken mixed;
  private static ApiTestClient scoped;
  private static ApiTestClient viewer;
  private static ApiTestClient operator;
  private static ApiTestClient admin;
  private static TestUsers.TestUser adminUser;

  @BeforeAll
  static void start() throws Exception {
    env = SecuritySuiteAccess.environment();
    server = SecuritySuiteAccess.server();
    String suffix = Long.toHexString(System.nanoTime());
    try (Connection c = env.connect(PgAccount.APP)) {
      appA = AgentTokens.issue(c, AgentTokens.ensureApp(c, "sec-live-a-" + suffix, "prod"));
      appB = AgentTokens.issue(c, AgentTokens.ensureApp(c, "sec-live-b-" + suffix, "prod"));
      mixed = AgentTokens.issue(c, AgentTokens.ensureApp(c, "sec-live-m-" + suffix, "prod"));
    }
    TestUsers users = new TestUsers(env);
    TestUsers.TestUser limited = users.create(Role.VIEWER, o -> o.mustChangePassword(false));
    sql("UPDATE argos.users SET app_scope = 'listed' WHERE id = ?", limited.id());
    sql(
        "INSERT INTO argos.user_app_grants (user_id, kind, app_id) VALUES (?, 'app', ?)",
        limited.id(),
        appA.appId());
    scoped = login(limited);
    viewer = login(users.create(Role.VIEWER, o -> o.mustChangePassword(false)));
    operator = login(users.create(Role.OPERATOR, o -> o.mustChangePassword(false)));
    adminUser = users.create(Role.ADMIN, o -> o.mustChangePassword(false));
    admin = login(adminUser);
  }

  @AfterAll
  static void stop() {
    AGENTS.forEach(FakeAgent::close);
  }

  private static ApiTestClient login(TestUsers.TestUser user) {
    ApiTestClient c = server.client();
    ApiResponse r = c.login(user.username(), user.password());
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    return c;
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

  private static FakeAgent agent(
      AgentTokens.IssuedToken token,
      String instance,
      UnaryOperator<io.argos.proto.v1.AgentHello.Builder> hello) {
    FakeAgent a =
        FakeAgent.builder(
                AgentChannels.tls(
                    "localhost", server.collectorPort(), env.collectorCaCertificate()))
            .ownsChannel(true)
            .token(token.token())
            .appName(appName(token))
            .instanceName(instance)
            .hello(hello)
            .build();
    AGENTS.add(a);
    HelloResult r = a.connect();
    assertThat(r.accepted()).as(r.toString()).isTrue();
    return a;
  }

  private static String appName(AgentTokens.IssuedToken token) {
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps = c.prepareStatement("SELECT name FROM argos.apps WHERE id = ?")) {
      ps.setInt(1, token.appId());
      try (var rs = ps.executeQuery()) {
        assertThat(rs.next()).isTrue();
        return rs.getString(1);
      }
    } catch (java.sql.SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String range() {
    Instant now = Instant.now();
    return "from=" + now.minus(Duration.ofMinutes(10)) + "&to=" + now.plus(Duration.ofMinutes(1));
  }

  @Test
  @Tag("req:SEC-137")
  @DisplayName(
      "T-SEC-137a/b a user limited to application A: pulse with B (alone or with A) is forbidden,"
          + " GET /live/pulse and GET /xlog/groups for B are 404, A works")
  void pulseScope() throws Exception {
    try (WsTestClient ws = WsTestClient.open(scoped)) {
      ws.subscribe("b", "pulse", "{\"apps\":[" + appB.appId() + "]}");
      Frame onlyB = ws.expect("error", "b", Duration.ofSeconds(10));
      assertThat(onlyB.json().path("code").asString()).isEqualTo("forbidden");
      ws.subscribe("ab", "pulse", "{\"apps\":[" + appA.appId() + "," + appB.appId() + "]}");
      assertThat(ws.expect("error", "ab", Duration.ofSeconds(10)).json().path("code").asString())
          .isEqualTo("forbidden");
      // An id that exists nowhere answers the same: no existence oracle.
      ws.subscribe("x", "pulse", "{\"apps\":[987654321]}");
      assertThat(ws.expect("error", "x", Duration.ofSeconds(10)).json().path("code").asString())
          .isEqualTo("forbidden");
      ws.subscribe("a", "pulse", "{\"apps\":[" + appA.appId() + "]}");
      ws.expect("ack", "a", Duration.ofSeconds(10));
      Frame push =
          ws.await(
                  f -> f.op().equals("push") && f.json().path("id").asString().equals("a"),
                  Duration.ofSeconds(10))
              .orElseThrow(() -> new AssertionError("no pulse push for A"));
      for (JsonNode app : push.json().path("data").path("apps")) {
        assertThat(app.path("app_id").asInt()).isEqualTo(appA.appId());
      }
      for (Frame f : ws.frames()) {
        assertThat(f.text()).doesNotContain("\"app_id\":" + appB.appId() + ",");
      }
    }
    assertThat(scoped.get("/api/v1/live/pulse?app=" + appB.appId()).status()).isEqualTo(404);
    assertThat(
            scoped.get("/api/v1/live/pulse?app=" + appA.appId() + "&app=" + appB.appId()).status())
        .isEqualTo(404);
    assertThat(scoped.get("/api/v1/live/pulse?app=" + appA.appId()).status()).isEqualTo(200);
    assertThat(
            scoped
                .get(
                    "/api/v1/apps/"
                        + appB.appId()
                        + "/xlog/groups?"
                        + range()
                        + "&group_by=service")
                .status())
        .isEqualTo(404);
    assertThat(
            scoped
                .get(
                    "/api/v1/apps/"
                        + appA.appId()
                        + "/xlog/groups?"
                        + range()
                        + "&group_by=service")
                .status())
        .isEqualTo(200);
  }

  @Test
  @Tag("req:SEC-138")
  @DisplayName(
      "T-SEC-138a/b group_by user and ip group only what the instances collected: plain and hashed"
          + " user ids as stored, full addresses only; a masked address and a missing user id are"
          + " never a group; an application without such an instance is 400 not_collected")
  void groupsFollowCollectionModes() throws Exception {
    String hashed = "h1:" + "ab".repeat(16);
    FakeAgent full =
        agent(
            mixed,
            "sec-live-full-1:8080",
            h -> h.setIpMode(IpMode.IP_FULL).setUserIdMode(UserIdMode.USER_ID_PLAIN));
    FakeAgent masked =
        agent(
            mixed,
            "sec-live-masked-1:8080",
            h -> h.setIpMode(IpMode.IP_MASKED).setUserIdMode(UserIdMode.USER_ID_HASHED));
    FakeAgent off =
        agent(
            mixed,
            "sec-live-off-1:8080",
            h -> h.setIpMode(IpMode.IP_OFF).setUserIdMode(UserIdMode.USER_ID_OFF));
    send(full, "carol", "10.20.30.40");
    // The masking agent sends its last octet zeroed and a hash, as an agent in these modes does.
    send(masked, hashed, "10.20.31.0");
    send(off, "", "0.0.0.0");
    awaitRows(mixed.appId(), 3);

    String base = "/api/v1/apps/" + mixed.appId() + "/xlog/groups?" + range();
    JsonNode users = viewer.get(base + "&group_by=user").json().path("data").path("groups");
    List<String> userKeys = new ArrayList<>();
    users.forEach(g -> userKeys.add(g.path("key").asString()));
    assertThat(userKeys).containsExactlyInAnyOrder("carol", hashed);
    JsonNode ips = viewer.get(base + "&group_by=ip").json().path("data").path("groups");
    List<String> ipKeys = new ArrayList<>();
    ips.forEach(g -> ipKeys.add(g.path("key").asString()));
    assertThat(ipKeys).containsExactly("10.20.30.40");

    ApiResponse none =
        viewer.get("/api/v1/apps/" + appB.appId() + "/xlog/groups?" + range() + "&group_by=user");
    // appB has no instance yet: nothing collects user ids.
    assertThat(none.status()).isEqualTo(400);
    assertThat(none.json().path("error").path("details").toString()).contains("not_collected");
  }

  @Test
  @Tag("req:SEC-139")
  @DisplayName(
      "T-SEC-139a/b PUT /admin/ui/menu: viewer and operator 403 without an audit row, no CSRF"
          + " token 403; an administrator's change is audited UI_MENU_CHANGED with the actor;"
          + " the API of a hidden screen and area still answers a viewer")
  void menuIsDisplayOnly() throws Exception {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("hidden_areas", List.of("apm"));
    body.put("hidden_screens", List.of("xlog"));
    int before = AuditLog.rows(env, "UI_MENU_CHANGED").size();
    assertThat(viewer.put("/api/v1/admin/ui/menu", body).status()).isEqualTo(403);
    assertThat(operator.put("/api/v1/admin/ui/menu", body).status()).isEqualTo(403);
    ApiTestClient noCsrf = admin.newBrowser();
    ApiResponse login = noCsrf.login(adminUser.username(), adminUser.password());
    assertThat(login.status()).isEqualTo(200);
    assertThat(noCsrf.csrf(false).put("/api/v1/admin/ui/menu", body).status()).isEqualTo(403);
    assertThat(AuditLog.rows(env, "UI_MENU_CHANGED")).hasSize(before);

    ApiResponse ok = admin.put("/api/v1/admin/ui/menu", body);
    assertThat(ok.status()).as(ok.toString()).isEqualTo(200);
    List<AuditLog.Row> rows = AuditLog.rows(env, "UI_MENU_CHANGED");
    assertThat(rows).hasSize(before + 1);
    AuditLog.Row row = rows.get(rows.size() - 1);
    assertThat(row.actorType()).isEqualTo("user");
    assertThat(row.actorId()).isEqualTo(adminUser.id().toString());
    assertThat(row.after()).contains("apm", "xlog");
    try {
      assertThat(
              viewer.get("/api/v1/ui/menu").json().path("data").path("hidden_screens").toString())
          .contains("xlog");
      // Hiding is display only: the hidden screen's API answers as before.
      assertThat(viewer.get("/api/v1/apps/" + appA.appId() + "/xlog?" + range()).status())
          .isEqualTo(200);
      assertThat(viewer.get("/api/v1/apps/" + appA.appId() + "/active").status()).isEqualTo(200);
    } finally {
      Map<String, Object> reset = new LinkedHashMap<>();
      reset.put("hidden_areas", List.of());
      reset.put("hidden_screens", List.of());
      assertThat(admin.put("/api/v1/admin/ui/menu", reset).status()).isEqualTo(200);
    }
  }

  private static void send(FakeAgent agent, String user, String ip) throws Exception {
    Records records = agent.records();
    TransactionRecord tx =
        records
            .http("GET /api/sec/live", agent.clock().nowMs() - 3_000, 15_000)
            .setUserId(user)
            .setRemoteIp(ByteString.copyFrom(InetAddress.getByName(ip).getAddress()))
            .build();
    agent.sendNewDictionaryEntries();
    CallResult r = agent.sendTransactions(agent.batches().transactions(List.of(tx)));
    assertThat(r.ackStatus()).as(r.toString()).isEqualTo(AckStatus.ACK_OK);
  }

  private static void awaitRows(int app, int expected) throws InterruptedException {
    long deadline = System.nanoTime() + WAIT.toNanos();
    int seen = 0;
    while (System.nanoTime() < deadline) {
      ApiResponse r = viewer.get("/api/v1/apps/" + app + "/xlog?" + range());
      assertThat(r.status()).as(r.toString()).isEqualTo(200);
      seen = r.json().path("data").path("tx_id").size();
      if (seen >= expected) {
        return;
      }
      TimeUnit.MILLISECONDS.sleep(500);
    }
    throw new AssertionError("xlog rows " + seen + " of " + expected + " " + UUID.randomUUID());
  }
}
