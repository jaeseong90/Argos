/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.logs;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.ByteString;
import io.argos.proto.v1.AckStatus;
import io.argos.proto.v1.KeyValue;
import io.argos.proto.v1.LogLevel;
import io.argos.proto.v1.LogRecord;
import io.argos.server.auth.Role;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.fakeagent.AgentChannels;
import io.argos.server.testing.fakeagent.AgentClock;
import io.argos.server.testing.fakeagent.AgentTokens;
import io.argos.server.testing.fakeagent.CallResult;
import io.argos.server.testing.fakeagent.FakeAgent;
import io.argos.server.testing.fakeagent.HelloResult;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import tools.jackson.databind.JsonNode;

/**
 * T-SV-063g (ADR-0010 C-280 (6), (7), (10)): the log pipeline on the real server (real PostgreSQL
 * and ClickHouse, TLS gRPC). A fake agent sends a {@code LogBatch} whose texts are not masked (the
 * fake agent skips the agent's masking); the log component stores them in {@code logs} masked by
 * the server, and the log API answers with the values sent: the search (every line, by level, by
 * whole word, anywhere case-insensitive, by logger prefix, by transaction), the level histogram,
 * the logger list and the lines of a trace. An application that does not exist is 404.
 */
@Tag("integration")
@Tag("req:F-S13")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LogsIngestIT {

  private static final Duration WAIT = Duration.ofSeconds(30);
  private static final long TX = 0x1234_5678_9abc_def0L;
  private static final byte[] TRACE = HexFormat.of().parseHex("0af7651916cd43dd8448eb211c80319c");

  private ServerTestEnvironment env;
  private ArgosTestServer server;
  private FakeAgent agent;
  private ApiTestClient viewer;
  private long appId;
  private Instant from;
  private Instant to;

  @BeforeAll
  void start() throws Exception {
    env = ServerTestEnvironment.start();
    server = ArgosTestServer.start(env);
    String app = "logs-it-" + Long.toHexString(System.nanoTime());
    AgentTokens.IssuedToken token;
    try (Connection c = env.connect(PgAccount.APP)) {
      token = AgentTokens.issue(c, AgentTokens.ensureApp(c, app, "prod"));
    }
    appId = token.appId();
    agent =
        FakeAgent.builder(
                AgentChannels.tls(
                    "localhost", server.collectorPort(), env.collectorCaCertificate()))
            .ownsChannel(true)
            .token(token.token())
            .appName(app)
            .instanceName(app + "-1:8080")
            .clock(AgentClock.system())
            .callDeadline(Duration.ofSeconds(30))
            .build();
    HelloResult hello = agent.connect();
    assertThat(hello.accepted()).as(hello.toString()).isTrue();
    TestUsers users = new TestUsers(env);
    TestUsers.TestUser user = users.create(Role.VIEWER);
    viewer = server.client();
    ApiResponse login = viewer.login(user.username(), user.password());
    assertThat(login.status()).as(login.body()).isEqualTo(200);
  }

  @AfterAll
  void stop() {
    try {
      if (agent != null) {
        agent.close();
      }
    } finally {
      try {
        if (server != null) {
          server.close();
        }
      } finally {
        if (env != null) {
          env.close();
        }
      }
    }
  }

  private static LogRecord.Builder line(long tsMs, LogLevel level, String logger, String message) {
    return LogRecord.newBuilder()
        .setTsMs(tsMs)
        .setLevel(level)
        .setLogger(logger)
        .setThread("http-nio-8080-exec-1")
        .setMessage(message);
  }

  private Map<String, Object> body(Map<String, Object> filters) {
    Map<String, Object> b = new HashMap<>();
    b.put("from", from.toString());
    b.put("to", to.toString());
    b.put("filters", filters);
    return b;
  }

  private List<JsonNode> search(Map<String, Object> filters) {
    ApiResponse r = viewer.post("/api/v1/apps/" + appId + "/logs/search", body(filters));
    assertThat(r.status()).as(r.body()).isEqualTo(200);
    List<JsonNode> rows = new ArrayList<>();
    r.json().path("data").forEach(rows::add);
    return rows;
  }

  private static String messageOf(List<JsonNode> rows, String logger) {
    for (JsonNode row : rows) {
      if (row.path("logger").asString().equals(logger)) {
        return row.path("message").asString();
      }
    }
    throw new AssertionError("no row of " + logger + " in " + rows);
  }

  @Test
  @DisplayName(
      "T-SV-063g SendLogs -> logs (masked by the server) -> search, histogram, loggers and trace"
          + " lines equal what was sent; an unknown application is 404")
  void endToEnd() throws Exception {
    long now = System.currentTimeMillis();
    from = Instant.ofEpochMilli(now).minus(10, ChronoUnit.MINUTES);
    to = Instant.ofEpochMilli(now).plus(1, ChronoUnit.MINUTES);
    List<LogRecord> records =
        List.of(
            line(
                    now - 3_000,
                    LogLevel.LOG_LEVEL_ERROR,
                    "com.shop.PayService",
                    "payment failed for kim@example.com order 42")
                .setTxId(TX)
                .setTraceId(ByteString.copyFrom(TRACE))
                .setSpanId(7)
                .setExceptionClass("java.lang.IllegalStateException")
                .setStack(
                    "java.lang.IllegalStateException: boom\n\tat com.shop.Pay.run(Pay.java:1)")
                .addMdc(KeyValue.newBuilder().setKey("tenant").setValue("password=s3cret"))
                .build(),
            line(
                    now - 2_000,
                    LogLevel.LOG_LEVEL_WARN,
                    "com.shop.CartService",
                    "Cart SLOW token=abc123")
                .build(),
            line(now - 1_000, LogLevel.LOG_LEVEL_INFO, "System.out", "hello from stdout").build());
    CallResult sent = agent.sendLogs(agent.batches().logs(records));
    assertThat(sent.ackStatus()).as(sent.toString()).isEqualTo(AckStatus.ACK_OK);

    // The writer flushes every second.
    long deadline = System.nanoTime() + WAIT.toNanos();
    List<JsonNode> all = search(Map.of());
    while (all.size() < 3 && System.nanoTime() < deadline) {
      Thread.sleep(250);
      all = search(Map.of());
    }
    assertThat(all).hasSize(3);
    // Newest first.
    assertThat(all.get(0).path("logger").asString()).isEqualTo("System.out");
    // The server masks again what the fake agent did not.
    assertThat(messageOf(all, "com.shop.PayService"))
        .isEqualTo("payment failed for <email> order 42");
    assertThat(messageOf(all, "com.shop.CartService")).isEqualTo("Cart SLOW token=****");
    JsonNode error = all.get(2);
    assertThat(error.path("level").asString()).isEqualTo("ERROR");
    assertThat(error.path("tx_id").asString()).isEqualTo(Long.toUnsignedString(TX));
    assertThat(error.path("trace_id").asString()).isEqualTo(HexFormat.of().formatHex(TRACE));
    assertThat(error.path("exception_class").asString())
        .isEqualTo("java.lang.IllegalStateException");
    assertThat(error.path("stack").asString()).contains("\tat com.shop.Pay.run");
    assertThat(error.path("mdc").path("tenant").asString()).isEqualTo("password=****");
    // ADR-0011 C-340: a Java agent line is source java, of no host and file, without attributes
    assertThat(error.path("source").asString()).isEqualTo("java");
    assertThat(
            error.path("host_entity_id").isNull() || error.path("host_entity_id").isMissingNode())
        .isTrue();
    assertThat(error.path("file").isNull() || error.path("file").isMissingNode()).isTrue();
    assertThat(error.path("attributes").isEmpty()).isTrue();

    assertThat(search(Map.of("level", List.of("ERROR")))).hasSize(1);
    assertThat(search(Map.of("q", "payment", "match", "token")))
        .singleElement()
        .satisfies(r -> assertThat(r.path("logger").asString()).isEqualTo("com.shop.PayService"));
    assertThat(search(Map.of("q", "slow", "match", "token")))
        .as("tokens are case-sensitive")
        .isEmpty();
    assertThat(search(Map.of("q", "slow", "match", "substring")))
        .singleElement()
        .satisfies(r -> assertThat(r.path("logger").asString()).isEqualTo("com.shop.CartService"));
    assertThat(search(Map.of("logger", "com.shop."))).hasSize(2);
    assertThat(search(Map.of("tx_id", Long.toUnsignedString(TX)))).hasSize(1);

    ApiResponse histogram =
        viewer.post("/api/v1/apps/" + appId + "/logs/histogram", body(Map.of()));
    assertThat(histogram.status()).as(histogram.body()).isEqualTo(200);
    long errors = 0;
    long warns = 0;
    long infos = 0;
    for (JsonNode b : histogram.json().path("data").path("buckets")) {
      errors += b.path("error").asLong();
      warns += b.path("warn").asLong();
      infos += b.path("info").asLong();
    }
    assertThat(new long[] {errors, warns, infos}).containsExactly(1, 1, 1);

    String range = "from=" + from + "&to=" + to;
    ApiResponse loggers = viewer.get("/api/v1/apps/" + appId + "/logs/loggers?" + range);
    assertThat(loggers.status()).as(loggers.body()).isEqualTo(200);
    List<String> names = new ArrayList<>();
    loggers.json().path("data").forEach(n -> names.add(n.path("logger").asString()));
    assertThat(names)
        .containsExactlyInAnyOrder("com.shop.PayService", "com.shop.CartService", "System.out");

    ApiResponse trace =
        viewer.get("/api/v1/traces/" + HexFormat.of().formatHex(TRACE) + "/logs?" + range);
    assertThat(trace.status()).as(trace.body()).isEqualTo(200);
    assertThat(trace.json().path("data")).hasSize(1);
    assertThat(trace.json().path("data").get(0).path("logger").asString())
        .isEqualTo("com.shop.PayService");

    ApiResponse unknown = viewer.post("/api/v1/apps/999999/logs/search", body(Map.of()));
    assertThat(unknown.status()).as(unknown.body()).isEqualTo(404);
  }
}
