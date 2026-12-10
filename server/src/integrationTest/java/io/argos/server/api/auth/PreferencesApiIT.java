/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.auth;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.auth.Role;
import io.argos.server.config.IntegrationLogs;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.TestUsers;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * T-SV-374 and T-API-362 on a real server with PostgreSQL (JENNIFER P0 (3), ADR-0011 C-313; 14
 * §4.1, 12 §5.14.3, 13 §3.9, 16 §8.9): {@code GET·PUT /auth/me/preferences} gives the defaults to a
 * user that never saved any, stores only the known keys within their ranges (at most 4 KiB),
 * refuses anything else with 400 and a detail per field, keeps one row per user that the user
 * delete removes, and offers no path to another user's settings.
 */
@Tag("integration")
@Tag("req:C-313")
@Tag("req:SEC-129")
class PreferencesApiIT {

  private static final String PATH = "/api/v1/auth/me/preferences";
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;

  @BeforeAll
  static void start() {
    IntegrationLogs.ensureLogPath();
    env = ServerTestEnvironment.start();
    server =
        ArgosTestServer.start(
            env,
            Map.of(
                "argos.ratelimit.login-per-ip-per-minute", "100000",
                "argos.ratelimit.api-per-user-per-second", "100000",
                "argos.ratelimit.api-burst-per-user", "100000"));
  }

  @AfterAll
  static void stop() {
    if (server != null) {
      server.close();
    }
    if (env != null) {
      env.close();
    }
  }

  private static TestUsers.TestUser user(Role role) {
    return new TestUsers(env).create(role, o -> o.mustChangePassword(false));
  }

  private static ApiTestClient browser(TestUsers.TestUser user) {
    ApiTestClient client = server.client().userAgent("PreferencesApiIT/" + UUID.randomUUID());
    ApiResponse r = client.login(user.username(), user.password());
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    return client;
  }

  private static List<String> details(ApiResponse r) {
    List<String> out = new ArrayList<>();
    for (JsonNode d : r.json().path("error").path("details")) {
      out.add(d.path("field").asString() + ": " + d.path("reason").asString());
    }
    return out;
  }

  /** The stored {@code prefs} of a user, or null without a row. */
  private static String stored(UUID userId) throws Exception {
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement st =
            c.prepareStatement(
                "SELECT prefs::text FROM argos.user_preferences WHERE user_id = ?")) {
      st.setObject(1, userId);
      try (ResultSet rs = st.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static void assertDefaults(JsonNode data) {
    assertThat(data.propertyNames())
        .containsExactlyInAnyOrder(
            "alert_sound", "desktop_notify", "alert_scope", "network_device_views", "updated_at");
    JsonNode sound = data.path("alert_sound");
    assertThat(sound.propertyNames())
        .containsExactlyInAnyOrder(
            "enabled", "min_severity", "repeat_s", "volume", "resolved_chime");
    assertThat(sound.path("enabled").asBoolean()).isFalse();
    assertThat(sound.path("min_severity").asString()).isEqualTo("critical");
    assertThat(sound.path("repeat_s").asInt()).isEqualTo(60);
    assertThat(sound.path("volume").asInt()).isEqualTo(70);
    assertThat(sound.path("resolved_chime").asBoolean()).isFalse();
    JsonNode desktop = data.path("desktop_notify");
    assertThat(desktop.propertyNames()).containsExactlyInAnyOrder("enabled", "min_severity");
    assertThat(desktop.path("enabled").asBoolean()).isFalse();
    assertThat(desktop.path("min_severity").asString()).isEqualTo("critical");
    assertThat(data.path("alert_scope").asString()).isEqualTo("all_visible");
    assertThat(data.has("updated_at")).isTrue();
    assertThat(data.path("updated_at").isNull()).isTrue();
  }

  @Test
  @DisplayName(
      "T-SV-374a T-API-362 GET /auth/me/preferences without a saved row: the 14 §4.1 defaults"
          + " (sound and desktop off, critical, repeat 60 s, volume 70, all_visible, updated_at"
          + " null) for viewer, operator and admin; no session 401")
  void defaults() throws Exception {
    for (Role role : new Role[] {Role.VIEWER, Role.OPERATOR, Role.ADMIN}) {
      TestUsers.TestUser u = user(role);
      ApiResponse r = browser(u).get(PATH);
      assertThat(r.status()).as(role + " " + r).isEqualTo(200);
      assertDefaults(r.json().path("data"));
      assertThat(stored(u.id())).as("a read stores nothing").isNull();
    }
    assertThat(server.client().get(PATH).status()).isEqualTo(401);
    assertThat(server.client().put(PATH, Map.of("alert_scope", "my_teams")).status())
        .isIn(401, 403);
  }

  @Test
  @DisplayName(
      "T-SV-374b T-API-362 PUT stores a part (the other keys stay), answers and reads back the"
          + " merged settings with updated_at; the row holds exactly the known keys")
  void partialUpdate() throws Exception {
    TestUsers.TestUser u = user(Role.VIEWER);
    ApiTestClient b = browser(u);
    ApiResponse first =
        b.put(
            PATH,
            Map.of(
                "alert_sound",
                Map.of("enabled", true, "repeat_s", 30, "volume", 40),
                "alert_scope",
                "my_teams"));
    assertThat(first.status()).as(first.toString()).isEqualTo(200);
    JsonNode data = first.json().path("data");
    assertThat(data.path("alert_sound").path("enabled").asBoolean()).isTrue();
    assertThat(data.path("alert_sound").path("repeat_s").asInt()).isEqualTo(30);
    assertThat(data.path("alert_sound").path("volume").asInt()).isEqualTo(40);
    assertThat(data.path("alert_sound").path("min_severity").asString()).isEqualTo("critical");
    assertThat(data.path("alert_scope").asString()).isEqualTo("my_teams");
    assertThat(data.path("updated_at").isString()).isTrue();

    ApiResponse second =
        b.put(
            PATH,
            Map.of(
                "desktop_notify", Map.of("enabled", true, "min_severity", "warn"),
                "alert_sound", Map.of("resolved_chime", true)));
    assertThat(second.status()).as(second.toString()).isEqualTo(200);
    JsonNode read = b.get(PATH).json().path("data");
    assertThat(read.path("alert_sound").path("enabled").asBoolean()).isTrue();
    assertThat(read.path("alert_sound").path("repeat_s").asInt()).isEqualTo(30);
    assertThat(read.path("alert_sound").path("volume").asInt()).isEqualTo(40);
    assertThat(read.path("alert_sound").path("resolved_chime").asBoolean()).isTrue();
    assertThat(read.path("desktop_notify").path("enabled").asBoolean()).isTrue();
    assertThat(read.path("desktop_notify").path("min_severity").asString()).isEqualTo("warn");
    assertThat(read.path("alert_scope").asString()).isEqualTo("my_teams");

    // The object the GET answered may be sent back as is (updated_at is ignored).
    ApiResponse echo = b.put(PATH, JSON.writeValueAsString(read));
    assertThat(echo.status()).as(echo.toString()).isEqualTo(200);

    JsonNode row = JSON.readTree(stored(u.id()));
    assertThat(row.propertyNames())
        .containsExactlyInAnyOrder(
            "alert_sound", "desktop_notify", "alert_scope", "network_device_views");
    assertThat(row.path("alert_sound").propertyNames())
        .containsExactlyInAnyOrder(
            "enabled", "min_severity", "repeat_s", "volume", "resolved_chime");
    assertThat(row.path("desktop_notify").propertyNames())
        .containsExactlyInAnyOrder("enabled", "min_severity");
  }

  @Test
  @DisplayName(
      "T-SV-374b T-API-362 400 for an unknown key (<key>: unknown_field), a value out of range"
          + " (invalid, out_of_range, not_a_boolean, not_an_object), a body that is not an object,"
          + " and above 4 KiB (payload_too_large, body: too_large); nothing is stored")
  void refused() throws Exception {
    TestUsers.TestUser u = user(Role.OPERATOR);
    ApiTestClient b = browser(u);

    ApiResponse unknown = b.put(PATH, Map.of("sound_file", "https://example.com/a.mp3"));
    assertThat(unknown.status()).isEqualTo(400);
    assertThat(unknown.errorCode()).hasValue("invalid_request");
    assertThat(details(unknown)).containsExactly("sound_file: unknown_field");

    ApiResponse nested = b.put(PATH, Map.of("alert_sound", Map.of("enabled", true, "x", 1)));
    assertThat(nested.status()).isEqualTo(400);
    assertThat(details(nested)).containsExactly("alert_sound.x: unknown_field");

    ApiResponse ranges =
        b.put(
            PATH,
            Map.of(
                "alert_sound",
                Map.of("volume", 101, "repeat_s", 45, "min_severity", "info", "enabled", "on"),
                "desktop_notify",
                "yes",
                "alert_scope",
                "all"));
    assertThat(ranges.status()).isEqualTo(400);
    assertThat(details(ranges))
        .containsExactlyInAnyOrder(
            "alert_sound.volume: out_of_range",
            "alert_sound.repeat_s: invalid",
            "alert_sound.min_severity: invalid",
            "alert_sound.enabled: not_a_boolean",
            "desktop_notify: not_an_object",
            "alert_scope: invalid");

    ApiResponse array = b.put(PATH, "[1, 2]");
    assertThat(array.status()).isEqualTo(400);
    assertThat(details(array)).containsExactly("body: required");

    String big = "{\"alert_scope\": \"all_visible\", \"pad\": \"" + "x".repeat(4_200) + "\"}";
    ApiResponse tooLarge = b.put(PATH, big);
    assertThat(tooLarge.status()).isEqualTo(400);
    assertThat(tooLarge.errorCode()).hasValue("payload_too_large");
    assertThat(details(tooLarge)).containsExactly("body: too_large");

    assertThat(stored(u.id())).as("a refused PUT stores nothing").isNull();
    assertDefaults(b.get(PATH).json().path("data"));
  }

  @Test
  @DisplayName(
      "T-SV-374c deleting the user (an anonymisation) deletes its user_preferences row; the table"
          + " references users ON DELETE CASCADE")
  void deletedWithUser() throws Exception {
    TestUsers.TestUser admin = user(Role.ADMIN);
    TestUsers.TestUser victim = user(Role.VIEWER);
    ApiResponse saved = browser(victim).put(PATH, Map.of("alert_sound", Map.of("enabled", true)));
    assertThat(saved.status()).as(saved.toString()).isEqualTo(200);
    assertThat(stored(victim.id())).isNotNull();

    ApiResponse deleted = browser(admin).delete("/api/v1/admin/users/" + victim.id());
    assertThat(deleted.status()).as(deleted.toString()).isEqualTo(204);
    assertThat(stored(victim.id())).as("deleted with the user").isNull();

    try (Connection c = env.connect(PgAccount.OWNER);
        PreparedStatement st =
            c.prepareStatement(
                "SELECT confdeltype FROM pg_constraint WHERE conrelid ="
                    + " 'argos.user_preferences'::regclass AND contype = 'f'")) {
      try (ResultSet rs = st.executeQuery()) {
        assertThat(rs.next()).isTrue();
        assertThat(rs.getString(1)).as("ON DELETE CASCADE").isEqualTo("c");
        assertThat(rs.next()).as("one foreign key").isFalse();
      }
    }
  }

  @Test
  @DisplayName(
      "T-SV-374d no path to another user's settings: the user is always the caller (query and"
          + " body ids are ignored or refused), one user's change never shows for another")
  void ownOnly() throws Exception {
    TestUsers.TestUser a = user(Role.ADMIN);
    TestUsers.TestUser v = user(Role.VIEWER);
    ApiTestClient admin = browser(a);
    ApiTestClient viewer = browser(v);

    ApiResponse changed =
        admin.put(PATH + "?user_id=" + v.id(), Map.of("alert_sound", Map.of("volume", 5)));
    assertThat(changed.status()).as(changed.toString()).isEqualTo(200);
    assertThat(stored(a.id())).contains("\"volume\": 5");
    assertThat(stored(v.id())).as("the query names nobody").isNull();
    assertDefaults(viewer.get(PATH).json().path("data"));
    assertThat(
            viewer
                .get(PATH + "?user_id=" + a.id())
                .json()
                .path("data")
                .path("alert_sound")
                .path("volume")
                .asInt())
        .isEqualTo(70);

    ApiResponse other = admin.put(PATH, Map.of("user_id", v.id().toString()));
    assertThat(other.status()).isEqualTo(400);
    assertThat(details(other)).containsExactly("user_id: unknown_field");

    for (String path :
        List.of(
            "/api/v1/admin/users/" + v.id() + "/preferences",
            "/api/v1/users/" + v.id() + "/preferences",
            "/api/v1/auth/users/" + v.id() + "/preferences")) {
      assertThat(admin.get(path).status()).as(path).isEqualTo(404);
    }
  }
}
