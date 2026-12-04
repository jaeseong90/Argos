/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.crash;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.proto.v1.AckStatus;
import io.argos.proto.v1.AgentMessage;
import io.argos.proto.v1.CrashReport;
import io.argos.proto.v1.GcEvent;
import io.argos.proto.v1.GcPoolUsage;
import io.argos.proto.v1.MetricKind;
import io.argos.proto.v1.MetricSample;
import io.argos.proto.v1.MetricSeries;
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
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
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
 * T-SV-068c to T-SV-068e, T-API-024a (ADR-0010 C-282 (1), (2)) on the real server (real PostgreSQL
 * and ClickHouse, TLS gRPC, a protocol-level fake agent): GC events of a metric batch reach {@code
 * gc_events} and the GC event API; a crash report on the session stream is stored once per file (a
 * resend is the same row), encrypted at rest (the planted sentinel is in no PostgreSQL text),
 * becomes an instance event {@code crash} at its crash time and a {@code jvm_crashes} count, is
 * listed for viewers and readable by operators only (audited), and the retention job deletes it
 * after 90 days.
 */
@Tag("integration")
@Tag("req:F-A38")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PostmortemIT {

  private static final Duration WAIT = Duration.ofSeconds(30);
  private static final String SENTINEL = "ARGOS_SENTINEL_CRASH_7f3a9c";

  private ServerTestEnvironment env;
  private ArgosTestServer server;
  private FakeAgent agent;
  private ApiTestClient viewer;
  private ApiTestClient operator;
  private long appId;
  private int instanceId;

  @BeforeAll
  void start() throws Exception {
    env = ServerTestEnvironment.start();
    server = ArgosTestServer.start(env);
    String app = "postmortem-it-" + Long.toHexString(System.nanoTime());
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
    instanceId = agent.instanceId();
    TestUsers users = new TestUsers(env);
    viewer = login(users.create(Role.VIEWER));
    operator = login(users.create(Role.OPERATOR));
  }

  private ApiTestClient login(TestUsers.TestUser user) {
    ApiTestClient client = server.client();
    ApiResponse login = client.login(user.username(), user.password());
    assertThat(login.status()).as(login.body()).isEqualTo(200);
    return client;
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

  private static GcEvent gc(long startMs, int durationMs, boolean major, long before, long after) {
    return GcEvent.newBuilder()
        .setStartMs(startMs)
        .setDurationMs(durationMs)
        .setCollector(major ? "G1 Old Generation" : "G1 Young Generation")
        .setGc("g1")
        .setGcType(major ? "old" : "young")
        .setPause(true)
        .setMajor(major)
        .setAction(major ? "end of major GC" : "end of minor GC")
        .setCause(major ? "Allocation Failure" : "G1 Evacuation Pause")
        .setHeapBeforeBytes(before)
        .setHeapAfterBytes(after)
        .addPools(
            GcPoolUsage.newBuilder()
                .setName("G1 Eden Space")
                .setBeforeBytes(before / 2)
                .setAfterBytes(0))
        .addPools(
            GcPoolUsage.newBuilder()
                .setName("G1 Old Gen")
                .setBeforeBytes(before / 4)
                .setAfterBytes(after))
        .setGcId(major ? 3 : 41)
        .build();
  }

  private JsonNode await(ApiTestClient client, String path, int atLeast) throws Exception {
    long deadline = System.nanoTime() + WAIT.toNanos();
    while (true) {
      ApiResponse r = client.get(path);
      assertThat(r.status()).as(r.body()).isEqualTo(200);
      JsonNode data = r.json().path("data");
      JsonNode list = data.has("events") ? data.path("events") : data;
      if (list.size() >= atLeast || System.nanoTime() > deadline) {
        return r.json();
      }
      Thread.sleep(250);
    }
  }

  @Test
  @Order(1)
  @DisplayName(
      "T-SV-068c GcEvent of a MetricBatch -> gc_events -> GET /instances/{id}/gc-events: fields,"
          + " newest first, reclaimed bytes, pools, summary totals and min_ms")
  void gcEvents() throws Exception {
    long now = System.currentTimeMillis();
    long grid = now - now % 5_000;
    MetricSeries series =
        MetricSeries.newBuilder()
            .setIndex(0)
            .setName("jvm_threads_live")
            .setKind(MetricKind.GAUGE)
            .build();
    MetricSample sample =
        MetricSample.newBuilder().setSeriesIndex(0).setTsMs(grid).setValue(42).build();
    CallResult sent =
        agent.sendMetrics(
            agent.batches().metrics(List.of(series), List.of(sample)).toBuilder()
                .addGcEvents(gc(now - 4_000, 12, false, 300_000_000L, 100_000_000L))
                .addGcEvents(gc(now - 2_000, 1_500, true, 900_000_000L, 400_000_000L))
                .build());
    assertThat(sent.ackStatus()).as(sent.toString()).isEqualTo(AckStatus.ACK_OK);

    Instant from = Instant.ofEpochMilli(now).minus(10, ChronoUnit.MINUTES);
    Instant to = Instant.ofEpochMilli(now).plus(1, ChronoUnit.MINUTES);
    String path = "/api/v1/instances/" + instanceId + "/gc-events?from=" + from + "&to=" + to;
    JsonNode body = await(viewer, path, 2);
    JsonNode events = body.path("data").path("events");
    assertThat(events).hasSize(2);
    JsonNode major = events.get(0);
    assertThat(major.path("collector").asString()).isEqualTo("G1 Old Generation");
    assertThat(major.path("gc_type").asString()).isEqualTo("old");
    assertThat(major.path("major").asBoolean()).isTrue();
    assertThat(major.path("pause").asBoolean()).isTrue();
    assertThat(major.path("duration_ms").asLong()).isEqualTo(1_500);
    assertThat(major.path("cause").asString()).isEqualTo("Allocation Failure");
    assertThat(major.path("reclaimed_bytes").asLong()).isEqualTo(500_000_000L);
    assertThat(major.path("pools")).hasSize(2);
    assertThat(major.path("pools").get(1).path("name").asString()).isEqualTo("G1 Old Gen");
    assertThat(Instant.parse(major.path("ts").asString()).toEpochMilli()).isEqualTo(now - 2_000);
    JsonNode summary = body.path("data").path("summary");
    assertThat(summary.path("events").asLong()).isEqualTo(2);
    assertThat(summary.path("long_pauses").asLong()).isEqualTo(1);
    assertThat(summary.path("max_pause_ms").asLong()).isEqualTo(1_500);
    assertThat(summary.path("pause_ms").asLong()).isEqualTo(1_512);
    assertThat(summary.path("reclaimed_bytes").asLong()).isEqualTo(700_000_000L);

    ApiResponse longOnly = viewer.get(path + "&min_ms=1000");
    assertThat(longOnly.json().path("data").path("events")).hasSize(1);
    ApiResponse tooLong =
        viewer.get(
            "/api/v1/instances/"
                + instanceId
                + "/gc-events?from="
                + from.minus(8, ChronoUnit.DAYS)
                + "&to="
                + to);
    assertThat(tooLong.status()).isEqualTo(400);
  }

  private CrashReport report() {
    long crashTs =
        Instant.now().minus(2, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS).toEpochMilli();
    String body =
        "#  SIGSEGV (0xb) at pc=0x00007f3a2c1b4e50, pid=4242, tid=4243\n"
            + "Native frames:\nj  com.example.Crash.main()V+5 "
            + SENTINEL
            + "\n";
    return CrashReport.newBuilder()
        .setFileName("hs_err_pid4242.log")
        .setFileSize(58_340)
        .setFileMtimeMs(crashTs + 1_000)
        .setCrashTsMs(crashTs)
        .setPid(4242)
        .setSummary("SIGSEGV (0xb) at pc=0x00007f3a2c1b4e50, pid=4242, tid=4243")
        .setBody(body)
        .build();
  }

  private static List<String> texts(Connection c, String sql, Object... args) throws Exception {
    List<String> out = new ArrayList<>();
    try (PreparedStatement ps = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(rs.getString(1));
        }
      }
    }
    return out;
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SV-068d CrashReport -> crash_reports once per file (a resend is the same row), body"
          + " encrypted at rest (sentinel in no PostgreSQL text), events type crash at the crash"
          + " time, jvm_crashes count")
  void crashReportStored() throws Exception {
    CrashReport report = report();
    agent.send(AgentMessage.newBuilder().setCrashReport(report).build());
    String list = "/api/v1/instances/" + instanceId + "/crashes";
    await(viewer, list, 1);
    // The same file again (the next agent start): no second row.
    agent.send(AgentMessage.newBuilder().setCrashReport(report).build());
    Thread.sleep(2_000);
    JsonNode rows = await(viewer, list, 1).path("data");
    assertThat(rows).hasSize(1);
    JsonNode row = rows.get(0);
    assertThat(row.path("file_name").asString()).isEqualTo("hs_err_pid4242.log");
    assertThat(row.path("pid").asLong()).isEqualTo(4242);
    assertThat(row.path("summary").asString()).startsWith("SIGSEGV (0xb)");
    assertThat(Instant.parse(row.path("ts").asString()).toEpochMilli())
        .isEqualTo(report.getCrashTsMs());
    assertThat(row.has("body")).as("no body in the list").isFalse();

    try (Connection c = env.connect(PgAccount.APP)) {
      List<String> stored =
          texts(
              c,
              "SELECT row_to_json(r)::text FROM argos.crash_reports r WHERE instance_id = ?",
              instanceId);
      assertThat(stored).hasSize(1);
      assertThat(stored.get(0)).doesNotContain(SENTINEL).contains("hs_err_pid4242.log");
      List<String> envelope =
          texts(
              c,
              "SELECT convert_from(body_enc, 'UTF8') FROM argos.crash_reports WHERE instance_id = ?",
              instanceId);
      assertThat(envelope.get(0)).startsWith("v1:").doesNotContain(SENTINEL);
      List<String> events =
          texts(
              c,
              "SELECT type || ' ' || title || ' ' || detail::text || ' ' || ts FROM argos.events"
                  + " WHERE instance_id = ? AND type = 'crash'",
              instanceId);
      assertThat(events).hasSize(1);
      assertThat(events.get(0)).startsWith("crash JVM crash").doesNotContain(SENTINEL);
    }
    Instant from = Instant.ofEpochMilli(report.getCrashTsMs()).minus(1, ChronoUnit.HOURS);
    Instant to = Instant.now().plus(1, ChronoUnit.MINUTES);
    ApiResponse events =
        viewer.get("/api/v1/apps/" + appId + "/events?type=crash&from=" + from + "&to=" + to);
    assertThat(events.status()).as(events.body()).isEqualTo(200);
    assertThat(events.json().path("data")).hasSize(1);
    assertThat(events.json().path("data").get(0).path("type").asString()).isEqualTo("crash");

    CrashReportService service = server.bean(CrashReportService.class);
    assertThat(service.count((int) appId, null, from, to)).isEqualTo(1);
    assertThat(service.count((int) appId, instanceId, from, to)).isEqualTo(1);
    assertThat(service.count((int) appId, instanceId, to, to.plusSeconds(60))).isZero();
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-API-024a the crash body needs the operator role (viewer 403), is decrypted for an operator"
          + " and audited SENSITIVE_VIEW crash_report; an unknown id is 404")
  void crashBodyPermissions() throws Exception {
    JsonNode rows = await(viewer, "/api/v1/instances/" + instanceId + "/crashes", 1).path("data");
    long crashId = rows.get(0).path("crash_id").asLong();
    String detail = "/api/v1/instances/" + instanceId + "/crashes/" + crashId;
    ApiResponse denied = viewer.get(detail);
    assertThat(denied.status()).as(denied.body()).isEqualTo(403);
    ApiResponse ok = operator.get(detail);
    assertThat(ok.status()).as(ok.body()).isEqualTo(200);
    assertThat(ok.json().path("data").path("body").asString())
        .contains("Native frames:")
        .contains(SENTINEL);
    assertThat(ok.json().path("data").path("report").path("crash_id").asLong()).isEqualTo(crashId);
    ApiResponse missing =
        operator.get("/api/v1/instances/" + instanceId + "/crashes/" + (crashId + 1_000));
    assertThat(missing.status()).isEqualTo(404);
    try (Connection c = env.connect(PgAccount.APP)) {
      long audited = 0;
      long deadline = System.nanoTime() + WAIT.toNanos();
      while (audited == 0 && System.nanoTime() < deadline) {
        audited =
            texts(
                    c,
                    "SELECT target_id FROM argos.audit_logs WHERE action = 'SENSITIVE_VIEW' AND"
                        + " target_type = 'crash_report' AND target_id = ?",
                    Long.toString(crashId))
                .size();
        if (audited == 0) {
          Thread.sleep(250);
        }
      }
      assertThat(audited).isPositive();
    }
  }

  @Test
  @Order(4)
  @DisplayName("T-SV-068e the retention deletes reports received more than 90 days ago")
  void retention() throws Exception {
    try (Connection c = env.connect(PgAccount.APP)) {
      try (PreparedStatement ps =
          c.prepareStatement(
              "UPDATE argos.crash_reports SET received_at = now() - interval '91 days'"
                  + " WHERE instance_id = ?")) {
        ps.setInt(1, instanceId);
        assertThat(ps.executeUpdate()).isEqualTo(1);
      }
    }
    server.bean(CrashReportService.class).retention();
    ApiResponse after = viewer.get("/api/v1/instances/" + instanceId + "/crashes");
    assertThat(after.json().path("data")).isEmpty();
  }
}
