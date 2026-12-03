/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.stats;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.auth.Role;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.querydata.HandMadeRows;
import io.argos.server.testing.querydata.HandMadeRows.XlogRow;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
 * Error issue status and regression (15 §9.7, 14 §4.8, ADR-0010 C-266) on real PostgreSQL (V016,
 * {@code error_groups}, {@code dictionary}) and ClickHouse ({@code xlog} rows whose materialized
 * view fills {@code error_stat_1m}): {@code PUT .../errors/groups/{groupId}/status} by role, the
 * {@code status}, {@code regressed} and {@code issue} of the list and detail, the {@code status}
 * filter (ignored hidden by default), the regression by time and by resolved version (older
 * versions still running do not regress, the resolved version does), the history and the CSV
 * columns.
 */
@Tag("req:F-U07")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ErrorIssueStatusIT {

  private static final int APP = 960;
  private static final int INSTANCE = 9601;
  private static final long SERVICE = 0x7E60_0000_0000_0001L;

  /** Never given a status. */
  private static final long G_OPEN = 0x7C60_0000_0000_0001L;

  /** Ignored. */
  private static final long G_IGNORED = 0x7C60_0000_0000_0002L;

  /** Resolved without a version; no occurrence after. */
  private static final long G_RESOLVED = 0x7C60_0000_0000_0003L;

  /** Resolved without a version; occurs again after: regressed. */
  private static final long G_REGRESSED = 0xFC60_0000_0000_0004L; // above 2^63: unsigned key

  /** Resolved in 1.4.3; occurs again only in 1.4.2 (an old instance): not regressed. */
  private static final long G_OLD_VERSION = 0x7C60_0000_0000_0005L;

  /** Resolved in 1.4.3; occurs again in 1.4.3: regressed. */
  private static final long G_NEW_VERSION = 0x7C60_0000_0000_0006L;

  /** Known to ClickHouse only (never in error_groups): the status write refuses it. */
  private static final long G_UNKNOWN = 0x7C60_0000_0000_0007L;

  private static final long V_142 = 0x7D60_0000_0000_0142L;
  private static final long V_143 = 0x7D60_0000_0000_0143L;

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ApiTestClient viewer;
  private static ApiTestClient operator;
  private static ApiTestClient admin;
  private static Instant first;
  private static Instant changedAt;
  private static Instant again;

  @BeforeAll
  static void start() throws Exception {
    env = ServerTestEnvironment.start();
    server = ArgosTestServer.start(env, Map.of());
    try (Connection c = env.connect(PgAccount.APP)) {
      update(
          c,
          "INSERT INTO argos.apps (id, name, env, auto_register) VALUES (?, 'c266-issues', 'prod',"
              + " TRUE)",
          APP);
      first = Instant.now().minus(Duration.ofMinutes(10));
      for (long g :
          new long[] {G_OPEN, G_IGNORED, G_RESOLVED, G_REGRESSED, G_OLD_VERSION, G_NEW_VERSION}) {
        update(
            c,
            "INSERT INTO argos.error_groups (app_id, group_id, error_class, message_pattern,"
                + " top_frame, first_seen, last_seen, count_total) VALUES (?, ?,"
                + " 'java.lang.IllegalStateException', 'state <num>', 'shop.Cart.add', ?, ?, 2)",
            APP,
            g,
            Timestamp.from(first),
            Timestamp.from(first));
      }
      version(c, V_142, "1.4.2", first.minus(Duration.ofDays(3)));
      version(c, V_143, "1.4.3", first.minus(Duration.ofDays(1)));
    }
    List<XlogRow> rows = new ArrayList<>();
    for (long g :
        new long[] {
          G_OPEN, G_IGNORED, G_RESOLVED, G_REGRESSED, G_OLD_VERSION, G_NEW_VERSION, G_UNKNOWN
        }) {
      rows.add(error(first, g, V_142));
      rows.add(error(first.plusSeconds(30), g, V_142));
    }
    HandMadeRows.of(env).xlog(rows);
    viewer = login(Role.VIEWER);
    operator = login(Role.OPERATOR);
    admin = login(Role.ADMIN);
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

  // ------------------------------------------------------------------------------------- writes

  @Test
  @Order(1)
  @DisplayName(
      "T-API-017c PUT .../status: operators and administrators set it, viewers get 403; invalid"
          + " fields are 400 with a detail per field; unknown groups and applications are 404; no"
          + " status row is written by a refused call")
  void writesByRoleAndValidation() throws Exception {
    ApiResponse denied = viewer.put(statusPath(G_IGNORED), Map.of("status", "ignored"));
    assertThat(denied.status()).as(denied.body()).isEqualTo(403);

    assertRefused(operator.put(statusPath(G_IGNORED), Map.of()), "status", "required");
    assertRefused(
        operator.put(statusPath(G_IGNORED), Map.of("status", "closed")), "status", "invalid");
    assertRefused(
        operator.put(
            statusPath(G_IGNORED), Map.of("status", "ignored", "resolved_in_version", "1.0")),
        "resolved_in_version",
        "not_allowed");
    assertRefused(
        operator.put(
            statusPath(G_IGNORED),
            Map.of("status", "resolved", "resolved_in_version", "v".repeat(129))),
        "resolved_in_version",
        "too_long");
    assertRefused(
        operator.put(statusPath(G_IGNORED), Map.of("status", "ignored", "note", "n".repeat(501))),
        "note",
        "too_long");
    ApiResponse unknown = operator.put(statusPath(G_UNKNOWN), Map.of("status", "ignored"));
    assertThat(unknown.status()).as(unknown.body()).isEqualTo(404);
    ApiResponse noApp =
        operator.put(
            "/api/v1/apps/9699/errors/groups/" + unsigned(G_IGNORED) + "/status",
            Map.of("status", "ignored"));
    assertThat(noApp.status()).as(noApp.body()).isEqualTo(404);
    assertThat(pgCount("SELECT count(*) FROM argos.error_issue_status WHERE app_id = " + APP))
        .isZero();

    JsonNode ignored =
        ok(
            operator.put(
                statusPath(G_IGNORED),
                Map.of("status", "ignored", "note", "Known noise\nfrom the batch")));
    assertThat(ignored.path("group_id").asString()).isEqualTo(unsigned(G_IGNORED));
    assertThat(ignored.path("status").asString()).isEqualTo("ignored");
    assertThat(ignored.path("regressed").asBoolean()).isFalse();
    assertThat(ignored.path("issue").path("stored_status").asString()).isEqualTo("ignored");
    assertThat(ignored.path("issue").path("note").asString())
        .isEqualTo("Known noise\nfrom the batch");
    assertThat(ignored.path("issue").path("changed_by_name").isNull()).isFalse();

    // Resolved twice and reopened once (history newest first), then resolved again.
    ok(operator.put(statusPath(G_RESOLVED), Map.of("status", "resolved")));
    ok(admin.put(statusPath(G_RESOLVED), Map.of("status", "open", "note", "not fixed")));
    ok(admin.put(statusPath(G_RESOLVED), Map.of("status", "resolved", "note", "fixed")));
    ok(operator.put(statusPath(G_REGRESSED), Map.of("status", "resolved")));
    JsonNode versioned =
        ok(
            operator.put(
                statusPath(G_OLD_VERSION),
                Map.of("status", "resolved", "resolved_in_version", " 1.4.3 ")));
    assertThat(versioned.path("issue").path("resolved_in_version").asString()).isEqualTo("1.4.3");
    ok(
        operator.put(
            statusPath(G_NEW_VERSION),
            Map.of("status", "resolved", "resolved_in_version", "1.4.3")));
    changedAt = Instant.now();
    assertThat(pgCount("SELECT count(*) FROM argos.error_issue_history WHERE app_id = " + APP))
        .isEqualTo(7);

    // The groups occur again after the change: what the ingest does (xlog rows, last_seen).
    Thread.sleep(1_100);
    again = Instant.now().minusMillis(200);
    List<XlogRow> rows = new ArrayList<>();
    rows.add(error(again, G_REGRESSED, 0));
    rows.add(error(again, G_OLD_VERSION, V_142));
    rows.add(error(again, G_NEW_VERSION, V_143));
    rows.add(error(again, G_IGNORED, V_143));
    HandMadeRows.of(env).xlog(rows);
    try (Connection c = env.connect(PgAccount.APP)) {
      for (long g : new long[] {G_REGRESSED, G_OLD_VERSION, G_NEW_VERSION, G_IGNORED}) {
        update(
            c,
            "UPDATE argos.error_groups SET last_seen = ? WHERE app_id = ? AND group_id = ?",
            Timestamp.from(again),
            APP,
            g);
      }
    }
  }

  // -------------------------------------------------------------------------------------- reads

  @Test
  @Order(2)
  @DisplayName(
      "T-API-017b the list carries status, regressed and issue: resolved groups that occurred again"
          + " regress (by time, or in the resolved version), older versions still running do not,"
          + " ignored stays ignored; default hides ignored")
  void listStatusAndRegression() {
    Map<String, JsonNode> rows = byGroup(list(""));
    assertThat(rows)
        .containsOnlyKeys(
            unsigned(G_OPEN),
            unsigned(G_RESOLVED),
            unsigned(G_REGRESSED),
            unsigned(G_OLD_VERSION),
            unsigned(G_NEW_VERSION),
            unsigned(G_UNKNOWN));
    assertStatus(rows.get(unsigned(G_OPEN)), "open", false);
    assertThat(rows.get(unsigned(G_OPEN)).path("issue").isNull()).isTrue();
    assertStatus(rows.get(unsigned(G_RESOLVED)), "resolved", false);
    assertThat(rows.get(unsigned(G_RESOLVED)).path("issue").path("note").asString())
        .isEqualTo("fixed");
    assertStatus(rows.get(unsigned(G_REGRESSED)), "open", true);
    assertThat(rows.get(unsigned(G_REGRESSED)).path("issue").path("stored_status").asString())
        .as("the stored status is kept")
        .isEqualTo("resolved");
    assertStatus(rows.get(unsigned(G_OLD_VERSION)), "resolved", false);
    assertStatus(rows.get(unsigned(G_NEW_VERSION)), "open", true);
    assertThat(
            rows.get(unsigned(G_NEW_VERSION)).path("issue").path("resolved_in_version").asString())
        .isEqualTo("1.4.3");
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-API-017b the status filter narrows the ClickHouse statement: open (with regressed),"
          + " regressed, resolved, ignored, lists of them and all; an invalid value is 400"
          + " filter_invalid; limit and truncated keep their meaning; new_only combines")
  void statusFilter() {
    assertThat(byGroup(list("&status=open")))
        .containsOnlyKeys(
            unsigned(G_OPEN), unsigned(G_REGRESSED), unsigned(G_NEW_VERSION), unsigned(G_UNKNOWN));
    assertThat(byGroup(list("&status=regressed")))
        .containsOnlyKeys(unsigned(G_REGRESSED), unsigned(G_NEW_VERSION));
    assertThat(byGroup(list("&status=resolved")))
        .containsOnlyKeys(unsigned(G_RESOLVED), unsigned(G_OLD_VERSION));
    Map<String, JsonNode> ignored = byGroup(list("&status=ignored"));
    assertThat(ignored).containsOnlyKeys(unsigned(G_IGNORED));
    assertStatus(ignored.get(unsigned(G_IGNORED)), "ignored", false);
    assertThat(byGroup(list("&status=resolved,ignored")))
        .containsOnlyKeys(unsigned(G_RESOLVED), unsigned(G_OLD_VERSION), unsigned(G_IGNORED));
    assertThat(byGroup(list("&status=all"))).hasSize(7);

    JsonNode top1 = viewer.get(listPath("&status=open&limit=1")).json();
    assertThat(top1.path("data").size()).isEqualTo(1);
    assertThat(top1.path("meta").path("truncated").asBoolean()).isTrue();
    JsonNode fresh = viewer.get(listPath("&status=regressed&new_only=true")).json();
    assertThat(byGroup(fresh)).containsOnlyKeys(unsigned(G_REGRESSED), unsigned(G_NEW_VERSION));

    ApiResponse bad = viewer.get(listPath("&status=closed"));
    assertThat(bad.status()).as(bad.body()).isEqualTo(400);
    assertThat(bad.errorCode()).contains("filter_invalid");
  }

  @Test
  @Order(4)
  @DisplayName(
      "T-API-017b the detail carries the issue and its history newest first (user, note,"
          + " version); the CSV carries status and regressed")
  void detailHistoryAndCsv() {
    JsonNode detail = ok(viewer.get(detailPath(G_RESOLVED)));
    assertStatus(detail.path("group"), "resolved", false);
    JsonNode history = detail.path("history");
    assertThat(history.size()).isEqualTo(3);
    assertThat(history.path(0).path("status").asString()).isEqualTo("resolved");
    assertThat(history.path(0).path("note").asString()).isEqualTo("fixed");
    assertThat(history.path(1).path("status").asString()).isEqualTo("open");
    assertThat(history.path(1).path("note").asString()).isEqualTo("not fixed");
    assertThat(history.path(2).path("status").asString()).isEqualTo("resolved");
    assertThat(history.path(0).path("changed_by_name").asString()).isNotBlank();
    for (JsonNode h : history) {
      assertThat(Instant.parse(h.path("changed_at").asString()))
          .isBeforeOrEqualTo(changedAt)
          .isBefore(again);
    }

    JsonNode regressed = ok(viewer.get(detailPath(G_NEW_VERSION)));
    assertStatus(regressed.path("group"), "open", true);
    assertThat(regressed.path("history").size()).isEqualTo(1);
    assertThat(regressed.path("history").path(0).path("resolved_in_version").asString())
        .isEqualTo("1.4.3");

    JsonNode never = ok(viewer.get(detailPath(G_OPEN)));
    assertStatus(never.path("group"), "open", false);
    assertThat(never.path("history").isArray()).isTrue();
    assertThat(never.path("history").size()).isZero();

    ApiResponse csv = viewer.get(listPath("&format=csv&status=all"));
    assertThat(csv.status()).as(csv.toString()).isEqualTo(200);
    String[] lines = csv.body().split("\r\n", -1);
    assertThat(lines[0]).endsWith("\"delta_count\",\"status\",\"regressed\"");
    String row =
        Arrays.stream(lines)
            .filter(l -> l.startsWith("\"" + unsigned(G_REGRESSED) + "\""))
            .findFirst()
            .orElseThrow();
    assertThat(row).endsWith(",\"open\",\"true\"");
  }

  @Test
  @Order(5)
  @DisplayName(
      "T-API-017b setting a status again ends the regression (the new change time) and is kept"
          + " in the history; the history keeps the latest 100 changes")
  void resolvingAgainAndHistoryBound() throws Exception {
    ok(operator.put(statusPath(G_REGRESSED), Map.of("status", "resolved", "note", "again")));
    assertStatus(byGroup(list("")).get(unsigned(G_REGRESSED)), "resolved", false);
    ok(operator.put(statusPath(G_REGRESSED), Map.of("status", "open")));
    assertStatus(byGroup(list("")).get(unsigned(G_REGRESSED)), "open", false);
    for (int i = 0; i < 105; i++) {
      ok(operator.put(statusPath(G_OPEN), Map.of("status", i % 2 == 0 ? "resolved" : "open")));
      Thread.sleep(30); // below the per-user API rate limit (14 §2.7: 50/s)
    }
    assertThat(
            pgCount(
                "SELECT count(*) FROM argos.error_issue_history WHERE app_id = "
                    + APP
                    + " AND group_id = "
                    + G_OPEN))
        .isEqualTo(100);
    assertThat(ok(viewer.get(detailPath(G_OPEN))).path("history").size()).isEqualTo(50);
  }

  // ---------------------------------------------------------------------------------- helpers

  private static void assertStatus(JsonNode row, String status, boolean regressed) {
    assertThat(row).as("row").isNotNull();
    assertThat(row.path("status").asString()).as(row.toString()).isEqualTo(status);
    assertThat(row.path("regressed").asBoolean()).as(row.toString()).isEqualTo(regressed);
  }

  private static void assertRefused(ApiResponse r, String field, String reason) {
    assertThat(r.status()).as(r.body()).isEqualTo(400);
    assertThat(r.body()).contains("\"field\":\"" + field + "\"").contains(reason);
  }

  private static JsonNode ok(ApiResponse r) {
    assertThat(r.status()).as(r.body()).isEqualTo(200);
    return r.json().path("data");
  }

  private static JsonNode list(String extra) {
    ApiResponse r = viewer.get(listPath(extra));
    assertThat(r.status()).as(r.body()).isEqualTo(200);
    return r.json();
  }

  private static String listPath(String extra) {
    return "/api/v1/apps/" + APP + "/errors/groups?" + range() + extra;
  }

  private static String detailPath(long group) {
    return "/api/v1/apps/" + APP + "/errors/groups/" + unsigned(group) + "?" + range();
  }

  private static String statusPath(long group) {
    return "/api/v1/apps/" + APP + "/errors/groups/" + unsigned(group) + "/status";
  }

  private static String range() {
    Instant to = Instant.now().plus(Duration.ofMinutes(1));
    return "from=" + first.minus(Duration.ofMinutes(5)) + "&to=" + to;
  }

  private static Map<String, JsonNode> byGroup(JsonNode answer) {
    Map<String, JsonNode> out = new LinkedHashMap<>();
    for (JsonNode row : answer.path("data")) {
      out.put(row.path("group_id").asString(), row);
    }
    return out;
  }

  private static XlogRow error(Instant ts, long group, long version) {
    return XlogRow.at(APP, INSTANCE, ts)
        .service(SERVICE)
        .error(true)
        .httpStatus(500)
        .set("error_group_id", Long.toUnsignedString(group))
        .set("app_version_id", Long.toUnsignedString(version));
  }

  private static String unsigned(long key) {
    return Long.toUnsignedString(key);
  }

  private static ApiTestClient login(Role role) {
    TestUsers.TestUser user = new TestUsers(env).create(role);
    ApiTestClient client = server.client();
    ApiResponse r = client.login(user.username(), user.password());
    assertThat(r.status()).as("login " + r.body()).isEqualTo(200);
    return client;
  }

  private static long pgCount(String sql) throws SQLException {
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps = c.prepareStatement(sql);
        var rs = ps.executeQuery()) {
      rs.next();
      return rs.getLong(1);
    }
  }

  private static void version(Connection c, long key, String text, Instant firstSeen)
      throws SQLException {
    update(
        c,
        "INSERT INTO argos.dictionary (app_id, kind, hash64, text, first_seen, last_seen)"
            + " VALUES (?, 'app_version', ?, ?, ?, ?)",
        APP,
        key,
        text,
        Timestamp.from(firstSeen),
        Timestamp.from(firstSeen));
  }

  private static void update(Connection c, String sql, Object... values) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement(sql)) {
      for (int i = 0; i < values.length; i++) {
        ps.setObject(i + 1, values[i]);
      }
      ps.executeUpdate();
    }
  }
}
