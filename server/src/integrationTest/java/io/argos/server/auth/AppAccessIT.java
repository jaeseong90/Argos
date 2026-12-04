/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.auth;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.realtime.RealtimeBus;
import io.argos.server.session.api.InstanceState;
import io.argos.server.session.api.InstanceStateChange;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.AuditLog;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.auth.TestUsers.TestUser;
import io.argos.server.testing.ws.WsTestClient;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Per-application user permissions (ADR-0010 C-276, 16 §7.3, §7.10, §7.11, 14 §4.14) on the real
 * server with real PostgreSQL and ClickHouse, with real login sessions: the administration of the
 * scope, what a {@code listed} viewer and operator see and may do on representative endpoints of
 * every package, the global lists, a group grant that covers an application put into the group
 * later, the WebSocket subscription check and the filtered {@code overview} push, and the session
 * and WebSocket end after a scope change.
 */
@Tag("req:SEC-50")
@Tag("req:SEC-49")
@Tag("req:F-S05")
class AppAccessIT {

  private static final String USERS = "/api/v1/admin/users";

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static TestUsers users;
  private static ApiTestClient admin;
  private static int appA;
  private static int appB;
  private static int appC;
  private static int instanceA;
  private static int instanceB;
  private static String groupG;

  @BeforeAll
  static void start() throws Exception {
    env = ServerTestEnvironment.start();
    server =
        ArgosTestServer.start(
            env,
            Map.of(
                "argos.ratelimit.login-per-ip-per-minute", "10000",
                "argos.ratelimit.api-per-user-per-second", "10000",
                "argos.ratelimit.api-burst-per-user", "10000",
                "argos.ratelimit.export-per-user-per-minute", "10000"));
    users = new TestUsers(env);
    admin = login(users.create(Role.ADMIN));
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    groupG = "grp-" + suffix;
    appA = createApp("visible-" + suffix, groupG);
    appB = createApp("hidden-" + suffix, null);
    appC = createApp("later-" + suffix, null);
    instanceA = insertInstance(appA, "a-1");
    instanceB = insertInstance(appB, "b-1");
  }

  @AfterAll
  static void stop() {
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

  // --- helpers -----------------------------------------------------------------------------------

  private static ApiTestClient login(TestUser user) {
    ApiTestClient client = server.client();
    assertThat(client.login(user.username(), user.password()).status()).isEqualTo(200);
    return client;
  }

  private static int createApp(String name, String group) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("name", name);
    body.put("env", "prod");
    if (group != null) {
      body.put("group", group);
    }
    ApiResponse created = admin.post("/api/v1/apps", body);
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    return created.json().path("data").path("app_id").asInt();
  }

  private static int insertInstance(int appId, String name) throws Exception {
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement st =
            c.prepareStatement(
                "INSERT INTO argos.instances (app_id, name, last_seen_at) VALUES (?, ?, now())"
                    + " RETURNING id")) {
      st.setInt(1, appId);
      st.setString(2, name);
      try (ResultSet rs = st.executeQuery()) {
        assertThat(rs.next()).isTrue();
        return rs.getInt(1);
      }
    }
  }

  private static Map<String, Object> listed(List<Integer> apps, List<String> groups) {
    return Map.of("app_access", Map.of("scope", "listed", "apps", apps, "groups", groups));
  }

  /** A user of {@code role} restricted to {@code apps} and {@code groups}, logged in after. */
  private static ApiTestClient listedUser(Role role, List<Integer> apps, List<String> groups) {
    TestUser user = users.create(role);
    ApiResponse patched = admin.patch(USERS + "/" + user.id(), listed(apps, groups));
    assertThat(patched.status()).as(patched.toString()).isEqualTo(200);
    return login(user);
  }

  private static String range() {
    Instant to = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    return "from=" + to.minus(1, ChronoUnit.HOURS) + "&to=" + to;
  }

  private static void assertHidden(ApiResponse response) {
    assertThat(response.status()).as(response.toString()).isEqualTo(404);
    assertThat(response.errorCode()).contains("not_found");
  }

  private static List<Integer> ids(JsonNode array, String field) {
    List<Integer> out = new ArrayList<>();
    for (JsonNode n : array) {
      out.add(n.path(field).asInt());
    }
    return out;
  }

  private static Map<String, Object> rule(String name, Integer app, String type) {
    Map<String, Object> target = new LinkedHashMap<>();
    target.put("app_id", app);
    target.put("env", app == null ? null : "prod");
    target.put("type", type);
    target.put("ids", List.of());
    Map<String, Object> rule = new LinkedHashMap<>();
    rule.put("name", name);
    rule.put("target", target);
    rule.put("metric", "error_rate");
    rule.put("window", "30s");
    rule.put("for", "0s");
    rule.put("condition", Map.of("operator", ">=", "warn", 0.5));
    rule.put("min_samples", 1);
    rule.put("warmup_grace", "0s");
    return rule;
  }

  // --- tests
  // ---------------------------------------------------------------------------------------

  @Test
  @DisplayName(
      "T-SV-062c the administrator sets the scope: listed with applications and groups in the"
          + " list, the user's own /auth/me, an APP_ACCESS_CHANGED row with before and after, the"
          + " user's sessions end (401 session_revoked)")
  void administration() {
    TestUser user = users.create(Role.VIEWER);
    ApiTestClient before = login(user);
    assertThat(
            before
                .get("/api/v1/auth/me")
                .json()
                .path("data")
                .path("app_access")
                .path("scope")
                .asString())
        .isEqualTo("all");

    ApiResponse patched =
        admin.patch(USERS + "/" + user.id(), listed(List.of(appA), List.of(groupG)));
    assertThat(patched.status()).as(patched.toString()).isEqualTo(200);
    JsonNode access = patched.json().path("data").path("app_access");
    assertThat(access.path("scope").asString()).isEqualTo("listed");
    assertThat(access.path("apps").get(0).asInt()).isEqualTo(appA);
    assertThat(access.path("groups").get(0).asString()).isEqualTo(groupG);

    ApiResponse stale = before.get("/api/v1/apps");
    assertThat(stale.status()).isEqualTo(401);
    assertThat(stale.errorCode()).contains("session_revoked");

    ApiTestClient after = login(user);
    JsonNode me = after.get("/api/v1/auth/me").json().path("data").path("app_access");
    assertThat(me.path("scope").asString()).isEqualTo("listed");
    assertThat(me.path("apps").get(0).asInt()).isEqualTo(appA);

    JsonNode row = null;
    for (JsonNode u : admin.get(USERS).json().path("data")) {
      if (u.path("id").asString().equals(user.id().toString())) {
        row = u;
      }
    }
    assertThat(row).isNotNull();
    assertThat(row.path("app_access").path("scope").asString()).isEqualTo("listed");

    List<AuditLog.Row> rows =
        AuditLog.rows(env, "APP_ACCESS_CHANGED").stream()
            .filter(r -> user.id().toString().equals(r.targetId()))
            .toList();
    assertThat(rows).hasSize(1);
    assertThat(rows.get(0).before())
        .contains("app_scope")
        .contains("all")
        .doesNotContain("app_ids");
    assertThat(rows.get(0).after())
        .contains("listed")
        .contains(Integer.toString(appA))
        .contains(groupG);
    assertThat(
            AuditLog.rows(env, "SESSION_REVOKED").stream()
                .anyMatch(
                    r ->
                        r.after() != null
                            && r.after().contains(user.id().toString())
                            && "role_changed".equals(r.reason())))
        .as("the sessions ended like a role change")
        .isTrue();

    // Back to all: grants gone, audited again.
    ApiResponse all =
        admin.patch(USERS + "/" + user.id(), Map.of("app_access", Map.of("scope", "all")));
    assertThat(all.json().path("data").path("app_access").path("apps").size()).isZero();
    assertThat(
            AuditLog.rows(env, "APP_ACCESS_CHANGED").stream()
                .filter(r -> user.id().toString().equals(r.targetId()))
                .count())
        .isEqualTo(2);
  }

  @Test
  @DisplayName(
      "T-SV-062c an administrator is always all: listed for an administrator is 400"
          + " app_access.scope admin_all, promoting a listed user makes it all; invalid grants are"
          + " 400")
  void administratorsAndValidation() {
    TestUser adminUser = users.create(Role.ADMIN);
    ApiResponse refused =
        admin.patch(USERS + "/" + adminUser.id(), listed(List.of(appA), List.of()));
    assertThat(refused.status()).isEqualTo(400);
    assertThat(refused.body()).contains("app_access.scope").contains("admin_all");

    Map<String, Object> create = new LinkedHashMap<>();
    create.put("username", TestUsers.newUsername());
    create.put("roles", List.of("admin"));
    create.put("app_access", Map.of("scope", "listed", "apps", List.of(appA)));
    assertThat(admin.post(USERS, create).status()).isEqualTo(400);

    TestUser viewer = users.create(Role.VIEWER);
    assertThat(admin.patch(USERS + "/" + viewer.id(), listed(List.of(appA), List.of())).status())
        .isEqualTo(200);
    ApiResponse promoted =
        admin.patch(USERS + "/" + viewer.id(), Map.of("roles", List.of("admin")));
    assertThat(promoted.status()).as(promoted.toString()).isEqualTo(200);
    assertThat(promoted.json().path("data").path("app_access").path("scope").asString())
        .isEqualTo("all");

    TestUser other = users.create(Role.VIEWER);
    String path = USERS + "/" + other.id();
    assertThat(admin.patch(path, listed(List.of(999_999), List.of())).body())
        .contains("app_access.apps")
        .contains("not_found");
    assertThat(
            admin
                .patch(path, Map.of("app_access", Map.of("scope", "all", "apps", List.of(appA))))
                .status())
        .isEqualTo(400);
    assertThat(admin.patch(path, Map.of("app_access", Map.of("scope", "some"))).status())
        .isEqualTo(400);
    assertThat(admin.patch(path, listed(List.of(), List.of("x".repeat(65)))).status())
        .isEqualTo(400);

    // Created listed in one step (a viewer), the grants in the response.
    Map<String, Object> listedCreate = new LinkedHashMap<>();
    listedCreate.put("username", TestUsers.newUsername());
    listedCreate.put("roles", List.of("viewer"));
    listedCreate.put("app_access", Map.of("scope", "listed", "groups", List.of(groupG)));
    ApiResponse created = admin.post(USERS, listedCreate);
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    assertThat(
            created
                .json()
                .path("data")
                .path("user")
                .path("app_access")
                .path("groups")
                .get(0)
                .asString())
        .isEqualTo(groupG);
  }

  @Test
  @DisplayName(
      "T-SV-062f a listed viewer: its application everywhere, the other one 404 not_found on every"
          + " package's endpoint, global lists without it, all-scope objects 403")
  void listedViewer() {
    ApiTestClient viewer = listedUser(Role.VIEWER, List.of(appA), List.of());
    String r = range();

    // Lists and global screens.
    assertThat(ids(viewer.get("/api/v1/apps").json().path("data"), "app_id"))
        .contains(appA)
        .doesNotContain(appB, appC);
    assertThat(ids(viewer.get("/api/v1/overview").json().path("data").path("apps"), "app_id"))
        .contains(appA)
        .doesNotContain(appB, appC);
    ApiResponse map = viewer.get("/api/v1/map?" + r);
    assertThat(map.status()).as(map.toString()).isEqualTo(200);
    for (JsonNode n : map.json().path("data").path("nodes")) {
      if (n.path("type").asString().equals("app")) {
        assertThat(n.path("app_id").asInt()).isEqualTo(appA);
      }
    }
    assertThat(viewer.get("/api/v1/overview/alerts").status()).isEqualTo(200);
    assertThat(viewer.get("/api/v1/alerts/events?" + r).status()).isEqualTo(200);
    assertThat(viewer.get("/api/v1/search?q=b-1&type=instance").body())
        .doesNotContain("\"instanceId\":\"" + instanceB + "\"");
    assertThat(viewer.get("/api/v1/search?q=a-1&type=instance").body())
        .contains("\"instanceId\":\"" + instanceA + "\"");

    // The visible application answers.
    assertThat(viewer.get("/api/v1/apps/" + appA).status()).isEqualTo(200);
    assertThat(viewer.get("/api/v1/apps/" + appA + "/instances").status()).isEqualTo(200);
    assertThat(viewer.get("/api/v1/instances/" + instanceA).status()).isEqualTo(200);
    assertThat(viewer.get("/api/v1/apps/" + appA + "/services/stats?" + r).status()).isEqualTo(200);

    // The hidden one is 404 everywhere, like an application that does not exist.
    for (String path :
        List.of(
            "/api/v1/apps/" + appB,
            "/api/v1/apps/" + appB + "/instances",
            "/api/v1/apps/" + appB + "/dashboard?" + r,
            "/api/v1/apps/" + appB + "/xlog?" + r,
            "/api/v1/apps/" + appB + "/active",
            "/api/v1/apps/" + appB + "/services/stats?" + r,
            "/api/v1/apps/" + appB + "/sql/stats?" + r,
            "/api/v1/apps/" + appB + "/external/stats?" + r,
            "/api/v1/apps/" + appB + "/errors/groups?" + r,
            "/api/v1/apps/" + appB + "/events?" + r,
            "/api/v1/apps/" + appB + "/map?" + r,
            "/api/v1/apps/" + appB + "/collection-health?" + r,
            "/api/v1/apps/" + appB + "/instances/compare?" + r,
            "/api/v1/instances/" + instanceB,
            "/api/v1/instances/" + instanceB + "/metrics/names",
            "/api/v1/alerts/events?app=" + appB + "&" + r,
            "/api/v1/alerts/rules?app=" + appB,
            "/api/v1/alerts/stats?app=" + appB,
            "/api/v1/reports?app=" + appB,
            "/api/v1/search?q=checkout&app=" + appB,
            "/api/v1/transactions/1?app=" + appB)) {
      assertHidden(viewer.get(path));
    }
    assertHidden(viewer.get("/api/v1/apps/" + 999_999));
    ApiResponse unknown = viewer.get("/api/v1/apps/" + 999_999);
    ApiResponse hidden = viewer.get("/api/v1/apps/" + appB);
    assertThat(hidden.json().path("error").path("message").asString())
        .as("a hidden application answers as one that does not exist")
        .isEqualTo(unknown.json().path("error").path("message").asString());

    // Objects of no application need the all scope.
    for (String path :
        List.of(
            "/api/v1/alerts/routing/policies",
            "/api/v1/alerts/routing/inhibitions",
            "/api/v1/reports?all_apps=true")) {
      ApiResponse response = viewer.get(path);
      assertThat(response.status()).as(path).isEqualTo(403);
      assertThat(response.body()).contains("all_required");
    }
  }

  @Test
  @DisplayName(
      "T-SV-062g a group grant covers the group's applications and one put into the group later,"
          + " at once after the administrator's change")
  void groupGrant() {
    ApiTestClient viewer = listedUser(Role.VIEWER, List.of(), List.of(groupG));
    assertThat(viewer.get("/api/v1/apps/" + appA).status()).isEqualTo(200);
    assertHidden(viewer.get("/api/v1/apps/" + appC));
    ApiResponse moved = admin.patch("/api/v1/apps/" + appC, Map.of("group", groupG));
    assertThat(moved.status()).as(moved.toString()).isEqualTo(200);
    assertThat(viewer.get("/api/v1/apps/" + appC).status()).isEqualTo(200);
    assertThat(ids(viewer.get("/api/v1/apps").json().path("data"), "app_id"))
        .contains(appA, appC)
        .doesNotContain(appB);
    ApiResponse back = admin.patch("/api/v1/apps/" + appC, Map.of("group", ""));
    assertThat(back.status()).isEqualTo(200);
    assertHidden(viewer.get("/api/v1/apps/" + appC));
  }

  @Test
  @DisplayName(
      "T-SV-062h a listed operator creates rules of its applications only (hidden 404, server"
          + " rule 403), sees no hidden or server rule, no global mute (403), commands only on its"
          + " instances")
  void listedOperator() {
    ApiTestClient operator = listedUser(Role.OPERATOR, List.of(appA), List.of());

    ApiResponse own = operator.post("/api/v1/alerts/rules", rule("own", appA, "app"));
    assertThat(own.status()).as(own.toString()).isEqualTo(201);
    assertHidden(operator.post("/api/v1/alerts/rules", rule("other", appB, "app")));
    ApiResponse server = operator.post("/api/v1/alerts/rules", rule("srv", null, "server"));
    assertThat(server.status()).as(server.toString()).isEqualTo(403);

    ApiResponse hiddenRule = admin.post("/api/v1/alerts/rules", rule("hidden", appB, "app"));
    assertThat(hiddenRule.status()).as(hiddenRule.toString()).isEqualTo(201);
    String hiddenId = hiddenRule.json().path("data").path("rule_id").asString();
    assertHidden(operator.get("/api/v1/alerts/rules/" + hiddenId));
    assertHidden(operator.post("/api/v1/alerts/rules/" + hiddenId + "/disable", null));
    assertHidden(operator.delete("/api/v1/alerts/rules/" + hiddenId));
    List<String> names = new ArrayList<>();
    for (JsonNode rule : operator.get("/api/v1/alerts/rules").json().path("data")) {
      names.add(rule.path("name").asString());
      assertThat(rule.path("target").path("app_id").asInt()).isEqualTo(appA);
    }
    assertThat(names).contains("own").doesNotContain("hidden");
    assertThat(admin.get("/api/v1/alerts/rules/" + hiddenId).status()).isEqualTo(200);

    Instant now = Instant.now();
    Map<String, Object> mute = new LinkedHashMap<>();
    mute.put("from", now.toString());
    mute.put("to", now.plusSeconds(600).toString());
    ApiResponse global = operator.post("/api/v1/alerts/mutes", mute);
    assertThat(global.status()).as(global.toString()).isEqualTo(403);
    mute.put("target", Map.of("app", appB));
    assertHidden(operator.post("/api/v1/alerts/mutes", mute));
    mute.put("target", Map.of("app", appA));
    assertThat(operator.post("/api/v1/alerts/mutes", mute).status()).isEqualTo(201);

    assertHidden(
        operator.post(
            "/api/v1/instances/" + instanceB + "/commands", Map.of("type", "thread_dump")));
    assertHidden(operator.get("/api/v1/instances/" + instanceB + "/commands"));
    assertHidden(operator.get("/api/v1/instances/" + instanceB + "/effective-config"));
    assertThat(operator.get("/api/v1/instances/" + instanceA + "/commands").status())
        .isEqualTo(200);
    ApiResponse schedule =
        operator.post(
            "/api/v1/reports/schedules",
            Map.of("name", "all", "kind", "daily", "channel_ids", List.of(UUID.randomUUID())));
    assertThat(schedule.status()).as(schedule.toString()).isEqualTo(403);
  }

  @Test
  @DisplayName(
      "T-SV-062i WebSocket: a listed viewer's subscription to a hidden application is refused like"
          + " an unknown one, its overview push carries its applications only; a scope change"
          + " sends reauth and closes 4401")
  void webSocket() throws Exception {
    TestUser user = users.create(Role.VIEWER);
    assertThat(admin.patch(USERS + "/" + user.id(), listed(List.of(appA), List.of())).status())
        .isEqualTo(200);
    ApiTestClient viewer = login(user);
    RealtimeBus bus = server.bean(RealtimeBus.class);
    Instant now = Instant.now();
    bus.onInstanceState(
        new InstanceStateChange(
            instanceA, appA, "prod", InstanceState.DOWN, InstanceState.UP, Set.of(), now));
    bus.onInstanceState(
        new InstanceStateChange(
            instanceB, appB, "prod", InstanceState.DOWN, InstanceState.UP, Set.of(), now));
    try (WsTestClient ws = WsTestClient.open(viewer)) {
      ws.subscribe("hidden", "xlog", "{\"app\":" + appB + "}");
      WsTestClient.Frame refused = ws.expect("error", "hidden", Duration.ofSeconds(5));
      ws.subscribe("unknown", "xlog", "{\"app\":2147483000}");
      WsTestClient.Frame unknown = ws.expect("error", "unknown", Duration.ofSeconds(5));
      assertThat(refused.json().path("code").asString()).isEqualTo("invalid_params");
      assertThat(refused.json().path("message").asString())
          .isEqualTo(unknown.json().path("message").asString());

      ws.subscribe("own", "counter", "{\"app\":" + appA + "}");
      ws.expect("ack", "own", Duration.ofSeconds(5));

      ws.subscribe("ov", "overview", "{}");
      ws.expect("ack", "ov", Duration.ofSeconds(5));
      Optional<WsTestClient.Frame> push =
          ws.await(
              f ->
                  "push".equals(f.op())
                      && "ov".equals(f.json().path("id").asString())
                      && f.json().path("data").path("apps").size() > 0,
              Duration.ofSeconds(20));
      assertThat(push).as("an overview push with rows").isPresent();
      assertThat(ids(push.get().json().path("data").path("apps"), "app_id")).containsExactly(appA);

      // The administrator changes the scope: reauth, then 4401 within a second or so.
      long t0 = System.nanoTime();
      assertThat(
              admin.patch(USERS + "/" + user.id(), listed(List.of(appA, appB), List.of())).status())
          .isEqualTo(200);
      assertThat(ws.awaitClose(Duration.ofSeconds(5))).isTrue();
      assertThat(ws.closeCode()).isEqualTo(4401);
      assertThat(ws.frames().stream().anyMatch(f -> "reauth".equals(f.op()))).isTrue();
      assertThat(Duration.ofNanos(ws.closedNanos() - t0)).isLessThan(Duration.ofSeconds(3));
    }
  }
}
