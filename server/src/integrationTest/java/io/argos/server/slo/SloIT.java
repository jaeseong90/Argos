/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.slo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import io.argos.server.alert.engine.AlertEngine;
import io.argos.server.audit.AuditEvent;
import io.argos.server.auth.Role;
import io.argos.server.config.IntegrationLogs;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.MutableClock;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.querydata.HandMadeRows;
import io.argos.server.testing.querydata.HandMadeRows.XlogRow;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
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
 * SLOs end to end on real PostgreSQL and ClickHouse (ADR-0010 C-285 (9)) with a known error pattern
 * written as transactions (the rollups fill through their materialized views), on a {@link
 * MutableClock}: the API (T-SV-105: create, validation, change, delete, audit, the per-application
 * limit), the computed SLI, budget and burn rates (T-SV-103), the burn-rate alert rules made from
 * the SLO firing and resolving through the alert engine (T-SV-104), and the application scope and
 * team filter (T-SV-106).
 *
 * <p>The pattern of application {@value #APP} (T0 = the clock at the start, target 99%): service
 * checkout has 1,000 requests with 10 errors and 100 slow ones (3 s, above 4 T) at T0 − 150 min,
 * 400 with 70 errors at T0 − 40 min and 100 with 20 errors at T0 − 2 min; service other has 500
 * good requests at T0 − 150 min.
 */
@Tag("integration")
@Tag("req:C-285")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SloIT {

  static final int APP = 9_501;
  static final int OTHER_APP = 9_502;
  static final int INSTANCE = 95_011;
  static final long CHECKOUT = 0x7E85_0000_0000_0001L;
  static final long OTHER = 0x7E85_0000_0000_0002L;
  static final String BASE = "/api/v1/slos";

  private static ServerTestEnvironment env;
  private static MutableClock clock;
  private static ArgosTestServer server;
  private static ApiTestClient operator;
  private static ApiTestClient viewer;
  private static TestUsers.TestUser listedUser;
  private static TestUsers.TestUser operatorUser;
  private static TestUsers.TestUser viewerUser;
  private static Instant t0;
  private static long checkoutSlo;
  private static long appSlo;
  private static long latencySlo;
  private static UUID team;

  @BeforeAll
  static void start() throws Exception {
    IntegrationLogs.ensureLogPath();
    env = ServerTestEnvironment.start();
    clock = new MutableClock();
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    server = ArgosTestServer.start(env, p, clock.installer());
    t0 = clock.instant();
    try (Connection c = env.connect(PgAccount.APP)) {
      update(
          c,
          "INSERT INTO argos.apps (id, name, env, auto_register) VALUES (?, 'c285-slo-shop',"
              + " 'prod', TRUE)",
          APP);
      update(
          c,
          "INSERT INTO argos.apps (id, name, env, auto_register) VALUES (?, 'c285-slo-pay',"
              + " 'prod', TRUE)",
          OTHER_APP);
      dictionary(c, APP, CHECKOUT, "POST /checkout");
      dictionary(c, APP, OTHER, "GET /other");
      team = UUID.randomUUID();
      update(c, "INSERT INTO argos.teams (id, name) VALUES (?, 'c285-payments')", team);
    }
    TestUsers users = new TestUsers(env);
    operatorUser = users.create(Role.OPERATOR, o -> o.mustChangePassword(false));
    viewerUser = users.create(Role.VIEWER, o -> o.mustChangePassword(false));
    operator = login(operatorUser);
    viewer = login(viewerUser);
    listedUser = users.create(Role.OPERATOR, o -> o.mustChangePassword(false));
    try (Connection c = env.connect(PgAccount.APP)) {
      update(c, "UPDATE argos.users SET app_scope = 'listed' WHERE id = ?", listedUser.id());
    }
    seed();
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

  private static ApiTestClient login(TestUsers.TestUser user) {
    ApiTestClient client = server.client();
    ApiResponse r = client.login(user.username(), user.password());
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    return client;
  }

  private static void seed() {
    List<XlogRow> rows = new ArrayList<>();
    for (int i = 0; i < 1_000; i++) {
      rows.add(
          tx(t0.minus(Duration.ofMinutes(150)).plusMillis(i), CHECKOUT)
              .error(i < 10)
              .elapsedMs(i >= 900 ? 3_000 : 100));
    }
    for (int i = 0; i < 400; i++) {
      rows.add(tx(t0.minus(Duration.ofMinutes(40)).plusMillis(i), CHECKOUT).error(i < 70));
    }
    for (int i = 0; i < 100; i++) {
      rows.add(tx(t0.minus(Duration.ofMinutes(2)).plusMillis(i), CHECKOUT).error(i < 20));
    }
    for (int i = 0; i < 500; i++) {
      rows.add(tx(t0.minus(Duration.ofMinutes(150)).plusMillis(i), OTHER));
    }
    // A batch job of the same application: excluded from every SLO.
    for (int i = 0; i < 50; i++) {
      rows.add(
          tx(t0.minus(Duration.ofMinutes(2)).plusMillis(i), CHECKOUT).kind("BATCH").error(true));
    }
    HandMadeRows.of(env).xlog(rows);
  }

  private static XlogRow tx(Instant ts, long service) {
    return XlogRow.at(APP, INSTANCE, ts).service(service).elapsedMs(100).set("apdex_t_ms", 500);
  }

  private static Map<String, Object> body(Object... kv) {
    Map<String, Object> m = new LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) {
      m.put((String) kv[i], kv[i + 1]);
    }
    return m;
  }

  private static Map<String, Object> slo(String name, int app, Object... extra) {
    Map<String, Object> m =
        body(
            "name",
            name,
            "app_id",
            app,
            "sli_type",
            "availability",
            "target_percent",
            99.0,
            "window_days",
            7);
    for (int i = 0; i < extra.length; i += 2) {
      m.put((String) extra[i], extra[i + 1]);
    }
    return m;
  }

  /** One refresh of every SLO (waits while the periodic one runs). */
  private static void refresh() {
    SloEvaluator evaluator = server.bean(SloEvaluator.class);
    Awaitility.await().atMost(30, TimeUnit.SECONDS).until(() -> evaluator.refreshAll() >= 0);
  }

  private static JsonNode status(long id) {
    ApiResponse r = viewer.get(BASE + "/" + id);
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    return r.json().path("data").path("slo").path("status");
  }

  @Test
  @Order(1)
  @DisplayName(
      "T-SV-105 operators create SLOs (application, service, latency SLI, team); 400 per invalid"
          + " reference, 409 for a duplicate name, 403 for a viewer, 404 for an application the"
          + " caller may not see; SLO_CREATED audited")
  void create() throws Exception {
    ApiResponse service =
        operator.post(
            BASE, slo("Checkout availability", APP, "service_id", Long.toUnsignedString(CHECKOUT)));
    assertThat(service.status()).as(service.toString()).isEqualTo(201);
    JsonNode s = service.json().path("data");
    checkoutSlo = s.path("id").asLong();
    assertThat(s.path("service_name").asString()).isEqualTo("POST /checkout");
    assertThat(s.path("max_burn_rate").asDouble()).isEqualTo(100.0);
    assertThat(s.path("status").path("evaluated_at").isNull()).isFalse();

    ApiResponse app =
        operator.post(BASE, slo("Shop availability", APP, "team_id", team.toString()));
    assertThat(app.status()).as(app.toString()).isEqualTo(201);
    appSlo = app.json().path("data").path("id").asLong();
    assertThat(app.json().path("data").path("team_name").asString()).isEqualTo("c285-payments");

    ApiResponse latency =
        operator.post(
            BASE,
            slo(
                "Checkout latency",
                APP,
                "service_id",
                Long.toUnsignedString(CHECKOUT),
                "sli_type",
                "latency",
                "latency_threshold",
                "apdex_t",
                "target_percent",
                99.9,
                "window_days",
                30));
    assertThat(latency.status()).as(latency.toString()).isEqualTo(201);
    latencySlo = latency.json().path("data").path("id").asLong();

    assertThat(operator.post(BASE, slo("x", APP, "env", "staging")).errorCode())
        .contains("invalid_request");
    assertThat(operator.post(BASE, slo("x", APP, "service_id", "123")).json().toString())
        .contains("service_id")
        .contains("not_found");
    assertThat(
            operator
                .post(BASE, slo("x", APP, "team_id", UUID.randomUUID().toString()))
                .json()
                .toString())
        .contains("team_id");
    ApiResponse duplicate = operator.post(BASE, slo("SHOP AVAILABILITY", APP));
    assertThat(duplicate.status()).isEqualTo(409);
    assertThat(duplicate.errorCode()).contains("already_exists");
    assertThat(viewer.post(BASE, slo("viewer", APP)).status()).isEqualTo(403);
    ApiTestClient listed = login(listedUser);
    ApiResponse hidden = listed.post(BASE, slo("hidden", APP));
    assertThat(hidden.status()).isEqualTo(404);
    assertThat(hidden.errorCode()).contains("not_found");

    Awaitility.await()
        .atMost(10, TimeUnit.SECONDS)
        .untilAsserted(
            () ->
                assertThat(
                        rows(
                            "SELECT target_name FROM argos.audit_logs WHERE action = ?"
                                + " AND target_type = 'slo' AND target_id = ?",
                            AuditEvent.SLO_CREATED.name(),
                            Long.toString(checkoutSlo)))
                    .hasSize(1));
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SV-103 SLI, remaining budget and burn rates from the rollups match the known pattern:"
          + " service SLO, application SLO (other service included), latency SLI at T; batch jobs"
          + " excluded; the hourly series adds up to the window and ends at the remaining budget")
  void computed() {
    refresh();
    JsonNode s = status(checkoutSlo);
    assertThat(s.path("total").asLong()).isEqualTo(1_500);
    assertThat(s.path("bad").asLong()).isEqualTo(100);
    assertThat(s.path("sli").asDouble()).isCloseTo(1_400.0 / 1_500, within(1e-9));
    assertThat(s.path("budget_remaining").asDouble()).isCloseTo(1 - 100 / 15.0, within(1e-9));
    assertThat(s.path("state").asString()).isEqualTo("exhausted");
    JsonNode burn = s.path("burn_rates");
    assertThat(burn.path("5m").asDouble()).isCloseTo(20.0, within(1e-9));
    assertThat(burn.path("30m").asDouble()).isCloseTo(20.0, within(1e-9));
    assertThat(burn.path("1h").asDouble()).isCloseTo(18.0, within(1e-9));
    assertThat(burn.path("6h").asDouble()).isCloseTo(100.0 / 1_500 / 0.01, within(1e-9));
    assertThat(burn.path("24h").asDouble()).isCloseTo(100.0 / 1_500 / 0.01, within(1e-9));

    JsonNode a = status(appSlo);
    assertThat(a.path("total").asLong()).as("both services, no batch job").isEqualTo(2_000);
    assertThat(a.path("bad").asLong()).isEqualTo(100);
    assertThat(a.path("burn_rates").path("6h").asDouble()).isCloseTo(5.0, within(1e-9));

    JsonNode l = status(latencySlo);
    assertThat(l.path("total").asLong()).isEqualTo(1_500);
    assertThat(l.path("bad").asLong()).as("the 100 slow requests").isEqualTo(100);
    assertThat(l.path("burn_rates").path("5m").asDouble()).isZero();
    ApiResponse detail = viewer.get(BASE + "/" + latencySlo);
    assertThat(detail.json().path("data").path("apdex_t_ms").asInt()).isEqualTo(500);

    ApiResponse series = viewer.get(BASE + "/" + checkoutSlo + "/series");
    assertThat(series.status()).as(series.toString()).isEqualTo(200);
    JsonNode points = series.json().path("data").path("points");
    assertThat(points.size()).isBetween(7 * 24, 7 * 24 + 1);
    long total = 0;
    long bad = 0;
    for (JsonNode p : points) {
      total += p.path("total").asLong();
      bad += p.path("bad").asLong();
    }
    assertThat(total).isEqualTo(1_500);
    assertThat(bad).isEqualTo(100);
    assertThat(points.get(points.size() - 1).path("budget_remaining").asDouble())
        .isCloseTo(1 - 100 / 15.0, within(1e-9));
    assertThat(points.get(0).path("budget_remaining").asDouble()).isEqualTo(1.0);
    assertThat(points.get(0).path("sli").isNull()).as("no request in the first hour").isTrue();
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SV-104 the burn-rate rules made from the SLO: fast (1h/5m > 14.4) critical and slow"
          + " (6h/30m > 6) warn fire through the alert engine and resolve when the short windows"
          + " are quiet; a second call skips both, a 92% SLO skips the fast rule, a rule above the"
          + " maximum burn rate is refused")
  void burnRateAlerts() throws Exception {
    ApiResponse made = operator.post(BASE + "/" + checkoutSlo + "/alert-rules", Map.of());
    assertThat(made.status()).as(made.toString()).isEqualTo(201);
    JsonNode created = made.json().path("data").path("created");
    assertThat(created.size()).isEqualTo(2);
    UUID fast = null;
    UUID slow = null;
    for (JsonNode c : created) {
      UUID id = UUID.fromString(c.path("rule_id").asString());
      if (c.path("kind").asString().equals("fast")) {
        fast = id;
      } else {
        slow = id;
      }
    }
    ApiResponse again = operator.post(BASE + "/" + checkoutSlo + "/alert-rules", Map.of());
    assertThat(again.json().path("data").path("skipped").toString())
        .contains("exists")
        .doesNotContain("threshold_above");
    assertThat(viewer.get(BASE + "/" + checkoutSlo).json().path("data").path("rules").size())
        .isEqualTo(2);

    refresh();
    AlertEngine engine = server.bean(AlertEngine.class);
    engine.evaluateNow();
    engine.evaluateNow();
    assertThat(events(fast)).contains("FIRING");
    assertThat(events(slow)).contains("FIRING");
    assertThat(severity(fast)).isEqualTo("critical");
    assertThat(severity(slow)).isEqualTo("warn");

    clock.advance(Duration.ofMinutes(35));
    // The sessions of the moved clock have expired (access tokens): sign in again.
    operator = login(operatorUser);
    viewer = login(viewerUser);
    refresh();
    engine.evaluateNow();
    engine.evaluateNow();
    assertThat(events(fast)).last().isEqualTo("RESOLVED");
    assertThat(events(slow)).last().isEqualTo("RESOLVED");

    ApiResponse low = operator.post(BASE, slo("Low target", APP, "target_percent", 92.0));
    long lowId = low.json().path("data").path("id").asLong();
    JsonNode skipped =
        operator.post(BASE + "/" + lowId + "/alert-rules", Map.of()).json().path("data");
    assertThat(skipped.path("created").size()).isEqualTo(1);
    assertThat(skipped.path("skipped").toString()).contains("threshold_above_max_burn_rate");

    Map<String, Object> rule = new LinkedHashMap<>();
    rule.put("name", "Too high");
    rule.put(
        "target", body("app_id", APP, "type", "slo", "ids", List.of(Long.toString(checkoutSlo))));
    rule.put("metric", "slo_burn_rate");
    rule.put("window", "1h");
    rule.put("condition", body("operator", ">", "critical", 150.0));
    ApiResponse refused = operator.post("/api/v1/alerts/rules", rule);
    assertThat(refused.status()).isEqualTo(400);
    assertThat(refused.json().toString()).contains("above_max_burn_rate");
    rule.put("condition", body("operator", ">", "critical", 50.0));
    rule.put("window", "30m");
    assertThat(operator.post("/api/v1/alerts/rules", rule).json().toString())
        .contains("unsupported_for_slo");
    assertThat(operator.delete(BASE + "/" + lowId).status()).isEqualTo(204);
  }

  @Test
  @Order(4)
  @DisplayName(
      "T-SV-106 a listed user without grants sees no SLO (list empty, app filter and id 404); with"
          + " a grant of the application it sees exactly its SLOs; the team filter keeps the"
          + " team's SLOs; an unknown team is 400")
  void access() throws Exception {
    ApiResponse other = operator.post(BASE, slo("Pay availability", OTHER_APP));
    assertThat(other.status()).isEqualTo(201);
    long otherId = other.json().path("data").path("id").asLong();

    ApiTestClient listed = login(listedUser);
    ApiResponse list = listed.get(BASE);
    assertThat(list.status()).isEqualTo(200);
    assertThat(list.json().path("data").size()).isZero();
    assertThat(listed.get(BASE + "?app=" + APP).status()).isEqualTo(404);
    assertThat(listed.get(BASE + "/" + checkoutSlo).status()).isEqualTo(404);
    assertThat(listed.get(BASE + "/" + checkoutSlo + "/series").status()).isEqualTo(404);
    assertThat(listed.delete(BASE + "/" + checkoutSlo).status()).isEqualTo(404);

    try (Connection c = env.connect(PgAccount.APP)) {
      update(
          c,
          "INSERT INTO argos.user_app_grants (user_id, kind, app_id) VALUES (?, 'app', ?)",
          listedUser.id(),
          OTHER_APP);
    }
    ApiTestClient granted = login(listedUser);
    JsonNode visible = granted.get(BASE).json().path("data");
    assertThat(visible.size()).isEqualTo(1);
    assertThat(visible.get(0).path("id").asLong()).isEqualTo(otherId);

    JsonNode teamList = viewer.get(BASE + "?team=" + team).json().path("data");
    assertThat(teamList.size()).isEqualTo(1);
    assertThat(teamList.get(0).path("id").asLong()).isEqualTo(appSlo);
    assertThat(viewer.get(BASE + "?team=" + UUID.randomUUID()).errorCode())
        .contains("filter_invalid");
    JsonNode exhausted = viewer.get(BASE + "?app=" + APP + "&state=exhausted").json();
    for (JsonNode s : exhausted.path("data")) {
      assertThat(s.path("status").path("state").asString()).isEqualTo("exhausted");
    }
  }

  @Test
  @Order(5)
  @DisplayName(
      "T-SV-105 PUT changes the fields (SLO_CHANGED with before and after), refuses a new"
          + " application; at most 50 SLOs per application; DELETE removes the SLO and its alert"
          + " rules (SLO_DELETED, RULE_DELETED)")
  void changeLimitDelete() throws Exception {
    Map<String, Object> changed =
        slo(
            "Checkout availability",
            APP,
            "service_id",
            Long.toUnsignedString(CHECKOUT),
            "target_percent",
            99.5,
            "description",
            "Payments must work");
    ApiResponse put = operator.put(BASE + "/" + checkoutSlo, changed);
    assertThat(put.status()).as(put.toString()).isEqualTo(200);
    assertThat(put.json().path("data").path("target_percent").asDouble()).isEqualTo(99.5);
    changed.put("app_id", OTHER_APP);
    assertThat(operator.put(BASE + "/" + checkoutSlo, changed).json().toString())
        .contains("immutable");
    Awaitility.await()
        .atMost(10, TimeUnit.SECONDS)
        .untilAsserted(
            () ->
                assertThat(
                        rows(
                            "SELECT before::text, after::text FROM argos.audit_logs"
                                + " WHERE action = ? AND target_id = ?",
                            AuditEvent.SLO_CHANGED.name(),
                            Long.toString(checkoutSlo)))
                    .singleElement()
                    .satisfies(
                        r -> {
                          assertThat((String) r.get(0)).contains("99.00");
                          assertThat((String) r.get(1)).contains("99.50");
                        }));

    int existing = viewer.get(BASE + "?app=" + OTHER_APP).json().path("data").size();
    for (int i = existing; i < SloService.MAX_PER_APP; i++) {
      assertThat(operator.post(BASE, slo("fill " + i, OTHER_APP)).status()).isEqualTo(201);
    }
    ApiResponse over = operator.post(BASE, slo("one too many", OTHER_APP));
    assertThat(over.status()).isEqualTo(400);
    assertThat(over.errorCode()).contains("limit_exceeded");
    assertThat(over.json().toString()).contains("too_many_for_app");

    List<List<Object>> rules =
        rows(
            "SELECT id FROM argos.alert_rules WHERE deleted_at IS NULL"
                + " AND spec -> 'target' ->> 'type' = 'slo'"
                + " AND jsonb_exists(spec -> 'target' -> 'ids', ?)",
            Long.toString(checkoutSlo));
    assertThat(rules).hasSize(2);
    assertThat(operator.delete(BASE + "/" + checkoutSlo).status()).isEqualTo(204);
    assertThat(viewer.get(BASE + "/" + checkoutSlo).status()).isEqualTo(404);
    assertThat(
            rows(
                "SELECT id FROM argos.alert_rules WHERE deleted_at IS NULL"
                    + " AND jsonb_exists(spec -> 'target' -> 'ids', ?)",
                Long.toString(checkoutSlo)))
        .isEmpty();
    Awaitility.await()
        .atMost(10, TimeUnit.SECONDS)
        .untilAsserted(
            () -> {
              assertThat(
                      rows(
                          "SELECT after FROM argos.audit_logs WHERE action = ?"
                              + " AND target_id = ?",
                          AuditEvent.SLO_DELETED.name(),
                          Long.toString(checkoutSlo)))
                  .hasSize(1);
              assertThat(
                      rows(
                          "SELECT target_id FROM argos.audit_logs WHERE action = 'RULE_DELETED'"
                              + " AND reason = 'slo_deleted'"))
                  .hasSizeGreaterThanOrEqualTo(2);
            });
  }

  private static List<String> events(UUID ruleId) throws SQLException {
    List<String> out = new ArrayList<>();
    for (List<Object> r :
        rows(
            "SELECT to_state FROM argos.alert_events WHERE rule_id = ? ORDER BY ts, to_state",
            ruleId)) {
      out.add((String) r.get(0));
    }
    return out;
  }

  private static String severity(UUID ruleId) throws SQLException {
    List<List<Object>> r =
        rows(
            "SELECT severity FROM argos.alert_events WHERE rule_id = ? AND to_state = 'FIRING'"
                + " ORDER BY ts DESC LIMIT 1",
            ruleId);
    return r.isEmpty() ? null : (String) r.get(0).get(0);
  }

  private static void dictionary(Connection c, int app, long hash, String text)
      throws SQLException {
    update(
        c,
        "INSERT INTO argos.dictionary (app_id, kind, hash64, text) VALUES (?,"
            + " 'service'::argos.dict_kind, ?, ?) ON CONFLICT DO NOTHING",
        app,
        hash,
        text);
  }

  private static void update(Connection c, String sql, Object... values) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement(sql)) {
      for (int i = 0; i < values.length; i++) {
        ps.setObject(i + 1, values[i]);
      }
      ps.executeUpdate();
    }
  }

  private static List<List<Object>> rows(String sql, Object... args) throws SQLException {
    try (Connection c = env.connect(PgAccount.APP);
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
}
