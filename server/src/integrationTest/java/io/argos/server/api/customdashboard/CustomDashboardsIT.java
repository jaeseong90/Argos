/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.customdashboard;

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
import java.util.LinkedHashMap;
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
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * User-defined dashboards on a real server and PostgreSQL (F-U15, ADR-0010 C-266; 14 §4.18, 15
 * §9.14, 16 §7.10): T-API-015a create, read, list, replace, duplicate and delete with the stored
 * row; T-API-015b who reads and changes what (owner, another viewer, an operator, an administrator,
 * anonymous, a write without the CSRF header); T-API-015c the validation limits through the API;
 * T-API-015d optimistic concurrency; T-API-015e the per-user limit.
 */
@Tag("integration")
@Tag("req:F-U15")
class CustomDashboardsIT {

  private static final String BASE = "/api/v1/dashboards";
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static TestUsers.TestUser ownerUser;
  private static ApiTestClient owner;
  private static ApiTestClient otherViewer;
  private static ApiTestClient operator;
  private static ApiTestClient admin;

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
    ownerUser = new TestUsers(env).create(Role.VIEWER, o -> o.mustChangePassword(false));
    owner = login(ownerUser);
    otherViewer = login(Role.VIEWER);
    operator = login(Role.OPERATOR);
    admin = login(Role.ADMIN);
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

  private static ApiTestClient login(Role role) {
    return login(new TestUsers(env).create(role, o -> o.mustChangePassword(false)));
  }

  private static ApiTestClient login(TestUsers.TestUser user) {
    ApiTestClient client = server.client();
    ApiResponse r = client.login(user.username(), user.password());
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    return client;
  }

  private static Map<String, Object> body(Object... kv) {
    Map<String, Object> m = new LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) {
      m.put((String) kv[i], kv[i + 1]);
    }
    return m;
  }

  /** A definition with a time series, a number and a note widget. */
  private static JsonNode definition() {
    return JSON.readTree(
        """
        {"version": 1,
         "variables": {"apps": [1], "env": "prod", "instance": null},
         "widgets": [
          {"id": "tps", "type": "timeseries", "title": "TPS", "x": 0, "y": 0, "w": 8, "h": 2,
           "options": {"source": "app", "app": "$apps", "series": ["tps"]}},
          {"id": "err", "type": "number", "title": "Errors", "x": 8, "y": 0, "w": 4, "h": 1,
           "options": {"app": 1, "metric": "error_rate", "warn": 0.05, "critical": 0.1}},
          {"id": "memo", "type": "note", "title": "", "x": 8, "y": 1, "w": 4, "h": 1,
           "options": {"text": "<script>alert(1)</script>"}}]}
        """);
  }

  private static JsonNode create(ApiTestClient client, String title, String visibility) {
    ApiResponse r =
        client.post(
            BASE, body("title", title, "visibility", visibility, "definition", definition()));
    assertThat(r.status()).as(r.toString()).isEqualTo(201);
    return r.json().path("data");
  }

  private static String unique(String prefix) {
    return prefix + "-" + Long.toHexString(System.nanoTime());
  }

  private static List<String> ids(ApiResponse list) {
    List<String> out = new ArrayList<>();
    for (JsonNode n : list.json().path("data")) {
      out.add(n.path("dashboard_id").asString());
    }
    return out;
  }

  private static Map<String, Object> update(JsonNode current, String title, int revision) {
    return body(
        "title",
        title,
        "description",
        current.path("description").isNull() ? null : current.path("description").asString(),
        "visibility",
        current.path("visibility").asString(),
        "definition",
        current.path("definition"),
        "revision",
        revision);
  }

  private static String dbTitle(String id) throws Exception {
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement st =
            c.prepareStatement("SELECT title FROM argos.dashboards WHERE id = ?")) {
      st.setObject(1, UUID.fromString(id));
      try (ResultSet rs = st.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  @Test
  @DisplayName(
      "T-API-015a create 201 (owner, private, revision 1, definition as sent), get, list newest"
          + " first, replace (revision 2), duplicate (the caller's private copy), delete 204 then"
          + " 404; responses are no-store")
  void lifecycle() throws Exception {
    String title = unique("Payments");
    ApiResponse created =
        owner.post(
            BASE,
            body(
                "title",
                "  " + title + "  ",
                "description",
                "Checkout flow\nowned by team A",
                "definition",
                definition()));
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    assertThat(created.header("Cache-Control")).hasValue("no-store");
    JsonNode d = created.json().path("data");
    String id = d.path("dashboard_id").asString();
    assertThat(UUID.fromString(id).version()).isEqualTo(4);
    assertThat(d.path("title").asString()).isEqualTo(title);
    assertThat(d.path("description").asString()).isEqualTo("Checkout flow\nowned by team A");
    assertThat(d.path("visibility").asString()).isEqualTo("private");
    assertThat(d.path("owner_id").asString()).isEqualTo(ownerUser.id().toString());
    assertThat(d.path("owner_name").asString()).isEqualTo(ownerUser.username());
    assertThat(d.path("can_edit").asBoolean()).isTrue();
    assertThat(d.path("revision").asInt()).isEqualTo(1);
    assertThat(d.path("definition_version").asInt()).isEqualTo(1);
    assertThat(d.path("widget_count").asInt()).isEqualTo(3);
    assertThat(d.path("definition")).isEqualTo(definition());
    assertThat(dbTitle(id)).isEqualTo(title);

    ApiResponse got = owner.get(BASE + "/" + id);
    assertThat(got.status()).isEqualTo(200);
    assertThat(got.json().path("data").path("definition")).isEqualTo(definition());
    assertThat(
            got.json()
                .path("data")
                .path("definition")
                .path("widgets")
                .path(2)
                .path("options")
                .path("text")
                .asString())
        .as("stored and returned as text, never interpreted")
        .isEqualTo("<script>alert(1)</script>");

    JsonNode second = create(owner, unique("Second"), "private");
    ApiResponse list = owner.get(BASE);
    assertThat(list.status()).isEqualTo(200);
    List<String> listed = ids(list);
    assertThat(listed).contains(id, second.path("dashboard_id").asString());
    assertThat(listed.indexOf(second.path("dashboard_id").asString()))
        .as("newest change first")
        .isLessThan(listed.indexOf(id));
    JsonNode summary = list.json().path("data").path(listed.indexOf(id));
    assertThat(summary.has("definition")).as("lists carry no definition").isFalse();
    assertThat(summary.path("widget_count").asInt()).isEqualTo(3);

    ApiResponse replaced =
        owner.put(BASE + "/" + id, update(got.json().path("data"), "Renamed", 1));
    assertThat(replaced.status()).as(replaced.toString()).isEqualTo(200);
    assertThat(replaced.json().path("data").path("revision").asInt()).isEqualTo(2);
    assertThat(replaced.json().path("data").path("title").asString()).isEqualTo("Renamed");
    assertThat(replaced.json().path("data").path("updated_by_name").asString())
        .isEqualTo(ownerUser.username());
    assertThat(owner.get(BASE).json().path("data").path(0).path("dashboard_id").asString())
        .as("the replaced dashboard is the newest change")
        .isEqualTo(id);

    ApiResponse copy = otherViewer.post(BASE + "/" + id + "/duplicate", body("title", "Mine"));
    assertThat(copy.status()).as("a private dashboard of another user is hidden").isEqualTo(404);
    ApiResponse own = owner.post(BASE + "/" + id + "/duplicate", null);
    assertThat(own.status()).as(own.toString()).isEqualTo(201);
    JsonNode c = own.json().path("data");
    assertThat(c.path("dashboard_id").asString()).isNotEqualTo(id);
    assertThat(c.path("title").asString()).isEqualTo("Renamed");
    assertThat(c.path("visibility").asString()).isEqualTo("private");
    assertThat(c.path("revision").asInt()).isEqualTo(1);
    assertThat(c.path("definition")).isEqualTo(definition());

    ApiResponse deleted = owner.delete(BASE + "/" + id);
    assertThat(deleted.status()).isEqualTo(204);
    assertThat(owner.get(BASE + "/" + id).status()).isEqualTo(404);
    assertThat(owner.delete(BASE + "/" + id).status()).isEqualTo(404);
    assertThat(dbTitle(id)).isNull();
  }

  @Test
  @DisplayName(
      "T-API-015b private dashboards are the owner's only (404 for everybody else, administrators"
          + " included); shared ones are read and duplicated by every role and changed or deleted"
          + " only by the owner and administrators (403 not_owner otherwise)")
  void permissions() {
    JsonNode priv = create(owner, unique("Private"), "private");
    JsonNode shared = create(owner, unique("Shared"), "shared");
    String p = priv.path("dashboard_id").asString();
    String s = shared.path("dashboard_id").asString();

    for (ApiTestClient other : List.of(otherViewer, operator, admin)) {
      ApiResponse list = other.get(BASE);
      assertThat(list.status()).isEqualTo(200);
      assertThat(ids(list)).contains(s).doesNotContain(p);
      assertThat(other.get(BASE + "/" + p).status()).isEqualTo(404);
      assertThat(other.put(BASE + "/" + p, update(priv, "x", 1)).status()).isEqualTo(404);
      assertThat(other.delete(BASE + "/" + p).status()).isEqualTo(404);
      ApiResponse got = other.get(BASE + "/" + s);
      assertThat(got.status()).isEqualTo(200);
      assertThat(got.json().path("data").path("definition")).isEqualTo(definition());
      ApiResponse dup = other.post(BASE + "/" + s + "/duplicate", body("title", "Copy"));
      assertThat(dup.status()).as(dup.toString()).isEqualTo(201);
      assertThat(dup.json().path("data").path("visibility").asString()).isEqualTo("private");
      assertThat(dup.json().path("data").path("can_edit").asBoolean()).isTrue();
    }

    for (ApiTestClient notOwner : List.of(otherViewer, operator)) {
      assertThat(notOwner.get(BASE + "/" + s).json().path("data").path("can_edit").asBoolean())
          .isFalse();
      ApiResponse put = notOwner.put(BASE + "/" + s, update(shared, "Hijacked", 1));
      assertThat(put.status()).isEqualTo(403);
      assertThat(put.errorCode()).hasValue("not_owner");
      ApiResponse del = notOwner.delete(BASE + "/" + s);
      assertThat(del.status()).isEqualTo(403);
      assertThat(del.errorCode()).hasValue("not_owner");
    }

    JsonNode asAdmin = admin.get(BASE + "/" + s).json().path("data");
    assertThat(asAdmin.path("can_edit").asBoolean()).isTrue();
    ApiResponse adminPut = admin.put(BASE + "/" + s, update(asAdmin, "Edited by admin", 1));
    assertThat(adminPut.status()).as(adminPut.toString()).isEqualTo(200);
    assertThat(adminPut.json().path("data").path("owner_id").asString())
        .as("the owner stays")
        .isEqualTo(ownerUser.id().toString());
    assertThat(admin.delete(BASE + "/" + s).status()).isEqualTo(204);

    ApiTestClient anonymous = server.client();
    assertThat(anonymous.get(BASE).status()).isEqualTo(401);
    anonymous.fetchCsrf();
    assertThat(anonymous.post(BASE, body("title", "x", "definition", definition())).status())
        .isEqualTo(401);

    ApiTestClient noCsrf = login(Role.VIEWER).csrf(false);
    ApiResponse refused = noCsrf.post(BASE, body("title", "x", "definition", definition()));
    assertThat(refused.status()).isEqualTo(403);
    assertThat(refused.errorCode()).hasValue("csrf_invalid");
    assertThat(owner.get(BASE + "/" + p).status()).isEqualTo(200);
  }

  @Test
  @DisplayName(
      "T-API-015c validation through the API: unknown fields and widget types, the grid, 51"
          + " widgets (limit_exceeded), a body above 256 KB (payload_too_large), title length,"
          + " visibility, malformed ids")
  void validation() {
    ApiResponse unknownField =
        owner.post(BASE, body("title", "x", "definition", definition(), "owner_id", "x"));
    assertThat(unknownField.status()).isEqualTo(400);
    assertThat(unknownField.errorCode()).hasValue("invalid_request");
    assertThat(unknownField.body()).contains("owner_id").contains("unknown_field");

    JsonNode badType = definition();
    ((ObjectNode) badType.path("widgets").path(0)).put("type", "html");
    ((ObjectNode) badType.path("widgets").path(1)).put("w", 1);
    ApiResponse invalid = owner.post(BASE, body("title", "x", "definition", badType));
    assertThat(invalid.status()).isEqualTo(400);
    assertThat(invalid.body())
        .contains("definition.widgets[0].type")
        .contains("unknown_type")
        .contains("definition.widgets[1].w");

    ObjectNode many = JSON.createObjectNode().put("version", 1);
    ArrayNode widgets = many.putArray("widgets");
    for (int i = 0; i < 51; i++) {
      widgets
          .addObject()
          .put("id", "n" + i)
          .put("type", "note")
          .put("x", 0)
          .put("y", i)
          .put("w", 2)
          .put("h", 1)
          .putObject("options")
          .put("text", "");
    }
    ApiResponse tooMany = owner.post(BASE, body("title", "x", "definition", many));
    assertThat(tooMany.status()).isEqualTo(400);
    assertThat(tooMany.errorCode()).hasValue("limit_exceeded");

    ObjectNode big = JSON.createObjectNode().put("version", 1);
    big.putArray("widgets");
    big.put("pad", "x".repeat(300 * 1024));
    ApiResponse tooLarge = owner.post(BASE, body("title", "x", "definition", big));
    assertThat(tooLarge.status()).isEqualTo(400);
    assertThat(tooLarge.errorCode()).hasValue("payload_too_large");

    assertThat(
            owner.post(BASE, body("title", "t".repeat(121), "definition", definition())).status())
        .isEqualTo(400);
    assertThat(
            owner
                .post(BASE, body("title", "x", "visibility", "public", "definition", definition()))
                .status())
        .isEqualTo(400);
    assertThat(owner.post(BASE, body("title", "x")).status()).isEqualTo(400);
    assertThat(owner.post(BASE, null).status()).isEqualTo(400);
    ApiResponse badId = owner.get(BASE + "/not-a-uuid");
    assertThat(badId.status()).isEqualTo(400);
    assertThat(badId.body()).contains("invalid_format");
    assertThat(owner.get(BASE + "/" + UUID.randomUUID()).status()).isEqualTo(404);

    JsonNode d = create(owner, unique("Revision"), "private");
    Map<String, Object> noRevision = update(d, "x", 1);
    noRevision.remove("revision");
    assertThat(owner.put(BASE + "/" + d.path("dashboard_id").asString(), noRevision).status())
        .isEqualTo(400);
  }

  @Test
  @DisplayName(
      "T-API-015d two editors read revision 1: the first replace wins (revision 2), the second"
          + " gets 409 invalid_state (revision: conflict) and changes nothing")
  void concurrentUpdates() throws Exception {
    JsonNode shared = create(owner, unique("Concurrent"), "shared");
    String id = shared.path("dashboard_id").asString();
    JsonNode readByOwner = owner.get(BASE + "/" + id).json().path("data");
    JsonNode readByAdmin = admin.get(BASE + "/" + id).json().path("data");
    assertThat(readByOwner.path("revision").asInt()).isEqualTo(1);
    assertThat(readByAdmin.path("revision").asInt()).isEqualTo(1);

    ApiResponse first = owner.put(BASE + "/" + id, update(readByOwner, "First", 1));
    assertThat(first.status()).isEqualTo(200);
    assertThat(first.json().path("data").path("revision").asInt()).isEqualTo(2);

    ApiResponse second = admin.put(BASE + "/" + id, update(readByAdmin, "Second", 1));
    assertThat(second.status()).isEqualTo(409);
    assertThat(second.errorCode()).hasValue("invalid_state");
    assertThat(second.body()).contains("\"revision\"").contains("conflict");
    assertThat(dbTitle(id)).isEqualTo("First");

    ApiResponse retried = admin.put(BASE + "/" + id, update(readByAdmin, "Second", 2));
    assertThat(retried.status()).isEqualTo(200);
    assertThat(retried.json().path("data").path("revision").asInt()).isEqualTo(3);
    assertThat(dbTitle(id)).isEqualTo("Second");
  }

  @Test
  @DisplayName(
      "T-API-015e a user owns at most 100 dashboards: the 101st create and duplicate answer 409"
          + " invalid_state (dashboards: too_many); deleting one makes room")
  void perUserLimit() {
    ApiTestClient busy = login(Role.VIEWER);
    String last = null;
    for (int i = 0; i < 100; i++) {
      last = create(busy, "Board " + i, "private").path("dashboard_id").asString();
    }
    ApiResponse refused = busy.post(BASE, body("title", "one more", "definition", definition()));
    assertThat(refused.status()).isEqualTo(409);
    assertThat(refused.errorCode()).hasValue("invalid_state");
    assertThat(refused.body()).contains("too_many");
    assertThat(busy.post(BASE + "/" + last + "/duplicate", null).status()).isEqualTo(409);
    assertThat(busy.delete(BASE + "/" + last).status()).isEqualTo(204);
    assertThat(busy.post(BASE, body("title", "one more", "definition", definition())).status())
        .isEqualTo(201);
  }
}
