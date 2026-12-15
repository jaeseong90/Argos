/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent;

import static io.argos.server.testing.hostagent.OtlpRequests.gauge;
import static io.argos.server.testing.hostagent.OtlpRequests.host;
import static io.argos.server.testing.hostagent.OtlpRequests.hostScrape;
import static io.argos.server.testing.hostagent.OtlpRequests.point;
import static io.argos.server.testing.hostagent.OtlpRequests.request;
import static io.argos.server.testing.hostagent.OtlpRequests.resource;
import static org.assertj.core.api.Assertions.assertThat;

import io.argos.proto.v1.AckStatus;
import io.argos.proto.v1.TransactionRecord;
import io.argos.server.alert.AlertRuleService;
import io.argos.server.alert.engine.AlertEngine;
import io.argos.server.alert.rule.RuleCodec;
import io.argos.server.alert.templates.DefaultTemplates;
import io.argos.server.alert.templates.HostTemplates;
import io.argos.server.auth.Role;
import io.argos.server.collector.auth.IpAuthFailureLimiter;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityUpsert;
import io.argos.server.hostagent.HostAgentIntakeIT.OffsetClock;
import io.argos.server.hostagent.otlp.HostAuthFailures;
import io.argos.server.otlp.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.AuditLog;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.fakeagent.AgentChannels;
import io.argos.server.testing.fakeagent.AgentTokens;
import io.argos.server.testing.fakeagent.CallResult;
import io.argos.server.testing.fakeagent.FakeAgent;
import io.argos.server.testing.hostagent.OtlpClient;
import io.argos.server.testing.hostagent.OtlpClient.Result;
import io.argos.storage.clickhouse.Account;
import io.grpc.ManagedChannel;
import io.grpc.Status;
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
import tools.jackson.databind.node.ObjectNode;

/**
 * The host agent's trust boundary on the real server with PostgreSQL and ClickHouse (ADR-0011 C-339
 * (1), C-341 (1), SEC-142):
 *
 * <ul>
 *   <li>a revoked host token that keeps reporting from an address is refused each time and never
 *       blocks the address: a Java agent on the same connection keeps ingesting;
 *   <li>unknown host tokens block the address on the OTLP service only, never on the Java agent
 *       service;
 *   <li>a host bound to a token issued with a team gets the team: the team's member sees the host,
 *       and the host-down incident has the team without a routing policy;
 *   <li>the administrator's team entity list takes hosts ({@code kind=host}).
 * </ul>
 *
 * The OTLP client and the Java agent share one gRPC channel (one TCP connection), so they come from
 * the same client address.
 */
@Tag("integration")
@Tag("req:C-339")
@Tag("req:C-341")
@Tag("req:SEC-142")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class HostAgentTrustIT {

  static final OffsetClock CLOCK = new OffsetClock();

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ApiTestClient admin;
  private static ApiTestClient member;
  private static ApiTestClient outsider;
  private static ManagedChannel channel;
  private static OtlpClient shared;
  private static OtlpClient otlp;
  private static AgentTokens.IssuedToken appToken;
  private static final List<FakeAgent> AGENTS = new ArrayList<>();
  private static UUID team;
  private static String teamToken;
  private static String plainToken;
  private static long teamHost;

  @BeforeAll
  static void start() throws Exception {
    env = ServerTestEnvironment.start();
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("argos.ratelimit.login-per-ip-per-minute", "100000");
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    // the test clock jumps over more than the 15-minute access token lifetime
    p.put("argos.auth.access-ttl", "6h");
    p.put("argos.alert.group-window", "1s");
    server = ArgosTestServer.start(env, p, CLOCK.installer());
    TestUsers users = new TestUsers(env);
    admin = login(users.create(Role.ADMIN, o -> o.mustChangePassword(false)));
    TestUsers.TestUser m = users.create(Role.OPERATOR, o -> o.mustChangePassword(false));
    TestUsers.TestUser o = users.create(Role.OPERATOR, x -> x.mustChangePassword(false));
    sql("UPDATE argos.users SET app_scope = 'listed' WHERE id = ?", m.id());
    sql("UPDATE argos.users SET app_scope = 'listed' WHERE id = ?", o.id());
    member = login(m);
    outsider = login(o);
    team = UUID.randomUUID();
    sql("INSERT INTO argos.teams (id, name) VALUES (?, ?)", team, "c341-hosts");
    sql("INSERT INTO argos.team_members (team_id, user_id) VALUES (?, ?)", team, m.id());
    channel = AgentChannels.tls("localhost", server.collectorPort(), env.collectorCaCertificate());
    shared = OtlpClient.on(channel);
    otlp = OtlpClient.tls(server.collectorPort(), env.collectorCaCertificate());
    try (Connection c = env.connect(PgAccount.APP)) {
      appToken = AgentTokens.issue(c, AgentTokens.ensureApp(c, "host-trust-app", "prod"));
    }
  }

  @AfterAll
  static void stop() {
    AGENTS.forEach(FakeAgent::close);
    if (otlp != null) {
      otlp.close();
    }
    if (channel != null) {
      channel.shutdownNow();
    }
    if (server != null) {
      server.close();
    }
    if (env != null) {
      env.close();
    }
  }

  private static ApiTestClient login(TestUsers.TestUser user) {
    ApiTestClient c = server.client();
    ApiResponse r = c.login(user.username(), user.password());
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    return c;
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
    try (Connection c = env.connect(PgAccount.OWNER);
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

  private static JsonNode issue(Map<String, Object> body) {
    ApiResponse r = admin.post("/api/v1/admin/host-agents/tokens", body);
    assertThat(r.status()).as(r.toString()).isEqualTo(201);
    return r.json().path("data");
  }

  /** One request of each of the 4 pipelines (host, processes, two nginx endpoints). */
  private static List<ExportMetricsServiceRequest> pipelines(String hostName) {
    Instant now = Instant.now();
    Instant start = now.minusSeconds(3600);
    List<ExportMetricsServiceRequest> out = new ArrayList<>();
    out.add(request(resource(host(hostName), hostScrape(start, now, cpuSeconds(), 1))));
    for (int i = 0; i < 3; i++) {
      out.add(
          request(resource(host(hostName), List.of(gauge("system.uptime", point(start, now, i))))));
    }
    return out;
  }

  private static Map<String, Double> cpuSeconds() {
    Map<String, Double> m = new LinkedHashMap<>();
    m.put("user", 1.0);
    m.put("system", 0.0);
    m.put("idle", 1.0);
    return m;
  }

  private static FakeAgent agent(String instance) {
    FakeAgent a =
        FakeAgent.builder(channel)
            .token(appToken.token())
            .appName("host-trust-app")
            .instanceName(instance)
            .build();
    AGENTS.add(a);
    return a;
  }

  /** Sends one transaction and waits until ClickHouse has it. */
  private static void ingests(FakeAgent agent) {
    agent.sendNewDictionaryEntries();
    TransactionRecord tx =
        agent.records().http("GET /trust", agent.records().clock().nowMs() - 1_000, 40_000).build();
    CallResult r = agent.sendTransactions(agent.batches().transactions(List.of(tx)));
    assertThat(r.ackStatus()).as(r.toString()).isEqualTo(AckStatus.ACK_OK);
    String id = Long.toUnsignedString(tx.getTxId());
    Awaitility.await()
        .atMost(60, TimeUnit.SECONDS)
        .pollInterval(Duration.ofMillis(500))
        .until(
            () ->
                "1"
                    .equals(
                        env.clickHouse(Account.READER)
                            .scalar("SELECT count() FROM argos.xlog WHERE tx_id = " + id)
                            .strip()));
  }

  private static boolean javaBlocked() {
    IpAuthFailureLimiter java = server.bean(IpAuthFailureLimiter.class);
    return java.isBlocked("127.0.0.1") || java.isBlocked("0:0:0:0:0:0:0:1");
  }

  private static boolean otlpBlocked() {
    HostAuthFailures otlpFailures = server.bean(HostAuthFailures.class);
    return otlpFailures.isBlocked("127.0.0.1") || otlpFailures.isBlocked("0:0:0:0:0:0:0:1");
  }

  @Test
  @Order(1)
  @DisplayName(
      "T-SV-700: a revoked host token reporting 10 rounds of its 4 pipelines from one address is"
          + " UNAUTHENTICATED each time, never RESOURCE_EXHAUSTED; the address is blocked on neither"
          + " service; a Java agent on the same connection ingests; one AGENT_AUTH_FAILED record"
          + " for the token")
  void revokedTokenNeverBlocksTheAddress() throws Exception {
    JsonNode issued = issue(Map.of("name", "it-revoked"));
    String revoked = issued.path("token").asString();
    String id = issued.path("token_id").asString();
    String prefix = issued.path("prefix").asString();
    for (ExportMetricsServiceRequest r : pipelines("revoked-host-1")) {
      assertThat(shared.export(revoked, r).accepted()).isTrue();
    }
    FakeAgent java = agent("trust-1");
    assertThat(java.connect().accepted()).isTrue();
    ingests(java);
    ApiResponse del = admin.delete("/api/v1/admin/host-agents/tokens/" + id + "?reason=it");
    assertThat(del.status()).as(del.toString()).isEqualTo(204);
    List<Status.Code> codes = new ArrayList<>();
    for (int round = 0; round < 10; round++) {
      for (ExportMetricsServiceRequest r : pipelines("revoked-host-1")) {
        codes.add(shared.export(revoked, r).code());
      }
    }
    assertThat(codes).hasSize(40).containsOnly(Status.Code.UNAUTHENTICATED);
    assertThat(otlpBlocked()).isFalse();
    assertThat(javaBlocked()).isFalse();
    ingests(java);
    FakeAgent second = agent("trust-2");
    assertThat(second.connect().accepted()).isTrue();
    Awaitility.await()
        .atMost(30, TimeUnit.SECONDS)
        .until(
            () ->
                AuditLog.rows(env, "AGENT_AUTH_FAILED").stream()
                    .anyMatch(
                        a ->
                            prefix.equals(a.targetId())
                                && "host_token_revoked".equals(a.reason())));
    Thread.sleep(2_000);
    assertThat(
            AuditLog.rows(env, "AGENT_AUTH_FAILED").stream()
                .filter(a -> prefix.equals(a.targetId()))
                .toList())
        .hasSize(1)
        .allSatisfy(a -> assertThat(a.after()).doesNotContain(revoked));
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SV-701: unknown host tokens over the threshold block the address on the OTLP service"
          + " only: the Java agent on the same connection keeps ingesting and a new Java session"
          + " is accepted; the block ends after argos.collector.auth-fail.block-minutes")
  void unknownTokensBlockOtlpOnly() throws Exception {
    ExportMetricsServiceRequest req = pipelines("unknown-host-1").get(1);
    List<Status.Code> codes = new ArrayList<>();
    for (int i = 0; i < 25; i++) {
      codes.add(shared.export("argos_h_" + "B".repeat(43), req).code());
    }
    assertThat(codes.subList(0, 20)).containsOnly(Status.Code.UNAUTHENTICATED);
    assertThat(codes.subList(20, 25)).containsOnly(Status.Code.RESOURCE_EXHAUSTED);
    assertThat(otlpBlocked()).isTrue();
    assertThat(javaBlocked()).isFalse();
    JsonNode valid = issue(Map.of("name", "it-valid"));
    assertThat(shared.export(valid.path("token").asString(), req).code())
        .isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
    FakeAgent java = AGENTS.get(0);
    ingests(java);
    FakeAgent third = agent("trust-3");
    assertThat(third.connect().accepted()).isTrue();
    ingests(third);
    AGENTS.forEach(FakeAgent::close);
    CLOCK.jumpTo(CLOCK.instant().plus(Duration.ofMinutes(11)));
    assertThat(otlpBlocked()).isFalse();
    assertThat(shared.export(valid.path("token").asString(), req).accepted()).isTrue();
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SV-720: a host bound to a token issued with a team gets the team: the team's member"
          + " opens /hosts/:id, an outsider gets 404, and the host-down incident has the team"
          + " without a routing policy")
  void hostGetsTheTokensTeam() throws Exception {
    JsonNode issued =
        issue(Map.of("name", "it-team", "teams", List.of(team.toString()), "expires_in_days", 30));
    teamToken = issued.path("token").asString();
    String tokenId = issued.path("token_id").asString();
    JsonNode listed = null;
    for (JsonNode t : admin.get("/api/v1/admin/host-agents/tokens").json().path("data")) {
      if (t.path("token_id").asString().equals(tokenId)) {
        listed = t;
      }
    }
    assertThat(listed).isNotNull();
    assertThat(listed.path("teams").toString()).contains(team.toString()).contains("c341-hosts");
    assertThat(AuditLog.rows(env, "HOST_TOKEN_ISSUED"))
        .anyMatch(a -> tokenId.equals(a.targetId()) && a.after().contains(team.toString()));
    ApiResponse missing =
        admin.post(
            "/api/v1/admin/host-agents/tokens",
            Map.of("name", "it-team-missing", "teams", List.of(UUID.randomUUID().toString())));
    assertThat(missing.status()).isEqualTo(400);
    assertThat(missing.body()).contains("not_found");

    Instant start = Instant.now().minusSeconds(3600);
    Result r =
        otlp.export(
            teamToken,
            request(
                resource(host("team-host-1"), hostScrape(start, Instant.now(), cpuSeconds(), 1))));
    assertThat(r.accepted()).as(r.toString()).isTrue();
    HostAgentTracker tracker = server.bean(HostAgentTracker.class);
    Awaitility.await()
        .atMost(30, TimeUnit.SECONDS)
        .pollInterval(Duration.ofMillis(300))
        .until(
            () -> {
              tracker.flush();
              return !column(
                      "SELECT te.entity_id::text FROM argos.team_entities te"
                          + " JOIN argos.host_agents h ON h.entity_id = te.entity_id"
                          + " WHERE te.team_id = ? AND h.host_name = 'team-host-1'",
                      team)
                  .isEmpty();
            });
    teamHost =
        Long.parseLong(
            column("SELECT entity_id::text FROM argos.host_agents WHERE host_name = 'team-host-1'")
                .get(0));
    String hostId = Long.toUnsignedString(teamHost);
    Awaitility.await()
        .atMost(10, TimeUnit.SECONDS)
        .until(() -> member.get("/api/v1/hosts/" + hostId).status() == 200);
    assertThat(outsider.get("/api/v1/hosts/" + hostId).status()).isEqualTo(404);
    assertThat(member.get("/api/v1/hosts?q=team-host-1").body()).contains("team-host-1");

    DefaultTemplates.Template down =
        HostTemplates.all().stream()
            .filter(t -> t.key().equals(HostTemplates.HOST_DOWN))
            .findFirst()
            .orElseThrow();
    ObjectNode body =
        RuleCodec.toJson(DefaultTemplates.instantiate(down, down.parts().get(0), null, null));
    body.put("for", "0s");
    UUID ruleId = server.bean(AlertRuleService.class).create(body, null).id();
    tracker.tick();
    CLOCK.jumpTo(CLOCK.instant().plusSeconds(HostAgentTracker.UP_SECONDS + 15));
    tracker.tick();
    CLOCK.jumpTo(CLOCK.instant().plusSeconds(20));
    tracker.tick();
    Awaitility.await()
        .atMost(45, TimeUnit.SECONDS)
        .pollInterval(Duration.ofMillis(500))
        .until(
            () ->
                Long.parseLong(
                        env.clickHouse(Account.READER)
                            .scalar(
                                "SELECT count() FROM argos.metric_point WHERE entity_id = "
                                    + hostId
                                    + " AND name = 'host_agent_up' AND value = 0")
                            .strip())
                    >= 2);
    AlertEngine engine = server.bean(AlertEngine.class);
    Awaitility.await()
        .atMost(60, TimeUnit.SECONDS)
        .pollInterval(Duration.ofSeconds(2))
        .until(
            () -> {
              engine.evaluateNow();
              return !column(
                      "SELECT DISTINCT incident_id::text FROM argos.incident_alerts"
                          + " WHERE rule_id = ?",
                      ruleId)
                  .isEmpty();
            });
    UUID incident =
        UUID.fromString(
            column(
                    "SELECT DISTINCT incident_id::text FROM argos.incident_alerts WHERE rule_id = ?",
                    ruleId)
                .get(0));
    assertThat(
            column(
                "SELECT team_id::text FROM argos.incident_teams WHERE incident_id = ?", incident))
        .containsExactly(team.toString());
    assertThat(
            column(
                "SELECT entity_id::text FROM argos.incident_entities WHERE incident_id = ?",
                incident))
        .contains(Long.toString(teamHost));
    assertThat(member.get("/api/v1/incidents/" + incident).status()).isEqualTo(200);
  }

  @Test
  @Order(4)
  @DisplayName(
      "T-SV-721: the team entity API takes hosts with kind=host (list, replace, not_host for a"
          + " database, invalid kind); a database list replace keeps the team's hosts")
  void teamEntityApiTakesHosts() throws Exception {
    JsonNode plain = issue(Map.of("name", "it-plain"));
    plainToken = plain.path("token").asString();
    Result r =
        otlp.export(
            plainToken,
            request(
                resource(
                    host("team-host-2"),
                    List.of(gauge("system.uptime", point(Instant.now(), Instant.now(), 1))))));
    assertThat(r.accepted()).as(r.toString()).isTrue();
    HostAgentTracker tracker = server.bean(HostAgentTracker.class);
    tracker.flush();
    Awaitility.await()
        .atMost(30, TimeUnit.SECONDS)
        .until(
            () ->
                !column(
                        "SELECT entity_id::text FROM argos.host_agents WHERE host_name = ?",
                        "team-host-2")
                    .isEmpty());
    long second =
        Long.parseLong(
            column(
                    "SELECT entity_id::text FROM argos.host_agents WHERE host_name = ?",
                    "team-host-2")
                .get(0));
    String secondId = Long.toUnsignedString(second);
    assertThat(member.get("/api/v1/hosts/" + secondId).status()).isEqualTo(404);
    String base = "/api/v1/admin/teams/" + team + "/entities";
    ApiResponse hosts = admin.get(base + "?kind=host");
    assertThat(hosts.status()).as(hosts.toString()).isEqualTo(200);
    assertThat(hosts.body()).contains(Long.toUnsignedString(teamHost)).doesNotContain(secondId);
    ApiResponse put =
        admin.put(
            base + "?kind=host",
            Map.of("entity_ids", List.of(Long.toUnsignedString(teamHost), secondId)));
    assertThat(put.status()).as(put.toString()).isEqualTo(200);
    assertThat(put.body()).contains(secondId);
    assertThat(member.get("/api/v1/hosts/" + secondId).status()).isEqualTo(200);
    assertThat(admin.get(base).body()).doesNotContain(secondId);
    assertThat(AuditLog.rows(env, "TEAM_ENTITIES_CHANGED"))
        .anyMatch(
            a -> a.after() != null && a.after().contains("host") && a.after().contains(secondId));

    long db =
        server
            .bean(EntityRegistry.class)
            .upsert(
                new EntityUpsert(
                    EntityKind.DATABASE,
                    "postgresql://trust-db:5432",
                    "trust-db",
                    "prod",
                    Map.of(),
                    "integration"));
    String dbId = Long.toUnsignedString(db);
    ApiResponse notHost = admin.put(base + "?kind=host", Map.of("entity_ids", List.of(dbId)));
    assertThat(notHost.status()).isEqualTo(400);
    assertThat(notHost.body()).contains("not_host");
    ApiResponse notDb = admin.put(base, Map.of("entity_ids", List.of(secondId)));
    assertThat(notDb.status()).isEqualTo(400);
    assertThat(notDb.body()).contains("not_database");
    assertThat(admin.get(base + "?kind=device").status()).isEqualTo(400);
    ApiResponse dbs = admin.put(base, Map.of("entity_ids", List.of(dbId)));
    assertThat(dbs.status()).as(dbs.toString()).isEqualTo(200);
    assertThat(admin.get(base + "?kind=host").body()).contains(secondId);
    assertThat(member.get("/api/v1/hosts/" + secondId).status()).isEqualTo(200);
    assertThat(member.put(base + "?kind=host", Map.of("entity_ids", List.of())).status())
        .isEqualTo(403);
  }
}
