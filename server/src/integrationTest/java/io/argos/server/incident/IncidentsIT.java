/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.incident;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.alert.api.AlertTransition;
import io.argos.server.auth.Role;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.alert.FakeWebhookReceiver;
import io.argos.server.testing.alert.TestMasterKey;
import io.argos.server.testing.alert.TestTls;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.AuditLog;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.fakeagent.TestCertificates;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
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
 * Incidents end to end (ADR-0010 C-285 (8); 14 §4.22, 16 §7.10, §11.1) on a real server with real
 * PostgreSQL and ClickHouse, real login sessions and an in-process HTTPS webhook receiver:
 *
 * <ul>
 *   <li>T-SV-097a the declaration with its audit row, the notification to the picked channel and to
 *       the owning team's channel (incident fields only) and its timeline row;
 *   <li>T-SV-097b access: 404 for an incident of hidden applications, the {@code all} scope for one
 *       without an application, hidden applications counted not named, roles;
 *   <li>T-SV-097c status changes with the reopening window, severity notifications, notes and their
 *       owner rule;
 *   <li>T-SV-097d alerts linked by hand and by the engine hook (automatic attachment, automatic
 *       declaration onto the newest open incident), the merged timeline and "what changed";
 *   <li>T-SV-097e the postmortem draft and the Markdown download, statistics, the shell count, the
 *       team filter and the deletion by an administrator.
 * </ul>
 */
@Tag("integration")
@Tag("req:SEC-50")
@Tag("req:SEC-80")
@Tag("req:SEC-39")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class IncidentsIT {

  private static final String BASE = "/api/v1/incidents";

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static FakeWebhookReceiver receiver;

  private static ApiTestClient admin;
  private static ApiTestClient operator;
  private static ApiTestClient operator2;
  private static ApiTestClient viewer;
  private static ApiTestClient listedB;
  private static UUID operatorId;
  private static int appA;
  private static int appB;
  private static UUID team;
  private static String pickedChannel;
  private static String teamChannel;
  private static String incident;
  private static long number;
  private static String suffix;

  @BeforeAll
  static void start() throws Exception {
    env = ServerTestEnvironment.start();
    Path dir = Files.createTempDirectory("argos-c285-incidents-it");
    TestCertificates.TestPki pki = TestTls.pki(dir);
    SSLContext tls = TestTls.serverContext(pki);
    receiver = FakeWebhookReceiver.https(tls);
    TestMasterKey key = TestMasterKey.create(dir);
    Map<String, Object> p = new LinkedHashMap<>();
    p.put(key.property(), key.file().toString());
    p.put("argos.alert.webhook.allow-cidrs[0]", "127.0.0.1/32");
    p.put("argos.testing.alert-ca-file", pki.caCertificate().toString());
    p.put("argos.testing.notify-retry-delays", "100ms,100ms,100ms");
    p.put("argos.ratelimit.login-per-ip-per-minute", "100000");
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    server = ArgosTestServer.start(env, p);
    TestUsers users = new TestUsers(env);
    admin = login(users.create(Role.ADMIN, o -> o.mustChangePassword(false)));
    TestUsers.TestUser op = users.create(Role.OPERATOR, o -> o.mustChangePassword(false));
    operatorId = op.id();
    operator = login(op);
    operator2 = login(users.create(Role.OPERATOR, o -> o.mustChangePassword(false)));
    viewer = login(users.create(Role.VIEWER, o -> o.mustChangePassword(false)));
    suffix = UUID.randomUUID().toString().substring(0, 8);
    appA = createApp("inc-a-" + suffix);
    appB = createApp("inc-b-" + suffix);
    TestUsers.TestUser listed = users.create(Role.OPERATOR, o -> o.mustChangePassword(false));
    sql("UPDATE argos.users SET app_scope = 'listed' WHERE id = ?", listed.id());
    sql(
        "INSERT INTO argos.user_app_grants (user_id, kind, app_id) VALUES (?, 'app', ?)",
        listed.id(),
        appB);
    listedB = login(listed);
    pickedChannel = channel("inc-picked-" + suffix, "/picked");
    teamChannel = channel("inc-team-" + suffix, "/team");
    team = UUID.randomUUID();
    sql("INSERT INTO argos.teams (id, name) VALUES (?, ?)", team, "inc-team-" + suffix);
    sql("INSERT INTO argos.team_apps (team_id, kind, app_id) VALUES (?, 'app', ?)", team, appA);
    sql("INSERT INTO argos.team_members (team_id, user_id) VALUES (?, ?)", team, operatorId);
    ApiResponse settings =
        admin.put(
            "/api/v1/admin/teams/" + team + "/notifications",
            Map.of("channels", List.of(teamChannel)));
    assertThat(settings.status()).as(settings.toString()).isEqualTo(200);
  }

  @AfterAll
  static void stop() {
    if (server != null) {
      server.close();
    }
    if (receiver != null) {
      receiver.close();
    }
    if (env != null) {
      env.close();
    }
  }

  // --- set-up
  // -------------------------------------------------------------------------------------

  private static ApiTestClient login(TestUsers.TestUser user) {
    ApiTestClient client = server.client();
    ApiResponse r = client.login(user.username(), user.password());
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    return client;
  }

  private static int createApp(String name) {
    ApiResponse created = admin.post("/api/v1/apps", Map.of("name", name, "env", "prod"));
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    return created.json().path("data").path("app_id").asInt();
  }

  private static String channel(String name, String path) {
    Map<String, Object> c = new LinkedHashMap<>();
    c.put("type", "webhook");
    c.put("name", name);
    c.put("target", receiver.url(path));
    ApiResponse created = admin.post("/api/v1/alerts/channels", c);
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    return created.json().path("data").path("channel").path("channel_id").asString();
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

  private static String scalar(String statement, Object... args) throws Exception {
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps = c.prepareStatement(statement)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  /** An alert rule of {@code app} on {@code metric}; returns its id. */
  private static UUID rule(int app, String name, String metric) throws Exception {
    UUID id = UUID.randomUUID();
    sql(
        "INSERT INTO argos.alert_rules (id, app_id, env, name, enabled, spec) VALUES (?, ?, 'prod',"
            + " ?, TRUE, CAST(? AS jsonb))",
        id,
        app,
        name,
        "{\"metric\":\"" + metric + "\"}");
    return id;
  }

  /** One alert transition row; returns its id. */
  private static UUID alertEvent(
      UUID rule, int app, String from, String to, String severity, Instant ts) throws Exception {
    UUID id = UUID.randomUUID();
    sql(
        "INSERT INTO argos.alert_events (id, rule_id, app_id, env, target_kind, target_id,"
            + " target_name, from_state, to_state, severity, value, threshold, ts) VALUES (?, ?, ?,"
            + " 'prod', 'app', NULL, NULL, ?, ?, ?, 1.0, 0.5, ?)",
        id,
        rule,
        app,
        from,
        to,
        severity,
        Timestamp.from(ts));
    return id;
  }

  private static void event(int app, Integer instance, String type, String to, Instant ts)
      throws Exception {
    sql(
        "INSERT INTO argos.events (id, app_id, env, instance_id, type, title, detail, version, ts)"
            + " VALUES (?, ?, 'prod', ?, ?, 'event title', CAST(? AS jsonb), ?, ?)",
        UUID.randomUUID(),
        app,
        instance,
        type,
        to == null ? null : "{\"to\":\"" + to + "\"}",
        "deploy".equals(type) ? "2.0.1" : null,
        Timestamp.from(ts));
  }

  private static JsonNode data(ApiResponse r, int status) {
    assertThat(r.status()).as(r.toString()).isEqualTo(status);
    return r.json().path("data");
  }

  private static List<String> ids(JsonNode list, String field) {
    List<String> out = new ArrayList<>();
    list.forEach(n -> out.add(n.path(field).asString()));
    return out;
  }

  // --- declaration
  // --------------------------------------------------------------------------------

  @Test
  @Order(1)
  @DisplayName(
      "T-SV-097a an operator declares: 201 INC-<n>, INCIDENT_DECLARED, notified to the picked"
          + " channel and the owning team's channel with incident fields only, a notification row")
  void declare() {
    receiver.clear();
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("title", "Checkout fails " + suffix);
    body.put("severity", "SEV2");
    body.put("app_ids", List.of(appA));
    body.put("impact", "Payments fail\nfor some users");
    body.put("channel_ids", List.of(pickedChannel));
    JsonNode d = data(operator.post(BASE, body), 201);
    incident = d.path("incident_id").asString();
    number = d.path("number").asLong();
    assertThat(d.path("name").asString()).isEqualTo("INC-" + number);
    assertThat(d.path("status").asString()).isEqualTo("active");
    assertThat(d.path("commander_id").asString()).isEqualTo(operatorId.toString());
    assertThat(d.path("impact").asString()).isEqualTo("Payments fail\nfor some users");
    assertThat(ids(d.path("apps"), "app_id")).containsExactly(Integer.toString(appA));
    assertThat(ids(d.path("channels"), "channel_id")).containsExactly(pickedChannel);
    assertThat(AuditLog.rows(env, "INCIDENT_DECLARED"))
        .anyMatch(r -> incident.equals(r.targetId()) && ("INC-" + number).equals(r.targetName()));
    List<FakeWebhookReceiver.Received> got = receiver.await(2, Duration.ofSeconds(20));
    assertThat(got)
        .extracting(FakeWebhookReceiver.Received::path)
        .containsExactlyInAnyOrder("/picked", "/team");
    for (FakeWebhookReceiver.Received r : got) {
      String text = r.bodyText();
      assertThat(text)
          .contains("\"kind\":\"incident\"")
          .contains("[INC-" + number + "] SEV2 declared: Checkout fails " + suffix)
          .contains("Payments fail")
          .contains("\"incident\":\"INC-" + number + "\"");
    }
    Awaitility.await()
        .atMost(20, TimeUnit.SECONDS)
        .untilAsserted(
            () -> {
              JsonNode timeline = data(viewer.get(BASE + "/" + incident + "/timeline"), 200);
              List<String> kinds = ids(timeline, "kind");
              assertThat(kinds).contains("declared", "notification");
              for (JsonNode e : timeline) {
                if ("notification".equals(e.path("kind").asString())) {
                  assertThat(e.path("detail").path("channels_sent").asString()).isEqualTo("2");
                }
              }
            });
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SV-097b access: a listed user without the incident's application gets 404 and no list"
          + " row; an incident without an application is the all scope's; roles hold")
  void access() {
    assertThat(listedB.get(BASE + "/" + incident).status()).isEqualTo(404);
    assertThat(listedB.get(BASE + "/" + incident + "/timeline").status()).isEqualTo(404);
    assertThat(listedB.get(BASE + "/" + incident + "/postmortem.md").status()).isEqualTo(404);
    assertThat(ids(data(listedB.get(BASE), 200), "incident_id")).doesNotContain(incident);
    assertThat(listedB.get(BASE + "?app=" + appA).status()).isEqualTo(404);
    assertThat(viewer.post(BASE, Map.of("title", "x", "severity", "SEV4")).status()).isEqualTo(403);
    ApiResponse global = listedB.post(BASE, Map.of("title", "global", "severity", "SEV4"));
    assertThat(global.status()).as(global.toString()).isEqualTo(403);
    String appless =
        data(admin.post(BASE, Map.of("title", "Argos itself " + suffix, "severity", "SEV4")), 201)
            .path("incident_id")
            .asString();
    assertThat(listedB.get(BASE + "/" + appless).status()).isEqualTo(404);
    assertThat(viewer.get(BASE + "/" + appless).status()).isEqualTo(200);
    String both =
        data(
                operator.post(
                    BASE,
                    Map.of(
                        "title",
                        "Both " + suffix,
                        "severity",
                        "SEV3",
                        "app_ids",
                        List.of(appA, appB))),
                201)
            .path("incident_id")
            .asString();
    JsonNode seen = data(listedB.get(BASE + "/" + both), 200);
    assertThat(ids(seen.path("apps"), "app_id")).containsExactly(Integer.toString(appB));
    assertThat(seen.path("restricted_apps").asInt()).isEqualTo(1);
    assertThat(admin.delete(BASE + "/" + appless).status()).isEqualTo(204);
    assertThat(admin.patch(BASE + "/" + both, Map.of("status", "resolved")).status())
        .isEqualTo(200);
    assertThat(operator.delete(BASE + "/" + both).status()).isEqualTo(403);
  }

  // --- changes
  // ------------------------------------------------------------------------------------

  @Test
  @Order(3)
  @DisplayName(
      "T-SV-097c status stable, resolved and reopened, severity notified, the 7-day window, notes"
          + " with their owner rule")
  void changes() throws Exception {
    receiver.clear();
    JsonNode stable = data(operator.patch(BASE + "/" + incident, Map.of("status", "stable")), 200);
    assertThat(stable.path("status").asString()).isEqualTo("stable");
    assertThat(stable.path("stable_at").isNull()).isFalse();
    data(operator.patch(BASE + "/" + incident, Map.of("severity", "SEV1")), 200);
    List<FakeWebhookReceiver.Received> got = receiver.await(4, Duration.ofSeconds(20));
    assertThat(got)
        .extracting(FakeWebhookReceiver.Received::bodyText)
        .anyMatch(t -> t.contains("Stable (mitigated)"))
        .anyMatch(t -> t.contains("Severity SEV1 (was SEV2)"));
    assertThat(operator.patch(BASE + "/" + incident, Map.of("status", "resolved")).status())
        .isEqualTo(200);
    ApiResponse toStable = operator.patch(BASE + "/" + incident, Map.of("status", "stable"));
    assertThat(toStable.status()).isEqualTo(409);
    assertThat(toStable.body()).contains("not_allowed");
    JsonNode reopened =
        data(operator.patch(BASE + "/" + incident, Map.of("status", "active")), 200);
    assertThat(reopened.path("resolved_at").isNull()).isTrue();
    assertThat(operator.patch(BASE + "/" + incident, Map.of("status", "resolved")).status())
        .isEqualTo(200);
    sql(
        "UPDATE argos.incidents SET resolved_at = now() - interval '8 days' WHERE id = ?",
        UUID.fromString(incident));
    ApiResponse late = operator.patch(BASE + "/" + incident, Map.of("status", "active"));
    assertThat(late.status()).isEqualTo(409);
    assertThat(late.body()).contains("reopen_window_passed");
    sql(
        "UPDATE argos.incidents SET resolved_at = now() - interval '1 day' WHERE id = ?",
        UUID.fromString(incident));
    data(operator.patch(BASE + "/" + incident, Map.of("status", "active")), 200);
    assertThat(AuditLog.rows(env, "INCIDENT_UPDATED"))
        .anyMatch(
            r ->
                incident.equals(r.targetId()) && r.after() != null && r.after().contains("stable"));

    JsonNode note =
        data(
            operator.post(BASE + "/" + incident + "/notes", Map.of("text", "Rolled back\n2.0.1")),
            201);
    String noteId = note.path("entry_id").asString();
    assertThat(note.path("text").asString()).isEqualTo("Rolled back\n2.0.1");
    ApiResponse old =
        operator.post(
            BASE + "/" + incident + "/notes",
            Map.of("text", "too old", "ts", Instant.now().minus(Duration.ofDays(3)).toString()));
    assertThat(old.status()).isEqualTo(400);
    assertThat(operator2.delete(BASE + "/" + incident + "/notes/" + noteId).status())
        .isEqualTo(403);
    assertThat(operator.delete(BASE + "/" + incident + "/notes/" + noteId).status()).isEqualTo(204);
    data(operator.post(BASE + "/" + incident + "/notes", Map.of("text", "Pool raised to 50")), 201);
    assertThat(
            AuditLog.rows(env, "INCIDENT_UPDATED").stream()
                .filter(r -> incident.equals(r.targetId()))
                .map(AuditLog.Row::after)
                .filter(a -> a != null && a.contains("note_added"))
                .count())
        .isEqualTo(2);
    assertThat(AuditLog.all(env))
        .noneMatch(r -> r.after() != null && r.after().contains("Rolled back"));
  }

  // --- alerts, timeline, what changed
  // -------------------------------------------------------------

  @Test
  @Order(4)
  @DisplayName(
      "T-SV-097d alerts: linked by hand and detached, attached automatically by the engine hook,"
          + " automatic declaration onto the newest open incident or a new one; the merged"
          + " timeline and what changed (no symptoms)")
  void alertsTimelineChanges() throws Exception {
    Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    UUID errorRule = rule(appA, "Error rate " + suffix, "error_rate");
    UUID manual = alertEvent(errorRule, appA, "PENDING", "FIRING", "warn", now.minusSeconds(60));
    assertThat(
            operator
                .post(BASE + "/" + incident + "/alerts", Map.of("event_id", manual.toString()))
                .status())
        .isEqualTo(204);
    assertThat(
            operator
                .post(BASE + "/" + incident + "/alerts", Map.of("event_id", manual.toString()))
                .status())
        .as("linking twice changes nothing")
        .isEqualTo(204);
    JsonNode linked = data(viewer.get(BASE + "/" + incident + "/alerts"), 200);
    assertThat(ids(linked, "event_id")).containsExactly(manual.toString());
    assertThat(linked.get(0).path("auto").asBoolean()).isFalse();
    assertThat(linked.get(0).path("rule_name").asString()).isEqualTo("Error rate " + suffix);

    IncidentAlertListener hook = server.bean(IncidentAlertListener.class);
    UUID poolRule = rule(appA, "Pool " + suffix, "pool_usage_ratio");
    UUID firing = alertEvent(poolRule, appA, "OK", "FIRING", "critical", now.minusSeconds(30));
    hook.onTransition(
        new AlertTransition(
            firing,
            now.minusSeconds(30),
            poolRule,
            "Pool " + suffix,
            appA,
            "prod",
            "app",
            null,
            null,
            "OK",
            "FIRING",
            "critical",
            true));
    JsonNode afterHook = data(viewer.get(BASE + "/" + incident + "/alerts"), 200);
    assertThat(ids(afterHook, "event_id")).contains(firing.toString());
    assertThat(
            scalar(
                "SELECT count(*) FROM argos.incidents i JOIN argos.incident_apps a"
                    + " ON a.incident_id = i.id WHERE a.app_id = ? AND i.source = 'auto'",
                appA))
        .as("no second incident: the critical firing attached to the open one")
        .isEqualTo("0");
    // An application without an open incident: the declaring rule declares one.
    UUID bRule = rule(appB, "B down " + suffix, "instance_down");
    UUID bFiring = alertEvent(bRule, appB, "OK", "FIRING", "critical", now.minusSeconds(10));
    hook.onTransition(
        new AlertTransition(
            bFiring,
            now.minusSeconds(10),
            bRule,
            "B down " + suffix,
            appB,
            "prod",
            "app",
            null,
            null,
            "OK",
            "FIRING",
            "critical",
            true));
    String auto =
        scalar("SELECT incident_id::text FROM argos.incident_alerts WHERE event_id = ?", bFiring);
    assertThat(auto).isNotNull();
    JsonNode autoIncident = data(listedB.get(BASE + "/" + auto), 200);
    assertThat(autoIncident.path("source").asString()).isEqualTo("auto");
    assertThat(autoIncident.path("severity").asString()).isEqualTo("SEV2");
    assertThat(autoIncident.path("title").asString()).isEqualTo("B down " + suffix);
    assertThat(autoIncident.path("commander_id").isNull()).isTrue();
    assertThat(AuditLog.rows(env, "INCIDENT_DECLARED"))
        .anyMatch(
            r ->
                auto.equals(r.targetId())
                    && "system".equals(r.actorType().toLowerCase(java.util.Locale.ROOT)));

    assertThat(operator.delete(BASE + "/" + incident + "/alerts/" + manual).status())
        .isEqualTo(204);
    assertThat(ids(data(viewer.get(BASE + "/" + incident + "/alerts"), 200), "event_id"))
        .doesNotContain(manual.toString());

    JsonNode timeline = data(viewer.get(BASE + "/" + incident + "/timeline"), 200);
    List<String> types = ids(timeline, "type");
    assertThat(types).contains("incident", "note", "alert");
    assertThat(ids(timeline, "kind"))
        .contains("alert_attached", "alert_detached", "status", "severity");

    // What changed: a deploy and a DOWN before the start; a STALE, a symptom alert, an older
    // deploy and another application's deploy are not changes of this incident.
    Instant start =
        Instant.parse(data(viewer.get(BASE + "/" + incident), 200).path("started_at").asString());
    int instance =
        Integer.parseInt(
            scalar(
                "INSERT INTO argos.instances (app_id, name, status) VALUES (?, ?, 'DOWN')"
                    + " RETURNING id",
                appA,
                "shop-" + suffix));
    event(appA, null, "deploy", null, start.minus(Duration.ofMinutes(20)));
    event(appA, instance, "state", "DOWN", start.minus(Duration.ofMinutes(5)));
    event(appA, instance, "state", "STALE", start.minus(Duration.ofMinutes(6)));
    event(appA, null, "deploy", null, start.minus(Duration.ofMinutes(90)));
    event(appB, null, "deploy", null, start.minus(Duration.ofMinutes(10)));
    alertEvent(errorRule, appA, "OK", "FIRING", "critical", start.minus(Duration.ofMinutes(3)));
    JsonNode changes = data(viewer.get(BASE + "/" + incident + "/changes"), 200);
    assertThat(ids(changes, "kind"))
        .as("nearest first, only app A's concrete changes")
        .containsExactly("instance_down", "deploy");
    assertThat(changes.get(0).path("instance_name").asString()).isEqualTo("shop-" + suffix);
    assertThat(changes.get(1).path("version").asString()).isEqualTo("2.0.1");
    assertThat(changes.get(1).path("seconds_before").asLong()).isEqualTo(1_200);
  }

  // --- postmortem, statistics, deletion
  // -----------------------------------------------------------

  @Test
  @Order(5)
  @DisplayName(
      "T-SV-097e the postmortem draft and Markdown download, statistics, the shell count, the"
          + " team filter and the deletion")
  void postmortemStatsDelete() {
    JsonNode draft = data(viewer.get(BASE + "/" + incident + "/postmortem/draft"), 200);
    assertThat(draft.path("text").asString()).contains("## Summary").contains("## Timeline");
    ApiResponse md = viewer.get(BASE + "/" + incident + "/postmortem.md");
    assertThat(md.status()).isEqualTo(200);
    assertThat(md.header("Content-Type"))
        .hasValueSatisfying(v -> assertThat(v).startsWith("text/markdown"));
    assertThat(md.header("Content-Disposition"))
        .hasValueSatisfying(
            v -> assertThat(v).contains("attachment").contains("INC-" + number + "-postmortem.md"));
    assertThat(md.header("Cache-Control")).contains("no-store");
    assertThat(md.body())
        .startsWith("# INC-" + number + ": Checkout fails")
        .contains("| Severity | SEV1");

    JsonNode stats = data(viewer.get(BASE + "/stats"), 200);
    assertThat(stats.path("severities").size()).isEqualTo(4);
    assertThat(stats.path("active").asInt()).isGreaterThanOrEqualTo(1);
    JsonNode count = data(listedB.get(BASE + "/open-count"), 200);
    assertThat(count.path("active").asInt()).as("the automatic incident of app B").isEqualTo(1);
    assertThat(ids(data(operator.get(BASE + "?team=mine"), 200), "incident_id")).contains(incident);
    assertThat(ids(data(viewer.get(BASE + "?team=mine"), 200), "incident_id")).isEmpty();
    assertThat(ids(data(viewer.get(BASE + "?team=" + team), 200), "incident_id"))
        .contains(incident);

    assertThat(operator.delete(BASE + "/" + incident).status()).isEqualTo(403);
    assertThat(admin.delete(BASE + "/" + incident).status()).isEqualTo(204);
    assertThat(viewer.get(BASE + "/" + incident).status()).isEqualTo(404);
    assertThat(AuditLog.rows(env, "INCIDENT_DELETED")).anyMatch(r -> incident.equals(r.targetId()));
  }
}
