/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.proto.v1.ByeReason;
import io.argos.proto.v1.TransactionRecord;
import io.argos.server.alert.engine.ActiveAlert;
import io.argos.server.alert.engine.AlertEngine;
import io.argos.server.alert.engine.AlertState;
import io.argos.server.alert.engine.UnitState;
import io.argos.server.auth.Role;
import io.argos.server.session.InstanceStateTracker;
import io.argos.server.session.InstanceStateWriter;
import io.argos.server.session.SessionRegistry;
import io.argos.server.session.api.InstanceState;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.MutableClock;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.fakeagent.AgentTokens;
import io.argos.server.testing.fakeagent.FakeAgent;
import io.argos.server.testing.ws.WsTestClient;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * The alert engine with the instance states and the warm-up grace over the whole server (gRPC
 * session, monitor, ingest, engine) on real PostgreSQL and ClickHouse, with the server clock moved
 * by hand (S-17 automatic part, F-S25): an {@code AgentBye} followed by a reconnect within 5
 * minutes fires no "instance down" alert, an instance that does not come back fires it (and its
 * reconnect resolves it, restored from {@code alert_states} after a server restart), and the p95
 * rule is not evaluated during the 3-minute warm-up of a new agent epoch. ADR-0011 C-320/C-321: a
 * stream end fires {@code instance_down} 15 s later, never at its STALE suspicion; a rule's {@code
 * for} delays the event rules; {@code instance_busy} fires on BUSY and resolves on recovery.
 */
@Tag("integration")
@Tag("req:F-S25")
@Tag("req:S-17")
class AlertInstanceStateIT {

  private static final MutableClock CLOCK = new MutableClock();
  private static AlertStack stack;

  @BeforeAll
  static void start() {
    stack = AlertStack.start(CLOCK);
  }

  @AfterAll
  static void stop() {
    if (stack != null) {
      stack.close();
    }
  }

  private static InstanceState state(int instanceId) {
    return stack.server.bean(InstanceStateTracker.class).state(instanceId);
  }

  /**
   * An {@code AgentBye} the server has handled (its {@code stop} event), then the session's end.
   */
  private static void bye(FakeAgent a, int id) throws Exception {
    long stops = stopEvents(id);
    a.sendBye(ByeReason.SHUTDOWN);
    a.completeSession();
    Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> stopEvents(id) > stops);
    a.cancelSession();
    Awaitility.await()
        .atMost(10, TimeUnit.SECONDS)
        .until(() -> stack.server.bean(SessionRegistry.class).find(id).isEmpty());
  }

  private static long stopEvents(int id) throws Exception {
    assertThat(stack.server.bean(InstanceStateWriter.class).flush()).isTrue();
    return (Long)
        stack
            .rows("SELECT count(*) FROM argos.events WHERE instance_id = ? AND type = 'stop'", id)
            .get(0)
            .get(0);
  }

  private static AlertState unitState(UUID rule, String unit) {
    UnitState s = stack.engine().state(rule, unit);
    return s == null ? AlertState.OK : s.state();
  }

  @Test
  @DisplayName(
      "T-SV-023 AgentBye then a reconnect after 4:59: no instance-down alert (no event, OK);"
          + " without a reconnect DOWN at 5:00 fires it (alert_events, alert_states, active"
          + " alerts, WebSocket alert push), ACK stops it (FIRING only), the state survives a"
          + " restart and the reconnect resolves it")
  @Tag("req:F-S26")
  void byeGraceNoDownAlert() throws Exception {
    AgentTokens.IssuedToken token = stack.app("alert-bye");
    stack.engine().housekeepingNow();
    UUID rule = stack.templateRule(token.appId(), "instance_down");
    int id;
    try (FakeAgent a = stack.agent(token, "alert-bye", "host-b:8080")) {
      assertThat(a.connect().accepted()).isTrue();
      id = a.instanceId();
      assertThat(a.heartbeatRound(Duration.ofSeconds(5))).isPresent();
      bye(a, id);
    }
    for (int s = 0; s < 29; s++) {
      CLOCK.advance(Duration.ofSeconds(10));
      stack.tick();
    }
    CLOCK.advance(Duration.ofSeconds(9));
    stack.tick();
    assertThat(state(id)).isEqualTo(InstanceState.UP);
    String unit = "instance:" + id;
    try (FakeAgent again = stack.agent(token, "alert-bye", "host-b:8080")) {
      assertThat(again.connect().accepted()).isTrue();
      assertThat(again.instanceId()).isEqualTo(id);
      // 5 s heartbeats (C-320): the monitor also ticks on its own, so the clock never moves past
      // the 12 s suspicion between two heartbeats.
      for (int s = 0; s < 24; s++) {
        CLOCK.advance(Duration.ofSeconds(5));
        assertThat(again.heartbeatRound(Duration.ofSeconds(5))).isPresent();
        stack.tick();
        stack.engine().evaluateNow();
      }
      assertThat(unitState(rule, unit)).isEqualTo(AlertState.OK);
      assertThat(stack.events(rule)).as("no instance-down event across the restart").isEmpty();
      bye(again, id);
    }
    CLOCK.advance(Duration.ofSeconds(299));
    stack.tick();
    stack.engine().evaluateNow();
    assertThat(unitState(rule, unit)).isEqualTo(AlertState.OK);
    TestUsers.TestUser viewer = new TestUsers(stack.env).create(Role.VIEWER);
    ApiTestClient client = stack.server.client();
    assertThat(client.login(viewer.username(), viewer.password()).status()).isEqualTo(200);
    try (WsTestClient ws = WsTestClient.open(client)) {
      ws.subscribe("al", "alert", "{\"env\":\"prod\"}");
      ws.expect("ack", "al", Duration.ofSeconds(5));
      // The ack precedes the bus subscription (14 §5.1); frames are handled in order, so the pong
      // of a later ping proves the subscription is attached.
      ws.ping(1);
      ws.expect("pong", null, Duration.ofSeconds(5));
      CLOCK.advance(Duration.ofSeconds(1));
      stack.tick();
      assertThat(state(id)).isEqualTo(InstanceState.DOWN);
      stack.engine().evaluateNow();
      assertThat(unitState(rule, unit)).isEqualTo(AlertState.FIRING);
      assertThat(stack.events(rule)).containsExactly("FIRING");
      WsTestClient.Frame push =
          ws.await(
                  f ->
                      "push".equals(f.op())
                          && "alert".equals(f.json().path("topic").asString())
                          && rule.toString()
                              .equals(
                                  f.json()
                                      .path("data")
                                      .path("event")
                                      .path("rule")
                                      .path("id")
                                      .asString()),
                  Duration.ofSeconds(5))
              .orElseThrow(() -> new AssertionError("no alert push: " + ws.frames()));
      assertThat(push.json().path("data").path("event").path("state").asString())
          .isEqualTo("FIRING");
      assertThat(push.json().path("data").path("event").path("app").path("id").asInt())
          .isEqualTo(token.appId());
      // C-228 (2): every push carries the reason of its transition, the alert_events value.
      JsonNode pushed = push.json().path("data").path("event");
      assertThat(pushed.path("reason").asString())
          .as("push reason = alert_events.reason of the same event")
          .isEqualTo("condition")
          .isEqualTo(
              stack
                  .rows(
                      "SELECT reason FROM argos.alert_events WHERE id = ?",
                      UUID.fromString(pushed.path("event_id").asString()))
                  .get(0)
                  .get(0));
    }
    assertThat(
            stack.rows(
                "SELECT state, severity, target_kind, target_id FROM argos.alert_states"
                    + " WHERE rule_id = ? AND unit_key = ?",
                rule,
                unit))
        .containsExactly(List.of("FIRING", "critical", "instance", (long) id));
    List<ActiveAlert> active = new ArrayList<>(stack.engine().activeAlerts());
    assertThat(active)
        .filteredOn(x -> x.ruleId().equals(rule))
        .singleElement()
        .satisfies(
            x -> {
              assertThat(x.appId()).isEqualTo(token.appId());
              assertThat(x.appName()).isEqualTo("alert-bye");
              assertThat(x.severity()).isEqualTo("critical");
              assertThat(x.state()).isEqualTo("FIRING");
              assertThat(x.targetType()).isEqualTo("instance");
              assertThat(x.targetName()).isEqualTo("host-b:8080");
              assertThat(x.deeplink())
                  .startsWith(
                      stack.server.baseUrl()
                          + "/apps/"
                          + token.appId()
                          + "/dashboard?env=prod&from=")
                  .contains("&f.instance=" + id + "&alert=" + x.eventId());
            });

    UUID firing =
        active.stream().filter(x -> x.ruleId().equals(rule)).findFirst().orElseThrow().eventId();
    CLOCK.advance(Duration.ofSeconds(1));
    assertThat(stack.engine().ack(firing, viewer.id(), viewer.username(), "checking the host"))
        .isEqualTo(AlertEngine.AckResult.ACKED);
    assertThat(stack.engine().ack(firing, viewer.id(), viewer.username(), null))
        .as("ACK of an ACKED alert")
        .isEqualTo(AlertEngine.AckResult.NOT_FIRING);
    assertThat(stack.engine().ack(UUID.randomUUID(), viewer.id(), viewer.username(), null))
        .isEqualTo(AlertEngine.AckResult.NOT_FOUND);
    assertThat(
            stack.rows(
                "SELECT to_state, acked_by, ack_note FROM argos.alert_events WHERE rule_id = ?"
                    + " AND to_state = 'ACKED'",
                rule))
        .containsExactly(List.of("ACKED", viewer.id(), "checking the host"));
    assertThat(stack.engine().activeAlerts())
        .filteredOn(x -> x.ruleId().equals(rule))
        .singleElement()
        .satisfies(
            x -> {
              assertThat(x.state()).isEqualTo("ACKED");
              assertThat(x.eventId()).isEqualTo(firing);
              assertThat(x.ackedByName()).isEqualTo(viewer.username());
              assertThat(x.note()).isEqualTo("checking the host");
            });

    stack.restartServer();
    assertThat(unitState(rule, unit)).as("restored from alert_states").isEqualTo(AlertState.ACKED);
    try (FakeAgent back = stack.agent(token, "alert-bye", "host-b:8080")) {
      assertThat(back.connect().accepted()).isTrue();
      Awaitility.await()
          .atMost(20, TimeUnit.SECONDS)
          .until(
              () -> {
                stack.engine().evaluateNow();
                return unitState(rule, unit) == AlertState.OK
                    || unitState(rule, unit) == AlertState.RESOLVED;
              });
      assertThat(stack.events(rule)).containsExactly("FIRING", "ACKED", "RESOLVED");
      bye(back, id);
    }
  }

  @Test
  @DisplayName(
      "T-SV-023 warm-up: slow requests (p95 20 s, 30 per minute) during the first 3 minutes of a"
          + " new agent epoch do not evaluate the p95 rule (no PENDING); after 3 minutes the same"
          + " traffic does")
  void warmupGrace() throws Exception {
    AgentTokens.IssuedToken token = stack.app("alert-warm");
    stack.engine().housekeepingNow();
    UUID rule = stack.templateRule(token.appId(), "p95_latency");
    keepLive();
    try (FakeAgent a = stack.agent(token, "alert-warm", "host-w:8080")) {
      assertThat(a.connect().accepted()).isTrue();
      beat(a, Duration.ofSeconds(60));
      slowTraffic(a);
      stack.engine().evaluateNow();
      assertThat(unitState(rule, "app")).as("within the 3-minute warm-up").isEqualTo(AlertState.OK);
      assertThat(stack.events(rule)).isEmpty();

      beat(a, Duration.ofSeconds(121));
      assertThat(a.heartbeatRound(Duration.ofSeconds(5))).isPresent();
      slowTraffic(a);
      stack.engine().evaluateNow();
      assertThat(unitState(rule, "app")).isEqualTo(AlertState.PENDING);
      assertThat(stack.events(rule)).containsExactly("PENDING");
      bye(a, a.instanceId());
    }
  }

  @Test
  @DisplayName(
      "T-SV-023 no_data ignore instance units whose instance is gone resolve (C-226 (12)): a"
          + " FIRING unit of a deleted instance at the next housekeeping, a FIRING unit of an"
          + " instance without a session when it becomes DOWN (alert_events RESOLVED, value"
          + " null); a stored UP instance without a session keeps FIRING")
  void targetGoneResolves() throws Exception {
    AgentTokens.IssuedToken token = stack.app("alert-gone");
    stack.engine().housekeepingNow();
    // Active transactions: instance units, no_data ignore (the default).
    UUID rule = stack.templateRule(token.appId(), "active_transactions");
    assertThat(
            stack.rows(
                "SELECT spec->>'evaluation_unit', coalesce(spec->>'no_data', 'ignore')"
                    + " FROM argos.alert_rules WHERE id = ?",
                rule))
        .containsExactly(List.of("instance", "ignore"));
    int id;
    try (FakeAgent a = stack.agent(token, "alert-gone", "host-g:8080")) {
      assertThat(a.connect().accepted()).isTrue();
      id = a.instanceId();
      assertThat(a.heartbeatRound(Duration.ofSeconds(5))).isPresent();
      bye(a, id);
    }
    int deleted = 2_000_000_000;
    String unit = "instance:" + id;
    String deletedUnit = "instance:" + deleted;
    firingRow(rule, token.appId(), unit, id);
    firingRow(rule, token.appId(), deletedUnit, deleted);
    stack.restartServer();
    // (The engine's own first housekeeping may already have resolved the deleted one.)
    assertThat(unitState(rule, unit)).as("restored").isEqualTo(AlertState.FIRING);

    stack.engine().housekeepingNow();
    stack.engine().evaluateNow();
    assertThat(unitState(rule, deletedUnit)).as("deleted instance").isEqualTo(AlertState.RESOLVED);
    assertThat(unitState(rule, unit))
        .as("stored UP, no session yet: not gone")
        .isEqualTo(AlertState.FIRING);

    // The restored instance does not reconnect: DOWN after the 60 s startup grace, without STALE
    // first (12 §4.2, ADR-0011 C-320; was STALE after 60 s, DOWN after 180 s).
    for (int s = 0; s < 19 && state(id) != InstanceState.DOWN; s++) {
      CLOCK.advance(Duration.ofSeconds(10));
      stack.tick();
    }
    assertThat(state(id)).isEqualTo(InstanceState.DOWN);
    stack.engine().evaluateNow();
    assertThat(unitState(rule, unit)).as("DOWN instance").isEqualTo(AlertState.RESOLVED);
    assertThat(
            stack.rows(
                "SELECT target_id, from_state, to_state, value FROM argos.alert_events"
                    + " WHERE rule_id = ? ORDER BY target_id",
                rule))
        .containsExactly(
            Arrays.asList((long) id, "FIRING", "RESOLVED", null),
            Arrays.asList((long) deleted, "FIRING", "RESOLVED", null));
    assertThat(stack.engine().activeAlerts()).noneMatch(x -> x.ruleId().equals(rule));
  }

  @Test
  @DisplayName(
      "T-SV-023a instance_down alerts resolve as target_gone when the instance is archived"
          + " (C-236 (2), 12 §4.2): a DOWN instance keeps its FIRING alert across housekeeping;"
          + " once archived the next housekeeping resolves it (alert_events RESOLVED, reason"
          + " target_gone) and it leaves the active alerts")
  @Tag("req:C-236")
  void instanceDownArchivedResolves() throws Exception {
    AgentTokens.IssuedToken token = stack.app("alert-archived");
    stack.engine().housekeepingNow();
    UUID rule = stack.templateRule(token.appId(), "instance_down");
    int id;
    try (FakeAgent a = stack.agent(token, "alert-archived", "host-x:8080")) {
      assertThat(a.connect().accepted()).isTrue();
      id = a.instanceId();
      assertThat(a.heartbeatRound(Duration.ofSeconds(5))).isPresent();
      bye(a, id);
    }
    // The Bye grace is 5 minutes (12 §4.2): DOWN afterwards fires instance_down.
    for (int s = 0; s < 40 && state(id) != InstanceState.DOWN; s++) {
      CLOCK.advance(Duration.ofSeconds(10));
      stack.tick();
    }
    assertThat(state(id)).isEqualTo(InstanceState.DOWN);
    String unit = "instance:" + id;
    Awaitility.await()
        .atMost(20, TimeUnit.SECONDS)
        .until(
            () -> {
              stack.engine().evaluateNow();
              return unitState(rule, unit) == AlertState.FIRING;
            });

    // DOWN (live state and stored state) is what fires it, never what resolves it.
    stack.engine().housekeepingNow();
    stack.engine().evaluateNow();
    assertThat(unitState(rule, unit)).as("DOWN, not archived").isEqualTo(AlertState.FIRING);

    try (Connection c = stack.env.connect(PgAccount.APP);
        PreparedStatement ps =
            c.prepareStatement("UPDATE argos.instances SET archived_at = now() WHERE id = ?")) {
      ps.setInt(1, id);
      assertThat(ps.executeUpdate()).isEqualTo(1);
    }
    CLOCK.advance(Duration.ofSeconds(1));
    stack.engine().housekeepingNow();
    assertThat(unitState(rule, unit)).as("archived").isEqualTo(AlertState.RESOLVED);
    assertThat(
            stack.rows(
                "SELECT target_id, to_state, reason FROM argos.alert_events"
                    + " WHERE rule_id = ? ORDER BY ts, to_state",
                rule))
        .containsExactly(
            Arrays.asList((long) id, "FIRING", "condition"),
            Arrays.asList((long) id, "RESOLVED", "target_gone"));
    assertThat(stack.engine().activeAlerts()).noneMatch(x -> x.ruleId().equals(rule));
  }

  @Test
  @Tag("req:C-321")
  @Tag("req:C-320")
  @DisplayName(
      "T-SV-394a,d a stream that ends without Bye: STALE at once fires nothing (no event, OK);"
          + " DOWN 15 s later fires instance_down; [jp0-liveness] stream_end STALE, DOWN and FIRING"
          + " offsets")
  void streamEndFiresAfter15s() throws Exception {
    AgentTokens.IssuedToken token = stack.app("alert-close");
    stack.engine().housekeepingNow();
    UUID rule = stack.templateRule(token.appId(), "instance_down");
    UUID busyRule = stack.templateRule(token.appId(), "instance_busy");
    int id;
    long endAt;
    try (FakeAgent a = stack.agent(token, "alert-close", "host-c:8080")) {
      assertThat(a.connect().accepted()).isTrue();
      id = a.instanceId();
      assertThat(a.heartbeatRound(Duration.ofSeconds(5))).isPresent();
      endAt = CLOCK.millis();
      a.cancelSession();
      Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> state(id) == InstanceState.STALE);
    }
    String unit = "instance:" + id;
    long staleMs = CLOCK.millis() - endAt;
    stack.engine().evaluateNow();
    assertThat(unitState(rule, unit)).as("T-SV-394d STALE: no alert").isEqualTo(AlertState.OK);
    CLOCK.advance(Duration.ofSeconds(14));
    stack.tick();
    stack.engine().evaluateNow();
    assertThat(state(id)).isEqualTo(InstanceState.STALE);
    assertThat(unitState(rule, unit)).isEqualTo(AlertState.OK);
    assertThat(stack.events(rule)).as("no event while suspected").isEmpty();
    CLOCK.advance(Duration.ofSeconds(1));
    stack.tick();
    assertThat(state(id)).isEqualTo(InstanceState.DOWN);
    long downMs = CLOCK.millis() - endAt;
    Awaitility.await()
        .atMost(20, TimeUnit.SECONDS)
        .until(
            () -> {
              stack.engine().evaluateNow();
              return unitState(rule, unit) == AlertState.FIRING;
            });
    long firingMs = CLOCK.millis() - endAt;
    System.out.printf(
        java.util.Locale.ROOT,
        "[jp0-liveness] scenario=stream_end stale_ms=%d down_ms=%d firing_ms=%d%n",
        staleMs,
        downMs,
        firingMs);
    assertThat(downMs).isEqualTo(15_000);
    assertThat(stack.events(rule)).containsExactly("FIRING");
    assertThat(stack.events(busyRule)).as("instance_busy stays quiet").isEmpty();
  }

  @Test
  @Tag("req:C-321")
  @DisplayName(
      "T-SV-394b an instance_down rule with for: 30s waits PENDING: a 20 s cut (DOWN 15 s after the"
          + " stream end, back 5 s later) clears without FIRING or notification; a DOWN that lasts"
          + " 30 s fires it")
  void forDelaysInstanceDown() throws Exception {
    AgentTokens.IssuedToken token = stack.app("alert-for");
    stack.engine().housekeepingNow();
    UUID rule = stack.templateRule(token.appId(), "instance_down");
    stack.rows(
        "UPDATE argos.alert_rules SET spec = jsonb_set(spec, '{for}', '\"30s\"') WHERE id = ?"
            + " RETURNING id",
        rule);
    stack.engine().reload();
    int id;
    try (FakeAgent a = stack.agent(token, "alert-for", "host-f:8080")) {
      assertThat(a.connect().accepted()).isTrue();
      id = a.instanceId();
      assertThat(a.heartbeatRound(Duration.ofSeconds(5))).isPresent();
      a.cancelSession();
      Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> state(id) == InstanceState.STALE);
      CLOCK.advance(Duration.ofSeconds(15));
      stack.tick();
      assertThat(state(id)).isEqualTo(InstanceState.DOWN);
      String unit = "instance:" + id;
      Awaitility.await()
          .atMost(20, TimeUnit.SECONDS)
          .until(
              () -> {
                stack.engine().evaluateNow();
                return unitState(rule, unit) == AlertState.PENDING;
              });
      CLOCK.advance(Duration.ofSeconds(5));
      stack.engine().evaluateNow();
      assertThat(unitState(rule, unit)).isEqualTo(AlertState.PENDING);
      assertThat(a.connect().accepted()).as("back 20 s after the cut").isTrue();
      Awaitility.await()
          .atMost(20, TimeUnit.SECONDS)
          .until(
              () -> {
                stack.engine().evaluateNow();
                return unitState(rule, unit) == AlertState.OK;
              });
      assertThat(stack.events(rule)).containsExactly("PENDING", "OK");

      a.cancelSession();
      Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> state(id) == InstanceState.STALE);
      CLOCK.advance(Duration.ofSeconds(15));
      stack.tick();
      assertThat(state(id)).isEqualTo(InstanceState.DOWN);
      Awaitility.await()
          .atMost(20, TimeUnit.SECONDS)
          .until(
              () -> {
                stack.engine().evaluateNow();
                return unitState(rule, unit) == AlertState.PENDING;
              });
      CLOCK.advance(Duration.ofSeconds(29));
      stack.engine().evaluateNow();
      assertThat(unitState(rule, unit)).isEqualTo(AlertState.PENDING);
      CLOCK.advance(Duration.ofSeconds(1));
      stack.engine().evaluateNow();
      assertThat(unitState(rule, unit)).isEqualTo(AlertState.FIRING);
      assertThat(stack.events(rule)).containsExactly("PENDING", "OK", "PENDING", "FIRING");
    }
  }

  @Test
  @Tag("req:C-321")
  @DisplayName(
      "T-SV-394c the recommended instance_busy rule fires a warning when the instance becomes BUSY"
          + " (GC evidence, 12 s without a heartbeat) and resolves on the recovering heartbeat;"
          + " instance_down stays quiet")
  void busyFiresAndResolves() throws Exception {
    AgentTokens.IssuedToken token = stack.app("alert-busy");
    stack.engine().housekeepingNow();
    UUID busyRule = stack.templateRule(token.appId(), "instance_busy");
    UUID downRule = stack.templateRule(token.appId(), "instance_down");
    try (FakeAgent a = stack.agent(token, "alert-busy", "host-y:8080")) {
      assertThat(a.connect().accepted()).isTrue();
      int id = a.instanceId();
      assertThat(a.heartbeatRound(Duration.ofSeconds(5), hb -> hb.setGcPauseMaxMs(3_000)))
          .isPresent();
      CLOCK.advance(Duration.ofSeconds(12));
      stack.tick();
      assertThat(state(id)).isEqualTo(InstanceState.BUSY);
      String unit = "instance:" + id;
      Awaitility.await()
          .atMost(20, TimeUnit.SECONDS)
          .until(
              () -> {
                stack.engine().evaluateNow();
                return unitState(busyRule, unit) == AlertState.FIRING;
              });
      assertThat(
              stack.rows(
                  "SELECT severity FROM argos.alert_states WHERE rule_id = ? AND unit_key = ?",
                  busyRule,
                  unit))
          .containsExactly(List.of("warn"));
      CLOCK.advance(Duration.ofSeconds(6));
      assertThat(
              a.heartbeatRound(
                  Duration.ofSeconds(5), hb -> hb.setGcPauseMaxMs(17_000).setEarly(true)))
          .isPresent();
      assertThat(state(id)).isEqualTo(InstanceState.UP);
      Awaitility.await()
          .atMost(20, TimeUnit.SECONDS)
          .until(
              () -> {
                stack.engine().evaluateNow();
                return unitState(busyRule, unit) == AlertState.RESOLVED;
              });
      assertThat(stack.events(busyRule)).containsExactly("FIRING", "RESOLVED");
      assertThat(stack.events(downRule)).isEmpty();
      bye(a, id);
    }
  }

  /** A FIRING {@code alert_states} row of an instance unit (restored at the next start). */
  private static void firingRow(UUID rule, int appId, String unit, int instanceId)
      throws Exception {
    try (Connection c = stack.env.connect(PgAccount.APP);
        PreparedStatement ps =
            c.prepareStatement(
                "INSERT INTO argos.alert_states (rule_id, unit_key, app_id, env, target_kind,"
                    + " target_id, target_name, state, severity, state_since, pending_since,"
                    + " firing_since, last_notified_at, event_id, event_ts, value, threshold)"
                    + " VALUES (?, ?, ?, 'prod', 'instance', ?, 'gone', 'FIRING', 'critical',"
                    + " ?, ?, ?, ?, ?, ?, 0.9, 0.8)")) {
      Timestamp at = new Timestamp(CLOCK.millis());
      ps.setObject(1, rule);
      ps.setString(2, unit);
      ps.setInt(3, appId);
      ps.setLong(4, instanceId);
      ps.setTimestamp(5, at);
      ps.setTimestamp(6, at);
      ps.setTimestamp(7, at);
      ps.setTimestamp(8, at);
      ps.setObject(9, UUID.randomUUID());
      ps.setTimestamp(10, at);
      assertThat(ps.executeUpdate()).isEqualTo(1);
    }
  }

  /** Moves the server clock to the real time at least (records count as live within 5 s). */
  private static void keepLive() {
    long behind = System.currentTimeMillis() + 1_000 - CLOCK.millis();
    if (behind > 0) {
      CLOCK.advance(Duration.ofMillis(behind));
    }
  }

  /**
   * {@link #keepLive()} in steps of at most 5 s with {@code a} heartbeating (C-320: a live session
   * silent for 20 s is DOWN and closed).
   */
  private static void keepLive(FakeAgent a) {
    long behind = System.currentTimeMillis() + 1_000 - CLOCK.millis();
    if (behind > 0) {
      beat(a, Duration.ofMillis(behind));
    }
  }

  /** Moves the server clock by {@code total} in steps of at most 5 s, {@code a} heartbeating. */
  private static void beat(FakeAgent a, Duration total) {
    long left = total.toMillis();
    while (left > 0) {
      long step = Math.min(5_000, left);
      CLOCK.advance(Duration.ofMillis(step));
      left -= step;
      assertThat(a.heartbeatRound(Duration.ofSeconds(5))).isPresent();
    }
  }

  /** 30 transactions of 20 s that ended now, and the wait for the alert windows to have them. */
  private static void slowTraffic(FakeAgent a) {
    keepLive(a);
    long before = stack.xlogPoints();
    long now = a.clock().nowMs();
    List<TransactionRecord> txs = new ArrayList<>();
    for (int i = 0; i < 30; i++) {
      txs.add(a.records().http("GET /slow", now - 20_000 - i, 20_000_000).build());
    }
    assertThat(a.sendTransactions(a.batches().transactions(txs)).ok()).isTrue();
    Awaitility.await().atMost(30, TimeUnit.SECONDS).until(() -> stack.xlogPoints() >= before + 30);
    AlertEngine engine = stack.engine();
    assertThat(engine).isNotNull();
  }
}
