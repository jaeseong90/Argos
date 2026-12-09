/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.auth.Role;
import io.argos.server.entity.EntitySources;
import io.argos.server.entity.EntitySync;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityUpsert;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.AuditLog;
import io.argos.server.testing.auth.TestUsers;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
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
 * T-SV-323a~e: network devices assigned to teams (docs/24 section 13 PD-5, ADR-0011 C-307 lane
 * NDM-TEAMS) on the real server with PostgreSQL and ClickHouse. A device names its teams on create
 * and change and in the CSV import; the rows are {@code team_entities} and the catalog reflects
 * them at once, so members of the teams see the device without a reload. The team screen's database
 * set leaves a team's devices alone. Devices are loopback addresses nobody answers on ({@code
 * argos.testing.ndm-allow-loopback=true}); no packet leaves loopback.
 */
@Tag("integration")
@Tag("req:C-307")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class NetworkDeviceTeamsIT {

  private static final String BASE = "/api/v1/admin/network";
  private static final String NETWORK = "/api/v1/network";
  private static final String TEAMS = "/api/v1/admin/teams";
  private static final String SUFFIX = NdmItData.secret("").substring(0, 8);

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ApiTestClient admin;

  /** A viewer of listed applications, member of team one. */
  private static ApiTestClient member;

  /** A viewer of listed applications, member of team two. */
  private static ApiTestClient outsider;

  private static String teamOne;
  private static String teamOneName;
  private static String teamTwo;
  private static String teamTwoName;
  private static String deviceId;
  private static String deviceEntity;

  @BeforeAll
  static void start() throws Exception {
    env = ServerTestEnvironment.start();
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    p.put("argos.testing.ndm-allow-loopback", "true");
    server = ArgosTestServer.start(env, p);
    TestUsers users = new TestUsers(env);
    TestUsers.TestUser adminUser = users.create(Role.ADMIN, x -> x.mustChangePassword(false));
    TestUsers.TestUser memberUser = users.create(Role.VIEWER, x -> x.mustChangePassword(false));
    TestUsers.TestUser outsiderUser = users.create(Role.VIEWER, x -> x.mustChangePassword(false));
    for (TestUsers.TestUser u : List.of(memberUser, outsiderUser)) {
      assertThat(sql("UPDATE argos.users SET app_scope = 'listed' WHERE id = ?", u.id()))
          .isEqualTo(1);
    }
    admin = login(adminUser);
    teamOneName = "net-one-" + SUFFIX;
    teamTwoName = "net-two-" + SUFFIX;
    teamOne = team(teamOneName, memberUser);
    teamTwo = team(teamTwoName, outsiderUser);
    // Team membership reaches the catalog with its next context load: now.
    server.bean(EntitySync.class).refreshContext();
    member = login(memberUser);
    outsider = login(outsiderUser);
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

  private static ApiTestClient login(TestUsers.TestUser u) {
    ApiTestClient c = server.client().newBrowser();
    assertThat(c.login(u.username(), u.password()).status()).isEqualTo(200);
    return c;
  }

  private static String team(String name, TestUsers.TestUser memberUser) {
    ApiResponse created = admin.post(TEAMS, Map.of("name", name));
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    String id = created.json().path("data").path("team").path("id").asString();
    ApiResponse members =
        admin.put(
            TEAMS + "/" + id + "/members", Map.of("user_ids", List.of(memberUser.id().toString())));
    assertThat(members.status()).as(members.toString()).isEqualTo(200);
    return id;
  }

  private static int sql(String statement, Object... args) throws Exception {
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps = c.prepareStatement(statement)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      return ps.executeUpdate();
    }
  }

  /** The team ids of one entity's {@code team_entities} rows. */
  private static Set<String> rows(String entity) throws Exception {
    Set<String> out = new LinkedHashSet<>();
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps =
            c.prepareStatement(
                "SELECT team_id FROM argos.team_entities WHERE entity_id = ? ORDER BY team_id")) {
      ps.setLong(1, Long.parseUnsignedLong(entity));
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(rs.getObject(1, UUID.class).toString());
        }
      }
    }
    return out;
  }

  private static int teamRows(String team) throws Exception {
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps =
            c.prepareStatement("SELECT count(*) FROM argos.team_entities WHERE team_id = ?")) {
      ps.setObject(1, UUID.fromString(team));
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getInt(1);
      }
    }
  }

  private static Set<String> teamIds(JsonNode settings) {
    Set<String> out = new LinkedHashSet<>();
    for (JsonNode t : settings.path("teams")) {
      out.add(t.path("id").asString());
    }
    return out;
  }

  private static Set<String> listed(ApiTestClient client, String query) {
    ApiResponse r = client.get(NETWORK + "/devices?limit=200" + query);
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    Set<String> out = new LinkedHashSet<>();
    for (JsonNode row : r.json().path("data")) {
      out.add(row.path("entity_id").asString());
    }
    return out;
  }

  private static String byTeam(String name) {
    return "&team=" + URLEncoder.encode(name, StandardCharsets.UTF_8);
  }

  private static Map<String, Object> device(String address, int port, String name) {
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("address", address);
    b.put("port", port);
    b.put("name", name);
    return b;
  }

  @Test
  @Order(1)
  @DisplayName(
      "T-SV-323a a device names its teams on create and change (absent: unchanged, empty: none);"
          + " the response and the settings carry id and name, members of the teams see it at once"
          + " and others do not, the team filter of the list follows, and a new address takes the"
          + " teams along")
  void assignOnCreateAndChange() throws Exception {
    Map<String, Object> body = device("127.0.0.81", 1161, "sw-team-" + SUFFIX);
    body.put("teams", List.of(teamOne));
    ApiResponse created = admin.post(BASE + "/devices", body);
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    JsonNode d = created.json().path("data");
    deviceId = d.path("device_id").asString();
    deviceEntity = d.path("entity_id").asString();
    assertThat(teamIds(d)).containsExactly(teamOne);
    assertThat(d.path("teams").get(0).path("name").asString()).isEqualTo(teamOneName);
    assertThat(rows(deviceEntity)).containsExactly(teamOne);
    assertThat(listed(member, "")).as("member of team one, no reload").contains(deviceEntity);
    assertThat(member.get(NETWORK + "/devices/" + deviceEntity).status()).isEqualTo(200);
    assertThat(listed(outsider, "")).doesNotContain(deviceEntity);
    assertThat(outsider.get(NETWORK + "/devices/" + deviceEntity).status()).isEqualTo(404);
    assertThat(listed(admin, byTeam(teamOneName))).containsExactly(deviceEntity);
    assertThat(listed(admin, byTeam(teamTwoName))).isEmpty();
    JsonNode detail =
        admin.get(NETWORK + "/devices/" + deviceEntity).json().path("data").path("device");
    assertThat(detail.path("teams").toString()).contains(teamOneName);

    // absent: unchanged
    ApiResponse renamed =
        admin.put(
            BASE + "/devices/" + deviceId,
            Map.of("address", "127.0.0.81", "name", "sw-team-renamed-" + SUFFIX));
    assertThat(renamed.status()).as(renamed.toString()).isEqualTo(200);
    assertThat(teamIds(renamed.json().path("data"))).containsExactly(teamOne);
    assertThat(teamIds(admin.get(BASE + "/devices/" + deviceId).json().path("data")))
        .containsExactly(teamOne);

    // replaced: team two only
    ApiResponse moved =
        admin.put(
            BASE + "/devices/" + deviceId,
            Map.of("address", "127.0.0.81", "teams", List.of(teamTwo)));
    assertThat(moved.status()).as(moved.toString()).isEqualTo(200);
    assertThat(teamIds(moved.json().path("data"))).containsExactly(teamTwo);
    assertThat(listed(member, "")).doesNotContain(deviceEntity);
    assertThat(member.get(NETWORK + "/devices/" + deviceEntity).status()).isEqualTo(404);
    assertThat(listed(outsider, "")).contains(deviceEntity);
    assertThat(listed(admin, byTeam(teamOneName))).isEmpty();
    assertThat(listed(admin, byTeam(teamTwoName))).containsExactly(deviceEntity);

    // both, then a new port: another entity, which takes the teams along
    ApiResponse both =
        admin.put(
            BASE + "/devices/" + deviceId,
            Map.of("address", "127.0.0.81", "teams", List.of(teamOne, teamTwo, teamOne)));
    assertThat(both.status()).as(both.toString()).isEqualTo(200);
    assertThat(teamIds(both.json().path("data"))).containsExactlyInAnyOrder(teamOne, teamTwo);
    ApiResponse newPort =
        admin.put(BASE + "/devices/" + deviceId, Map.of("address", "127.0.0.81", "port", 1162));
    assertThat(newPort.status()).as(newPort.toString()).isEqualTo(200);
    String oldEntity = deviceEntity;
    deviceEntity = newPort.json().path("data").path("entity_id").asString();
    assertThat(deviceEntity).isNotEqualTo(oldEntity);
    assertThat(teamIds(newPort.json().path("data"))).containsExactlyInAnyOrder(teamOne, teamTwo);
    assertThat(rows(oldEntity)).isEmpty();
    assertThat(rows(deviceEntity)).containsExactlyInAnyOrder(teamOne, teamTwo);
    assertThat(listed(member, "")).contains(deviceEntity).doesNotContain(oldEntity);

    // empty: none
    ApiResponse cleared =
        admin.put(
            BASE + "/devices/" + deviceId, Map.of("address", "127.0.0.81", "teams", List.of()));
    assertThat(cleared.status()).as(cleared.toString()).isEqualTo(200);
    assertThat(teamIds(cleared.json().path("data"))).isEmpty();
    assertThat(rows(deviceEntity)).isEmpty();
    assertThat(listed(member, "")).doesNotContain(deviceEntity);
    assertThat(listed(outsider, "")).doesNotContain(deviceEntity);
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SV-323b a malformed team id, an unknown team and more than 16 teams are 400"
          + " invalid_request (teams: invalid, not_found, max_16) and change nothing")
  void refusedTeams() throws Exception {
    Map<String, Object> body = device("127.0.0.82", 1161, "sw-refused-" + SUFFIX);
    body.put("teams", List.of("not-a-team"));
    ApiResponse malformed = admin.post(BASE + "/devices", body);
    assertThat(malformed.status()).isEqualTo(400);
    assertThat(malformed.json().path("error").path("code").asString()).isEqualTo("invalid_request");
    assertThat(malformed.body()).contains("teams").contains("invalid");
    body.put("teams", List.of(UUID.randomUUID().toString()));
    ApiResponse unknown = admin.post(BASE + "/devices", body);
    assertThat(unknown.status()).isEqualTo(400);
    assertThat(unknown.body()).contains("teams").contains("not_found");
    List<String> many = new ArrayList<>();
    for (int i = 0; i < 17; i++) {
      many.add(UUID.randomUUID().toString());
    }
    body.put("teams", many);
    ApiResponse tooMany = admin.post(BASE + "/devices", body);
    assertThat(tooMany.status()).isEqualTo(400);
    assertThat(tooMany.body()).contains("max_16");
    for (JsonNode row : admin.get(BASE + "/devices").json().path("data")) {
      assertThat(row.path("address").asString()).as("nothing stored").isNotEqualTo("127.0.0.82");
    }

    ApiResponse change =
        admin.put(
            BASE + "/devices/" + deviceId,
            Map.of(
                "address",
                "127.0.0.81",
                "name",
                "sw-not-renamed",
                "teams",
                List.of(teamOne, UUID.randomUUID().toString())));
    assertThat(change.status()).isEqualTo(400);
    assertThat(change.body()).contains("not_found");
    JsonNode after = admin.get(BASE + "/devices/" + deviceId).json().path("data");
    assertThat(after.path("name").asString()).isNotEqualTo("sw-not-renamed");
    assertThat(teamIds(after)).isEmpty();
    assertThat(rows(deviceEntity)).isEmpty();
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SV-323c the device change audit carries the team ids before and after; deleting the"
          + " device removes its team rows")
  void auditAndDelete() throws Exception {
    ApiResponse set =
        admin.put(
            BASE + "/devices/" + deviceId,
            Map.of("address", "127.0.0.81", "teams", List.of(teamTwo)));
    assertThat(set.status()).as(set.toString()).isEqualTo(200);
    List<AuditLog.Row> updated =
        AuditLog.rows(env, "NDM_DEVICE_UPDATED").stream()
            .filter(r -> deviceId.equals(r.targetId()))
            .toList();
    assertThat(updated).isNotEmpty();
    AuditLog.Row last = updated.get(updated.size() - 1);
    assertThat(last.before()).contains("\"teams\"").doesNotContain(teamTwo);
    assertThat(last.after()).contains("\"teams\"").contains(teamTwo);
    assertThat(
            AuditLog.rows(env, "NDM_DEVICE_CREATED").stream()
                .filter(r -> deviceId.equals(r.targetId())))
        .singleElement()
        .satisfies(r -> assertThat(r.after()).contains(teamOne));
    assertThat(updated)
        .anySatisfy(
            r -> {
              assertThat(r.before()).contains(teamOne);
              assertThat(r.after()).doesNotContain(teamOne).contains(teamTwo);
            });

    assertThat(admin.delete(BASE + "/devices/" + deviceId).status()).isEqualTo(204);
    assertThat(rows(deviceEntity)).isEmpty();
    assertThat(
            AuditLog.rows(env, "NDM_DEVICE_DELETED").stream()
                .filter(r -> deviceId.equals(r.targetId())))
        .singleElement()
        .satisfies(r -> assertThat(r.before()).contains(teamTwo));
    assertThat(listed(outsider, "")).doesNotContain(deviceEntity);
  }

  @Test
  @Order(4)
  @DisplayName(
      "T-SV-323d the team screen replaces a team's databases only: the team's devices keep their"
          + " rows and stay visible to its members, the team's entity list shows databases only,"
          + " and a device id there is still 400 not_database")
  void teamDatabasesKeepDevices() throws Exception {
    Map<String, Object> body = device("127.0.0.83", 1161, "sw-keep-" + SUFFIX);
    body.put("teams", List.of(teamOne));
    ApiResponse created = admin.post(BASE + "/devices", body);
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    String entity = created.json().path("data").path("entity_id").asString();
    String keptId = created.json().path("data").path("device_id").asString();
    long db =
        server
            .bean(EntityRegistry.class)
            .upsert(
                new EntityUpsert(
                    EntityKind.DATABASE,
                    "mysql://dwh-" + SUFFIX + ":3306",
                    "dwh-" + SUFFIX,
                    null,
                    Map.of(),
                    EntitySources.INTEGRATION));
    String dbId = EntityIds.format(db);
    String path = TEAMS + "/" + teamOne + "/entities";

    ApiResponse withDb = admin.put(path, Map.of("entity_ids", List.of(dbId)));
    assertThat(withDb.status()).as(withDb.toString()).isEqualTo(200);
    assertThat(withDb.body()).contains(dbId).doesNotContain(entity);
    ApiResponse list = admin.get(path);
    List<String> ids = new ArrayList<>();
    for (JsonNode row : list.json().path("data")) {
      ids.add(row.path("id").asString());
    }
    assertThat(ids).containsExactly(dbId);
    assertThat(teamRows(teamOne)).isEqualTo(2);
    assertThat(rows(entity)).containsExactly(teamOne);

    ApiResponse none = admin.put(path, Map.of("entity_ids", List.of()));
    assertThat(none.status()).as(none.toString()).isEqualTo(200);
    assertThat(teamRows(teamOne)).isEqualTo(1);
    assertThat(rows(entity)).containsExactly(teamOne);
    assertThat(listed(member, "")).as("still assigned on the device").contains(entity);
    assertThat(teamIds(admin.get(BASE + "/devices/" + keptId).json().path("data")))
        .containsExactly(teamOne);

    ApiResponse notDb = admin.put(path, Map.of("entity_ids", List.of(entity)));
    assertThat(notDb.status()).isEqualTo(400);
    assertThat(notDb.body()).contains("not_database");
    assertThat(rows(entity)).containsExactly(teamOne);
  }

  @Test
  @Order(5)
  @DisplayName(
      "T-SV-323e CSV import: the optional teams column names teams by name (a;b, any case); an"
          + " unknown team refuses the row in the dry run too, and the import assigns the rest")
  void importTeams() throws Exception {
    String csv =
        "address,port,name,teams\n"
            + "127.0.0.91,1161,csv-one-"
            + SUFFIX
            + ","
            + teamOneName
            + "\n"
            + "127.0.0.92,1161,csv-both-"
            + SUFFIX
            + ",\""
            + teamOneName
            + "; "
            + teamTwoName.toUpperCase(Locale.ROOT)
            + "\"\n"
            + "127.0.0.93,1161,csv-bad-"
            + SUFFIX
            + ",no-such-team-"
            + SUFFIX
            + "\n"
            + "127.0.0.94,1161,csv-none-"
            + SUFFIX
            + ",\n";
    ApiResponse dry = admin.post(BASE + "/devices/import", Map.of("csv", csv, "dry_run", true));
    assertThat(dry.status()).as(dry.toString()).isEqualTo(200);
    JsonNode d = dry.json().path("data");
    assertThat(d.path("created").asInt()).isEqualTo(3);
    assertThat(d.path("refused").path("3").asString()).isEqualTo("team_not_found");
    for (JsonNode row : admin.get(BASE + "/devices").json().path("data")) {
      assertThat(row.path("name").asString()).as("dry run stores nothing").doesNotStartWith("csv-");
    }

    ApiResponse run = admin.post(BASE + "/devices/import", Map.of("csv", csv, "dry_run", false));
    assertThat(run.status()).as(run.toString()).isEqualTo(200);
    assertThat(run.json().path("data").path("created").asInt()).isEqualTo(3);
    assertThat(run.json().path("data").path("refused").path("3").asString())
        .isEqualTo("team_not_found");
    Map<String, JsonNode> byName = new LinkedHashMap<>();
    for (JsonNode row : admin.get(BASE + "/devices").json().path("data")) {
      byName.put(row.path("name").asString(), row);
    }
    assertThat(byName).doesNotContainKey("csv-bad-" + SUFFIX);
    assertThat(teamIds(byName.get("csv-one-" + SUFFIX))).containsExactly(teamOne);
    assertThat(teamIds(byName.get("csv-both-" + SUFFIX)))
        .containsExactlyInAnyOrder(teamOne, teamTwo);
    assertThat(teamIds(byName.get("csv-none-" + SUFFIX))).isEmpty();
    String one = byName.get("csv-one-" + SUFFIX).path("entity_id").asString();
    String both = byName.get("csv-both-" + SUFFIX).path("entity_id").asString();
    assertThat(listed(member, "")).contains(one, both);
    assertThat(listed(outsider, "")).contains(both).doesNotContain(one);
  }
}
