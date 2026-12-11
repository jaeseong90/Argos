/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.realtime;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.ByteString;
import io.argos.proto.v1.AckStatus;
import io.argos.proto.v1.ActiveState;
import io.argos.proto.v1.ActiveTransactionSnapshot;
import io.argos.proto.v1.IpMode;
import io.argos.proto.v1.ServerHello;
import io.argos.proto.v1.TransactionRecord;
import io.argos.proto.v1.UserIdMode;
import io.argos.server.auth.Role;
import io.argos.server.session.ServerFeatures;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.AuditLog;
import io.argos.server.testing.fakeagent.AgentChannels;
import io.argos.server.testing.fakeagent.AgentClock;
import io.argos.server.testing.fakeagent.AgentTokens;
import io.argos.server.testing.fakeagent.CallResult;
import io.argos.server.testing.fakeagent.FakeAgent;
import io.argos.server.testing.fakeagent.HelloResult;
import io.argos.server.testing.fakeagent.Records;
import io.argos.server.testing.ws.WsTestClient;
import io.argos.server.testing.ws.WsTestClient.Frame;
import io.argos.storage.clickhouse.Account;
import io.argos.storage.clickhouse.ClickHouseHttp;
import java.net.InetAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;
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
 * The server side of the live console round (ADR-0011 C-329 to C-332) on one real server (real
 * PostgreSQL and ClickHouse, every start phase) with protocol-level fake agents over TLS gRPC:
 *
 * <ul>
 *   <li>C-329: {@code ServerHello.features} announces {@code active_summary}; the WebSocket topic
 *       {@code pulse} pushes one window per second with the counts of the transactions sent and the
 *       instances' active values from the 1-second summaries; {@code GET /live/pulse} returns the
 *       same windows with {@code meta.since}; a summary is never stored (no gauge row, not on
 *       {@code GET /active});
 *   <li>C-331: {@code fields} of {@code GET /xlog} and of the WebSocket {@code xlog} topic, and
 *       {@code GET /xlog/groups} (every dimension, y range, limit, {@code not_collected});
 *   <li>C-332: {@code GET /ui/menu} and {@code PUT /admin/ui/menu} with its audit row and refusals.
 * </ul>
 *
 * One stack for the round keeps the laptop to one pair of database containers.
 */
@Tag("integration")
@Tag("req:C-329")
@Tag("req:C-331")
@Tag("req:C-332")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class LiveConsoleIT {

  private static final Duration WAIT = Duration.ofSeconds(60);
  private static final String SERVICE_A = "GET /api/live/a";
  private static final String SERVICE_B = "POST /api/live/b";
  private static final String FAILURE = "java.lang.IllegalStateException";

  private RealtimeStack stack;
  private ApiTestClient viewer;
  private ApiTestClient admin;
  private WsTestClient ws;
  private final List<FakeAgent> agents = new CopyOnWriteArrayList<>();
  private final ScheduledExecutorService heartbeats = Executors.newSingleThreadScheduledExecutor();

  /** The pulse application, the depth application (masked IP, no user id), the user/IP one. */
  private AgentTokens.IssuedToken pulseApp;

  private AgentTokens.IssuedToken depthApp;
  private AgentTokens.IssuedToken userApp;
  private FakeAgent pulseAgent;
  private FakeAgent depthAgent;
  private FakeAgent userAgent;
  private final List<TransactionRecord> depthSent = new ArrayList<>();

  @BeforeAll
  void start() throws Exception {
    stack = RealtimeStack.start();
    String suffix = Long.toHexString(System.nanoTime());
    pulseApp = stack.app("it-pulse-" + suffix);
    depthApp = stack.app("it-depth-" + suffix);
    userApp = stack.app("it-user-" + suffix);
    pulseAgent = agent(pulseApp, "it-pulse-" + suffix, UnaryOperator.identity());
    depthAgent = agent(depthApp, "it-depth-" + suffix, UnaryOperator.identity());
    userAgent =
        agent(
            userApp,
            "it-user-" + suffix,
            h -> h.setIpMode(IpMode.IP_FULL).setUserIdMode(UserIdMode.USER_ID_PLAIN));
    viewer = stack.login(Role.VIEWER);
    admin = stack.login(Role.ADMIN);
    ws = WsTestClient.open(viewer);
    // A live session needs a heartbeat at least every 12 s (12 §4.2), like a real agent's 5 s.
    var unused =
        heartbeats.scheduleWithFixedDelay(
            () -> {
              for (FakeAgent a : agents) {
                try {
                  a.heartbeat();
                } catch (RuntimeException e) {
                  // A closed agent: the test that closed it says so.
                }
              }
            },
            0,
            5,
            TimeUnit.SECONDS);
  }

  @AfterAll
  void stop() {
    heartbeats.shutdownNow();
    if (ws != null) {
      ws.close();
    }
    agents.forEach(FakeAgent::close);
    if (stack != null) {
      stack.close();
    }
  }

  private FakeAgent agent(
      AgentTokens.IssuedToken token,
      String app,
      UnaryOperator<io.argos.proto.v1.AgentHello.Builder> hello) {
    FakeAgent a =
        FakeAgent.builder(
                AgentChannels.tls(
                    "localhost", stack.server.collectorPort(), stack.env.collectorCaCertificate()))
            .ownsChannel(true)
            .token(token.token())
            .appName(app)
            .instanceName(app + "-1:8080")
            .clock(AgentClock.of(stack.clock::millis, 0))
            .callDeadline(Duration.ofSeconds(30))
            .hello(hello)
            .build();
    agents.add(a);
    HelloResult r = a.connect();
    assertThat(r.accepted()).as(r.toString()).isTrue();
    return a;
  }

  // --- C-329: pulse and active summaries ---

  @Test
  @Order(1)
  @DisplayName(
      "T-SV-540 ServerHello.features has active_summary; the pulse topic pushes one window per"
          + " second, contiguous, with the count of every transaction sent and the instance's"
          + " active values from its 1-second summary (elapsed descending)")
  void pulsePushes() throws Exception {
    ServerHello hello = pulseAgent.serverHello().orElseThrow();
    assertThat(hello.getFeaturesList()).contains(ServerFeatures.ACTIVE_SUMMARY);

    int app = pulseApp.appId();
    ws.subscribe("p1", "pulse", "{\"apps\":[" + app + "]}");
    assertThat(ws.expect("ack", "p1", Duration.ofSeconds(10)).json().path("topic").asString())
        .isEqualTo("pulse");

    Records records = pulseAgent.records();
    int sent = 0;
    long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(7);
    long nextSummary = 0;
    while (System.nanoTime() < until) {
      long now = pulseAgent.clock().nowMs();
      TransactionRecord tx = records.http(SERVICE_A, now - 30, 30_000).build();
      pulseAgent.sendNewDictionaryEntries();
      ack(pulseAgent.sendTransactions(pulseAgent.batches().transactions(List.of(tx))));
      sent++;
      if (System.nanoTime() >= nextSummary) {
        ack(pulseAgent.sendActive(summary(pulseAgent, 3, List.of(3_000, 1_200, 40))));
        nextSummary = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
      }
      TimeUnit.MILLISECONDS.sleep(150);
    }
    // The last second closes 1.5 s after its end.
    TimeUnit.MILLISECONDS.sleep(3_500);

    TreeMap<Instant, JsonNode> windows = new TreeMap<>();
    List<Long> arrivals = new ArrayList<>();
    for (Frame f : ws.frames()) {
      if (f.op().equals("push") && f.json().path("id").asString().equals("p1")) {
        JsonNode data = f.json().path("data");
        windows.put(Instant.parse(data.path("window_end").asString()), data);
        arrivals.add(f.receivedNanos());
      }
    }
    assertThat(windows.size()).as("pushes in about 10 s").isGreaterThanOrEqualTo(8);
    List<Instant> ends = new ArrayList<>(windows.keySet());
    for (int i = 1; i < ends.size(); i++) {
      assertThat(Duration.between(ends.get(i - 1), ends.get(i)))
          .as("window %s after %s", ends.get(i), ends.get(i - 1))
          .isEqualTo(Duration.ofSeconds(1));
    }
    List<Long> gaps = new ArrayList<>();
    for (int i = 1; i < arrivals.size(); i++) {
      gaps.add(TimeUnit.NANOSECONDS.toMillis(arrivals.get(i) - arrivals.get(i - 1)));
    }
    gaps.sort(null);
    assertThat(gaps.get(gaps.size() / 2)).as("median interval ms").isBetween(700L, 1_300L);

    long counted = 0;
    boolean sawSummary = false;
    for (JsonNode data : windows.values()) {
      JsonNode a = data.path("apps").get(0);
      assertThat(a.path("app_id").asInt()).isEqualTo(app);
      assertThat(a.path("tps").asDouble()).isEqualTo(a.path("count").asDouble());
      counted += a.path("count").asLong();
      JsonNode inst = a.path("instances").get(0);
      assertThat(inst.path("instance_id").asInt()).isEqualTo(pulseAgent.instanceId());
      assertThat(inst.path("state").asString()).isEqualTo("UP");
      if (inst.path("active").isNumber()) {
        sawSummary = true;
        assertThat(inst.path("active").asLong()).isEqualTo(3);
        assertThat(inst.path("active_elapsed_ms").toString()).isEqualTo("[3000,1200,40]");
        assertThat(inst.path("active_truncated").asBoolean()).isFalse();
        assertThat(inst.path("active_at").asString()).isNotEmpty();
        assertThat(a.path("active").asLong()).isEqualTo(3);
      }
    }
    assertThat(counted).as("transactions counted by the pulse = sent").isEqualTo(sent);
    assertThat(sawSummary).as("a window with the summary's active values").isTrue();
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SV-541 a 1-second summary is never stored: the active gauge has rows of full snapshots"
          + " only, and GET /active does not list the summary")
  void summaryNotStored() throws Exception {
    int app = pulseApp.appId();
    ClickHouseHttp ch = stack.env.clickHouse(Account.READER);
    String where =
        " FROM argos.metric WHERE app_id = " + app + " AND name = 'argos_active_transactions'";
    // Summaries were sent for about 7 s in T-SV-540; none of them is a gauge row and REST /active
    // shows no running transaction.
    JsonNode active = viewer.get("/api/v1/apps/" + app + "/active").json().path("data");
    assertThat(active.path("items")).isEmpty();
    for (JsonNode row : active.path("per_instance")) {
      assertThat(row.path("count").asLong()).isZero();
    }
    // Positive control: one full snapshot of one item is stored as the only gauge row.
    Records records = pulseAgent.records();
    long now = pulseAgent.clock().nowMs();
    TransactionRecord running = records.http(SERVICE_A, now - 4_000, 0).build();
    pulseAgent.sendNewDictionaryEntries();
    ack(
        pulseAgent.sendActive(
            pulseAgent
                .batches()
                .active(List.of(records.active(running, ActiveState.IN_SQL, now).build()), 1)));
    long deadline = System.nanoTime() + WAIT.toNanos();
    while (ch.scalarLong("SELECT count()" + where) < 1 && System.nanoTime() < deadline) {
      TimeUnit.MILLISECONDS.sleep(250);
    }
    // A further summary after the snapshot: still one row once the writer has flushed again.
    ack(pulseAgent.sendActive(summary(pulseAgent, 9, List.of(5_000))));
    TimeUnit.SECONDS.sleep(5);
    assertThat(ch.rows("SELECT value" + where)).containsExactly(List.of("1"));
    JsonNode after = viewer.get("/api/v1/apps/" + app + "/active").json().path("data");
    assertThat(after.path("items")).hasSize(1);
    assertThat(after.path("items").get(0).path("tx_id").asString())
        .isEqualTo(Long.toUnsignedString(running.getTxId()));
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SV-542 GET /live/pulse returns the windows of the pushes (same counts), oldest first,"
          + " with meta.since; seconds bounds the history; 13 applications, seconds 0 and an"
          + " unknown application are refused")
  void pulseHistory() {
    int app = pulseApp.appId();
    ApiResponse r = viewer.get("/api/v1/live/pulse?app=" + app);
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    JsonNode data = r.json().path("data");
    assertThat(data.size()).isGreaterThanOrEqualTo(8);
    Instant since = Instant.parse(r.json().path("meta").path("since").asString());
    Map<Instant, Long> pushed = new HashMap<>();
    for (Frame f : ws.frames()) {
      if (f.op().equals("push") && f.json().path("id").asString().equals("p1")) {
        JsonNode d = f.json().path("data");
        pushed.put(
            Instant.parse(d.path("window_end").asString()),
            d.path("apps").get(0).path("count").asLong());
      }
    }
    Instant previous = null;
    int matched = 0;
    for (JsonNode w : data) {
      Instant end = Instant.parse(w.path("window_end").asString());
      assertThat(end).isAfter(since);
      if (previous != null) {
        assertThat(end).isAfter(previous);
      }
      previous = end;
      assertThat(w.path("apps").get(0).path("app_id").asInt()).isEqualTo(app);
      Long count = pushed.get(end);
      if (count != null) {
        assertThat(w.path("apps").get(0).path("count").asLong())
            .as("window %s", end)
            .isEqualTo(count);
        matched++;
      }
    }
    assertThat(matched).as("windows that were also pushed").isGreaterThanOrEqualTo(8);
    // Windows end on whole seconds and close 1.5 s after their end: 1 or 2 in the last 3 s.
    assertThat(
            viewer.get("/api/v1/live/pulse?app=" + app + "&seconds=3").json().path("data").size())
        .isBetween(1, 2);

    StringBuilder many = new StringBuilder("/api/v1/live/pulse?app=" + app);
    for (int i = 1; i <= 12; i++) {
      many.append("&app=").append(app + 100_000 + i);
    }
    ApiResponse tooMany = viewer.get(many.toString());
    assertThat(tooMany.status()).isEqualTo(400);
    assertThat(viewer.get("/api/v1/live/pulse?app=" + app + "&seconds=0").status()).isEqualTo(400);
    assertThat(viewer.get("/api/v1/live/pulse?app=" + app + "&seconds=601").status())
        .isEqualTo(400);
    assertThat(viewer.get("/api/v1/live/pulse?app=987654").status()).isEqualTo(404);
  }

  // --- C-331: XLog depth ---

  @Test
  @Order(10)
  @DisplayName(
      "T-API-371 GET /xlog fields returns exactly the requested depth columns aligned with tx_id"
          + " (cpu_time_ms -1 when not measured); an unknown name is 400 fields=unsupported_value")
  void xlogFields() throws Exception {
    Records records = depthAgent.records();
    long now = depthAgent.clock().nowMs();
    TransactionRecord t1 =
        records
            .http(SERVICE_A, now - 9_000, 120_000)
            .setSqlCount(7)
            .setSqlTimeMs(321)
            .setExtCount(2)
            .setExtTimeMs(45)
            .setDbcWaitMs(6)
            .setCpuTimeUs(12_000)
            .build();
    TransactionRecord t2 =
        Records.onVirtualThread(
                records.http(SERVICE_A, now - 8_000, 60_000).setSqlTimeMs(20).setSqlCount(1))
            .build();
    TransactionRecord t3 = records.http(SERVICE_A, now - 7_000, 80_000).setSqlTimeMs(40).build();
    TransactionRecord t4 =
        records
            .withError(
                records.http(SERVICE_B, now - 6_000, 900_000).setSqlTimeMs(10),
                FAILURE,
                "state",
                "com.shop.Pay.run(Pay.java)")
            .build();
    depthSent.addAll(List.of(t1, t2, t3, t4));
    depthAgent.sendNewDictionaryEntries();
    ack(depthAgent.sendTransactions(depthAgent.batches().transactions(depthSent)));
    awaitXlog(depthApp.appId(), 4);

    ApiResponse r =
        viewer.get(xlogPath(depthApp.appId(), "&fields=sql_time_ms,cpu_time_ms&fields=SQL_COUNT"));
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    JsonNode d = r.json().path("data");
    int n = d.path("tx_id").size();
    assertThat(n).isEqualTo(4);
    for (String column : List.of("sql_time_ms", "cpu_time_ms", "sql_count")) {
      assertThat(d.path(column).size()).as(column).isEqualTo(n);
    }
    for (String absent : List.of("ext_time_ms", "dbc_wait_ms", "ext_count")) {
      assertThat(d.has(absent)).as(absent).isFalse();
    }
    Map<String, List<Integer>> byTx = new HashMap<>();
    for (int i = 0; i < n; i++) {
      byTx.put(
          d.path("tx_id").get(i).asString(),
          List.of(
              d.path("sql_time_ms").get(i).asInt(),
              d.path("cpu_time_ms").get(i).asInt(),
              d.path("sql_count").get(i).asInt()));
    }
    assertThat(byTx.get(id(t1))).containsExactly(321, 12, 7);
    assertThat(byTx.get(id(t2))).containsExactly(20, -1, 1);

    JsonNode plain = viewer.get(xlogPath(depthApp.appId(), "")).json().path("data");
    assertThat(plain.has("sql_time_ms")).isFalse();

    ApiResponse bad = viewer.get(xlogPath(depthApp.appId(), "&fields=sql_time_ms,user_id"));
    assertThat(bad.status()).isEqualTo(400);
    assertThat(bad.errorCode()).contains("invalid_request");
    assertThat(details(bad)).containsEntry("fields", "unsupported_value");
  }

  @Test
  @Order(11)
  @DisplayName(
      "T-SV-543 the WebSocket xlog subscription with fields pushes the requested depth columns"
          + " aligned with tx_id, and only them")
  void xlogFieldsPush() throws Exception {
    int app = depthApp.appId();
    ws.subscribe("x1", "xlog", "{\"app\":" + app + ",\"fields\":[\"sql_count\",\"dbc_wait_ms\"]}");
    ws.expect("ack", "x1", Duration.ofSeconds(10));
    Records records = depthAgent.records();
    long now = depthAgent.clock().nowMs();
    TransactionRecord tx =
        records.http(SERVICE_A, now - 50, 40_000).setSqlCount(11).setDbcWaitMs(17).build();
    depthAgent.sendNewDictionaryEntries();
    ack(depthAgent.sendTransactions(depthAgent.batches().transactions(List.of(tx))));
    Frame push =
        ws.await(
                f ->
                    f.op().equals("push")
                        && f.json().path("id").asString().equals("x1")
                        && f.json().path("data").path("tx_id").toString().contains(id(tx)),
                Duration.ofSeconds(15))
            .orElseThrow(() -> new AssertionError("no xlog push with the transaction"));
    JsonNode d = push.json().path("data");
    int i = indexOf(d.path("tx_id"), id(tx));
    assertThat(d.path("sql_count").size()).isEqualTo(d.path("tx_id").size());
    assertThat(d.path("sql_count").get(i).asInt()).isEqualTo(11);
    assertThat(d.path("dbc_wait_ms").get(i).asInt()).isEqualTo(17);
    assertThat(d.has("sql_time_ms")).isFalse();
    assertThat(d.has("cpu_time_ms")).isFalse();
    ws.unsubscribe("x1");
    depthSent.add(tx);
    awaitXlog(app, depthSent.size());
  }

  @Test
  @Order(12)
  @DisplayName(
      "T-API-372 GET /xlog/groups by service, instance, status, error and trace: counts in"
          + " descending order with names, errors, avg/max/sum; limit, total and truncated; the y"
          + " range on another column; group_by missing or unknown and y unknown are 400")
  void groups() {
    int app = depthApp.appId();
    JsonNode service = groupsData(app, "&group_by=service");
    JsonNode g = service.path("groups");
    assertThat(g).hasSize(2);
    assertThat(g.get(0).path("label").asString()).isEqualTo(SERVICE_A);
    assertThat(g.get(0).path("count").asLong()).isEqualTo(4);
    assertThat(g.get(0).path("errors").asLong()).isZero();
    assertThat(g.get(0).path("max_ms").asLong()).isEqualTo(120);
    assertThat(g.get(0).path("sum_ms").asLong()).isEqualTo(120 + 60 + 80 + 40);
    assertThat(g.get(0).path("avg_ms").asDouble()).isEqualTo(75.0);
    assertThat(g.get(1).path("label").asString()).isEqualTo(SERVICE_B);
    assertThat(g.get(1).path("errors").asLong()).isEqualTo(1);
    assertThat(service.path("total").asLong()).isEqualTo(2);
    assertThat(service.path("truncated").asBoolean()).isFalse();

    JsonNode instance = groupsData(app, "&group_by=instance").path("groups");
    assertThat(instance).hasSize(1);
    assertThat(instance.get(0).path("key").asString())
        .isEqualTo(String.valueOf(depthAgent.instanceId()));
    assertThat(instance.get(0).path("label").asString()).endsWith("-1:8080");

    JsonNode status = groupsData(app, "&group_by=status").path("groups");
    assertThat(status.get(0).path("key").asString()).isEqualTo("200");
    assertThat(status.get(0).path("count").asLong()).isEqualTo(4);
    assertThat(status.get(1).path("key").asString()).isEqualTo("500");

    JsonNode error = groupsData(app, "&group_by=error").path("groups");
    assertThat(error).hasSize(1);
    assertThat(error.get(0).path("label").asString()).isEqualTo(FAILURE);
    assertThat(error.get(0).path("count").asLong()).isEqualTo(1);

    JsonNode trace = groupsData(app, "&group_by=trace&limit=2");
    assertThat(trace.path("groups")).hasSize(2);
    assertThat(trace.path("total").asLong()).isEqualTo(5);
    assertThat(trace.path("truncated").asBoolean()).isTrue();
    assertThat(trace.path("groups").get(0).path("key").asString()).matches("[0-9a-f]{32}");

    JsonNode heavySql = groupsData(app, "&group_by=service&y=sql_time_ms&y_min=300");
    assertThat(heavySql.path("groups")).hasSize(1);
    assertThat(heavySql.path("groups").get(0).path("count").asLong()).isEqualTo(1);
    // y_min defaults to 0: the virtual-thread transaction (cpu_time_ms -1, not measured) is out.
    JsonNode cpu = groupsData(app, "&group_by=service&y=cpu_time_ms");
    assertThat(cpu.path("groups").get(0).path("count").asLong()).isEqualTo(3);
    ApiResponse negative = viewer.get(groupsPath(app, "&group_by=service&y=cpu_time_ms&y_min=-1"));
    assertThat(details(negative)).containsEntry("y_min", "out_of_range");

    assertThat(viewer.get(groupsPath(app, "")).status()).isEqualTo(400);
    ApiResponse unknown = viewer.get(groupsPath(app, "&group_by=url"));
    assertThat(details(unknown)).containsEntry("group_by", "unsupported_value");
    ApiResponse badY = viewer.get(groupsPath(app, "&group_by=service&y=user_id"));
    assertThat(details(badY)).containsEntry("y", "unsupported_value");
    assertThat(viewer.get(groupsPath(app, "&group_by=service&limit=201")).status()).isEqualTo(400);
  }

  @Test
  @Order(14)
  @DisplayName(
      "T-API-376 POST /xlog/summary with y, y_min and y_max narrows the count, the groups and the"
          + " percentiles to the rectangle in another column (y_min 0 by default leaves out an"
          + " unmeasured CPU time); a negative y_min and an unknown y are 400")
  void summaryYRange() {
    int app = depthApp.appId();
    // Depth data of T-API-371 and T-SV-543: sql_time_ms 321 (120 ms), 20 (VT, cpu -1, 60 ms),
    // 40 (80 ms), 10 (failed, 900 ms), 12 (40 ms, sql_count 11).
    JsonNode all = summaryData(app, Map.of());
    assertThat(all.path("count").asLong()).isEqualTo(5);
    JsonNode heavy = summaryData(app, Map.of("y", "sql_time_ms", "y_min", 30));
    assertThat(heavy.path("count").asLong()).isEqualTo(2);
    assertThat(heavy.path("by_service")).hasSize(1);
    assertThat(heavy.path("by_service").get(0).path("name").asString()).isEqualTo(SERVICE_A);
    assertThat(heavy.path("by_service").get(0).path("count").asLong()).isEqualTo(2);
    assertThat(heavy.path("by_service").get(0).path("max_ms").asLong()).isEqualTo(120);
    // Nearest rank of the elapsed times 80 and 120: p50 is the 1st, p95 the 2nd.
    assertThat(heavy.path("p50_ms").asLong()).isEqualTo(80);
    assertThat(heavy.path("p95_ms").asLong()).isEqualTo(120);
    assertThat(heavy.path("by_status").get(0).path("count").asLong()).isEqualTo(2);
    JsonNode band = summaryData(app, Map.of("y", "SQL_TIME_MS", "y_min", 10, "y_max", 20));
    assertThat(band.path("count").asLong()).as("10, 12 and 20").isEqualTo(3);
    assertThat(band.path("by_error_class")).hasSize(1);
    assertThat(summaryData(app, Map.of("y", "cpu_time_ms")).path("count").asLong())
        .as("the virtual-thread transaction has no CPU time")
        .isEqualTo(4);
    assertThat(summaryData(app, Map.of("y", "sql_count", "y_min", 7)).path("count").asLong())
        .isEqualTo(2);
    assertThat(summaryData(app, Map.of("y", "sql_time_ms", "y_min", 1000)).path("p50_ms").isNull())
        .isTrue();

    ApiResponse negative = summary(app, Map.of("y", "cpu_time_ms", "y_min", -1));
    assertThat(negative.status()).isEqualTo(400);
    assertThat(details(negative)).containsEntry("y_min", "out_of_range");
    ApiResponse unknown = summary(app, Map.of("y", "http_status"));
    assertThat(unknown.status()).isEqualTo(400);
    assertThat(details(unknown)).containsEntry("y", "unsupported_value");
    ApiResponse reversed = summary(app, Map.of("y", "sql_count", "y_min", 5, "y_max", 4));
    assertThat(details(reversed)).containsEntry("y_max", "below_y_min");
  }

  @Test
  @Order(15)
  @DisplayName(
      "T-API-377 POST /transactions/search filters y, y_min and y_max: only the transactions of"
          + " the rectangle (list and meta.total), elapsed sort kept; y_min 0 by default leaves out"
          + " an unmeasured CPU time; a negative y_min and an unknown y are 400")
  void searchYRange() {
    int app = depthApp.appId();
    JsonNode heavy = search(app, Map.of("y", "sql_time_ms", "y_min", 30));
    assertThat(heavy.path("meta").path("total").asLong()).isEqualTo(2);
    JsonNode rows = heavy.path("data");
    assertThat(rows).hasSize(2);
    assertThat(rows.get(0).path("sql_time_ms").asLong()).isEqualTo(321);
    assertThat(rows.get(0).path("elapsed_ms").asLong()).isEqualTo(120);
    assertThat(rows.get(1).path("sql_time_ms").asLong()).isEqualTo(40);
    for (JsonNode row : rows) {
      assertThat(row.path("sql_time_ms").asLong()).isGreaterThanOrEqualTo(30);
    }
    JsonNode cpu = search(app, Map.of("y", "cpu_time_ms"));
    assertThat(cpu.path("meta").path("total").asLong()).isEqualTo(4);
    List<String> ids = new ArrayList<>();
    cpu.path("data").forEach(r -> ids.add(r.path("tx_id").asString()));
    assertThat(ids).doesNotContain(id(depthSent.get(1)));
    JsonNode counts = search(app, Map.of("y", "sql_count", "y_min", 7, "y_max", 7));
    assertThat(counts.path("data")).hasSize(1);
    assertThat(counts.path("data").get(0).path("tx_id").asString()).isEqualTo(id(depthSent.get(0)));

    ApiResponse negative = searchResponse(app, Map.of("y", "cpu_time_ms", "y_min", -1));
    assertThat(negative.status()).isEqualTo(400);
    assertThat(details(negative)).containsEntry("y_min", "out_of_range");
    ApiResponse unknown = searchResponse(app, Map.of("y", "thread_id"));
    assertThat(unknown.status()).isEqualTo(400);
    assertThat(details(unknown)).containsEntry("y", "unsupported_value");
  }

  @Test
  @Order(13)
  @DisplayName(
      "T-API-373 group_by user and ip need an instance that collects them: 400 group_by=not_collected"
          + " for masked IP and no user id; plain user ids and full addresses group as stored")
  void groupsByUserAndIp() throws Exception {
    ApiResponse user = viewer.get(groupsPath(depthApp.appId(), "&group_by=user"));
    assertThat(user.status()).isEqualTo(400);
    assertThat(details(user)).containsEntry("group_by", "not_collected");
    ApiResponse ip = viewer.get(groupsPath(depthApp.appId(), "&group_by=ip"));
    assertThat(ip.status()).isEqualTo(400);
    assertThat(details(ip)).containsEntry("group_by", "not_collected");

    Records records = userAgent.records();
    long now = userAgent.clock().nowMs();
    List<TransactionRecord> txs = new ArrayList<>();
    String[][] rows = {{"alice", "10.1.2.3"}, {"alice", "10.1.2.3"}, {"bob", "10.9.9.9"}};
    for (int i = 0; i < rows.length; i++) {
      // An address literal: no name lookup.
      byte[] addr = InetAddress.getByName(rows[i][1]).getAddress();
      txs.add(
          records
              .http(SERVICE_A, now - 5_000 + i * 100, 20_000)
              .setUserId(rows[i][0])
              .setRemoteIp(ByteString.copyFrom(addr))
              .build());
    }
    userAgent.sendNewDictionaryEntries();
    ack(userAgent.sendTransactions(userAgent.batches().transactions(txs)));
    awaitXlog(userApp.appId(), 3);

    JsonNode users = groupsData(userApp.appId(), "&group_by=user").path("groups");
    assertThat(users).hasSize(2);
    assertThat(users.get(0).path("key").asString()).isEqualTo("alice");
    assertThat(users.get(0).path("count").asLong()).isEqualTo(2);
    assertThat(users.get(1).path("key").asString()).isEqualTo("bob");
    JsonNode ips = groupsData(userApp.appId(), "&group_by=ip").path("groups");
    assertThat(ips).hasSize(2);
    assertThat(ips.get(0).path("key").asString()).isEqualTo("10.1.2.3");
    assertThat(ips.get(0).path("count").asLong()).isEqualTo(2);
    assertThat(ips.get(1).path("key").asString()).isEqualTo("10.9.9.9");
  }

  // --- C-332: menu display setting ---

  @Test
  @Order(20)
  @DisplayName(
      "T-API-374 GET /ui/menu for a viewer (nothing hidden, the fixed beta list); PUT"
          + " /admin/ui/menu by an administrator replaces both lists, deduplicated, audited"
          + " UI_MENU_CHANGED with before and after; a viewer's PUT is 403; bad ids, more than 100"
          + " and the areas and screens that cannot be hidden are 400")
  void menu() {
    ApiResponse initial = viewer.get("/api/v1/ui/menu");
    assertThat(initial.status()).as(initial.toString()).isEqualTo(200);
    JsonNode m = initial.json().path("data");
    assertThat(m.path("hidden_areas")).isEmpty();
    assertThat(m.path("hidden_screens")).isEmpty();
    assertThat(m.path("beta_screens").toString()).contains("\"network\"", "\"slos\"", "\"slo\"");

    Map<String, Object> body = new LinkedHashMap<>();
    body.put("hidden_areas", List.of("infrastructure", "infrastructure"));
    body.put("hidden_screens", List.of("compare", "reports"));
    ApiResponse put = admin.put("/api/v1/admin/ui/menu", body);
    assertThat(put.status()).as(put.toString()).isEqualTo(200);
    JsonNode after = viewer.get("/api/v1/ui/menu").json().path("data");
    assertThat(after.path("hidden_areas").toString()).isEqualTo("[\"infrastructure\"]");
    assertThat(after.path("hidden_screens").toString()).isEqualTo("[\"compare\",\"reports\"]");
    List<AuditLog.Row> audit = AuditLog.rows(stack.env, "UI_MENU_CHANGED");
    assertThat(audit).isNotEmpty();
    AuditLog.Row row = audit.get(audit.size() - 1);
    assertThat(row.result()).isEqualTo("success");
    assertThat(row.targetId()).isEqualTo("ui.menu");
    assertThat(row.before()).contains("\"hidden_areas\": []");
    assertThat(row.after()).contains("infrastructure", "compare", "reports");

    assertThat(viewer.put("/api/v1/admin/ui/menu", body).status()).isEqualTo(403);

    record Refused(Map<String, Object> body, String field, String reason) {}
    List<String> many = new ArrayList<>();
    for (int i = 0; i < 101; i++) {
      many.add("s" + i);
    }
    Map<String, Object> missing = new LinkedHashMap<>();
    missing.put("hidden_areas", List.of());
    List<Refused> refused =
        List.of(
            new Refused(menuBody(List.of("overview"), List.of()), "hidden_areas", "not_hideable"),
            new Refused(menuBody(List.of("admin"), List.of()), "hidden_areas", "not_hideable"),
            new Refused(menuBody(List.of(), List.of("live")), "hidden_screens", "not_hideable"),
            new Refused(menuBody(List.of(), List.of("overview")), "hidden_screens", "not_hideable"),
            new Refused(
                menuBody(List.of(), List.of("admin-users")), "hidden_screens", "not_hideable"),
            new Refused(menuBody(List.of(), List.of("Compare")), "hidden_screens", "invalid_value"),
            new Refused(
                menuBody(List.of("a".repeat(65)), List.of()), "hidden_areas", "invalid_value"),
            new Refused(menuBody(List.of(), many), "hidden_screens", "too_many_values"),
            new Refused(missing, "hidden_screens", "required"));
    for (Refused e : refused) {
      ApiResponse r = admin.put("/api/v1/admin/ui/menu", e.body());
      assertThat(r.status()).as(e + " " + r).isEqualTo(400);
      assertThat(details(r)).as(e.toString()).containsEntry(e.field(), e.reason());
    }
    // The refused requests changed nothing.
    assertThat(viewer.get("/api/v1/ui/menu").json().path("data").path("hidden_screens").toString())
        .isEqualTo("[\"compare\",\"reports\"]");
    ApiResponse reset = admin.put("/api/v1/admin/ui/menu", menuBody(List.of(), List.of()));
    assertThat(reset.status()).isEqualTo(200);
  }

  // --- helpers ---

  private static Map<String, Object> menuBody(List<String> areas, List<String> screens) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("hidden_areas", areas);
    m.put("hidden_screens", screens);
    return m;
  }

  private static ActiveTransactionSnapshot summary(
      FakeAgent agent, int total, List<Integer> elapsed) {
    return agent.batches().active(List.of(), total).toBuilder()
        .setSummaryOnly(true)
        .setTruncated(false)
        .addAllElapsedMs(elapsed)
        .build();
  }

  private static void ack(CallResult r) {
    assertThat(r.ackStatus()).as(r.toString()).isEqualTo(AckStatus.ACK_OK);
  }

  private static String id(TransactionRecord tx) {
    return Long.toUnsignedString(tx.getTxId());
  }

  private static int indexOf(JsonNode array, String value) {
    for (int i = 0; i < array.size(); i++) {
      if (array.get(i).asString().equals(value)) {
        return i;
      }
    }
    throw new AssertionError(value + " not in " + array);
  }

  private String range() {
    Instant now = Instant.ofEpochMilli(stack.clock.millis());
    return "from=" + now.minus(Duration.ofMinutes(10)) + "&to=" + now.plus(Duration.ofMinutes(1));
  }

  private String xlogPath(int app, String extra) {
    return "/api/v1/apps/" + app + "/xlog?" + range() + extra;
  }

  private String groupsPath(int app, String extra) {
    return "/api/v1/apps/" + app + "/xlog/groups?" + range() + extra;
  }

  private JsonNode groupsData(int app, String extra) {
    ApiResponse r = viewer.get(groupsPath(app, extra));
    assertThat(r.status()).as(extra + " " + r).isEqualTo(200);
    return r.json().path("data");
  }

  private ApiResponse summary(int app, Map<String, Object> y) {
    Map<String, Object> body = new LinkedHashMap<>(rangeBody());
    body.putAll(y);
    return viewer.post("/api/v1/apps/" + app + "/xlog/summary", body);
  }

  private JsonNode summaryData(int app, Map<String, Object> y) {
    ApiResponse r = summary(app, y);
    assertThat(r.status()).as(y + " " + r).isEqualTo(200);
    return r.json().path("data");
  }

  private ApiResponse searchResponse(int app, Map<String, Object> filters) {
    Map<String, Object> body = new LinkedHashMap<>(rangeBody());
    body.put("filters", filters);
    return viewer.post("/api/v1/apps/" + app + "/transactions/search", body);
  }

  private JsonNode search(int app, Map<String, Object> filters) {
    ApiResponse r = searchResponse(app, filters);
    assertThat(r.status()).as(filters + " " + r).isEqualTo(200);
    return r.json();
  }

  private Map<String, Object> rangeBody() {
    Instant now = Instant.ofEpochMilli(stack.clock.millis());
    return Map.of(
        "from",
        now.minus(Duration.ofMinutes(10)).toString(),
        "to",
        now.plus(Duration.ofMinutes(1)).toString());
  }

  private void awaitXlog(int app, int expected) throws InterruptedException {
    long deadline = System.nanoTime() + WAIT.toNanos();
    int seen = 0;
    while (System.nanoTime() < deadline) {
      ApiResponse r = viewer.get(xlogPath(app, ""));
      assertThat(r.status()).as(r.toString()).isEqualTo(200);
      seen = r.json().path("data").path("tx_id").size();
      if (seen >= expected) {
        return;
      }
      TimeUnit.MILLISECONDS.sleep(500);
    }
    throw new AssertionError("xlog of app " + app + ": " + seen + " of " + expected);
  }

  private static Map<String, String> details(ApiResponse r) {
    Map<String, String> out = new LinkedHashMap<>();
    for (JsonNode d : r.json().path("error").path("details")) {
      out.put(d.path("field").asString(), d.path("reason").asString());
    }
    return out;
  }
}
