/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.realtime;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.proto.v1.AckStatus;
import io.argos.proto.v1.ActiveState;
import io.argos.proto.v1.ActiveTransaction;
import io.argos.proto.v1.DictionaryKind;
import io.argos.proto.v1.SqlParamMode;
import io.argos.proto.v1.TransactionRecord;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.Role;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.AuditLog;
import io.argos.server.testing.fakeagent.AgentTokens;
import io.argos.server.testing.fakeagent.CallResult;
import io.argos.server.testing.fakeagent.FakeAgent;
import io.argos.server.testing.fakeagent.HelloResult;
import io.argos.server.testing.ws.WsTestClient;
import io.argos.server.testing.ws.WsTestClient.Frame;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import tools.jackson.databind.JsonNode;

/**
 * T-SV-375 and T-SEC-126 (ADR-0011 C-319, 12 §5.14.4, SEC-128) through the real server: a
 * protocol-level fake agent in {@code capture.sql-parameters: full} sends an active snapshot with
 * the step detail of C-319 (a running SQL with a seed bind value, a fetch with rows read, an
 * outgoing call with "METHOD /path"):
 *
 * <ul>
 *   <li>a: the WebSocket {@code active} push and {@code GET /apps/{appId}/active} carry the step
 *       time, target, rows, {@code http_detail} and {@code sql_count}, never the bind value (the
 *       server log is checked by the security suite, ActiveDetailSecurityTest);
 *   <li>b: {@code GET /apps/{appId}/active/{txId}} carries the normalized SQL and, for an
 *       administrator with {@code pii.view}, the values (audited {@code SENSITIVE_VIEW} type {@code
 *       active_binds}); anyone else gets none, {@code masked_by_role} and {@code
 *       step_detail_restricted}, and no audit row; a transaction outside the snapshot is 404;
 *   <li>c: the target and SQL names come from the dictionary the agent pre-sent.
 * </ul>
 */
@Tag("integration")
@Tag("req:F-U04")
@Tag("req:C-319")
@Tag("req:SEC-128")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ActiveDetailIT {

  private static final Duration WAIT = Duration.ofSeconds(15);
  private static final String SEED = "ARGOS_SEED_act" + Long.toHexString(System.nanoTime());
  private static final String SQL = "select * from orders where owner = ?";
  private static final String DB = "postgresql://db.example:5432/shop";
  private static final String HOST = "http://pay.example:80";

  private RealtimeStack stack;
  private AgentTokens.IssuedToken token;
  private FakeAgent agent;
  private ApiTestClient viewer;
  private ApiTestClient admin;
  private ApiTestClient piiAdmin;
  private WsTestClient ws;
  private int instanceId;
  private long sqlTx;
  private long fetchTx;
  private long httpTx;

  @BeforeAll
  void start() throws Exception {
    stack = RealtimeStack.start();
    String appName = "active-detail-" + Long.toHexString(System.nanoTime());
    token = stack.app(appName);
    agent =
        FakeAgent.builder(
                io.argos.server.testing.fakeagent.AgentChannels.tls(
                    "localhost", stack.server.collectorPort(), stack.env.collectorCaCertificate()))
            .ownsChannel(true)
            .token(token.token())
            .appName(appName)
            .instanceName(appName + "-1:8080")
            .clock(io.argos.server.testing.fakeagent.AgentClock.of(stack.clock::millis, 0L))
            .callDeadline(Duration.ofSeconds(30))
            .hello(b -> b.setSqlParamMode(SqlParamMode.SQL_PARAM_FULL))
            .build();
    HelloResult hello = agent.connect();
    assertThat(hello.accepted()).as(hello.toString()).isTrue();
    instanceId = agent.instanceId();
    viewer = stack.login(Role.VIEWER);
    admin = stack.login(Role.ADMIN);
    piiAdmin =
        stack.login(
            stack.users.create(
                Role.ADMIN, o -> o.mustChangePassword(false).permission(ArgosPrincipal.PII_VIEW)));
    ws = WsTestClient.open(viewer);
    ws.subscribe("a", "active", "{\"app\":" + token.appId() + "}");
    ws.expect("ack", "a", WAIT);

    long now = agent.clock().nowMs();
    long dbId = agent.records().id(DictionaryKind.DB_TARGET, DB);
    long hostId = agent.records().id(DictionaryKind.HOST, HOST);
    long sqlId = agent.records().id(DictionaryKind.SQL_TEXT, SQL);
    TransactionRecord q = agent.records().http("GET /api/orders", now - 9_000, 0).build();
    TransactionRecord f = agent.records().http("GET /api/items", now - 8_000, 0).build();
    TransactionRecord h = agent.records().http("POST /api/pay", now - 7_000, 0).build();
    sqlTx = q.getTxId();
    fetchTx = f.getTxId();
    httpTx = h.getTxId();
    List<ActiveTransaction> items =
        List.of(
            agent
                .records()
                .active(q, ActiveState.IN_SQL, now)
                .setStateNameId(sqlId)
                .setStepElapsedMs(4_200)
                .setStepTargetId(dbId)
                .setStepDetail("1='" + SEED + "', 2=42")
                .setSqlCount(27)
                .build(),
            agent
                .records()
                .active(f, ActiveState.IN_FETCH, now)
                .setStateNameId(sqlId)
                .setStepElapsedMs(2_000)
                .setStepTargetId(dbId)
                .setStepRows(12_345)
                .setStepDetail("1='" + SEED + "'")
                .setSqlCount(3)
                .build(),
            agent
                .records()
                .active(h, ActiveState.IN_HTTP, now)
                .setStateNameId(hostId)
                .setStepElapsedMs(1_500)
                .setStepTargetId(hostId)
                .setStepDetail("POST /v1/pay")
                .build());
    agent.sendNewDictionaryEntries();
    CallResult r = agent.sendActive(agent.batches().active(items, items.size()));
    assertThat(r.ackStatus()).as(r.toString()).isEqualTo(AckStatus.ACK_OK);
  }

  @AfterAll
  void stop() throws Exception {
    try {
      if (ws != null) {
        ws.close();
      }
      if (agent != null) {
        agent.close();
      }
    } finally {
      if (stack != null) {
        stack.close();
      }
    }
  }

  private JsonNode item(JsonNode items, long txId) {
    for (JsonNode n : items) {
      if (n.path("tx_id").asString().equals(Long.toUnsignedString(txId))) {
        return n;
      }
    }
    throw new AssertionError("no item " + txId + " in " + items);
  }

  @Test
  @Order(1)
  @DisplayName(
      "T-SV-375a T-SV-375c T-SEC-126a the active push and the list carry step time, target, rows,"
          + " http_detail and sql_count, never the bind value")
  void listAndPushWithoutBinds() {
    Frame push =
        ws.await(
                fr -> fr.op().equals("push") && fr.json().path("data").path("items").size() >= 3,
                WAIT)
            .orElseThrow(() -> new AssertionError("no active push with the three items"));
    ApiResponse list = viewer.get("/api/v1/apps/" + token.appId() + "/active?kind=ALL");
    assertThat(list.status()).as(list.toString()).isEqualTo(200);
    for (JsonNode items :
        List.of(push.json().path("data").path("items"), list.json().path("data").path("items"))) {
      JsonNode sql = item(items, sqlTx);
      assertThat(sql.path("state").asString()).isEqualTo("SQL");
      assertThat(sql.path("step_elapsed_ms").asLong()).isEqualTo(4_200);
      assertThat(sql.path("step_target").asString()).isEqualTo(DB);
      assertThat(sql.path("sql_count").asLong()).isEqualTo(27);
      assertThat(sql.has("binds")).isFalse();
      JsonNode fetch = item(items, fetchTx);
      assertThat(fetch.path("state").asString()).isEqualTo("FETCH");
      assertThat(fetch.path("step_rows").asLong()).isEqualTo(12_345);
      assertThat(fetch.path("state_detail").asString()).as("T-SV-375c the SQL text").isEqualTo(SQL);
      JsonNode call = item(items, httpTx);
      assertThat(call.path("http_detail").asString()).isEqualTo("POST /v1/pay");
      assertThat(call.path("step_target").asString()).isEqualTo(HOST);
    }
    assertThat(push.json().toString()).doesNotContain(SEED);
    assertThat(list.body()).doesNotContain(SEED);
    ApiResponse fetchState =
        viewer.get("/api/v1/apps/" + token.appId() + "/active?kind=ALL&state=FETCH");
    assertThat(fetchState.status()).isEqualTo(200);
    assertThat(fetchState.json().path("data").path("items").size()).isEqualTo(1);
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SV-375b T-SEC-126b T-SEC-126c the single transaction: SQL text; full binds only for an admin with"
          + " pii.view (SENSITIVE_VIEW active_binds), restricted for everyone else; 404 outside")
  void singleTransaction() throws Exception {
    String path =
        "/api/v1/apps/"
            + token.appId()
            + "/active/"
            + Long.toUnsignedString(sqlTx)
            + "?instance="
            + instanceId;
    int auditBefore = AuditLog.rows(stack.env, "SENSITIVE_VIEW").size();
    for (ApiTestClient client : List.of(viewer, admin)) {
      ApiResponse r = client.get(path);
      assertThat(r.status()).as(r.toString()).isEqualTo(200);
      JsonNode d = r.json().path("data");
      assertThat(d.path("sql_text").asString()).isEqualTo(SQL);
      assertThat(d.path("params_mode").asString()).isEqualTo("masked_by_role");
      assertThat(d.path("step_detail_restricted").asBoolean()).isTrue();
      assertThat(d.path("binds").isNull() || d.path("binds").isMissingNode()).isTrue();
      assertThat(r.body()).doesNotContain(SEED);
    }
    assertThat(AuditLog.rows(stack.env, "SENSITIVE_VIEW")).hasSize(auditBefore);

    ApiResponse full = piiAdmin.get(path);
    assertThat(full.status()).as(full.toString()).isEqualTo(200);
    JsonNode d = full.json().path("data");
    assertThat(d.path("params_mode").asString()).isEqualTo("full");
    assertThat(d.path("step_detail_restricted").asBoolean()).isFalse();
    assertThat(d.path("binds").size()).isEqualTo(2);
    assertThat(d.path("binds").get(0).asString()).isEqualTo("1='" + SEED + "'");
    List<AuditLog.Row> rows = AuditLog.rows(stack.env, "SENSITIVE_VIEW");
    assertThat(rows).hasSize(auditBefore + 1);
    AuditLog.Row row = rows.get(rows.size() - 1);
    assertThat(row.after()).contains("active_binds").contains(Long.toUnsignedString(sqlTx));
    assertThat(row.after()).doesNotContain(SEED);

    ApiResponse call =
        viewer.get(
            "/api/v1/apps/"
                + token.appId()
                + "/active/"
                + Long.toUnsignedString(httpTx)
                + "?instance="
                + instanceId);
    assertThat(call.status()).isEqualTo(200);
    assertThat(call.json().path("data").path("http_detail").asString()).isEqualTo("POST /v1/pay");
    assertThat(call.json().path("data").path("step_detail_restricted").asBoolean()).isFalse();

    ApiResponse gone =
        viewer.get("/api/v1/apps/" + token.appId() + "/active/12345?instance=" + instanceId);
    assertThat(gone.status()).isEqualTo(404);
    ApiResponse other =
        viewer.get(
            "/api/v1/apps/"
                + token.appId()
                + "/active/"
                + Long.toUnsignedString(sqlTx)
                + "?instance=999999");
    assertThat(other.status()).isEqualTo(404);
  }
}
