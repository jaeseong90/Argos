/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.security.active;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.proto.v1.AckStatus;
import io.argos.proto.v1.ActiveState;
import io.argos.proto.v1.ActiveTransaction;
import io.argos.proto.v1.DictionaryKind;
import io.argos.proto.v1.SqlParamMode;
import io.argos.proto.v1.TransactionRecord;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.Role;
import io.argos.server.security.SecuritySuiteAccess;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.alert.TestMasterKey;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.AuditLog;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.fakeagent.AgentChannels;
import io.argos.server.testing.fakeagent.AgentTokens;
import io.argos.server.testing.fakeagent.CallResult;
import io.argos.server.testing.fakeagent.CommandReplies;
import io.argos.server.testing.fakeagent.FakeAgent;
import io.argos.server.testing.fakeagent.HelloResult;
import io.argos.server.testing.ws.WsTestClient;
import io.grpc.ManagedChannel;
import java.nio.charset.StandardCharsets;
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
import java.util.function.Consumer;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * SEC-128 for the active detail (ADR-0011 C-319, 16 §8.9) on a real server with real login
 * sessions, PostgreSQL and a fake agent in {@code capture.sql-parameters: full} over TLS gRPC:
 *
 * <ul>
 *   <li>T-SEC-126a: a seed bind value in the agent's snapshot is in no WebSocket {@code active}
 *       push, no {@code GET /apps/{appId}/active} body and no server log line;
 *   <li>T-SEC-126b: {@code GET /apps/{appId}/active/{txId}} by role: viewer, operator and
 *       administrator without {@code pii.view} get no value and {@code step_detail_restricted}; an
 *       administrator with {@code pii.view} gets the values;
 *   <li>T-SEC-126c: that view is audited {@code SENSITIVE_VIEW} type {@code active_binds}, the
 *       restricted ones are not;
 *   <li>T-SEC-127a: a viewer may not request {@code active_profile} (403, nothing delivered);
 *   <li>T-SEC-127b: the stored result in {@code command_results} holds no plaintext;
 *   <li>T-SEC-127c: reading it is audited {@code COMMAND_RESULT_VIEWED}; its full bind values go
 *       masked by role to the operator who asked, and to an administrator with {@code pii.view}
 *       with a {@code SENSITIVE_VIEW} row.
 * </ul>
 */
@Tag("req:SEC-128")
@Tag("req:C-319")
class ActiveDetailSecurityTest {

  private static final String SEED = "ARGOS_SEED_actsec" + Long.toHexString(System.nanoTime());
  private static final Duration WAIT = Duration.ofSeconds(15);

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ManagedChannel channel;
  private static AgentTokens.IssuedToken token;
  private static FakeAgent agent;
  private static long txId;
  private static final String[] PROFILE = new String[1];
  private static final List<FakeAgent> AGENTS = new ArrayList<>();

  @BeforeAll
  static void start() throws Exception {
    env = SecuritySuiteAccess.environment();
    Path dir = Files.createTempDirectory("argos-active-security");
    TestMasterKey key = TestMasterKey.create(dir);
    Map<String, Object> p = new LinkedHashMap<>();
    p.put(key.property(), key.file().toString());
    p.put("argos.ratelimit.login-per-ip-per-minute", "100000");
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    server = ArgosTestServer.start(env, p);
    channel = AgentChannels.tls("localhost", server.collectorPort(), env.collectorCaCertificate());
    String appName = "active-sec-" + Long.toHexString(System.nanoTime());
    try (Connection c = env.connect(PgAccount.APP)) {
      token = AgentTokens.issue(c, AgentTokens.ensureApp(c, appName, "prod"));
    }
    agent =
        FakeAgent.builder(channel)
            .token(token.token())
            .appName(appName)
            .instanceName(appName + "-1:8080")
            .hello(b -> b.setSqlParamMode(SqlParamMode.SQL_PARAM_FULL))
            .onCommand(c -> CommandReplies.json(c, PROFILE[0], false, 2))
            .build();
    AGENTS.add(agent);
    HelloResult hello = agent.connect();
    assertThat(hello.accepted()).as(hello.toString()).isTrue();

    long now = agent.clock().nowMs();
    long sqlId = agent.records().id(DictionaryKind.SQL_TEXT, "select * from users where email = ?");
    TransactionRecord tx = agent.records().http("GET /api/users", now - 9_000, 0).build();
    txId = tx.getTxId();
    ActiveTransaction item =
        agent
            .records()
            .active(tx, ActiveState.IN_SQL, now)
            .setStateNameId(sqlId)
            .setStepElapsedMs(5_000)
            .setStepDetail("1='" + SEED + "'")
            .setSqlCount(1)
            .build();
    agent.sendNewDictionaryEntries();
    CallResult r = agent.sendActive(agent.batches().active(List.of(item), 1));
    assertThat(r.ackStatus()).as(r.toString()).isEqualTo(AckStatus.ACK_OK);
    PROFILE[0] =
        "{\"tx_id\":\""
            + Long.toUnsignedString(txId)
            + "\",\"captured_at_ms\":"
            + now
            + ",\"elapsed_ms\":9000,\"approximate\":true,\"total_steps\":1,\"summarized\":false,"
            + "\"truncated\":false,\"steps\":[{\"seq\":1,\"parent_seq\":0,\"type\":\"SQL\","
            + "\"start_offset_us\":0,\"elapsed_us\":5000000,\"fetch_us\":0,\"running\":true,"
            + "\"name_id\":\""
            + Long.toUnsignedString(sqlId)
            + "\",\"target_id\":\"0\",\"rows\":0,\"status\":0,\"failure\":0,\"error\":false,"
            + "\"detail\":\"1='"
            + SEED
            + "'\",\"batch_size\":0,\"repeat_count\":1}]}";
  }

  @AfterAll
  static void stop() throws Exception {
    AGENTS.forEach(FakeAgent::close);
    if (channel != null) {
      channel.shutdownNow();
    }
    if (server != null) {
      server.close();
    }
    String log = Files.readString(SecuritySuiteAccess.logFile(), StandardCharsets.UTF_8);
    assertThat(log).as("T-SEC-126a server log").doesNotContain(SEED);
  }

  private static ApiTestClient login(Role role, Consumer<TestUsers.Options> options) {
    TestUsers.TestUser user =
        new TestUsers(env).create(role, o -> options.accept(o.mustChangePassword(false)));
    ApiTestClient client = server.client();
    ApiResponse r = client.login(user.username(), user.password());
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    return client;
  }

  private static ApiTestClient login(Role role) {
    return login(role, o -> {});
  }

  private static long sensitive(String type) {
    return AuditLog.rows(env, "SENSITIVE_VIEW").stream()
        .filter(row -> row.after() != null && row.after().contains("\"" + type + "\""))
        .count();
  }

  @Test
  @DisplayName(
      "T-SEC-126a T-SEC-126b T-SEC-126c bind values: none in the push or the list; the single view by role, values"
          + " only for an admin with pii.view and audited SENSITIVE_VIEW active_binds")
  void activeBinds() throws Exception {
    ApiTestClient viewer = login(Role.VIEWER);
    try (WsTestClient ws = WsTestClient.open(viewer)) {
      ws.subscribe("a", "active", "{\"app\":" + token.appId() + "}");
      ws.expect("ack", "a", WAIT);
      var push =
          ws.await(
                  fr -> fr.op().equals("push") && fr.json().path("data").path("items").size() > 0,
                  WAIT)
              .orElseThrow(() -> new AssertionError("no active push"));
      assertThat(push.json().toString()).doesNotContain(SEED);
    }
    ApiResponse list = viewer.get("/api/v1/apps/" + token.appId() + "/active?kind=ALL");
    assertThat(list.status()).isEqualTo(200);
    assertThat(list.body()).doesNotContain(SEED);

    String path =
        "/api/v1/apps/"
            + token.appId()
            + "/active/"
            + Long.toUnsignedString(txId)
            + "?instance="
            + agent.instanceId();
    long before = sensitive("active_binds");
    for (ApiTestClient client : List.of(viewer, login(Role.OPERATOR), login(Role.ADMIN))) {
      ApiResponse r = client.get(path);
      assertThat(r.status()).as(r.toString()).isEqualTo(200);
      assertThat(r.body()).doesNotContain(SEED);
      JsonNode d = r.json().path("data");
      assertThat(d.path("step_detail_restricted").asBoolean()).isTrue();
      assertThat(d.path("params_mode").asString()).isEqualTo("masked_by_role");
    }
    assertThat(sensitive("active_binds")).isEqualTo(before);
    ApiResponse full = login(Role.ADMIN, o -> o.permission(ArgosPrincipal.PII_VIEW)).get(path);
    assertThat(full.status()).isEqualTo(200);
    assertThat(full.body()).contains(SEED);
    assertThat(full.json().path("data").path("step_detail_restricted").asBoolean()).isFalse();
    Awaitility.await()
        .atMost(WAIT.toMillis(), TimeUnit.MILLISECONDS)
        .untilAsserted(() -> assertThat(sensitive("active_binds")).isEqualTo(before + 1));
  }

  @Test
  @DisplayName(
      "T-SEC-127a T-SEC-127b T-SEC-127c partial profile: viewer 403, stored without plaintext, reads audited and"
          + " full bind values masked by role except for an admin with pii.view")
  void activeProfile() throws Exception {
    String body =
        "{\"type\":\"active_profile\",\"args\":{\"tx_id\":\""
            + Long.toUnsignedString(txId)
            + "\"}}";
    ApiTestClient viewer = login(Role.VIEWER);
    ApiResponse refused =
        viewer.post("/api/v1/instances/" + agent.instanceId() + "/commands", body);
    assertThat(refused.status()).as(refused.toString()).isEqualTo(403);

    ApiTestClient operator = login(Role.OPERATOR);
    ApiResponse queued =
        operator.post("/api/v1/instances/" + agent.instanceId() + "/commands", body);
    assertThat(queued.status()).as(queued.toString()).isEqualTo(202);
    UUID id = UUID.fromString(queued.json().path("data").path("command_id").asString());
    Awaitility.await()
        .atMost(WAIT.toMillis(), TimeUnit.MILLISECONDS)
        .pollInterval(100, TimeUnit.MILLISECONDS)
        .untilAsserted(
            () ->
                assertThat(
                        operator
                            .get("/api/v1/commands/" + id)
                            .json()
                            .path("data")
                            .path("status")
                            .asString())
                    .isEqualTo("done"));

    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement st =
            c.prepareStatement("SELECT body_enc FROM argos.command_results WHERE command_id = ?")) {
      st.setObject(1, id);
      try (ResultSet rs = st.executeQuery()) {
        assertThat(rs.next()).isTrue();
        assertThat(new String(rs.getBytes(1), StandardCharsets.ISO_8859_1))
            .doesNotContain(SEED)
            .doesNotContain("approximate");
      }
    }

    long viewedBefore =
        AuditLog.rows(env, "COMMAND_RESULT_VIEWED").stream()
            .filter(row -> id.toString().equals(row.targetId()))
            .count();
    ApiResponse masked = operator.get("/api/v1/commands/" + id + "/result");
    assertThat(masked.status()).as(masked.toString()).isEqualTo(200);
    assertThat(masked.body()).doesNotContain(SEED);
    assertThat(masked.json().path("data").path("active_profile").path("params_mode").asString())
        .isEqualTo("masked_by_role");
    long before = sensitive("active_binds");
    ApiResponse shown =
        login(Role.ADMIN, o -> o.permission(ArgosPrincipal.PII_VIEW))
            .get("/api/v1/commands/" + id + "/result");
    assertThat(shown.status()).isEqualTo(200);
    assertThat(shown.body()).contains(SEED);
    Awaitility.await()
        .atMost(WAIT.toMillis(), TimeUnit.MILLISECONDS)
        .untilAsserted(
            () -> {
              assertThat(
                      AuditLog.rows(env, "COMMAND_RESULT_VIEWED").stream()
                          .filter(row -> id.toString().equals(row.targetId()))
                          .count())
                  .isEqualTo(viewedBefore + 2);
              assertThat(sensitive("active_binds")).isEqualTo(before + 1);
            });
  }
}
