/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.auth;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.AuditLog;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.auth.TestUsers.TestUser;
import io.argos.server.testing.ws.WsTestClient;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Teams (ADR-0010 C-284 (1) to (4), (7); 14 §4.14, 16 §7.3, §7.11, §11.1) on the real server with
 * real PostgreSQL and ClickHouse and real login sessions: team administration and its audit rows,
 * what a {@code listed} member sees through its teams (404 elsewhere, lists filtered, a group
 * service covering an application put into the group later), the session end when membership or
 * services change or the team is deleted (and no session end where the scope stays), the current
 * database answer of {@link AppAccessPolicy#canUserSeeApp}, the {@code team} filter, the user
 * e-mail address of the administration and of the account page, and team dashboards.
 */
@Tag("req:SEC-95")
@Tag("req:SEC-50")
@Tag("req:SEC-80")
@Tag("req:F-S05")
class TeamsIT {

  private static final String USERS = "/api/v1/admin/users";
  private static final String TEAMS = "/api/v1/admin/teams";

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static TestUsers users;
  private static ApiTestClient admin;
  private static int appA;
  private static int appB;
  private static String groupG;
  private static String suffix;

  @BeforeAll
  static void start() {
    env = ServerTestEnvironment.start();
    server =
        ArgosTestServer.start(
            env,
            Map.of(
                "argos.ratelimit.login-per-ip-per-minute", "10000",
                "argos.ratelimit.api-per-user-per-second", "10000",
                "argos.ratelimit.api-burst-per-user", "10000"));
    users = new TestUsers(env);
    admin = login(users.create(Role.ADMIN));
    suffix = UUID.randomUUID().toString().substring(0, 8);
    groupG = "tgrp-" + suffix;
    appA = createApp("team-a-" + suffix, null);
    appB = createApp("team-b-" + suffix, null);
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

  private static String createTeam(String name) {
    ApiResponse created = admin.post(TEAMS, Map.of("name", name));
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    return created.json().path("data").path("team").path("id").asString();
  }

  private static ApiResponse members(String team, UUID... ids) {
    List<String> list = new ArrayList<>();
    for (UUID id : ids) {
      list.add(id.toString());
    }
    return admin.put(TEAMS + "/" + team + "/members", Map.of("user_ids", list));
  }

  private static ApiResponse services(String team, List<Integer> apps, List<String> groups) {
    return admin.put(TEAMS + "/" + team + "/apps", Map.of("apps", apps, "groups", groups));
  }

  /** A viewer with selected access and no personal grant. */
  private static TestUser listedViewer() {
    TestUser user = users.create(Role.VIEWER);
    ApiResponse patched =
        admin.patch(
            USERS + "/" + user.id(),
            Map.of(
                "app_access", Map.of("scope", "listed", "apps", List.of(), "groups", List.of())));
    assertThat(patched.status()).as(patched.toString()).isEqualTo(200);
    return user;
  }

  private static void assertHidden(ApiResponse response) {
    assertThat(response.status()).as(response.toString()).isEqualTo(404);
    assertThat(response.errorCode()).contains("not_found");
  }

  private static void assertRevoked(ApiTestClient client) {
    ApiResponse stale = client.get("/api/v1/apps");
    assertThat(stale.status()).as(stale.toString()).isEqualTo(401);
    assertThat(stale.errorCode()).contains("session_revoked");
  }

  private static List<Integer> appIds(ApiResponse list) {
    return appIds(list.json().path("data"));
  }

  private static List<Integer> appIds(JsonNode rows) {
    List<Integer> out = new ArrayList<>();
    for (JsonNode n : rows) {
      out.add(n.path("app_id").asInt());
    }
    return out;
  }

  private static List<AuditLog.Row> audit(String action, String targetId) {
    return AuditLog.rows(env, action).stream().filter(r -> targetId.equals(r.targetId())).toList();
  }

  private static JsonNode adminUser(UUID id) {
    for (JsonNode u : admin.get(USERS).json().path("data")) {
      if (u.path("id").asString().equals(id.toString())) {
        return u;
      }
    }
    throw new AssertionError("user not listed");
  }

  // --- tests -------------------------------------------------------------------------------------

  @Test
  @DisplayName(
      "T-SV-070a team administration: create, unique name ignoring case (409), rename and"
          + " description, detail with members and services, list counts, validation, audit"
          + " TEAM_CREATED/TEAM_UPDATED/TEAM_DELETED, administrators only")
  void administration() {
    String name = "Payments-" + suffix;
    ApiResponse created =
        admin.post(TEAMS, Map.of("name", name, "description", "  Owns the checkout  "));
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    JsonNode team = created.json().path("data").path("team");
    String id = team.path("id").asString();
    assertThat(team.path("name").asString()).isEqualTo(name);
    assertThat(team.path("description").asString()).isEqualTo("Owns the checkout");
    assertThat(team.path("member_count").asInt()).isZero();

    ApiResponse dup = admin.post(TEAMS, Map.of("name", name.toUpperCase(Locale.ROOT)));
    assertThat(dup.status()).isEqualTo(409);
    assertThat(dup.errorCode()).contains("already_exists");
    assertThat(admin.post(TEAMS, Map.of("name", "   ")).status()).isEqualTo(400);
    assertThat(admin.post(TEAMS, Map.of("name", "x".repeat(65))).status()).isEqualTo(400);
    assertThat(admin.post(TEAMS, Map.of("name", "ok", "description", "d".repeat(257))).status())
        .isEqualTo(400);

    ApiResponse renamed =
        admin.patch(TEAMS + "/" + id, Map.of("name", name + "-x", "description", ""));
    assertThat(renamed.status()).as(renamed.toString()).isEqualTo(200);
    assertThat(renamed.json().path("data").path("team").path("description").isNull()).isTrue();

    TestUser member = users.create(Role.VIEWER);
    assertThat(members(id, member.id()).status()).isEqualTo(200);
    assertThat(services(id, List.of(appA), List.of(groupG)).status()).isEqualTo(200);
    JsonNode detail = admin.get(TEAMS + "/" + id).json().path("data");
    assertThat(detail.path("members").get(0).path("id").asString())
        .isEqualTo(member.id().toString());
    assertThat(detail.path("members").get(0).path("app_scope").asString()).isEqualTo("all");
    assertThat(detail.path("services").path("apps").get(0).asInt()).isEqualTo(appA);
    assertThat(detail.path("services").path("groups").get(0).asString()).isEqualTo(groupG);
    boolean listed = false;
    for (JsonNode row : admin.get(TEAMS).json().path("data")) {
      if (row.path("id").asString().equals(id)) {
        listed = true;
        assertThat(row.path("member_count").asInt()).isEqualTo(1);
        assertThat(row.path("service_count").asInt()).isEqualTo(2);
      }
    }
    assertThat(listed).isTrue();

    // Validation of members and services.
    assertThat(
            admin
                .put(TEAMS + "/" + id + "/members", Map.of("user_ids", List.of("not-a-uuid")))
                .status())
        .isEqualTo(400);
    assertThat(members(id, UUID.randomUUID()).body()).contains("user_ids").contains("not_found");
    assertThat(services(id, List.of(999_999), List.of()).body())
        .contains("apps")
        .contains("not_found");
    assertThat(services(id, List.of(), List.of("g".repeat(65))).status()).isEqualTo(400);
    assertHidden(admin.get(TEAMS + "/" + UUID.randomUUID()));

    // Administrators only.
    ApiTestClient operator = login(users.create(Role.OPERATOR));
    assertThat(operator.get(TEAMS).status()).isEqualTo(403);
    assertThat(operator.post(TEAMS, Map.of("name", "nope")).status()).isEqualTo(403);

    assertThat(audit("TEAM_CREATED", id)).hasSize(1);
    assertThat(audit("TEAM_CREATED", id).get(0).after()).contains(name);
    assertThat(audit("TEAM_UPDATED", id).get(0).before()).contains("Owns the checkout");
    assertThat(audit("TEAM_MEMBERS_CHANGED", id).get(0).after()).contains(member.id().toString());
    assertThat(audit("TEAM_APPS_CHANGED", id).get(0).after())
        .contains(Integer.toString(appA))
        .contains(groupG);

    assertThat(admin.delete(TEAMS + "/" + id).status()).isEqualTo(204);
    assertHidden(admin.get(TEAMS + "/" + id));
    assertThat(audit("TEAM_DELETED", id).get(0).before())
        .contains(member.id().toString())
        .contains(Integer.toString(appA));
  }

  @Test
  @DisplayName(
      "T-SV-070b a listed member sees personal grants plus its teams' services: 404 before, its"
          + " team application after (lists, /auth/me), the other one still 404; joining, a"
          + " service change, leaving and the team's deletion each end its sessions at once")
  void visibilityThroughTeams() {
    TestUser user = listedViewer();
    ApiTestClient first = login(user);
    assertHidden(first.get("/api/v1/apps/" + appA));
    assertThat(appIds(first.get("/api/v1/apps"))).isEmpty();

    String team = createTeam("Checkout-" + suffix);
    assertThat(services(team, List.of(appA), List.of()).status()).isEqualTo(200);
    assertThat(members(team, user.id()).status()).isEqualTo(200);
    assertRevoked(first);

    ApiTestClient member = login(user);
    assertThat(member.get("/api/v1/apps/" + appA).status()).isEqualTo(200);
    assertHidden(member.get("/api/v1/apps/" + appB));
    assertThat(appIds(member.get("/api/v1/apps"))).containsExactly(appA);
    JsonNode me = member.get("/api/v1/auth/me").json().path("data").path("app_access");
    assertThat(me.path("scope").asString()).isEqualTo("listed");
    assertThat(me.path("apps").get(0).asInt()).isEqualTo(appA);
    // The administration shows the personal grants (none) and the team.
    JsonNode row = adminUser(user.id());
    assertThat(row.path("app_access").path("apps").size()).isZero();
    assertThat(row.path("team_ids").get(0).asString()).isEqualTo(team);

    // A service change: appB added, sessions end, appB visible after a new login.
    assertThat(services(team, List.of(appA, appB), List.of()).status()).isEqualTo(200);
    assertRevoked(member);
    ApiTestClient wider = login(user);
    assertThat(wider.get("/api/v1/apps/" + appB).status()).isEqualTo(200);

    // Leaving the team: back to nothing.
    assertThat(members(team).status()).isEqualTo(200);
    assertRevoked(wider);
    ApiTestClient outside = login(user);
    assertHidden(outside.get("/api/v1/apps/" + appA));

    // Deleting a team of a member ends its sessions too.
    assertThat(members(team, user.id()).status()).isEqualTo(200);
    ApiTestClient again = login(user);
    assertThat(again.get("/api/v1/apps/" + appA).status()).isEqualTo(200);
    assertThat(admin.delete(TEAMS + "/" + team).status()).isEqualTo(204);
    assertRevoked(again);
    assertHidden(login(user).get("/api/v1/apps/" + appA));
    assertThat(
            AuditLog.rows(env, "SESSION_REVOKED").stream()
                .anyMatch(
                    r ->
                        r.after() != null
                            && r.after().contains(user.id().toString())
                            && "role_changed".equals(r.reason())))
        .isTrue();
  }

  @Test
  @DisplayName(
      "T-SV-070c a group service covers an application put into the group later; members whose"
          + " scope does not change (all users, a service they already had) keep their sessions")
  void groupsAndNoNeedlessRevocation() {
    String team = createTeam("Group-" + suffix);
    assertThat(services(team, List.of(), List.of(groupG)).status()).isEqualTo(200);
    TestUser listedUser = listedViewer();
    TestUser allUser = users.create(Role.VIEWER);
    ApiTestClient allClient = login(allUser);
    assertThat(members(team, listedUser.id(), allUser.id()).status()).isEqualTo(200);
    // The all user's scope did not change: its session stays.
    assertThat(allClient.get("/api/v1/apps").status()).isEqualTo(200);

    ApiTestClient member = login(listedUser);
    assertThat(appIds(member.get("/api/v1/apps"))).isEmpty();
    int later = createApp("team-later-" + suffix, groupG);
    // The group map of the policy is dropped when an application joins a group.
    assertThat(member.get("/api/v1/apps/" + later).status()).isEqualTo(200);
    assertThat(appIds(member.get("/api/v1/apps"))).containsExactly(later);

    // A personal grant equal to the team service: adding the service again changes nothing.
    TestUser personal = users.create(Role.VIEWER);
    assertThat(
            admin
                .patch(
                    USERS + "/" + personal.id(),
                    Map.of("app_access", Map.of("scope", "listed", "apps", List.of(appA))))
                .status())
        .isEqualTo(200);
    String other = createTeam("Same-" + suffix);
    assertThat(services(other, List.of(appA), List.of()).status()).isEqualTo(200);
    ApiTestClient personalClient = login(personal);
    assertThat(members(other, personal.id()).status()).isEqualTo(200);
    // appA was already granted personally: the union is the same, so the session stays.
    assertThat(personalClient.get("/api/v1/apps").status()).isEqualTo(200);
  }

  @Test
  @DisplayName(
      "T-SV-070d AppAccessPolicy.canUserSeeApp answers from the current database: all and"
          + " administrators true, listed by personal grants or team services (groups now), false"
          + " for a disabled, deleted or unknown user")
  void canUserSeeApp() {
    AppAccessPolicy policy = server.bean(AppAccessPolicy.class);
    TestUser allUser = users.create(Role.VIEWER);
    TestUser adminUser = users.create(Role.ADMIN);
    TestUser listed = listedViewer();
    assertThat(policy.canUserSeeApp(allUser.id(), appB)).isTrue();
    assertThat(policy.canUserSeeApp(adminUser.id(), appB)).isTrue();
    assertThat(policy.canUserSeeApp(listed.id(), appA)).isFalse();

    String team = createTeam("Policy-" + suffix);
    String group = "pgrp-" + suffix;
    assertThat(services(team, List.of(appA), List.of(group)).status()).isEqualTo(200);
    assertThat(members(team, listed.id()).status()).isEqualTo(200);
    assertThat(policy.canUserSeeApp(listed.id(), appA)).isTrue();
    assertThat(policy.canUserSeeApp(listed.id(), appB)).isFalse();
    int inGroup = createApp("policy-group-" + suffix, group);
    assertThat(policy.canUserSeeApp(listed.id(), inGroup)).isTrue();

    // Losing the membership cuts it at once.
    assertThat(members(team).status()).isEqualTo(200);
    assertThat(policy.canUserSeeApp(listed.id(), appA)).isFalse();

    // A personal grant alone.
    assertThat(
            admin
                .patch(
                    USERS + "/" + listed.id(),
                    Map.of("app_access", Map.of("scope", "listed", "apps", List.of(appB))))
                .status())
        .isEqualTo(200);
    assertThat(policy.canUserSeeApp(listed.id(), appB)).isTrue();

    // Disabled and deleted users see nothing; unknown users neither.
    assertThat(admin.patch(USERS + "/" + allUser.id(), Map.of("enabled", false)).status())
        .isEqualTo(200);
    assertThat(policy.canUserSeeApp(allUser.id(), appA)).isFalse();
    assertThat(admin.delete(USERS + "/" + listed.id()).status()).isEqualTo(204);
    assertThat(policy.canUserSeeApp(listed.id(), appB)).isFalse();
    assertThat(policy.canUserSeeApp(UUID.randomUUID(), appA)).isFalse();
  }

  @Test
  @DisplayName(
      "T-SV-070e the team filter: GET /teams (mine, member counts, only visible app ids),"
          + " team=<id>|mine on the overview, the application list, the alert history of every"
          + " application and the report list (intersection with what the user sees); unknown"
          + " and malformed teams 400 filter_invalid")
  void teamFilter() {
    String team = createTeam("Filter-" + suffix);
    assertThat(services(team, List.of(appA), List.of()).status()).isEqualTo(200);
    TestUser allUser = users.create(Role.VIEWER);
    assertThat(members(team, allUser.id()).status()).isEqualTo(200);
    ApiTestClient viewer = login(allUser);

    JsonNode mine = null;
    for (JsonNode t : viewer.get("/api/v1/teams").json().path("data")) {
      if (t.path("id").asString().equals(team)) {
        mine = t;
      }
    }
    assertThat(mine).isNotNull();
    assertThat(mine.path("mine").asBoolean()).isTrue();
    assertThat(mine.path("member_count").asInt()).isEqualTo(1);
    assertThat(mine.path("app_ids").get(0).asInt()).isEqualTo(appA);

    // The application list and the overview narrowed to the team (an all user sees both).
    assertThat(appIds(viewer.get("/api/v1/apps"))).contains(appA, appB);
    assertThat(appIds(viewer.get("/api/v1/apps?team=" + team))).containsExactly(appA);
    assertThat(appIds(viewer.get("/api/v1/apps?team=mine"))).containsExactly(appA);
    ApiResponse overview = viewer.get("/api/v1/overview?team=" + team);
    assertThat(overview.status()).as(overview.toString()).isEqualTo(200);
    assertThat(appIds(overview.json().path("data").path("apps"))).doesNotContain(appB);
    assertThat(viewer.get("/api/v1/overview/alerts?team=mine").status()).isEqualTo(200);

    // A listed user outside the team: the team's services are not widened into its view.
    TestUser listedUser = listedViewer();
    ApiTestClient listed = login(listedUser);
    JsonNode seen = null;
    for (JsonNode t : listed.get("/api/v1/teams").json().path("data")) {
      if (t.path("id").asString().equals(team)) {
        seen = t;
      }
    }
    assertThat(seen).isNotNull();
    assertThat(seen.path("mine").asBoolean()).isFalse();
    assertThat(seen.path("app_ids").size()).isZero();
    assertThat(appIds(listed.get("/api/v1/apps?team=" + team))).isEmpty();
    // mine without teams: nothing.
    assertThat(appIds(listed.get("/api/v1/apps?team=mine"))).isEmpty();

    // Alert history and reports take the filter.
    Instant to = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    String r = "from=" + to.minus(1, ChronoUnit.HOURS) + "&to=" + to;
    assertThat(viewer.get("/api/v1/alerts/events?" + r + "&team=" + team).status()).isEqualTo(200);
    assertThat(viewer.get("/api/v1/reports?team=mine").status()).isEqualTo(200);

    // Unknown and malformed teams.
    ApiResponse unknown = viewer.get("/api/v1/apps?team=" + UUID.randomUUID());
    assertThat(unknown.status()).isEqualTo(400);
    assertThat(unknown.errorCode()).contains("filter_invalid");
    assertThat(unknown.body()).contains("not_found");
    ApiResponse bad = viewer.get("/api/v1/overview?team=everyone");
    assertThat(bad.status()).isEqualTo(400);
    assertThat(bad.errorCode()).contains("filter_invalid");
  }

  @Test
  @DisplayName(
      "T-SV-070f user e-mail and teams in the administration (create and patch, list, form"
          + " check, USER_EMAIL_CHANGED with email_set only) and on the account page (current"
          + " password: wrong 422, right 200, empty clears); the address never in audit rows")
  void emailAndUserTeams() {
    String team = createTeam("Mail-" + suffix);
    String address = "ops-" + suffix + "@example.com";
    Map<String, Object> create = new LinkedHashMap<>();
    create.put("username", TestUsers.newUsername());
    create.put("roles", List.of("viewer"));
    create.put("password", "Correct-Horse-" + suffix);
    create.put("must_change_password", false);
    create.put("email", address);
    create.put("team_ids", List.of(team));
    ApiResponse created = admin.post(USERS, create);
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    JsonNode user = created.json().path("data").path("user");
    String id = user.path("id").asString();
    assertThat(user.path("email").asString()).isEqualTo(address);
    assertThat(user.path("team_ids").get(0).asString()).isEqualTo(team);
    assertThat(audit("TEAM_MEMBERS_CHANGED", team)).hasSize(1);

    // Patch: invalid, changed, cleared; teams replaced.
    assertThat(admin.patch(USERS + "/" + id, Map.of("email", "not an address")).status())
        .isEqualTo(400);
    assertThat(admin.patch(USERS + "/" + id, Map.of("team_ids", List.of("bad"))).status())
        .isEqualTo(400);
    assertThat(
            admin
                .patch(USERS + "/" + id, Map.of("team_ids", List.of(UUID.randomUUID().toString())))
                .body())
        .contains("team_ids")
        .contains("not_found");
    ApiResponse changed = admin.patch(USERS + "/" + id, Map.of("email", "new-" + address));
    assertThat(changed.status()).as(changed.toString()).isEqualTo(200);
    assertThat(changed.json().path("data").path("email").asString()).isEqualTo("new-" + address);
    ApiResponse noTeams = admin.patch(USERS + "/" + id, Map.of("team_ids", List.of()));
    assertThat(noTeams.json().path("data").path("team_ids").size()).isZero();
    List<AuditLog.Row> emailRows = audit("USER_EMAIL_CHANGED", id);
    assertThat(emailRows).hasSize(1);
    assertThat(emailRows.get(0).before()).contains("email_set");
    for (String action :
        List.of("USER_CREATED", "USER_EMAIL_CHANGED", "TEAM_MEMBERS_CHANGED", "USER_UPDATED")) {
      for (AuditLog.Row row : AuditLog.rows(env, action)) {
        assertThat(String.valueOf(row.before()) + row.after() + row.reason())
            .as("no address in %s", action)
            .doesNotContain(address);
      }
    }

    // The account page: the user changes its own address with its password.
    ApiTestClient self = server.client();
    assertThat(self.login(user.path("username").asString(), "Correct-Horse-" + suffix).status())
        .isEqualTo(200);
    assertThat(self.get("/api/v1/account/email").json().path("data").path("email").asString())
        .isEqualTo("new-" + address);
    ApiResponse wrong =
        self.put("/api/v1/account/email", Map.of("current", "wrong-password", "email", address));
    assertThat(wrong.status()).isEqualTo(422);
    assertThat(wrong.body()).contains("current").contains("incorrect");
    assertThat(self.put("/api/v1/account/email", Map.of("email", address)).status()).isEqualTo(400);
    ApiResponse invalid =
        self.put(
            "/api/v1/account/email", Map.of("current", "Correct-Horse-" + suffix, "email", "a@b"));
    assertThat(invalid.status()).isEqualTo(400);
    ApiResponse own =
        self.put(
            "/api/v1/account/email",
            Map.of("current", "Correct-Horse-" + suffix, "email", address));
    assertThat(own.status()).as(own.toString()).isEqualTo(200);
    assertThat(own.json().path("data").path("email").asString()).isEqualTo(address);
    // No session ended.
    assertThat(self.get("/api/v1/apps").status()).isEqualTo(200);
    ApiResponse cleared =
        self.put(
            "/api/v1/account/email", Map.of("current", "Correct-Horse-" + suffix, "email", ""));
    assertThat(cleared.json().path("data").path("email").isNull()).isTrue();
    List<AuditLog.Row> selfRows = audit("USER_EMAIL_CHANGED", id);
    assertThat(selfRows.stream().filter(r -> "failure".equals(r.result())).count())
        .isGreaterThanOrEqualTo(1);
    for (AuditLog.Row row : selfRows) {
      assertThat(String.valueOf(row.before()) + row.after()).doesNotContain(address);
    }

    // Deleting the user removes its memberships.
    assertThat(admin.patch(USERS + "/" + id, Map.of("team_ids", List.of(team))).status())
        .isEqualTo(200);
    assertThat(admin.delete(USERS + "/" + id).status()).isEqualTo(204);
    assertThat(admin.get(TEAMS + "/" + team).json().path("data").path("members").size()).isZero();
  }

  @Test
  @DisplayName(
      "T-SV-070g team dashboards: members of the chosen teams, the owner and administrators read"
          + " it, anybody else 404; team without team_ids, team_ids with another visibility and"
          + " unknown teams are 400")
  void teamDashboards() {
    String team = createTeam("Board-" + suffix);
    TestUser member = users.create(Role.VIEWER);
    TestUser stranger = users.create(Role.VIEWER);
    TestUser owner = users.create(Role.OPERATOR);
    assertThat(members(team, member.id()).status()).isEqualTo(200);
    ApiTestClient ownerClient = login(owner);
    Map<String, Object> definition =
        Map.of("version", 1, "variables", Map.of(), "widgets", List.of());

    Map<String, Object> body = new LinkedHashMap<>();
    body.put("title", "Team board");
    body.put("visibility", "team");
    body.put("definition", definition);
    assertThat(ownerClient.post("/api/v1/dashboards", body).body())
        .contains("team_ids")
        .contains("required");
    body.put("team_ids", List.of(UUID.randomUUID().toString()));
    assertThat(ownerClient.post("/api/v1/dashboards", body).body())
        .contains("team_ids")
        .contains("not_found");
    Map<String, Object> shared = new LinkedHashMap<>(body);
    shared.put("visibility", "shared");
    shared.put("team_ids", List.of(team));
    assertThat(ownerClient.post("/api/v1/dashboards", shared).body()).contains("not_allowed");

    body.put("team_ids", List.of(team));
    ApiResponse created = ownerClient.post("/api/v1/dashboards", body);
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    String id = created.json().path("data").path("dashboard_id").asString();
    assertThat(created.json().path("data").path("team_ids").get(0).asString()).isEqualTo(team);

    ApiTestClient memberClient = login(member);
    assertThat(memberClient.get("/api/v1/dashboards/" + id).status()).isEqualTo(200);
    boolean inList = false;
    for (JsonNode d : memberClient.get("/api/v1/dashboards").json().path("data")) {
      inList |= d.path("dashboard_id").asString().equals(id);
    }
    assertThat(inList).isTrue();
    assertHidden(login(stranger).get("/api/v1/dashboards/" + id));
    assertThat(admin.get("/api/v1/dashboards/" + id).status()).isEqualTo(200);

    // Leaving the team hides it again; deleting the team leaves it to its owner.
    assertThat(members(team).status()).isEqualTo(200);
    assertHidden(login(member).get("/api/v1/dashboards/" + id));
    assertThat(ownerClient.get("/api/v1/dashboards/" + id).status()).isEqualTo(200);
  }

  @Test
  @DisplayName(
      "T-SEC-95a team scope enforcement: a team service widens only its members' view (404 for"
          + " everybody else on application, instance and dashboard endpoints), a team filter never"
          + " widens a view, the team list shows no service an outsider cannot see, and leaving"
          + " the team cuts HTTP and canUserSeeApp at once")
  void teamScopeEnforcement() {
    String team = createTeam("Scope-" + suffix);
    assertThat(services(team, List.of(appB), List.of()).status()).isEqualTo(200);
    TestUser member = listedViewer();
    TestUser outsider = listedViewer();
    assertThat(members(team, member.id()).status()).isEqualTo(200);
    ApiTestClient in = login(member);
    ApiTestClient out = login(outsider);
    Instant to = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    String r = "from=" + to.minus(1, ChronoUnit.HOURS) + "&to=" + to;
    for (String path :
        List.of(
            "/api/v1/apps/" + appB,
            "/api/v1/apps/" + appB + "/instances",
            "/api/v1/apps/" + appB + "/dashboard?" + r)) {
      assertThat(in.get(path).status()).as(path).isEqualTo(200);
      assertHidden(out.get(path));
    }
    // A filter on someone else's team narrows to nothing; it never adds the team's services.
    assertThat(appIds(out.get("/api/v1/apps?team=" + team))).isEmpty();
    ApiResponse overview = out.get("/api/v1/overview?team=" + team);
    assertThat(overview.status()).isEqualTo(200);
    assertThat(overview.json().path("data").path("apps").size()).isZero();
    for (JsonNode t : out.get("/api/v1/teams").json().path("data")) {
      if (t.path("id").asString().equals(team)) {
        assertThat(t.path("app_ids").size()).as("services hidden from an outsider").isZero();
      }
    }
    AppAccessPolicy policy = server.bean(AppAccessPolicy.class);
    assertThat(policy.canUserSeeApp(member.id(), appB)).isTrue();
    assertThat(policy.canUserSeeApp(outsider.id(), appB)).isFalse();
    assertThat(members(team).status()).isEqualTo(200);
    assertRevoked(in);
    assertThat(policy.canUserSeeApp(member.id(), appB)).isFalse();
    assertHidden(login(member).get("/api/v1/apps/" + appB));
  }

  @Test
  @DisplayName(
      "T-SV-070h a listed member's WebSocket gets reauth and closes 4401 when it leaves its team")
  void webSocket() throws Exception {
    String team = createTeam("Socket-" + suffix);
    assertThat(services(team, List.of(appA), List.of()).status()).isEqualTo(200);
    TestUser user = listedViewer();
    assertThat(members(team, user.id()).status()).isEqualTo(200);
    ApiTestClient member = login(user);
    try (WsTestClient ws = WsTestClient.open(member)) {
      ws.subscribe("own", "counter", "{\"app\":" + appA + "}");
      ws.expect("ack", "own", Duration.ofSeconds(5));
      long t0 = System.nanoTime();
      assertThat(members(team).status()).isEqualTo(200);
      assertThat(ws.awaitClose(Duration.ofSeconds(5))).isTrue();
      assertThat(ws.closeCode()).isEqualTo(4401);
      assertThat(ws.frames().stream().anyMatch(f -> "reauth".equals(f.op()))).isTrue();
      assertThat(Duration.ofNanos(ws.closedNanos() - t0)).isLessThan(Duration.ofSeconds(3));
    }
  }
}
