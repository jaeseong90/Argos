/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.incident;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.alert.AlertRuleService;
import io.argos.server.alert.api.AlertTransition;
import io.argos.server.alert.engine.AlertEngine;
import io.argos.server.alert.rule.RuleCodec;
import io.argos.server.alert.templates.AwsTemplates;
import io.argos.server.alert.templates.DefaultTemplates;
import io.argos.server.auth.Role;
import io.argos.server.entity.EntityAdministration;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityUpsert;
import io.argos.server.metricstore.api.Aggregation;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.metricstore.api.MetricQuery;
import io.argos.server.metricstore.api.MetricQueryResult;
import io.argos.server.metricstore.api.MetricQueryService;
import io.argos.server.metricstore.api.MetricSink;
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
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import org.awaitility.Awaitility;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Incidents of alerts without an application (ADR-0011 C-337, docs/27 section 3.4, SEC-144) on the
 * real server with real PostgreSQL and ClickHouse: the {@code ec2_status_check_failed} template
 * rule over two hosts owned by a team; the first host's critical firing declares one incident with
 * the channel the alert went to, the team and the host, the second host's firing attaches to it,
 * Argos self rules are ignored, the team's member sees the incident (list, detail, timeline,
 * alerts) while an outsider gets 404, the incident notification reaches the team's channel, and an
 * application's incident behaves as before.
 */
@Tag("integration")
@Tag("req:C-337")
@Tag("req:SEC-144")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ApplessIncidentIT {

  private static final String BASE = "/api/v1/incidents";
  private static final MutableClock CLOCK = new MutableClock();
  private static final String METRIC = "aws_ec2_status_check_failed";

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static FakeWebhookReceiver receiver;
  private static ApiTestClient admin;
  private static ApiTestClient member;
  private static ApiTestClient outsider;
  private static UUID team;
  private static String teamChannel;
  private static long host1;
  private static long host2;
  private static String suffix;
  private static UUID ruleId;
  private static String incident;

  @BeforeAll
  static void start() throws Exception {
    env = ServerTestEnvironment.start();
    Path dir = Files.createTempDirectory("argos-c337-incidents-it");
    TestCertificates.TestPki pki = TestTls.pki(dir);
    SSLContext tls = TestTls.serverContext(pki);
    receiver = FakeWebhookReceiver.https(tls);
    TestMasterKey key = TestMasterKey.create(dir);
    Map<String, Object> p = new LinkedHashMap<>();
    p.put(key.property(), key.file().toString());
    p.put("argos.alert.webhook.allow-cidrs[0]", "127.0.0.1/32");
    p.put("argos.testing.alert-ca-file", pki.caCertificate().toString());
    p.put("argos.testing.notify-retry-delays", "100ms,100ms,100ms");
    p.put("argos.alert.group-window", "1s");
    p.put("argos.ratelimit.login-per-ip-per-minute", "100000");
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    server = ArgosTestServer.start(env, p, CLOCK.installer());
    TestUsers users = new TestUsers(env);
    admin = login(users.create(Role.ADMIN, o -> o.mustChangePassword(false)));
    TestUsers.TestUser m = users.create(Role.OPERATOR, o -> o.mustChangePassword(false));
    TestUsers.TestUser o = users.create(Role.OPERATOR, x -> x.mustChangePassword(false));
    sql("UPDATE argos.users SET app_scope = 'listed' WHERE id = ?", m.id());
    sql("UPDATE argos.users SET app_scope = 'listed' WHERE id = ?", o.id());
    member = login(m);
    outsider = login(o);
    suffix = UUID.randomUUID().toString().substring(0, 8);
    teamChannel = channel("c337-team-" + suffix, "/team");
    team = UUID.randomUUID();
    sql("INSERT INTO argos.teams (id, name) VALUES (?, ?)", team, "c337-team-" + suffix);
    sql("INSERT INTO argos.team_members (team_id, user_id) VALUES (?, ?)", team, m.id());
    ApiResponse settings =
        admin.put(
            "/api/v1/admin/teams/" + team + "/notifications",
            Map.of("channels", List.of(teamChannel)));
    assertThat(settings.status()).as(settings.toString()).isEqualTo(200);
    EntityRegistry entities = server.bean(EntityRegistry.class);
    host1 =
        entities.upsert(
            new EntityUpsert(
                EntityKind.HOST, "web-1.c337.test", "web-1", "prod", Map.of(), "integration"));
    host2 =
        entities.upsert(
            new EntityUpsert(
                EntityKind.HOST, "web-2.c337.test", "web-2", "prod", Map.of(), "integration"));
    EntityAdministration administration = server.bean(EntityAdministration.class);
    administration.replaceDeviceTeams(host1, Set.of(team), null);
    administration.replaceDeviceTeams(host2, Set.of(team), null);
    ObjectNode body =
        RuleCodec.toJson(
            DefaultTemplates.instantiate(
                template(AwsTemplates.EC2_STATUS_CHECK_FAILED),
                template(AwsTemplates.EC2_STATUS_CHECK_FAILED).parts().get(0),
                null,
                null));
    body.put("for", "0s");
    ruleId = server.bean(AlertRuleService.class).create(body, null).id();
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

  private static DefaultTemplates.Template template(String key) {
    return AwsTemplates.all().stream().filter(t -> t.key().equals(key)).findFirst().orElseThrow();
  }

  private static ApiTestClient login(TestUsers.TestUser user) {
    ApiTestClient client = server.client();
    ApiResponse r = client.login(user.username(), user.password());
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    return client;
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

  private static List<String> column(String statement, Object... args) throws Exception {
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps = c.prepareStatement(statement)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      List<String> out = new ArrayList<>();
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(rs.getString(1));
        }
      }
      return out;
    }
  }

  /**
   * Writes one status-check value per host at the clock's now and waits until the store answers
   * those values as each host's latest (earlier points of the same hosts are in the window too).
   */
  private static void write(double h1, double h2) {
    Instant now = CLOCK.instant();
    List<MetricPoint> points =
        List.of(
            new MetricPoint(host1, METRIC, Map.of(), MetricKind.GAUGE, "1", now, h1),
            new MetricPoint(host2, METRIC, Map.of(), MetricKind.GAUGE, "1", now, h2));
    MetricSink.WriteResult r = server.bean(MetricSink.class).write(points);
    assertThat(r.accepted()).as("points kept: %s", r).isEqualTo(2);
    MetricQueryService store = server.bean(MetricQueryService.class);
    Awaitility.await()
        .atMost(30, TimeUnit.SECONDS)
        .pollInterval(Duration.ofMillis(500))
        .until(
            () ->
                store
                        .query(
                            new MetricQuery(
                                METRIC,
                                Map.of(),
                                Aggregation.LAST,
                                Aggregation.MAX,
                                List.of("host"),
                                now.minus(Duration.ofMinutes(2)),
                                now.plusSeconds(1),
                                null),
                            null)
                        .series()
                        .stream()
                        .filter(
                            s ->
                                Double.valueOf(
                                        "web-1.c337.test".equals(s.group().get("host")) ? h1 : h2)
                                    .equals(latest(s)))
                        .count()
                    == 2);
  }

  /** The latest value of a series, null when it has none. */
  private static @Nullable Double latest(MetricQueryResult.Series s) {
    Double last = null;
    for (Double v : s.values()) {
      if (v != null) {
        last = v;
      }
    }
    return last;
  }

  private static void evaluate() {
    CLOCK.advance(Duration.ofSeconds(61));
    server.bean(AlertEngine.class).evaluateNow();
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

  /** The incidents linking an alert of the rule. */
  private static List<String> incidentsOfRule() throws Exception {
    return column(
        "SELECT DISTINCT incident_id::text FROM argos.incident_alerts WHERE rule_id = ?", ruleId);
  }

  @Test
  @Order(1)
  @DisplayName(
      "T-SV-600 the first host's critical status-check firing declares one incident without an"
          + " application: SEV2 auto, '<rule>: host=...', the team's channel the alert went to,"
          + " the owning team, the host as affected entity; T-SV-604 the declaration reaches the"
          + " team's channel")
  void declares() throws Exception {
    receiver.clear();
    write(1.0, 0.0);
    evaluate();
    Awaitility.await().atMost(30, TimeUnit.SECONDS).until(() -> !incidentsOfRule().isEmpty());
    List<String> found = incidentsOfRule();
    assertThat(found).hasSize(1);
    incident = found.get(0);
    UUID id = UUID.fromString(incident);
    assertThat(column("SELECT title FROM argos.incidents WHERE id = ?", id))
        .containsExactly("EC2 status check failed: host=web-1.c337.test");
    assertThat(column("SELECT severity || ' ' || source FROM argos.incidents WHERE id = ?", id))
        .containsExactly("SEV2 auto");
    assertThat(column("SELECT app_id::text FROM argos.incident_apps WHERE incident_id = ?", id))
        .isEmpty();
    assertThat(column("SELECT team_id::text FROM argos.incident_teams WHERE incident_id = ?", id))
        .containsExactly(team.toString());
    assertThat(
            column(
                "SELECT channel_id::text FROM argos.incident_channels WHERE incident_id = ?", id))
        .containsExactly(teamChannel);
    assertThat(
            column(
                "SELECT entity_id::text || ' ' || kind FROM argos.incident_entities"
                    + " WHERE incident_id = ?",
                id))
        .containsExactly(host1 + " host");
    Awaitility.await()
        .atMost(30, TimeUnit.SECONDS)
        .untilAsserted(
            () ->
                assertThat(receiver.requests())
                    .anySatisfy(
                        r -> {
                          assertThat(r.path()).isEqualTo("/team");
                          assertThat(r.bodyText())
                              .contains("\"kind\":\"incident\"")
                              .contains("SEV2 declared: EC2 status check failed");
                        }));
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SV-601 the second host's firing of the same rule attaches to the same incident with its"
          + " entity; no second incident")
  void attachesSecondGroup() throws Exception {
    write(1.0, 1.0);
    evaluate();
    UUID id = UUID.fromString(incident);
    Awaitility.await()
        .atMost(30, TimeUnit.SECONDS)
        .until(
            () ->
                column("SELECT event_id::text FROM argos.incident_alerts WHERE incident_id = ?", id)
                        .size()
                    == 2);
    assertThat(incidentsOfRule()).containsExactly(incident);
    assertThat(
            column(
                "SELECT entity_id::text FROM argos.incident_entities WHERE incident_id = ?"
                    + " ORDER BY position",
                id))
        .containsExactly(Long.toString(host1), Long.toString(host2));
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SV-603 SEC-144: the team's member sees the incident in the list, detail, timeline and"
          + " alerts; an outsider without every application gets 404 and no list row; the admin"
          + " sees it; the shell count and the list header count it for the member only; T-SV-606"
          + " the detail names the team and the affected hosts")
  void visibility() {
    assertThat(ids(data(member.get(BASE), 200), "incident_id")).contains(incident);
    assertThat(ids(data(member.get(BASE + "?team=mine"), 200), "incident_id")).contains(incident);
    JsonNode detail = data(member.get(BASE + "/" + incident), 200);
    assertThat(ids(detail.path("teams"), "team_id")).containsExactly(team.toString());
    assertThat(ids(detail.path("affected_entities"), "entity_id"))
        .containsExactly(Long.toUnsignedString(host1), Long.toUnsignedString(host2));
    assertThat(ids(detail.path("affected_entities"), "kind")).containsOnly("host");
    JsonNode timeline = data(member.get(BASE + "/" + incident + "/timeline"), 200);
    assertThat(ids(timeline, "kind")).contains("declared", "alert_attached");
    assertThat(data(member.get(BASE + "/" + incident + "/alerts"), 200).size()).isEqualTo(2);
    // The shell count and the list header count what the list shows (the team makes it visible).
    assertThat(data(member.get(BASE + "/open-count"), 200).path("active").asInt())
        .as("the shell count of the team's member")
        .isEqualTo(1);
    assertThat(data(member.get(BASE + "/stats"), 200).path("active").asInt())
        .as("the list header count of the team's member")
        .isEqualTo(1);

    assertThat(outsider.get(BASE + "/" + incident).status()).isEqualTo(404);
    assertThat(outsider.get(BASE + "/" + incident + "/timeline").status()).isEqualTo(404);
    assertThat(ids(data(outsider.get(BASE), 200), "incident_id")).doesNotContain(incident);
    assertThat(data(outsider.get(BASE + "/open-count"), 200).path("active").asInt()).isZero();
    assertThat(data(outsider.get(BASE + "/stats"), 200).path("active").asInt()).isZero();

    assertThat(data(admin.get(BASE + "/" + incident), 200).path("incident_id").asString())
        .isEqualTo(incident);
  }

  @Test
  @Order(4)
  @DisplayName(
      "T-SV-602 a critical firing of an Argos self rule declares nothing; T-SV-605 an"
          + " application's critical firing still declares an incident of that application without"
          + " teams")
  void selfRulesAndApplications() throws Exception {
    IncidentAlertListener listener = server.bean(IncidentAlertListener.class);
    UUID selfRule = UUID.randomUUID();
    listener.onTransition(
        new AlertTransition(
            UUID.randomUUID(),
            CLOCK.instant(),
            selfRule,
            "Disk almost full",
            null,
            null,
            "server",
            null,
            null,
            "OK",
            "FIRING",
            "critical",
            true,
            true,
            List.of(UUID.fromString(teamChannel)),
            List.of(team),
            Map.of(),
            List.of(),
            null,
            null));
    ApiResponse created =
        admin.post("/api/v1/apps", Map.of("name", "c337-" + suffix, "env", "prod"));
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    int app = created.json().path("data").path("app_id").asInt();
    UUID appRule = UUID.randomUUID();
    listener.onTransition(
        new AlertTransition(
            UUID.randomUUID(),
            CLOCK.instant(),
            appRule,
            "Error rate",
            app,
            "prod",
            "app",
            null,
            null,
            "OK",
            "FIRING",
            "critical",
            true));
    Awaitility.await()
        .atMost(20, TimeUnit.SECONDS)
        .until(
            () ->
                !column(
                        "SELECT incident_id::text FROM argos.incident_alerts WHERE rule_id = ?",
                        appRule)
                    .isEmpty());
    assertThat(
            column(
                "SELECT incident_id::text FROM argos.incident_alerts WHERE rule_id = ?", selfRule))
        .isEmpty();
    UUID appIncident =
        UUID.fromString(
            column("SELECT incident_id::text FROM argos.incident_alerts WHERE rule_id = ?", appRule)
                .get(0));
    assertThat(
            column(
                "SELECT app_id::text FROM argos.incident_apps WHERE incident_id = ?", appIncident))
        .containsExactly(Integer.toString(app));
    assertThat(
            column(
                "SELECT team_id::text FROM argos.incident_teams WHERE incident_id = ?",
                appIncident))
        .isEmpty();
    assertThat(column("SELECT title FROM argos.incidents WHERE id = ?", appIncident))
        .containsExactly("Error rate");
  }

  @Test
  @Order(5)
  @Tag("req:C-339")
  @Tag("req:SEC-144")
  @DisplayName(
      "T-SV-744 C-339 (8): the team's operator sees the alerts of the team's incident without an"
          + " application in the active list, the event history and their evidence and"
          + " acknowledges one; the team's viewer opens them but may not acknowledge (403); an"
          + " operator outside the team gets no rows and 404 on acknowledgement and evidence")
  void teamMembersAcknowledgeIncidentAlerts() throws Exception {
    UUID id = UUID.fromString(incident);
    List<String> events =
        column(
            "SELECT event_id::text FROM argos.incident_alerts WHERE incident_id = ?"
                + " ORDER BY event_ts, event_id",
            id);
    assertThat(events).hasSize(2);
    assertThat(
            column(
                "SELECT app_id::text FROM argos.alert_events WHERE id = ?",
                UUID.fromString(events.get(0))))
        .containsExactly((String) null);
    TestUsers users = new TestUsers(env);
    TestUsers.TestUser v = users.create(Role.VIEWER, o -> o.mustChangePassword(false));
    sql("UPDATE argos.users SET app_scope = 'listed' WHERE id = ?", v.id());
    sql("INSERT INTO argos.team_members (team_id, user_id) VALUES (?, ?)", team, v.id());
    ApiTestClient viewer = login(v);

    // The active list (pinned alerts of /alerts, the incident's linked alerts).
    assertThat(ids(data(member.get("/api/v1/overview/alerts"), 200), "event_id"))
        .containsAll(events);
    assertThat(ids(data(member.get("/api/v1/overview/alerts?team=mine"), 200), "event_id"))
        .containsAll(events);
    assertThat(ids(data(viewer.get("/api/v1/overview/alerts"), 200), "event_id"))
        .containsAll(events);
    assertThat(ids(data(outsider.get("/api/v1/overview/alerts"), 200), "event_id"))
        .doesNotContainAnyElementsOf(events);
    assertThat(ids(data(admin.get("/api/v1/overview/alerts"), 200), "event_id"))
        .containsAll(events);

    // The event history.
    Instant now = CLOCK.instant();
    String range =
        "/api/v1/alerts/events?from="
            + now.minus(Duration.ofDays(1))
            + "&to="
            + now.plus(Duration.ofHours(1));
    assertThat(ids(data(member.get(range + "&limit=500"), 200), "event_id")).containsAll(events);
    assertThat(ids(data(viewer.get(range + "&limit=500&team=mine"), 200), "event_id"))
        .containsAll(events);
    assertThat(ids(data(outsider.get(range + "&limit=500"), 200), "event_id"))
        .doesNotContainAnyElementsOf(events);

    // The automatic evidence of the alert (none here: a list, not 404).
    String captures = "/api/v1/alerts/events/" + events.get(0) + "/captures";
    assertThat(data(member.get(captures), 200).size()).isZero();
    assertThat(data(viewer.get(captures), 200).size()).isZero();
    assertThat(outsider.get(captures).status()).isEqualTo(404);

    // Acknowledgement: operators of the team only.
    String ack = "/api/v1/alerts/events/" + events.get(0) + "/ack";
    assertThat(viewer.post(ack, Map.of("note", "viewer")).status()).isEqualTo(403);
    assertThat(outsider.post(ack, Map.of("note", "outsider")).status()).isEqualTo(404);
    ApiResponse bulk =
        outsider.post(
            "/api/v1/alerts/events/bulk-ack", Map.of("event_ids", List.of(events.get(0))));
    assertThat(bulk.status()).as(bulk.toString()).isEqualTo(200);
    assertThat(bulk.json().path("data").path("items").get(0).path("result").asString())
        .isEqualTo("not_found");
    ApiResponse acked = member.post(ack, Map.of("note", "on it"));
    assertThat(acked.status()).as(acked.toString()).isEqualTo(200);
    assertThat(ids(data(member.get("/api/v1/overview/alerts?state=ACKED"), 200), "event_id"))
        .contains(events.get(0));
  }
}
