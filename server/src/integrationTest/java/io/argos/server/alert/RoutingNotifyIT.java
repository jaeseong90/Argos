/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.proto.v1.TransactionRecord;
import io.argos.server.alert.engine.AlertEngine;
import io.argos.server.alert.engine.AlertState;
import io.argos.server.alert.engine.UnitState;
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
 * Label routing and inhibition end to end (ADR-0010 C-274) on a real server, PostgreSQL and
 * ClickHouse with the server clock moved by hand: a fake agent's failed transactions fire a source
 * rule ({@code layer=db}) and, 25 s later, a target rule ({@code team=payments}) whose channel
 * comes from a notification policy only; the inhibition holds the target's notification (its FIRING
 * row names the source), the preview reports it, disabling the source releases one notification to
 * the policy's webhook (labels in the body, {@code notification_deliveries.policy_id}), the event
 * history shows {@code inhibited_by}, and the policy's own 5-minute renotify interval sends a
 * RENOTIFY long before the rule's 30 minutes.
 */
@Tag("integration")
@Tag("req:F-S17")
@Tag("req:F-S25")
@Tag("req:F-S27")
class RoutingNotifyIT {

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final MutableClock CLOCK = new MutableClock();

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static FakeWebhookReceiver receiver;

  @BeforeAll
  static void start() throws Exception {
    env = ServerTestEnvironment.start();
    Path dir = Files.createTempDirectory("argos-routing-it");
    TestCertificates.TestPki pki = TestTls.pki(dir);
    SSLContext tls = TestTls.serverContext(pki);
    receiver = FakeWebhookReceiver.https(tls);
    TestMasterKey key = TestMasterKey.create(dir);
    Map<String, Object> p = new LinkedHashMap<>();
    p.put(key.property(), key.file().toString());
    p.put("argos.alert.webhook.allow-cidrs[0]", "127.0.0.1/32");
    p.put("argos.testing.alert-ca-file", pki.caCertificate().toString());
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

  private static Map<String, Object> rule(
      String name, int appId, String forDuration, Map<String, String> labels) {
    Map<String, Object> rule = new LinkedHashMap<>();
    rule.put("name", name);
    rule.put("target", Map.of("app_id", appId, "env", "prod", "type", "app", "ids", List.of()));
    rule.put("metric", "error_rate");
    rule.put("window", "1m");
    rule.put("for", forDuration);
    rule.put("condition", Map.of("operator", ">=", "warn", 0.5));
    rule.put("min_samples", 1);
    rule.put("warmup_grace", "0s");
    rule.put("labels", labels);
    return rule;
  }

  private static Map<String, Object> matcher(String label, String op, String value) {
    return Map.of("label", label, "op", op, "value", value);
  }

  /** Moves the server clock to the real time at least (records count as live within 5 s). */
  private static void keepLive() {
    long behind = System.currentTimeMillis() + 1_000 - CLOCK.millis();
    if (behind > 0) {
      CLOCK.advance(Duration.ofMillis(behind));
    }
  }

  private static void failures(FakeAgent agent, int count) {
    keepLive();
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

  private static UUID firingEvent(String ruleId) throws Exception {
    List<List<Object>> r =
        rows(
            "SELECT id FROM argos.alert_events WHERE rule_id = ? AND to_state = 'FIRING'"
                + " ORDER BY ts DESC LIMIT 1",
            UUID.fromString(ruleId));
    assertThat(r).as("FIRING of " + ruleId).hasSize(1);
    return (UUID) r.get(0).get(0);
  }

  @Test
  @DisplayName(
      "T-SV-060j source fires → target inhibited (no delivery, FIRING row inhibited_by = source"
          + " firing, preview says so) → source disabled → next evaluation sends one notification"
          + " through the policy (webhook alert.labels, deliveries.policy_id, history inhibited_by)"
          + " → the policy's 5 m renotify interval replaces the rule's 30 m")
  void inhibitReleaseRoute() throws Exception {
    ApiTestClient admin = login(Role.ADMIN);
    ApiTestClient operator = login(Role.OPERATOR);
    String appName = "routing-e2e-" + Long.toHexString(System.nanoTime());
    AgentTokens.IssuedToken token;
    int appId;
    try (Connection c = env.connect(PgAccount.APP)) {
      appId = AgentTokens.ensureApp(c, appName, "prod");
      token = AgentTokens.issue(c, appId);
    }

    Map<String, Object> channel = new LinkedHashMap<>();
    channel.put("type", "webhook");
    channel.put("name", "payments-hook");
    channel.put("target", receiver.url("/payments"));
    ApiResponse created = admin.post("/api/v1/alerts/channels", channel);
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    String channelId = created.json().path("data").path("channel").path("channel_id").asString();

    Map<String, Object> policy = new LinkedHashMap<>();
    policy.put("name", "payments team");
    policy.put("matchers", List.of(matcher("team", "=", "payments")));
    policy.put("channels", List.of(channelId));
    policy.put("group_by", List.of("team"));
    policy.put("renotify_interval", "5m");
    ApiResponse p = operator.post("/api/v1/alerts/routing/policies", policy);
    assertThat(p.status()).as(p.toString()).isEqualTo(201);
    String policyId = p.json().path("data").path("policy_id").asString();

    Map<String, Object> inhibition = new LinkedHashMap<>();
    inhibition.put("name", "database holds payments");
    inhibition.put("source", List.of(matcher("layer", "=", "db")));
    inhibition.put("target", List.of(matcher("team", "=", "payments")));
    inhibition.put("equal", List.of("app", "env"));
    assertThat(operator.post("/api/v1/alerts/routing/inhibitions", inhibition).status())
        .isEqualTo(201);

    ApiResponse src =
        operator.post(
            "/api/v1/alerts/rules", rule("db errors", appId, "0s", Map.of("layer", "db")));
    assertThat(src.status()).as(src.toString()).isEqualTo(201);
    String srcRule = src.json().path("data").path("rule_id").asString();
    ApiResponse tgt =
        operator.post(
            "/api/v1/alerts/rules",
            rule("checkout errors", appId, "20s", Map.of("team", "payments")));
    assertThat(tgt.status()).as(tgt.toString()).isEqualTo(201);
    String tgtRule = tgt.json().path("data").path("rule_id").asString();

    try (FakeAgent agent =
        FakeAgent.builder(
                AgentChannels.tls(
                    "localhost", server.collectorPort(), env.collectorCaCertificate()))
            .ownsChannel(true)
            .token(token.token())
            .appName(appName)
            .instanceName(appName + "-a:8080")
            .clock(AgentClock.of(CLOCK::millis, 0))
            .callDeadline(Duration.ofSeconds(30))
            .build()) {
      keepLive();
      assertThat(agent.connect().accepted()).isTrue();
      failures(agent, 10);
      engine().evaluateNow();
      UnitState s = engine().state(UUID.fromString(srcRule), "app");
      assertThat(s).isNotNull();
      assertThat(s.state()).isEqualTo(AlertState.FIRING);
      UUID srcFiring = firingEvent(srcRule);

      CLOCK.advance(Duration.ofSeconds(25));
      failures(agent, 10);
      engine().evaluateNow();
      UnitState t = engine().state(UUID.fromString(tgtRule), "app");
      assertThat(t.state()).isEqualTo(AlertState.FIRING);
      assertThat(t.inhibitedBy()).isEqualTo(srcFiring);
      UUID tgtFiring = firingEvent(tgtRule);
      assertThat(
              rows("SELECT inhibited_by FROM argos.alert_events WHERE id = ?", tgtFiring)
                  .get(0)
                  .get(0))
          .as("the history keeps the transition with the source")
          .isEqualTo(srcFiring);
      Thread.sleep(1_500);
      assertThat(receiver.requests()).as("held: nothing delivered").isEmpty();

      ApiResponse preview =
          operator.post(
              "/api/v1/alerts/routing/preview",
              Map.of(
                  "labels",
                  Map.of("team", "payments", "app", appName, "env", "prod", "severity", "warn")));
      assertThat(preview.status()).as(preview.toString()).isEqualTo(200);
      JsonNode result = preview.json().path("data").path("results").path(0);
      assertThat(result.path("inhibited_by").path("event_id").asString())
          .isEqualTo(srcFiring.toString());
      assertThat(result.path("inhibited_by").path("rule_name").asString()).isEqualTo("db errors");
      assertThat(result.path("channels").path(0).path("policy_id").asString()).isEqualTo(policyId);

      assertThat(operator.post("/api/v1/alerts/rules/" + srcRule + "/disable", Map.of()).status())
          .isEqualTo(204);
      CLOCK.advance(Duration.ofSeconds(10));
      engine().evaluateNow();
      List<FakeWebhookReceiver.Received> got = receiver.await(1, Duration.ofSeconds(30));
      JsonNode body = JSON.readTree(got.get(0).bodyText());
      assertThat(body.path("alert").path("kind").asString()).isEqualTo("firing");
      assertThat(body.path("alert").path("labels").path("team").asString()).isEqualTo("payments");
      assertThat(body.path("alert").path("labels").path("app").asString()).isEqualTo(appName);
      assertThat(body.path("alert").path("items").path(0).path("event_id").asString())
          .isEqualTo(tgtFiring.toString());
      assertThat(body.path("alert").path("items").path(0).path("labels").path("rule").asString())
          .isEqualTo("checkout errors");
      assertThat(engine().state(UUID.fromString(tgtRule), "app").inhibitedBy()).isNull();
      Awaitility.await()
          .atMost(20, TimeUnit.SECONDS)
          .until(
              () ->
                  !rows(
                          "SELECT 1 FROM argos.notification_deliveries WHERE alert_event_id = ?"
                              + " AND status = 'sent'",
                          tgtFiring)
                      .isEmpty());
      assertThat(
              rows(
                  "SELECT policy_id, channel_id FROM argos.notification_deliveries"
                      + " WHERE alert_event_id = ?",
                  tgtFiring))
          .containsExactly(List.of(UUID.fromString(policyId), UUID.fromString(channelId)));

      ApiResponse history =
          operator.get(
              "/api/v1/alerts/events?rule="
                  + tgtRule
                  + "&from="
                  + CLOCK.instant().minus(Duration.ofHours(1))
                  + "&to="
                  + CLOCK.instant().plus(Duration.ofMinutes(1)));
      assertThat(history.status()).as(history.toString()).isEqualTo(200);
      JsonNode firing = null;
      for (JsonNode e : history.json().path("data")) {
        if (e.path("event_id").asString().equals(tgtFiring.toString())) {
          firing = e;
        }
      }
      assertThat(firing).as(history.body()).isNotNull();
      assertThat(firing.path("inhibited_by").path("event_id").asString())
          .isEqualTo(srcFiring.toString());
      assertThat(firing.path("inhibited_by").path("rule_name").asString()).isEqualTo("db errors");
      assertThat(firing.path("deliveries").path(0).path("policy_id").asString())
          .isEqualTo(policyId);

      CLOCK.advance(Duration.ofSeconds(60));
      engine().evaluateNow();
      Thread.sleep(1_000);
      assertThat(receiver.requests()).as("released once").hasSize(1);
      CLOCK.advance(Duration.ofMinutes(4).plusSeconds(10));
      engine().evaluateNow();
      List<FakeWebhookReceiver.Received> again = receiver.await(2, Duration.ofSeconds(30));
      JsonNode renotify = JSON.readTree(again.get(1).bodyText());
      assertThat(renotify.path("alert").path("kind").asString())
          .as("the policy's 5 m interval, not the rule's 30 m")
          .isEqualTo("renotify");
      assertThat(engine().state(UUID.fromString(tgtRule), "app").state())
          .isEqualTo(AlertState.FIRING);
    }
  }
}
