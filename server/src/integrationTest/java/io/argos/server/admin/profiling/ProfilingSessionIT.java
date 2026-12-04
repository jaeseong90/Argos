/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.admin.profiling;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.proto.v1.AgentEvent;
import io.argos.proto.v1.AgentEventType;
import io.argos.proto.v1.ConfigApplyResult;
import io.argos.proto.v1.ConfigPush;
import io.argos.proto.v1.RejectCode;
import io.argos.proto.v1.RejectedKey;
import io.argos.proto.v1.ServerMessage;
import io.argos.server.auth.Role;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.MutableClock;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.fakeagent.AgentChannels;
import io.argos.server.testing.fakeagent.AgentTokens;
import io.argos.server.testing.fakeagent.FakeAgent;
import io.argos.server.testing.fakeagent.HelloResult;
import io.argos.storage.clickhouse.Account;
import io.grpc.ManagedChannel;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Dynamic method profiling sessions on a real server, PostgreSQL (V020), ClickHouse and the gRPC
 * listener with protocol-level fake agents (F-A18, ADR-0010 C-279 (6); T-SV-065d to T-SV-065h): the
 * start travels as a {@code ConfigPush} whose change id is the session id, the agent's answer makes
 * the session active or failed, an early stop and the TTL end are recorded (the TTL by the server's
 * clock and by the agent's {@code PROFILING_ENDED}), refusals happen before anything is pushed, and
 * the summary groups the METHOD steps of the session window per method.
 */
@Tag("integration")
@Tag("req:F-A18")
@Tag("req:SEC-25")
class ProfilingSessionIT {

  private static final Duration WAIT = Duration.ofSeconds(20);
  private static final String METHODS = "instrumentation.profiling.methods";
  private static final String TTL = "instrumentation.profiling.ttl-seconds";

  private static final MutableClock CLOCK = new MutableClock();
  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ManagedChannel channel;
  private static ApiTestClient admin;
  private static ApiTestClient operator;
  private static String appName;
  private static int appId;
  private static AgentTokens.IssuedToken token;
  private static final List<FakeAgent> AGENTS = new ArrayList<>();

  @BeforeAll
  static void start() throws Exception {
    env = ServerTestEnvironment.start();
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    server = ArgosTestServer.start(env, p, CLOCK.installer());
    channel = AgentChannels.tls("localhost", server.collectorPort(), env.collectorCaCertificate());
    admin = login(Role.ADMIN);
    operator = login(Role.OPERATOR);
    appName = "prof-it-" + Long.toHexString(System.nanoTime());
    try (Connection c = env.connect(PgAccount.APP)) {
      appId = AgentTokens.ensureApp(c, appName, "prod");
      token = AgentTokens.issue(c, appId);
    }
  }

  @AfterAll
  static void stop() {
    AGENTS.forEach(FakeAgent::close);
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

  private static ApiTestClient login(Role role) {
    TestUsers.TestUser user = new TestUsers(env).create(role, o -> o.mustChangePassword(false));
    ApiTestClient client = server.client();
    ApiResponse r = client.login(user.username(), user.password());
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    return client;
  }

  /** A fake agent that allows the profiling keys (or not) and records every push. */
  private static FakeAgent agent(
      String suffix, boolean allow, List<ConfigPush> pushes, boolean apply) {
    FakeAgent a =
        FakeAgent.builder(channel)
            .token(token.token())
            .appName(appName)
            .instanceName(appName + "-" + suffix + ":8080")
            .hello(
                h -> {
                  h.clearRemoteConfigAllow().addRemoteConfigAllow("sampling.**");
                  if (allow) {
                    h.addRemoteConfigAllow("instrumentation.profiling.*");
                  }
                  return h;
                })
            .onConfigPush(
                push -> {
                  pushes.add(push);
                  ConfigApplyResult.Builder r =
                      ConfigApplyResult.newBuilder().setChangeId(push.getChangeId());
                  if (apply) {
                    r.addAllAppliedKeys(push.getValuesMap().keySet()).setRetransformedClasses(3);
                  } else {
                    for (String key : push.getValuesMap().keySet()) {
                      r.addRejected(
                          RejectedKey.newBuilder()
                              .setKey(key)
                              .setCode(RejectCode.LIMIT_EXCEEDED)
                              .setMessage("retransform_limit: test"));
                    }
                  }
                  return r.build();
                })
            .build();
    AGENTS.add(a);
    HelloResult hello = a.connect();
    assertThat(hello.accepted()).as(hello.toString()).isTrue();
    return a;
  }

  private static UUID startSession(int instanceId, String body) {
    ApiResponse r = admin.post("/api/v1/instances/" + instanceId + "/profiling-sessions", body);
    assertThat(r.status()).as(r.toString()).isEqualTo(202);
    return UUID.fromString(r.json().path("data").path("session_id").asString());
  }

  private static JsonNode awaitStatus(UUID id, String status) {
    JsonNode[] last = new JsonNode[1];
    Awaitility.await()
        .atMost(WAIT.toMillis(), TimeUnit.MILLISECONDS)
        .pollInterval(200, TimeUnit.MILLISECONDS)
        .untilAsserted(
            () -> {
              ApiResponse r = operator.get("/api/v1/profiling-sessions/" + id);
              assertThat(r.status()).as(r.toString()).isEqualTo(200);
              last[0] = r.json().path("data");
              assertThat(last[0].path("status").asString()).isEqualTo(status);
            });
    return last[0];
  }

  private static long auditRows(UUID sessionId) throws Exception {
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement st =
            c.prepareStatement(
                "SELECT count(*) FROM argos.audit_logs WHERE action = 'CUSTOM_METHOD_CHANGED' AND"
                    + " target_id = ?")) {
      st.setString(1, sessionId.toString());
      try (ResultSet rs = st.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  @Test
  @DisplayName(
      "T-SV-065d a start is pushed as a ConfigPush (change id = session id, both keys, TTL in"
          + " seconds) and becomes active with its end; an early stop becomes stopped; both are"
          + " audited CUSTOM_METHOD_CHANGED")
  void startAndStop() throws Exception {
    List<ConfigPush> pushes = new CopyOnWriteArrayList<>();
    FakeAgent agent = agent("start", true, pushes, true);
    UUID id =
        startSession(
            agent.instanceId(),
            "{\"methods\":[\"com.example.shop.OrderService#place*\",\"com.example.shop.Repo#find\"],"
                + "\"ttl_minutes\":5}");
    Optional<ServerMessage> received = agent.awaitServerMessage(ServerMessage::hasConfigPush, WAIT);
    assertThat(received).isPresent();
    ConfigPush push = received.get().getConfigPush();
    assertThat(push.getChangeId()).isEqualTo(id.toString());
    assertThat(push.getValuesMap())
        .containsEntry(
            METHODS, "[\"com.example.shop.OrderService#place*\", \"com.example.shop.Repo#find\"]")
        .containsEntry(TTL, "300");

    JsonNode active = awaitStatus(id, "active");
    assertThat(active.path("retransformed_classes").asInt()).isEqualTo(3);
    Instant started = Instant.parse(active.path("started_at").asString());
    assertThat(Instant.parse(active.path("ends_at").asString()))
        .isEqualTo(started.plusSeconds(300));
    assertThat(active.path("remaining_s").asLong()).isBetween(1L, 300L);

    ApiResponse list =
        operator.get("/api/v1/instances/" + agent.instanceId() + "/profiling-sessions");
    assertThat(list.status()).isEqualTo(200);
    assertThat(list.json().path("data").get(0).path("session_id").asString())
        .isEqualTo(id.toString());

    ApiResponse stop = admin.post("/api/v1/profiling-sessions/" + id + "/stop", "{}");
    assertThat(stop.status()).as(stop.toString()).isEqualTo(200);
    JsonNode stopped = awaitStatus(id, "stopped");
    assertThat(stopped.path("end_reason").asString()).isEqualTo("stopped");
    assertThat(pushes).hasSize(2);
    assertThat(pushes.get(1).getValuesMap()).containsExactly(Map.entry(METHODS, "[]"));
    assertThat(pushes.get(1).getChangeId()).isNotEqualTo(id.toString());
    assertThat(auditRows(id)).isEqualTo(2);
  }

  @Test
  @DisplayName(
      "T-SV-065e refusals before anything is pushed: operator 403, a forbidden prefix or a suffix"
          + " 400, more than 50 methods 400, ttl 31 minutes 400, an agent whose allow list does not"
          + " name instrumentation.profiling.* 409 profiling_not_allowed, a second session 409"
          + " profiling_running; an agent refusal makes the session failed with its reject code")
  void refusals() {
    List<ConfigPush> pushes = new CopyOnWriteArrayList<>();
    FakeAgent allowed = agent("refuse", true, pushes, false);
    String path = "/api/v1/instances/" + allowed.instanceId() + "/profiling-sessions";
    assertThat(operator.post(path, "{\"methods\":[\"com.example.A#a\"]}").status()).isEqualTo(403);
    ApiResponse forbidden = admin.post(path, "{\"methods\":[\"java.lang.String#length\"]}");
    assertThat(forbidden.status()).isEqualTo(400);
    assertThat(forbidden.body()).contains("forbidden_pattern");
    assertThat(admin.post(path, "{\"methods\":[\"com.example.A#a|true\"]}").status())
        .isEqualTo(400);
    StringBuilder many = new StringBuilder("{\"methods\":[");
    for (int i = 0; i < 51; i++) {
      many.append(i == 0 ? "" : ",").append("\"com.example.C").append(i).append("#m\"");
    }
    assertThat(admin.post(path, many.append("]}").toString()).status()).isIn(400, 422);
    assertThat(admin.post(path, "{\"methods\":[\"com.example.A#a\"],\"ttl_minutes\":31}").status())
        .isEqualTo(400);
    assertThat(pushes).isEmpty();

    FakeAgent notAllowed = agent("no-allow", false, new CopyOnWriteArrayList<>(), true);
    ApiResponse r =
        admin.post(
            "/api/v1/instances/" + notAllowed.instanceId() + "/profiling-sessions",
            "{\"methods\":[\"com.example.A#a\"]}");
    assertThat(r.status()).isEqualTo(409);
    assertThat(r.body()).contains("profiling_not_allowed");

    UUID id = startSession(allowed.instanceId(), "{\"methods\":[\"com.example.A#a\"]}");
    JsonNode failed = awaitStatus(id, "failed");
    assertThat(failed.path("reject_code").asString()).isEqualTo("limit_exceeded");
    assertThat(failed.path("end_reason").asString()).isEqualTo("rejected");
  }

  @Test
  @DisplayName(
      "T-SV-065f the TTL ends on the server's clock (expired at ends_at, a later PROFILING_ENDED"
          + " still recorded as agent_reverted_at); an agent's PROFILING_ENDED ends a running"
          + " session at once; a second session while one runs is 409 profiling_running")
  void ttlEnd() {
    FakeAgent agent = agent("ttl", true, new CopyOnWriteArrayList<>(), true);
    String path = "/api/v1/instances/" + agent.instanceId() + "/profiling-sessions";
    UUID id =
        startSession(agent.instanceId(), "{\"methods\":[\"com.example.A#a\"],\"ttl_minutes\":1}");
    JsonNode active = awaitStatus(id, "active");
    Instant endsAt = Instant.parse(active.path("ends_at").asString());
    ApiResponse running = admin.post(path, "{\"methods\":[\"com.example.B#b\"]}");
    assertThat(running.status()).isEqualTo(409);
    assertThat(running.body()).contains("profiling_running");

    // The server's clock: expired at its end, no agent report yet.
    CLOCK.advance(Duration.ofSeconds(61));
    JsonNode expired = awaitStatus(id, "expired");
    assertThat(expired.path("end_reason").asString()).isEqualTo("ttl");
    assertThat(Instant.parse(expired.path("ended_at").asString())).isEqualTo(endsAt);
    assertThat(expired.path("agent_reverted_at").isNull()).isTrue();
    agent.sendEvent(ended(id));
    awaitReverted(id);

    // The agent's report ends a running session at once.
    UUID next = startSession(agent.instanceId(), "{\"methods\":[\"com.example.B#b\"]}");
    JsonNode nextActive = awaitStatus(next, "active");
    agent.sendEvent(ended(next));
    JsonNode nextExpired = awaitStatus(next, "expired");
    assertThat(Instant.parse(nextExpired.path("ended_at").asString()))
        .isBeforeOrEqualTo(Instant.parse(nextActive.path("ends_at").asString()));
    awaitReverted(next);
  }

  private static AgentEvent ended(UUID id) {
    return AgentEvent.newBuilder()
        .setType(AgentEventType.PROFILING_ENDED)
        .setModule("profiling")
        .setDetail(id + " ttl")
        .setAtMs(System.currentTimeMillis())
        .build();
  }

  private static void awaitReverted(UUID id) {
    Awaitility.await()
        .atMost(WAIT.toMillis(), TimeUnit.MILLISECONDS)
        .pollInterval(200, TimeUnit.MILLISECONDS)
        .untilAsserted(
            () ->
                assertThat(
                        operator
                            .get("/api/v1/profiling-sessions/" + id)
                            .json()
                            .path("data")
                            .path("agent_reverted_at")
                            .isNull())
                    .isFalse());
  }

  @Test
  @DisplayName(
      "T-SV-065g the summary groups the METHOD steps of the instance's profiled transactions in"
          + " the session window per method (calls, total, average, maximum, example transaction),"
          + " other instances and steps outside the window left out")
  void summary() throws Exception {
    FakeAgent agent = agent("sum", true, new CopyOnWriteArrayList<>(), true);
    UUID id = startSession(agent.instanceId(), "{\"methods\":[\"com.example.Svc#*\"]}");
    JsonNode active = awaitStatus(id, "active");
    Instant started = Instant.parse(active.path("started_at").asString());
    long place = 0x7000_0000_0000_0001L;
    long find = 0x7000_0000_0000_0002L;
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps =
            c.prepareStatement(
                "INSERT INTO argos.dictionary (app_id, kind, hash64, text) VALUES (?,"
                    + " 'method'::argos.dict_kind, ?, ?) ON CONFLICT DO NOTHING")) {
      ps.setInt(1, appId);
      ps.setLong(2, place);
      ps.setString(3, "com.example.Svc#place");
      ps.executeUpdate();
      ps.setLong(2, find);
      ps.setString(3, "com.example.Svc#find");
      ps.executeUpdate();
    }
    Instant in = started.plusSeconds(1);
    String rows =
        String.join(
            "\n",
            step(agent.instanceId(), 101, in, 1, place, 40, 1),
            step(agent.instanceId(), 101, in, 2, find, 10, 1),
            step(agent.instanceId(), 102, in.plusSeconds(1), 1, place, 90, 1),
            step(agent.instanceId(), 103, in.plusSeconds(2), 1, find, 30, 3),
            // another instance and a step before the window
            step(agent.instanceId() + 100_000, 104, in, 1, place, 999, 1),
            step(agent.instanceId(), 105, started.minusSeconds(60), 1, place, 999, 1));
    env.clickHouse(Account.MIGRATOR)
        .insert(
            "INSERT INTO argos.profile_step (app_id, env, instance_id, tx_id, ts, kind, seq,"
                + " parent_seq, type, start_offset_ms, elapsed_ms, exec_ms, fetch_ms, name_id,"
                + " target_id, rows, status, error, repeat_count, batch_size, detail, detail_enc,"
                + " stack) FORMAT TSV",
            rows,
            Map.of());
    CLOCK.advance(Duration.ofSeconds(10));
    ApiResponse r = operator.get("/api/v1/profiling-sessions/" + id + "/summary");
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    JsonNode methods = r.json().path("data").path("methods");
    assertThat(methods).hasSize(2);
    JsonNode first = methods.get(0);
    assertThat(first.path("method").asString()).isEqualTo("com.example.Svc#place");
    assertThat(first.path("calls").asLong()).isEqualTo(2);
    assertThat(first.path("total_ms").asLong()).isEqualTo(130);
    assertThat(first.path("avg_ms").asDouble()).isEqualTo(65.0);
    assertThat(first.path("max_ms").asLong()).isEqualTo(90);
    assertThat(first.path("transactions").asLong()).isEqualTo(2);
    assertThat(first.path("example_tx_id").asString()).isEqualTo("102");
    JsonNode second = methods.get(1);
    assertThat(second.path("method").asString()).isEqualTo("com.example.Svc#find");
    assertThat(second.path("calls").asLong()).isEqualTo(4);
    assertThat(second.path("total_ms").asLong()).isEqualTo(40);
    assertThat(second.path("max_ms").asLong()).isEqualTo(10);
  }

  private static final DateTimeFormatter TS =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(java.time.ZoneOffset.UTC);

  private static String step(
      int instanceId, long txId, Instant ts, int seq, long nameId, int elapsed, int repeat) {
    return String.join(
        "\t",
        Integer.toString(appId),
        "prod",
        Integer.toString(instanceId),
        Long.toString(txId),
        TS.format(ts.truncatedTo(ChronoUnit.MILLIS)),
        "HTTP",
        Integer.toString(seq),
        "0",
        "METHOD",
        "0",
        Integer.toString(elapsed),
        "0",
        "0",
        Long.toUnsignedString(nameId),
        "0",
        "0",
        "0",
        "0",
        Integer.toString(repeat),
        "0",
        "",
        "",
        "[]");
  }
}
