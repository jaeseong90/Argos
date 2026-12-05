/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.channel;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.proto.v1.TransactionRecord;
import io.argos.server.alert.api.AlertNotification;
import io.argos.server.alert.api.AlertNotification.UserTarget;
import io.argos.server.alert.engine.AlertEngine;
import io.argos.server.alert.engine.AlertState;
import io.argos.server.alert.engine.UnitState;
import io.argos.server.alert.metric.AlertSampleIntake;
import io.argos.server.auth.AppAccessPolicy;
import io.argos.server.auth.Role;
import io.argos.server.config.ArgosProperties;
import io.argos.server.config.IntegrationLogs;
import io.argos.server.storage.postgres.alert.audience.AudienceRepository;
import io.argos.server.storage.postgres.alert.channel.ChannelRepository;
import io.argos.server.storage.postgres.alert.channel.DeliveryRepository;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.alert.FakeSmtpServer;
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
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
 * Team notifications and personal alert subscriptions end to end (ADR-0010 C-284 (5) to (7), 06
 * SEC-96) on a real server, PostgreSQL and ClickHouse with an in-process SMTP server and HTTPS
 * webhook receiver:
 *
 * <ul>
 *   <li>the REST of a team's notification settings and of "My notifications" with their validation,
 *       roles and audit rows (T-API-027b);
 *   <li>a real alert fans out to the rule's channel, a policy's users, the owning team's channel
 *       and members and the subscriptions, each channel and each address once, with delivery rows
 *       that name the target and never an address (T-SV-071f);
 *   <li>at the send a user that left the team, lost access, was disabled or has no address gets
 *       nothing (T-SV-071g);
 *   <li>at most 60 mails per address and hour, then one self alert (T-SV-071h);
 *   <li>without an SMTP server nothing is sent and nothing is recorded (T-SV-071i);
 *   <li>a team or user named by a policy cannot be deleted (T-API-027c);
 *   <li>no address in the server log, the audit rows or the delivery rows (T-SEC-96a).
 * </ul>
 */
@Tag("integration")
@Tag("req:F-S27")
@Tag("req:SEC-96")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class TeamNotifyIT {

  private static final MutableClock CLOCK = new MutableClock();
  private static final String DOMAIN = "c284.example.test";
  private static final String SMTP_USER = "argos-c284";

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static FakeSmtpServer smtp;
  private static FakeWebhookReceiver receiver;
  private static long logOffset;

  private static ApiTestClient admin;
  private static ApiTestClient operator;
  private static int appId;
  private static String appName;
  private static AgentTokens.IssuedToken token;
  private static UUID team;
  private static String channelId;
  private static final Map<String, UUID> USERS = new LinkedHashMap<>();
  private static final Set<String> ADDRESSES = new HashSet<>();

  @BeforeAll
  static void start() throws Exception {
    IntegrationLogs.ensureLogPath();
    logOffset = IntegrationLogs.offset();
    env = ServerTestEnvironment.start();
    Path dir = Files.createTempDirectory("argos-c284-it");
    TestCertificates.TestPki pki = TestTls.pki(dir);
    SSLContext tls = TestTls.serverContext(pki);
    receiver = FakeWebhookReceiver.https(tls);
    String smtpPassword = "smtp-" + UUID.randomUUID();
    smtp = new FakeSmtpServer(true, tls, SMTP_USER, smtpPassword);
    Path passwordFile = Files.writeString(dir.resolve("smtp-password"), smtpPassword + "\n");
    TestMasterKey key = TestMasterKey.create(dir);
    Map<String, Object> p = new LinkedHashMap<>();
    p.put(key.property(), key.file().toString());
    p.put("argos.alert.webhook.allow-cidrs[0]", "127.0.0.1/32");
    p.put("argos.testing.alert-ca-file", pki.caCertificate().toString());
    p.put("argos.testing.notify-retry-delays", "100ms,100ms,100ms");
    p.put("argos.alert.smtp.host", "localhost");
    p.put("argos.alert.smtp.port", Integer.toString(smtp.port()));
    p.put("argos.alert.smtp.username", SMTP_USER);
    p.put("argos.alert.smtp.password-file", passwordFile.toString());
    p.put("argos.alert.smtp.from", "argos@example.test");
    p.put("argos.ratelimit.login-per-ip-per-minute", "100000");
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    server = ArgosTestServer.start(env, p, CLOCK.installer());
    admin = login(new TestUsers(env).create(Role.ADMIN, o -> o.mustChangePassword(false)));
    operator = login(new TestUsers(env).create(Role.OPERATOR, o -> o.mustChangePassword(false)));
    appName = "c284-shop-" + Long.toHexString(System.nanoTime());
    try (Connection c = env.connect(PgAccount.APP)) {
      appId = AgentTokens.ensureApp(c, appName, "prod");
      token = AgentTokens.issue(c, appId);
    }
    seed();
  }

  @AfterAll
  static void stop() {
    if (server != null) {
      server.close();
    }
    if (smtp != null) {
      smtp.close();
    }
    if (receiver != null) {
      receiver.close();
    }
    if (env != null) {
      env.close();
    }
  }

  // --- set-up -----------------------------------------------------------------------------------

  private static ApiTestClient login(TestUsers.TestUser user) {
    ApiTestClient client = server.client();
    ApiResponse r = client.login(user.username(), user.password());
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    return client;
  }

  /**
   * The users of the scenario, each with its own address (u4 and u5 share one): u1 listed and in
   * the team (its only way to the application), u2 all and in the team, u3 all (a policy target),
   * u4 and u5 all (subscribers with one address), u6 listed without access (a stale subscription),
   * u7 disabled (subscriber), u8 without an address (subscriber), u9 all (the cap).
   */
  private static void seed() throws Exception {
    for (int i = 1; i <= 9; i++) {
      String name = "u" + i;
      TestUsers.TestUser u =
          new TestUsers(env).create(Role.VIEWER, o -> o.mustChangePassword(false));
      USERS.put(name, u.id());
      String address = i == 5 ? address("u4") : i == 8 ? null : address(name);
      String scope = i == 1 || i == 6 ? "listed" : "all";
      sql(
          "UPDATE argos.users SET email = ?, app_scope = ?, enabled = ? WHERE id = ?",
          address,
          scope,
          i != 7,
          u.id());
      if (address != null) {
        ADDRESSES.add(address);
      }
    }
    team = UUID.randomUUID();
    sql("INSERT INTO argos.teams (id, name) VALUES (?, ?)", team, "c284-payments");
    sql(
        "INSERT INTO argos.team_members (team_id, user_id) VALUES (?, ?), (?, ?)",
        team,
        USERS.get("u1"),
        team,
        USERS.get("u2"));
    sql("INSERT INTO argos.team_apps (team_id, kind, app_id) VALUES (?, 'app', ?)", team, appId);

    Map<String, Object> channel = new LinkedHashMap<>();
    channel.put("type", "webhook");
    channel.put("name", "c284-hook");
    channel.put("target", receiver.url("/c284"));
    ApiResponse created = admin.post("/api/v1/alerts/channels", channel);
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    channelId = created.json().path("data").path("channel").path("channel_id").asString();
  }

  private static String address(String user) {
    return user + "@" + DOMAIN;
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

  private static AlertEngine engine() {
    return server.bean(AlertEngine.class);
  }

  private static double skipped(String reason) {
    Counter c =
        server
            .bean(MeterRegistry.class)
            .find("argos.alert.user.notifications.skipped")
            .tag("reason", reason)
            .counter();
    return c == null ? 0 : c.count();
  }

  private static List<String> mailedTo(List<FakeSmtpServer.Message> mails) {
    List<String> out = new ArrayList<>();
    mails.forEach(m -> out.addAll(m.recipients()));
    return out;
  }

  /** A notification of the application to the given users, as the engine would hand it over. */
  private static AlertNotification notification(UUID eventId, UserTarget... users) {
    AlertNotification.Item item =
        new AlertNotification.Item(
            eventId,
            UUID.randomUUID(),
            AlertNotification.Kind.FIRING,
            AlertNotification.Severity.WARN,
            Instant.now(),
            Map.of("rule", "c284 direct", "app", appName),
            "c284 direct message");
    AlertNotification.Group group =
        new AlertNotification.Group(appId, appName, "prod", AlertNotification.Severity.WARN);
    return new AlertNotification(
        group,
        AlertNotification.Kind.FIRING,
        List.of(item),
        0,
        "[WARN] FIRING: c284 direct",
        "c284 direct message",
        AlertNotification.Recipients.of(List.of(), Map.of(), List.of(users)),
        List.of(eventId));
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
                  agent.records().http("GET /pay", now - 200 - i, 120_000),
                  "java.lang.IllegalStateException",
                  "payment down",
                  "com.example.shop.PayService.pay(PayService.java:7)")
              .build());
    }
    assertThat(agent.sendTransactions(agent.batches().transactions(txs)).ok()).isTrue();
    Awaitility.await()
        .atMost(20, TimeUnit.SECONDS)
        .until(() -> server.bean(AlertSampleIntake.class).xlogPointsReceived() >= before + count);
    Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> engine().pendingSamples() == 0);
  }

  // --- tests ------------------------------------------------------------------------------------

  @Test
  @Order(1)
  @DisplayName(
      "T-API-027b team notification settings and My notifications: validation, roles, merge of"
          + " absent fields, accessible flag, audit rows TEAM_NOTIFICATION_CHANGED and"
          + " USER_SUBSCRIPTIONS_CHANGED without an address")
  void restAndAudit() throws Exception {
    String path = "/api/v1/admin/teams/" + team + "/notifications";
    ApiResponse initial = admin.get(path);
    assertThat(initial.status()).as(initial.toString()).isEqualTo(200);
    JsonNode d = initial.json().path("data");
    assertThat(d.path("member_email").asBoolean()).isFalse();
    assertThat(d.path("min_severity").asString()).isEqualTo("warn");
    assertThat(d.path("include_resolved").asBoolean()).isTrue();
    assertThat(d.path("channels").size()).isZero();
    assertThat(d.path("members").asInt()).isEqualTo(2);
    assertThat(d.path("members_with_email").asInt()).isEqualTo(2);
    assertThat(d.path("smtp_configured").asBoolean()).isTrue();

    assertThat(operator.get(path).status()).as("administrators only").isEqualTo(403);
    assertThat(admin.get("/api/v1/admin/teams/" + UUID.randomUUID() + "/notifications").status())
        .isEqualTo(404);
    ApiResponse bad =
        admin.put(
            path,
            Map.of("channels", List.of(UUID.randomUUID().toString()), "min_severity", "fatal"));
    assertThat(bad.status()).as(bad.toString()).isEqualTo(400);
    assertThat(bad.body()).contains("channel_not_found").contains("min_severity");

    ApiResponse put = admin.put(path, Map.of("channels", List.of(channelId), "member_email", true));
    assertThat(put.status()).as(put.toString()).isEqualTo(200);
    assertThat(put.json().path("data").path("member_email").asBoolean()).isTrue();
    assertThat(put.json().path("data").path("channels").path(0).asString()).isEqualTo(channelId);
    assertThat(put.json().path("data").path("min_severity").asString())
        .as("absent fields keep their value")
        .isEqualTo("warn");
    List<List<Object>> audit =
        rows(
            "SELECT before::text, after::text FROM argos.audit_logs WHERE action = ? AND"
                + " target_id = ?",
            "TEAM_NOTIFICATION_CHANGED",
            team.toString());
    assertThat(audit).hasSize(1);
    assertThat((String) audit.get(0).get(0)).contains("\"member_email\": false");
    assertThat((String) audit.get(0).get(1)).contains("\"member_email\": true").contains(channelId);
    assertThat(admin.put(path, Map.of("member_email", true)).status()).isEqualTo(200);
    assertThat(
            rows(
                "SELECT 1 FROM argos.audit_logs WHERE action = ? AND target_id = ?",
                "TEAM_NOTIFICATION_CHANGED",
                team.toString()))
        .as("no change, no audit row")
        .hasSize(1);
    assertThat(admin.delete("/api/v1/alerts/channels/" + channelId).status())
        .as("a team's channel cannot be deleted")
        .isEqualTo(409);

    // My notifications of a listed user that sees the application only through the team.
    TestUsers.TestUser login1 =
        new TestUsers(env).create(Role.VIEWER, o -> o.mustChangePassword(false));
    sql(
        "UPDATE argos.users SET app_scope = 'listed', email = ? WHERE id = ?",
        address("login1"),
        login1.id());
    ADDRESSES.add(address("login1"));
    sql("INSERT INTO argos.team_members (team_id, user_id) VALUES (?, ?)", team, login1.id());
    ApiTestClient u1 = login(login1);
    ApiResponse mine = u1.get("/api/v1/account/notifications");
    assertThat(mine.status()).as(mine.toString()).isEqualTo(200);
    assertThat(mine.json().path("data").path("smtp_configured").asBoolean()).isTrue();
    assertThat(mine.json().path("data").path("has_email").asBoolean()).isTrue();
    assertThat(mine.json().path("data").path("team_ids").path(0).asString())
        .isEqualTo(team.toString());

    ApiResponse hidden =
        u1.put(
            "/api/v1/account/notifications",
            Map.of("subscriptions", List.of(Map.of("kind", "app", "app_id", appId + 100_000))));
    assertThat(hidden.status()).as(hidden.toString()).isEqualTo(400);
    assertThat(hidden.body()).contains("subscriptions[0].app_id").contains("not_found");
    List<Map<String, Object>> tooMany = new ArrayList<>();
    for (int i = 0; i < 51; i++) {
      tooMany.add(Map.of("kind", "group", "app_group", "g" + i));
    }
    assertThat(u1.put("/api/v1/account/notifications", Map.of("subscriptions", tooMany)).status())
        .isEqualTo(400);
    ApiResponse dup =
        u1.put(
            "/api/v1/account/notifications",
            Map.of(
                "subscriptions", List.of(Map.of("kind", "my_teams"), Map.of("kind", "my_teams"))));
    assertThat(dup.status()).isEqualTo(400);
    assertThat(dup.body()).contains("duplicate");

    ApiResponse ok =
        u1.put(
            "/api/v1/account/notifications",
            Map.of(
                "subscriptions",
                List.of(
                    Map.of("kind", "app", "app_id", appId, "min_severity", "critical"),
                    Map.of("kind", "my_teams", "include_resolved", false))));
    assertThat(ok.status()).as(ok.toString()).isEqualTo(200);
    JsonNode subs = ok.json().path("data").path("subscriptions");
    assertThat(subs.size()).isEqualTo(2);
    assertThat(subs.path(0).path("accessible").asBoolean()).isTrue();
    assertThat(subs.path(0).path("min_severity").asString()).isEqualTo("critical");
    assertThat(subs.path(1).path("include_resolved").asBoolean()).isFalse();
    List<List<Object>> subAudit =
        rows(
            "SELECT before::text, after::text, target_type FROM argos.audit_logs WHERE action = ?"
                + " AND target_id = ?",
            "USER_SUBSCRIPTIONS_CHANGED",
            login1.id().toString());
    assertThat(subAudit).hasSize(1);
    assertThat((String) subAudit.get(0).get(1)).contains("my_teams").contains("\"app_id\"");
    assertThat(subAudit.get(0).get(2)).isEqualTo("user");

    // Losing the team removes the access: the subscription stays but is not accessible.
    sql("DELETE FROM argos.team_members WHERE team_id = ? AND user_id = ?", team, login1.id());
    JsonNode after = u1.get("/api/v1/account/notifications").json().path("data");
    assertThat(after.path("subscriptions").path(0).path("accessible").asBoolean()).isFalse();
    ApiResponse kept =
        u1.put(
            "/api/v1/account/notifications",
            Map.of(
                "subscriptions",
                List.of(
                    Map.of("kind", "app", "app_id", appId, "min_severity", "warn"),
                    Map.of("kind", "my_teams"))));
    assertThat(kept.status()).as("an entry it already had may stay: " + kept).isEqualTo(200);
    assertThat(
            kept.json().path("data").path("subscriptions").path(0).path("accessible").asBoolean())
        .isFalse();
    assertThat(u1.put("/api/v1/account/notifications", Map.of("subscriptions", List.of())).status())
        .isEqualTo(200);
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SV-071f a real alert reaches the rule's channel, the policy's users, the owning team's"
          + " members and the subscribers: one webhook call for the channel named by the rule and"
          + " the team, one mail per address (u4 and u5 share one), nobody without access, an"
          + " address or an enabled account; delivery rows name the target, never an address")
  void fanOutAndDeduplication() throws Exception {
    Map<String, Object> policy = new LinkedHashMap<>();
    policy.put("name", "c284 payments people");
    policy.put("matchers", List.of(Map.of("label", "team", "op", "=", "value", "payments")));
    policy.put("users", List.of(USERS.get("u2").toString(), USERS.get("u3").toString()));
    ApiResponse unknownTeam =
        operator.post(
            "/api/v1/alerts/routing/policies",
            Map.of("name", "x", "teams", List.of(UUID.randomUUID().toString())));
    assertThat(unknownTeam.status()).isEqualTo(400);
    assertThat(unknownTeam.body()).contains("team_not_found");
    ApiResponse p = operator.post("/api/v1/alerts/routing/policies", policy);
    assertThat(p.status()).as(p.toString()).isEqualTo(201);
    String policyId = p.json().path("data").path("policy_id").asString();
    assertThat(p.json().path("data").path("users").size()).isEqualTo(2);

    for (String u : List.of("u1", "u4", "u5", "u7", "u8")) {
      sql(
          "INSERT INTO argos.user_alert_subscriptions (id, user_id, kind, app_id) VALUES (?, ?,"
              + " 'app', ?)",
          UUID.randomUUID(),
          USERS.get(u),
          appId);
    }
    // u6 lost its access after subscribing.
    sql(
        "INSERT INTO argos.user_alert_subscriptions (id, user_id, kind, app_id) VALUES (?, ?,"
            + " 'app', ?)",
        UUID.randomUUID(),
        USERS.get("u6"),
        appId);
    engine().reloadAudience();

    Map<String, Object> rule = new LinkedHashMap<>();
    rule.put("name", "c284 pay errors");
    rule.put("target", Map.of("app_id", appId, "env", "prod", "type", "app", "ids", List.of()));
    rule.put("metric", "error_rate");
    rule.put("window", "1m");
    rule.put("for", "0s");
    rule.put("condition", Map.of("operator", ">=", "warn", 0.5));
    rule.put("min_samples", 1);
    rule.put("warmup_grace", "0s");
    rule.put("labels", Map.of("team", "payments"));
    rule.put("channels", Map.of("warn", List.of(channelId), "critical", List.of()));
    ApiResponse preview = operator.post("/api/v1/alerts/routing/preview", Map.of("rule", rule));
    assertThat(preview.status()).as(preview.toString()).isEqualTo(200);
    JsonNode result = preview.json().path("data").path("results").path(0);
    assertThat(result.path("channels").size()).as(result.toString()).isEqualTo(1);
    assertThat(result.path("channels").path(0).path("source").asString()).isEqualTo("rule");
    assertThat(result.path("teams").path(0).path("team_id").asString()).isEqualTo(team.toString());
    assertThat(result.path("teams").path(0).path("source").asString()).isEqualTo("owner");
    Map<String, String> previewUsers = new LinkedHashMap<>();
    result
        .path("users")
        .forEach(u -> previewUsers.put(u.path("id").asString(), u.path("source").asString()));
    assertThat(previewUsers)
        .containsEntry(USERS.get("u2").toString(), "policy")
        .containsEntry(USERS.get("u3").toString(), "policy")
        .containsEntry(USERS.get("u1").toString(), "team")
        .containsEntry(USERS.get("u4").toString(), "subscription")
        .doesNotContainKey(USERS.get("u7").toString());
    assertThat(preview.body()).doesNotContain(DOMAIN);

    ApiResponse created = operator.post("/api/v1/alerts/rules", rule);
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    String ruleId = created.json().path("data").path("rule_id").asString();

    int mailsBefore = smtp.inbox().size();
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
      UnitState s = engine().state(UUID.fromString(ruleId), "app");
      assertThat(s).isNotNull();
      assertThat(s.state()).isEqualTo(AlertState.FIRING);
    }
    List<FakeSmtpServer.Message> mails = smtp.await(mailsBefore + 4, Duration.ofSeconds(30));
    receiver.await(1, Duration.ofSeconds(30));
    Thread.sleep(1_500);
    List<FakeSmtpServer.Message> fresh = smtp.inbox().subList(mailsBefore, smtp.inbox().size());
    assertThat(mailedTo(fresh))
        .containsExactlyInAnyOrder(address("u1"), address("u2"), address("u3"), address("u4"));
    assertThat(fresh).allSatisfy(m -> assertThat(m.recipients()).hasSize(1));
    assertThat(fresh.get(0).header("Subject")).isNotBlank();
    assertThat(fresh.get(0).decodedBody()).contains("Sent by Argos APM");
    assertThat(receiver.requests()).as("the channel once (rule and team)").hasSize(1);
    assertThat(mails.size()).isGreaterThanOrEqualTo(4);
    assertThat(skipped("no_access")).isGreaterThanOrEqualTo(1);
    assertThat(skipped("no_email")).isGreaterThanOrEqualTo(1);
    assertThat(skipped("duplicate_address")).isGreaterThanOrEqualTo(1);

    UUID firing =
        (UUID)
            rows(
                    "SELECT id FROM argos.alert_events WHERE rule_id = ? AND to_state = 'FIRING'",
                    UUID.fromString(ruleId))
                .get(0)
                .get(0);
    Awaitility.await()
        .atMost(20, TimeUnit.SECONDS)
        .until(
            () ->
                rows(
                            "SELECT 1 FROM argos.notification_deliveries WHERE alert_event_id = ? AND"
                                + " status = 'sent'",
                            firing)
                        .size()
                    == 5);
    Set<List<Object>> deliveries =
        new HashSet<>(
            rows(
                "SELECT target_kind, target_id, recipient_user_id, channel_id, policy_id FROM"
                    + " argos.notification_deliveries WHERE alert_event_id = ?",
                firing));
    UUID ch = UUID.fromString(channelId);
    UUID pol = UUID.fromString(policyId);
    // u4 and u5 share one address: the subscriber first in the snapshot order (user id order of
    // PostgreSQL, the same as the canonical text order) gets the mail and the row.
    UUID sharedAddressUser =
        USERS.get("u4").toString().compareTo(USERS.get("u5").toString()) < 0
            ? USERS.get("u4")
            : USERS.get("u5");
    assertThat(deliveries)
        .containsExactlyInAnyOrder(
            java.util.Arrays.asList("channel", ch, null, ch, null),
            java.util.Arrays.asList("team", team, USERS.get("u1"), null, null),
            java.util.Arrays.asList("user", sharedAddressUser, sharedAddressUser, null, null),
            java.util.Arrays.asList("user", USERS.get("u2"), USERS.get("u2"), null, pol),
            java.util.Arrays.asList("user", USERS.get("u3"), USERS.get("u3"), null, pol));

    ApiResponse history =
        operator.get(
            "/api/v1/alerts/events?rule="
                + ruleId
                + "&from="
                + CLOCK.instant().minus(Duration.ofHours(1))
                + "&to="
                + CLOCK.instant().plus(Duration.ofMinutes(1)));
    assertThat(history.status()).as(history.toString()).isEqualTo(200);
    assertThat(history.body()).doesNotContain(DOMAIN);
    Set<String> kinds = new HashSet<>();
    for (JsonNode e : history.json().path("data")) {
      if (e.path("event_id").asString().equals(firing.toString())) {
        e.path("deliveries").forEach(x -> kinds.add(x.path("target_kind").asString()));
      }
    }
    assertThat(kinds).containsExactlyInAnyOrder("channel", "team", "user");
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SV-071g at the send: a user removed from the team gets nothing (not a member, no access);"
          + " a personal grant gives the mail back; a disabled user gets nothing")
  void accessRecheckedAtSend() throws Exception {
    Notifier notifier = server.bean(Notifier.class);
    UUID u1 = USERS.get("u1");
    sql("DELETE FROM argos.team_members WHERE team_id = ? AND user_id = ?", team, u1);
    assertThat(server.bean(AppAccessPolicy.class).canUserSeeApp(u1, appId)).isFalse();
    double notMember = skipped("not_member");
    double noAccess = skipped("no_access");
    int before = smtp.inbox().size();

    notifier.submit(notification(UUID.randomUUID(), new UserTarget(u1, team)));
    notifier.submit(notification(UUID.randomUUID(), new UserTarget(u1, null)));
    Awaitility.await()
        .atMost(10, TimeUnit.SECONDS)
        .until(() -> skipped("not_member") > notMember && skipped("no_access") > noAccess);

    sql(
        "INSERT INTO argos.user_app_grants (user_id, kind, app_id) VALUES (?, 'app', ?)",
        u1,
        appId);
    UUID granted = UUID.randomUUID();
    notifier.submit(notification(granted, new UserTarget(u1, null)));
    List<FakeSmtpServer.Message> got = smtp.await(before + 1, Duration.ofSeconds(20));
    assertThat(mailedTo(got.subList(before, got.size()))).containsExactly(address("u1"));

    UUID u4 = USERS.get("u4");
    sql("UPDATE argos.users SET enabled = FALSE WHERE id = ?", u4);
    double inactive = skipped("user_inactive");
    notifier.submit(notification(UUID.randomUUID(), new UserTarget(u4, null)));
    Awaitility.await()
        .atMost(10, TimeUnit.SECONDS)
        .until(() -> skipped("user_inactive") > inactive);
    Thread.sleep(500);
    assertThat(smtp.inbox()).hasSize(before + 1);
    assertThat(
            rows(
                "SELECT target_kind, recipient_user_id FROM argos.notification_deliveries WHERE"
                    + " alert_event_id = ?",
                granted))
        .containsExactly(List.of("user", u1));
  }

  @Test
  @Order(4)
  @DisplayName(
      "T-SV-071h at most 60 mails per address and hour: the 61st is dropped and counted, and the"
          + " channel_failure self alert fires once for the personal e-mail pseudo channel")
  void perAddressCap() throws Exception {
    Notifier notifier = server.bean(Notifier.class);
    UUID u9 = USERS.get("u9");
    double limited = skipped("rate_limited");
    int before = smtp.inbox().size();
    for (int i = 0; i < 61; i++) {
      notifier.submit(notification(UUID.randomUUID(), new UserTarget(u9, null)));
    }
    Awaitility.await()
        .atMost(60, TimeUnit.SECONDS)
        .until(
            () ->
                skipped("rate_limited") >= limited + 1
                    && mailedTo(smtp.inbox().subList(before, smtp.inbox().size())).stream()
                            .filter(address("u9")::equals)
                            .count()
                        == 60);
    Thread.sleep(1_000);
    assertThat(
            mailedTo(smtp.inbox().subList(before, smtp.inbox().size())).stream()
                .filter(address("u9")::equals)
                .count())
        .isEqualTo(60);
    assertThat(skipped("rate_limited")).isEqualTo(limited + 1);
    Awaitility.await()
        .atMost(20, TimeUnit.SECONDS)
        .until(
            () ->
                !rows(
                        "SELECT 1 FROM argos.alert_events WHERE target_name = ? AND to_state ="
                            + " 'FIRING'",
                        PersonalMail.RATE_LIMIT_NAME)
                    .isEmpty());
    assertThat(
            rows(
                "SELECT 1 FROM argos.alert_events WHERE target_name = ? AND to_state = 'FIRING'",
                PersonalMail.RATE_LIMIT_NAME))
        .as("one self alert")
        .hasSize(1);
  }

  @Test
  @Order(5)
  @DisplayName(
      "T-SV-071i without an SMTP server nobody is mailed, no delivery row is written and every user"
          + " counts as smtp_not_configured")
  void noSmtp() throws Exception {
    ArgosProperties.Alert.Smtp none =
        new ArgosProperties.Alert.Smtp(
            null,
            587,
            null,
            null,
            null,
            ArgosProperties.Alert.Smtp.StartTls.REQUIRED,
            true,
            false,
            List.of(),
            null);
    ChannelTls tls = server.bean(ChannelTls.class);
    EmailChannel email =
        new EmailChannel(
            none,
            null,
            new SmtpClient(
                tls, tls.insecureContext(), HostResolver.system(DestinationValidator.DNS_TIMEOUT)));
    SimpleMeterRegistry meters = new SimpleMeterRegistry();
    List<Object> events = new ArrayList<>();
    PersonalMail personal =
        new PersonalMail(
            server.bean(AudienceRepository.class),
            server.bean(AppAccessPolicy.class),
            email,
            meters,
            events::add,
            new AddressRateLimiter());
    assertThat(personal.smtpConfigured()).isFalse();
    Notifier notifier =
        new Notifier(
            server.bean(ChannelRepository.class),
            server.bean(DeliveryRepository.class),
            server.bean(ChannelVault.class),
            server.bean(ChannelSenders.class),
            events::add,
            meters,
            Clock.systemUTC(),
            List.of(Duration.ofMillis(50), Duration.ofMillis(50), Duration.ofMillis(50)),
            personal);
    try {
      int before = smtp.inbox().size();
      UUID event = UUID.randomUUID();
      notifier.submit(
          notification(
              event, new UserTarget(USERS.get("u2"), null), new UserTarget(USERS.get("u3"), null)));
      Awaitility.await()
          .atMost(10, TimeUnit.SECONDS)
          .until(
              () -> {
                Counter c =
                    meters
                        .find("argos.alert.user.notifications.skipped")
                        .tag("reason", "smtp_not_configured")
                        .counter();
                return c != null && c.count() == 2;
              });
      Thread.sleep(500);
      assertThat(smtp.inbox()).hasSize(before);
      assertThat(
              rows("SELECT 1 FROM argos.notification_deliveries WHERE alert_event_id = ?", event))
          .isEmpty();
    } finally {
      notifier.shutdown();
    }
  }

  @Test
  @Order(6)
  @DisplayName(
      "T-API-027c a team or a user named by a notification policy cannot be deleted: 409"
          + " invalid_state with team or user in_use and the policy name")
  void deleteReferenced() throws Exception {
    Map<String, Object> policy = new LinkedHashMap<>();
    policy.put("name", "c284 team target");
    policy.put("teams", List.of(team.toString()));
    ApiResponse p = operator.post("/api/v1/alerts/routing/policies", policy);
    assertThat(p.status()).as(p.toString()).isEqualTo(201);
    ApiResponse teamDelete = admin.delete("/api/v1/admin/teams/" + team);
    assertThat(teamDelete.status()).as(teamDelete.toString()).isEqualTo(409);
    assertThat(teamDelete.body()).contains("in_use").contains("c284 team target");
    ApiResponse userDelete = admin.delete("/api/v1/admin/users/" + USERS.get("u3"));
    assertThat(userDelete.status()).as(userDelete.toString()).isEqualTo(409);
    assertThat(userDelete.body()).contains("in_use").contains("c284 payments people");
    assertThat(rows("SELECT 1 FROM argos.teams WHERE id = ?", team)).hasSize(1);

    UUID u8 = USERS.get("u8");
    ApiResponse deleted = admin.delete("/api/v1/admin/users/" + u8);
    assertThat(deleted.status()).as(deleted.toString()).isEqualTo(204);
    assertThat(rows("SELECT 1 FROM argos.user_alert_subscriptions WHERE user_id = ?", u8))
        .as("a deleted user's subscriptions go with it")
        .isEmpty();
  }

  @Test
  @Order(7)
  @DisplayName(
      "T-SEC-96a no recipient address in the server log, the audit rows or the delivery rows")
  void noAddressAnywhere() throws Exception {
    String log = IntegrationLogs.since(logOffset);
    String audit =
        rows("SELECT string_agg(coalesce(before::text, '') || coalesce(after::text, '') ||"
                + " coalesce(reason, '') || coalesce(target_name, ''), '|') FROM"
                + " argos.audit_logs")
            .get(0)
            .get(0)
            .toString();
    String deliveries =
        String.valueOf(
            rows("SELECT string_agg(d::text, '|') FROM argos.notification_deliveries d")
                .get(0)
                .get(0));
    assertThat(ADDRESSES).hasSizeGreaterThan(5);
    for (String a : ADDRESSES) {
      assertThat(log).as("server log").doesNotContain(a);
      assertThat(audit).as("audit rows").doesNotContain(a);
      assertThat(deliveries).as("delivery rows").doesNotContain(a);
    }
    assertThat(log).doesNotContain(DOMAIN);
    assertThat(audit).doesNotContain(DOMAIN);
  }
}
