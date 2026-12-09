/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.proto.v1.TransactionRecord;
import io.argos.server.alert.engine.AlertEngine;
import io.argos.server.alert.engine.AlertState;
import io.argos.server.alert.metric.AlertSampleIntake;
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
import io.argos.server.testing.auth.MutableClock;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.fakeagent.AgentChannels;
import io.argos.server.testing.fakeagent.AgentClock;
import io.argos.server.testing.fakeagent.AgentTokens;
import io.argos.server.testing.fakeagent.FakeAgent;
import io.argos.server.testing.fakeagent.TestCertificates;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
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
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Outage preparedness end to end (ADR-0010 C-285 (2) to (6)) on a real server, PostgreSQL and
 * ClickHouse with the server clock moved by hand and a fake agent's failed transactions: a
 * maintenance window holds the firing (history kept, nothing delivered) and its early end sends one
 * "still firing after maintenance" notice with the acknowledgement link; maintenance events and the
 * maintenance audit trail; the mute API on top of the windows; an escalation step after its delay
 * with the step number in the delivery record; un-acknowledgement, acknowledgement expiry and the
 * bulk acknowledgement; the automatic thread dump of a critical instance alert as a command of
 * actor system; the health check.
 */
@Tag("integration")
@Tag("req:F-S17")
@Tag("req:F-S26")
@Tag("req:F-S27")
class PreparednessIT {

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final MutableClock CLOCK = new MutableClock();

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static FakeWebhookReceiver receiver;

  @BeforeAll
  static void start() throws Exception {
    env = ServerTestEnvironment.start();
    Path dir = Files.createTempDirectory("argos-preparedness-it");
    TestCertificates.TestPki pki = TestTls.pki(dir);
    SSLContext tls = TestTls.serverContext(pki);
    receiver = FakeWebhookReceiver.https(tls);
    TestMasterKey key = TestMasterKey.create(dir);
    Map<String, Object> p = new LinkedHashMap<>();
    p.put(key.property(), key.file().toString());
    p.put("argos.alert.webhook.allow-cidrs[0]", "127.0.0.1/32");
    p.put("argos.testing.alert-ca-file", pki.caCertificate().toString());
    // The shortest group window: each step below advances the clock by more than it.
    p.put("argos.alert.group-window", "1s");
    server = ArgosTestServer.start(env, p, CLOCK.installer());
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

  private static ApiTestClient login(Role role) {
    TestUsers.TestUser user = new TestUsers(env).create(role);
    ApiTestClient client = server.client();
    ApiResponse r = client.login(user.username(), user.password());
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    return client;
  }

  private static AlertEngine engine() {
    return server.bean(AlertEngine.class);
  }

  private static List<List<Object>> rows(String sql, Object... args) throws Exception {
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

  /** An error rate rule of the application (critical at 50%, at once). */
  private static Map<String, Object> rule(String name, int appId, String unit, String channel) {
    Map<String, Object> rule = new LinkedHashMap<>();
    rule.put("name", name);
    rule.put("target", Map.of("app_id", appId, "env", "prod", "type", "app", "ids", List.of()));
    rule.put("metric", "error_rate");
    rule.put("window", "1m");
    rule.put("for", "0s");
    rule.put("evaluation_unit", unit);
    rule.put("condition", Map.of("operator", ">=", "critical", 0.5));
    rule.put("min_samples", 1);
    rule.put("warmup_grace", "0s");
    rule.put("renotify_interval", "0s");
    rule.put(
        "channels",
        Map.of("warn", List.of(), "critical", channel == null ? List.of() : List.of(channel)));
    return rule;
  }

  private static void keepLive() {
    long behind = System.currentTimeMillis() + 1_000 - CLOCK.millis();
    if (behind > 0) {
      CLOCK.advance(Duration.ofMillis(behind));
    }
  }

  private static void failures(FakeAgent agent, int count) {
    keepLive();
    // ADR-0011 C-320: a clock jump past down-after (20 s) lets the 1 s liveness tick close the
    // session (LIVENESS_TIMEOUT) before the batch goes out. A heartbeat keeps an open session; a
    // closed one reconnects (the rules here count errors, not instance states).
    boolean live = agent.sessionOpen() && agent.heartbeatRound(Duration.ofSeconds(5)).isPresent();
    if (!live || !agent.sessionOpen()) {
      assertThat(agent.connect().accepted()).isTrue();
    }
    long before = server.bean(AlertSampleIntake.class).xlogPointsReceived();
    long now = agent.clock().nowMs();
    List<TransactionRecord> txs = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      txs.add(
          agent
              .records()
              .withError(
                  agent.records().http("GET /checkout", now - 200 - i, 120_000),
                  "java.lang.IllegalStateException",
                  "store down",
                  "com.example.shop.CheckoutService.pay(CheckoutService.java:42)")
              .build());
    }
    assertThat(agent.sendTransactions(agent.batches().transactions(txs)).ok()).isTrue();
    Awaitility.await()
        .atMost(20, TimeUnit.SECONDS)
        .until(() -> server.bean(AlertSampleIntake.class).xlogPointsReceived() >= before + count);
    Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> engine().pendingSamples() == 0);
  }

  private static FakeAgent agent(AgentTokens.IssuedToken token, String app) {
    return FakeAgent.builder(
            AgentChannels.tls("localhost", server.collectorPort(), env.collectorCaCertificate()))
        .ownsChannel(true)
        .token(token.token())
        .appName(app)
        .instanceName(app + "-a:8080")
        .clock(AgentClock.of(CLOCK::millis, 0))
        .callDeadline(Duration.ofSeconds(30))
        .build();
  }

  private static UUID firing(String ruleId) throws Exception {
    List<List<Object>> r =
        rows(
            "SELECT id FROM argos.alert_events WHERE rule_id = ? AND to_state = 'FIRING'"
                + " ORDER BY ts DESC LIMIT 1",
            UUID.fromString(ruleId));
    assertThat(r).as("FIRING of " + ruleId).hasSize(1);
    return (UUID) r.get(0).get(0);
  }

  private static String channel(ApiTestClient admin, String name, String path) {
    Map<String, Object> channel = new LinkedHashMap<>();
    channel.put("type", "webhook");
    channel.put("name", name);
    channel.put("target", receiver.url(path));
    ApiResponse created = admin.post("/api/v1/alerts/channels", channel);
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    return created.json().path("data").path("channel").path("channel_id").asString();
  }

  private static List<FakeWebhookReceiver.Received> at(String path) {
    return receiver.requests().stream().filter(r -> r.path().equals(path)).toList();
  }

  /**
   * The requests to {@code path} once there are at least {@code count} of them (or after 30
   * seconds): the receiver is shared by the tests, so a count over every path is not enough.
   */
  private static List<FakeWebhookReceiver.Received> awaitAt(String path, int count)
      throws InterruptedException {
    long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    List<FakeWebhookReceiver.Received> got = at(path);
    while (got.size() < count && System.nanoTime() < deadline) {
      Thread.sleep(100);
      got = at(path);
    }
    return got;
  }

  private static App app(String prefix) throws Exception {
    String name = prefix + "-" + Long.toHexString(System.nanoTime());
    try (Connection c = env.connect(PgAccount.APP)) {
      int id = AgentTokens.ensureApp(c, name, "prod");
      // Keep the engine's recommended-rule job away from this application.
      try (PreparedStatement ps =
          c.prepareStatement(
              "UPDATE argos.apps SET recommended_rules_applied = true WHERE id = ?")) {
        ps.setInt(1, id);
        ps.executeUpdate();
      }
      return new App(name, id, AgentTokens.issue(c, id));
    }
  }

  private record App(String name, int id, AgentTokens.IssuedToken token) {}

  @Test
  @DisplayName(
      "T-SV-080g a maintenance window holds the firing (FIRING row with maintenance_id, nothing"
          + " delivered, the active list names the window); ending it early sends one 'still firing"
          + " after maintenance' notice with ack_link; events of type maintenance start and end;"
          + " MAINTENANCE_CREATED/CHANGED/DELETED; a mute is a window of origin mute")
  void maintenanceHoldsAndEnds() throws Exception {
    ApiTestClient admin = login(Role.ADMIN);
    ApiTestClient operator = login(Role.OPERATOR);
    App app = app("maint");
    String ch = channel(admin, "maint-hook", "/maint");
    ApiResponse r =
        operator.post("/api/v1/alerts/rules", rule("maint errors", app.id(), "app", ch));
    assertThat(r.status()).as(r.toString()).isEqualTo(201);
    String ruleId = r.json().path("data").path("rule_id").asString();

    keepLive();
    Instant now = Instant.ofEpochMilli(CLOCK.millis());
    Map<String, Object> window = new LinkedHashMap<>();
    window.put("name", "release 42");
    window.put("reason", "rolling restart");
    window.put("scope", Map.of("app_ids", List.of(app.id())));
    window.put(
        "schedule",
        Map.of(
            "kind",
            "once",
            "starts_at",
            now.minusSeconds(60).toString(),
            "ends_at",
            now.plus(Duration.ofHours(1)).toString()));
    ApiResponse created = operator.post("/api/v1/alerts/maintenance", window);
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    String windowId = created.json().path("data").path("id").asString();
    assertThat(created.json().path("data").path("status").asString()).isEqualTo("active");
    assertThat(AuditLog.rows(env, "MAINTENANCE_CREATED")).isNotEmpty();

    try (FakeAgent agent = agent(app.token(), app.name())) {
      keepLive();
      assertThat(agent.connect().accepted()).isTrue();
      engine().evaluateNow();
      failures(agent, 10);
      engine().evaluateNow();
      assertThat(engine().state(UUID.fromString(ruleId), "app").state())
          .isEqualTo(AlertState.FIRING);
      UUID event = firing(ruleId);
      assertThat(rows("SELECT maintenance_id FROM argos.alert_events WHERE id = ?", event))
          .containsExactly(List.of(UUID.fromString(windowId)));
      Thread.sleep(1_500);
      assertThat(at("/maint")).as("held by the window").isEmpty();
      assertThat(
              rows(
                  "SELECT detail->>'phase' FROM argos.events WHERE app_id = ? AND type ="
                      + " 'maintenance'",
                  app.id()))
          .containsExactly(List.of("start"));
      ApiResponse active = operator.get("/api/v1/overview/alerts");
      JsonNode item = null;
      for (JsonNode a : active.json().path("data")) {
        if (a.path("event_id").asString().equals(event.toString())) {
          item = a;
        }
      }
      assertThat(item).isNotNull();
      assertThat(item.path("held_by_maintenance").path("id").asString()).isEqualTo(windowId);

      ApiResponse ended = operator.post("/api/v1/alerts/maintenance/" + windowId + "/end", null);
      assertThat(ended.status()).as(ended.toString()).isEqualTo(200);
      assertThat(AuditLog.rows(env, "MAINTENANCE_CHANGED")).isNotEmpty();
      CLOCK.advance(Duration.ofSeconds(10));
      failures(agent, 10);
      engine().evaluateNow();
      List<FakeWebhookReceiver.Received> got = awaitAt("/maint", 1);
      assertThat(got).hasSize(1);
      JsonNode body = JSON.readTree(got.get(0).bodyText());
      assertThat(body.path("alert").path("kind").asString()).isEqualTo("firing");
      assertThat(body.path("alert").path("items").path(0).path("notice").asString())
          .isEqualTo("after_maintenance");
      assertThat(body.path("ack_link").asString())
          .endsWith("/alerts?alert=" + event + "&action=ack");
      CLOCK.advance(Duration.ofSeconds(10));
      failures(agent, 10);
      engine().evaluateNow();
      Thread.sleep(1_500);
      assertThat(at("/maint")).as("once").hasSize(1);
      assertThat(
              rows(
                  "SELECT detail->>'phase' FROM argos.events WHERE app_id = ? AND type ="
                      + " 'maintenance' ORDER BY ts",
                  app.id()))
          .containsExactly(List.of("start"), List.of("end"));
    }

    assertThat(operator.delete("/api/v1/alerts/maintenance/" + windowId).status()).isEqualTo(204);
    assertThat(AuditLog.rows(env, "MAINTENANCE_DELETED")).isNotEmpty();

    keepLive();
    Instant t = Instant.ofEpochMilli(CLOCK.millis());
    ApiResponse mute =
        operator.post(
            "/api/v1/alerts/mutes",
            Map.of(
                "target",
                Map.of("app", app.id(), "rule", ruleId),
                "from",
                t.toString(),
                "to",
                t.plus(Duration.ofHours(2)).toString()));
    assertThat(mute.status()).as(mute.toString()).isEqualTo(201);
    String muteId = mute.json().path("data").path("mute_id").asString();
    JsonNode listed = null;
    for (JsonNode w : operator.get("/api/v1/alerts/maintenance").json().path("data")) {
      if (w.path("id").asString().equals(muteId)) {
        listed = w;
      }
    }
    assertThat(listed).as("a mute is a maintenance window").isNotNull();
    assertThat(listed.path("origin").asString()).isEqualTo("mute");
    assertThat(listed.path("scope").path("rule_ids").path(0).asString()).isEqualTo(ruleId);
    assertThat(operator.delete("/api/v1/alerts/mutes/" + muteId).status()).isEqualTo(204);
  }

  @Test
  @DisplayName(
      "T-SV-081d an escalation step goes out after its delay to its channel (alert.escalation_step,"
          + " notification_deliveries.escalation_step); un-ack (RULE_UNACKED) and an expiring"
          + " acknowledgement turn the alert back to FIRING (reasons unacked, ack_expired); the bulk"
          + " acknowledgement answers per item")
  void escalationAndAcks() throws Exception {
    ApiTestClient admin = login(Role.ADMIN);
    ApiTestClient operator = login(Role.OPERATOR);
    App app = app("esc");
    String ch = channel(admin, "escalation-hook", "/escalate");
    Map<String, Object> policy = new LinkedHashMap<>();
    policy.put("name", "escalate " + app.name());
    policy.put("matchers", List.of(Map.of("label", "app", "op", "=", "value", app.name())));
    policy.put("escalation", List.of(Map.of("after_minutes", 5, "channels", List.of(ch))));
    ApiResponse p = operator.post("/api/v1/alerts/routing/policies", policy);
    assertThat(p.status()).as(p.toString()).isEqualTo(201);
    assertThat(p.json().path("data").path("escalation").path(0).path("after_minutes").asInt())
        .isEqualTo(5);
    ApiResponse r =
        operator.post("/api/v1/alerts/rules", rule("esc errors", app.id(), "app", null));
    assertThat(r.status()).as(r.toString()).isEqualTo(201);
    String ruleId = r.json().path("data").path("rule_id").asString();

    try (FakeAgent agent = agent(app.token(), app.name())) {
      keepLive();
      assertThat(agent.connect().accepted()).isTrue();
      failures(agent, 10);
      engine().evaluateNow();
      UUID event = firing(ruleId);
      CLOCK.advance(Duration.ofMinutes(5));
      failures(agent, 10);
      engine().evaluateNow();
      List<FakeWebhookReceiver.Received> got = awaitAt("/escalate", 1);
      assertThat(got).hasSize(1);
      JsonNode body = JSON.readTree(got.get(0).bodyText());
      assertThat(body.path("alert").path("escalation_step").asInt()).isEqualTo(1);
      assertThat(body.path("alert").path("items").path(0).path("notice").asString())
          .isEqualTo("escalation");
      Awaitility.await()
          .atMost(20, TimeUnit.SECONDS)
          .until(
              () ->
                  !rows(
                          "SELECT 1 FROM argos.notification_deliveries WHERE alert_event_id = ?"
                              + " AND escalation_step = 1",
                          event)
                      .isEmpty());

      ApiResponse ack =
          operator.post(
              "/api/v1/alerts/events/" + event + "/ack",
              Map.of("note", "on it", "expires_in_hours", 1));
      assertThat(ack.status()).as(ack.toString()).isEqualTo(200);
      assertThat(ack.json().path("data").path("expires_at").isNull()).isFalse();
      ApiResponse unack = operator.post("/api/v1/alerts/events/" + event + "/unack", null);
      assertThat(unack.status()).as(unack.toString()).isEqualTo(200);
      assertThat(unack.json().path("data").path("state").asString()).isEqualTo("FIRING");
      assertThat(AuditLog.rows(env, "RULE_UNACKED")).isNotEmpty();
      assertThat(
              rows(
                  "SELECT reason FROM argos.alert_events WHERE rule_id = ? AND to_state = 'FIRING'"
                      + " ORDER BY ts DESC LIMIT 1",
                  UUID.fromString(ruleId)))
          .containsExactly(List.of("unacked"));
      assertThat(operator.post("/api/v1/alerts/events/" + event + "/unack", null).status())
          .as("not ACKED any more")
          .isEqualTo(409);

      ApiResponse bulk =
          operator.post(
              "/api/v1/alerts/events/bulk-ack",
              Map.of(
                  "event_ids",
                  List.of(event.toString(), UUID.randomUUID().toString()),
                  "expires_in_hours",
                  1));
      assertThat(bulk.status()).as(bulk.toString()).isEqualTo(200);
      JsonNode items = bulk.json().path("data").path("items");
      assertThat(items.path(0).path("result").asString()).isEqualTo("acked");
      assertThat(items.path(1).path("result").asString()).isEqualTo("not_found");

      CLOCK.advance(Duration.ofMinutes(61));
      failures(agent, 10);
      engine().evaluateNow();
      assertThat(engine().state(UUID.fromString(ruleId), "app").state())
          .isEqualTo(AlertState.FIRING);
      assertThat(
              rows(
                  "SELECT reason FROM argos.alert_events WHERE rule_id = ? AND to_state = 'FIRING'"
                      + " ORDER BY ts DESC LIMIT 1",
                  UUID.fromString(ruleId)))
          .containsExactly(List.of("ack_expired"));
    }
  }

  @Test
  @Tag("req:SEC-97")
  @DisplayName(
      "T-SV-083d a critical instance alert with on_fire_capture thread_dump asks the instance for a"
          + " thread dump as actor system once (commands.requested_by NULL, alert_event_captures);"
          + " GET /alerts/events/{id}/captures lists it; the health check reports an application"
          + " without rules")
  void captureAndHealth() throws Exception {
    ApiTestClient operator = login(Role.OPERATOR);
    App app = app("capture");
    Map<String, Object> spec = rule("capture errors", app.id(), "instance", null);
    spec.put("on_fire_capture", "thread_dump");
    spec.put("declare_incident", "on_critical");
    ApiResponse r = operator.post("/api/v1/alerts/rules", spec);
    assertThat(r.status()).as(r.toString()).isEqualTo(201);
    assertThat(r.json().path("data").path("on_fire_capture").asString()).isEqualTo("thread_dump");
    String ruleId = r.json().path("data").path("rule_id").asString();

    try (FakeAgent agent = agent(app.token(), app.name())) {
      keepLive();
      assertThat(agent.connect().accepted()).isTrue();
      failures(agent, 10);
      engine().evaluateNow();
      UUID event = firing(ruleId);
      Awaitility.await()
          .atMost(20, TimeUnit.SECONDS)
          .until(
              () ->
                  !rows(
                          "SELECT 1 FROM argos.alert_event_captures WHERE event_id = ?"
                              + " AND command_id IS NOT NULL",
                          event)
                      .isEmpty());
      List<List<Object>> cmd =
          rows(
              "SELECT m.type, m.requested_by FROM argos.alert_event_captures c JOIN"
                  + " argos.commands m ON m.id = c.command_id WHERE c.event_id = ?",
              event);
      assertThat(cmd).hasSize(1);
      assertThat(cmd.get(0).get(0)).isEqualTo("thread_dump");
      assertThat(cmd.get(0).get(1)).as("actor system").isNull();
      ApiResponse captures = operator.get("/api/v1/alerts/events/" + event + "/captures");
      assertThat(captures.status()).as(captures.toString()).isEqualTo(200);
      assertThat(captures.json().path("data").path(0).path("kind").asString())
          .isEqualTo("thread_dump");
      CLOCK.advance(Duration.ofSeconds(10));
      failures(agent, 10);
      engine().evaluateNow();
      Thread.sleep(1_000);
      assertThat(rows("SELECT count(*) FROM argos.alert_event_captures WHERE event_id = ?", event))
          .as("once per firing")
          .containsExactly(List.of(1L));
    }

    App bare = app("bare");
    ApiResponse health = login(Role.VIEWER).get("/api/v1/alerts/health");
    assertThat(health.status()).as(health.toString()).isEqualTo(200);
    boolean found = false;
    for (JsonNode f : health.json().path("data").path("findings")) {
      if (f.path("kind").asString().equals("app_no_rules")
          && f.path("app_id").asInt() == bare.id()) {
        found = true;
        assertThat(f.path("link").asString()).isEqualTo("/alerts/rules?app=" + bare.id());
      }
    }
    assertThat(found).as("app_no_rules of the bare application").isTrue();
  }
}
