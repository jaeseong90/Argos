/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.session;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.proto.v1.AgentEvent;
import io.argos.proto.v1.AgentEventType;
import io.argos.proto.v1.ByeReason;
import io.argos.proto.v1.CloseReason;
import io.argos.proto.v1.HeartbeatAck;
import io.argos.server.session.api.InstanceState;
import io.argos.server.session.api.InstanceStateChange;
import io.argos.server.testing.auth.MutableClock;
import io.argos.server.testing.fakeagent.AgentTokens;
import io.argos.server.testing.fakeagent.FakeAgent;
import io.argos.server.testing.fakeagent.HelloResult;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationListener;
import org.springframework.context.PayloadApplicationEvent;
import tools.jackson.databind.JsonNode;

/**
 * The instance state machine of 12 §4.2 over the whole server (gRPC session, the monitor, the
 * PostgreSQL writer, the query API) on real PostgreSQL and ClickHouse, with the server clock moved
 * by hand ({@link MutableClock}; the fake agents' clocks follow it, so no clock skew): {@code
 * instances.status}, {@code events} rows {@code type = 'state'}, the REST instance state, {@code
 * argos_instances{state}} and the {@code HeartbeatAck} state; the {@code AgentBye} grace (S-17).
 */
@Tag("integration")
@Tag("req:F-S28")
class InstanceStateIT {

  private static final MutableClock CLOCK = new MutableClock();
  private static final List<InstanceStateChange> CHANGES = new CopyOnWriteArrayList<>();
  private static StateStack stack;

  @BeforeAll
  static void start() {
    stack = StateStack.start(CLOCK);
    stack
        .server
        .context()
        .addApplicationListener(
            (ApplicationListener<PayloadApplicationEvent<InstanceStateChange>>)
                e -> CHANGES.add(e.getPayload()));
  }

  @AfterAll
  static void stop() {
    if (stack != null) {
      stack.close();
    }
  }

  private static double gauge(String state) {
    return stack
        .server
        .bean(MeterRegistry.class)
        .get("argos.instances")
        .tag("state", state)
        .gauge()
        .value();
  }

  @Test
  @Tag("req:C-320")
  @DisplayName(
      "T-SV-022, T-SV-392a,b,c,e heartbeats stop: STALE at 12 s, DOWN at 20 s (C-320; were 60 s and"
          + " 180 s) with instances.status and status_cause heartbeat_missed, state events with"
          + " session_lost and cause, REST state, argos_instances; the server closes the session"
          + " (LIVENESS_TIMEOUT) and a reconnect is UP again; the heartbeat interval is 5 s")
  void silence() throws Exception {
    AgentTokens.IssuedToken token = stack.token("state-silence");
    int id;
    long epoch;
    try (FakeAgent a = stack.agent(token, "state-silence", "host-a:8080", Duration.ZERO)) {
      epoch = a.helloTemplate().getAgentEpoch();
      HelloResult hello = a.connect();
      assertThat(hello.accepted()).isTrue();
      assertThat(a.serverHello().orElseThrow().getHeartbeatIntervalS())
          .as("T-SV-392e")
          .isEqualTo(5);
      id = a.instanceId();
      HeartbeatAck ack = a.heartbeatRound(Duration.ofSeconds(5)).orElseThrow();
      assertThat(ack.getState()).isEqualTo(io.argos.proto.v1.InstanceState.UP);
      stack.flush();
      assertThat(stack.stored(id).status()).isEqualTo("UP");
      assertThat(stack.stored(id).statusCause()).isNull();
      assertThat(stack.stored(id).lastSeenAt()).isNotNull();
      assertThat(stack.restState(token.appId(), id)).isEqualTo("UP");
      double upBefore = gauge("UP");
      assertThat(upBefore).isGreaterThanOrEqualTo(1);

      CLOCK.advance(Duration.ofSeconds(11));
      stack.tick();
      assertThat(stack.state(id)).isEqualTo(InstanceState.UP);
      CLOCK.advance(Duration.ofSeconds(1));
      stack.tick();
      assertThat(stack.state(id)).isEqualTo(InstanceState.STALE);
      stack.flush();
      assertThat(stack.stored(id).status()).isEqualTo("STALE");
      assertThat(stack.stored(id).statusCause()).as("T-SV-392c").isEqualTo("heartbeat_missed");
      assertThat(stack.restState(token.appId(), id)).isEqualTo("STALE");
      InstanceStateTracker tracker = stack.server.bean(InstanceStateTracker.class);
      assertThat(gauge("STALE"))
          .isGreaterThanOrEqualTo(1)
          .isEqualTo((double) tracker.counts().get(InstanceState.STALE));
      assertThat(gauge("UP")).isEqualTo((double) tracker.counts().get(InstanceState.UP));

      CLOCK.advance(Duration.ofSeconds(7));
      stack.tick();
      assertThat(stack.state(id)).isEqualTo(InstanceState.STALE);
      CLOCK.advance(Duration.ofSeconds(1));
      stack.tick();
      assertThat(stack.state(id)).isEqualTo(InstanceState.DOWN);
      stack.flush();
      assertThat(stack.stored(id).status()).isEqualTo("DOWN");
      assertThat(stack.stored(id).statusCause()).isEqualTo("heartbeat_missed");
      assertThat(stack.restState(token.appId(), id)).isEqualTo("DOWN");
      Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> a.sessionClose().isPresent());
      assertThat(a.sessionClose().orElseThrow().getReason())
          .as("T-SV-391a")
          .isEqualTo(CloseReason.LIVENESS_TIMEOUT);
      assertThat(stack.server.bean(SessionRegistry.class).find(id)).isEmpty();
    }
    // The same agent process reconnects after LIVENESS_TIMEOUT (its agent_epoch): no new start.
    try (FakeAgent back =
        stack.agent(
            token, "state-silence", "host-a:8080", Duration.ZERO, h -> h.setAgentEpoch(epoch))) {
      assertThat(back.connect().accepted()).isTrue();
      assertThat(back.instanceId()).isEqualTo(id);
      HeartbeatAck up = back.heartbeatRound(Duration.ofSeconds(5)).orElseThrow();
      assertThat(up.getState()).isEqualTo(io.argos.proto.v1.InstanceState.UP);
      stack.flush();
      assertThat(stack.stored(id).status()).isEqualTo("UP");
      assertThat(stack.stored(id).statusCause()).isNull();
      List<StateStack.Event> all = stack.events(id);
      assertThat(all)
          .as(
              "one agent start for the agent process (F-A26, ADR-0010 C-240 (1)), the rest state"
                  + " rows")
          .filteredOn(e -> !e.type().equals("state"))
          .extracting(StateStack.Event::type)
          .containsExactly("start");
      List<StateStack.Event> events = all.stream().filter(e -> e.type().equals("state")).toList();
      assertThat(events).allMatch(e -> e.type().equals("state"));
      assertThat(events)
          .extracting(e -> e.from() + ">" + e.to() + ":" + e.reason() + ":" + e.cause())
          .as("T-SV-392b")
          .containsExactly(
              "DOWN>UP:recovered:null",
              "UP>STALE:session_lost:heartbeat_missed",
              "STALE>DOWN:session_lost:heartbeat_missed",
              "DOWN>UP:recovered:null");
      assertThat(events.get(3).detail())
          .as("jsonb text form puts a space after ':'")
          .containsPattern("\"confirmed_cause\":\\s*\"reconnect\"")
          .contains("\"recovered_after_ms\"");
      assertThat(events).allMatch(e -> e.appId() == token.appId() && "prod".equals(e.env()));
      assertThat(events.get(1).ts()).isEqualTo(events.get(0).ts().plusSeconds(12));
      assertThat(events.get(2).ts()).isEqualTo(events.get(0).ts().plusSeconds(20));
      assertThat(CHANGES)
          .filteredOn(c -> c.instanceId() == id)
          .extracting(InstanceStateChange::to)
          .containsExactly(
              InstanceState.UP, InstanceState.STALE, InstanceState.DOWN, InstanceState.UP);
    }
  }

  @Test
  @Tag("req:C-320")
  @DisplayName(
      "T-SV-392a a stream that ends without AgentBye is STALE (stream_closed) at once and DOWN 15 s"
          + " later; a reconnect inside the 15 s is UP with no DOWN")
  void streamEnd() throws Exception {
    AgentTokens.IssuedToken token = stack.token("state-close");
    int id;
    try (FakeAgent a = stack.agent(token, "state-close", "host-c:8080", Duration.ZERO)) {
      assertThat(a.connect().accepted()).isTrue();
      id = a.instanceId();
      assertThat(a.heartbeatRound(Duration.ofSeconds(5))).isPresent();
      a.cancelSession();
      Awaitility.await()
          .atMost(10, TimeUnit.SECONDS)
          .until(() -> stack.state(id) == InstanceState.STALE);
      stack.flush();
      assertThat(stack.stored(id).statusCause()).isEqualTo("stream_closed");
      CLOCK.advance(Duration.ofSeconds(5));
      stack.tick();
      assertThat(stack.state(id)).isEqualTo(InstanceState.STALE);
      assertThat(a.connect().accepted()).as("reconnect within 15 s").isTrue();
      assertThat(stack.state(id)).isEqualTo(InstanceState.UP);
      a.cancelSession();
      Awaitility.await()
          .atMost(10, TimeUnit.SECONDS)
          .until(() -> stack.state(id) == InstanceState.STALE);
      CLOCK.advance(Duration.ofSeconds(14));
      stack.tick();
      assertThat(stack.state(id)).isEqualTo(InstanceState.STALE);
      CLOCK.advance(Duration.ofSeconds(1));
      stack.tick();
      assertThat(stack.state(id)).isEqualTo(InstanceState.DOWN);
    }
    stack.flush();
    assertThat(stack.events(id))
        .filteredOn(e -> e.type().equals("state"))
        .extracting(e -> e.from() + ">" + e.to() + ":" + e.cause())
        .containsExactly(
            "DOWN>UP:null",
            "UP>STALE:stream_closed",
            "STALE>UP:null",
            "UP>STALE:stream_closed",
            "STALE>DOWN:stream_closed");
    assertThat(stack.stored(id).statusCause()).isEqualTo("stream_closed");
  }

  @Test
  @Tag("req:C-320")
  @DisplayName(
      "T-SV-392a with GC evidence in the heartbeat (a 3 s pause) the silence is BUSY gc_pressure at"
          + " 12 s (REST state BUSY, state_cause, liveness), not DOWN at 20 s; DOWN busy_timeout at"
          + " 60 s")
  void busy() throws Exception {
    AgentTokens.IssuedToken token = stack.token("state-busy");
    try (FakeAgent a = stack.agent(token, "state-busy", "host-g:8080", Duration.ZERO)) {
      assertThat(a.connect().accepted()).isTrue();
      int id = a.instanceId();
      assertThat(
              a.heartbeatRound(
                  Duration.ofSeconds(5),
                  hb ->
                      hb.setGcPauseMaxMs(3_000)
                          .setGcPauseTotalMs(3_200)
                          .setHeapAfterGcPermille(930)))
          .isPresent();
      CLOCK.advance(Duration.ofSeconds(12));
      stack.tick();
      assertThat(stack.state(id)).isEqualTo(InstanceState.BUSY);
      assertThat(stack.restState(token.appId(), id)).isEqualTo("BUSY");
      JsonNode row = instanceRow(token.appId(), id);
      assertThat(row.path("state_cause").asString()).isEqualTo("gc_pressure");
      assertThat(row.path("state_since").isMissingNode()).isFalse();
      assertThat(row.path("liveness").path("gc_pause_max_ms_10m").asLong()).isEqualTo(3_000);
      assertThat(row.path("liveness").path("heap_after_gc_pct").asDouble()).isEqualTo(93.0);
      assertThat(row.path("liveness").path("heartbeat_interval_s").asInt()).isEqualTo(5);
      CLOCK.advance(Duration.ofSeconds(8));
      stack.tick();
      assertThat(stack.state(id)).as("20 s: still busy").isEqualTo(InstanceState.BUSY);
      CLOCK.advance(Duration.ofSeconds(39));
      stack.tick();
      assertThat(stack.state(id)).isEqualTo(InstanceState.BUSY);
      CLOCK.advance(Duration.ofSeconds(1));
      stack.tick();
      assertThat(stack.state(id)).isEqualTo(InstanceState.DOWN);
      stack.flush();
      assertThat(stack.stored(id).statusCause()).isEqualTo("busy_timeout");
      assertThat(stack.events(id))
          .filteredOn(e -> e.type().equals("state"))
          .extracting(e -> e.from() + ">" + e.to() + ":" + e.reason() + ":" + e.cause())
          .containsExactly(
              "DOWN>UP:recovered:null",
              "UP>BUSY:busy:gc_pressure",
              "BUSY>DOWN:session_lost:busy_timeout");
    }
  }

  /** The row of an instance in {@code GET /apps/{appId}/instances}. */
  private static JsonNode instanceRow(int appId, int instanceId) {
    for (JsonNode i : stack.get("/api/v1/apps/" + appId + "/instances")) {
      if (i.path("instance_id").asInt() == instanceId) {
        return i;
      }
    }
    throw new AssertionError("instance " + instanceId + " not listed");
  }

  @Test
  @DisplayName(
      "T-SV-022 KILL_SWITCH_ON makes the instance WARN kill_switch (warn_flags, REST,"
          + " HeartbeatAck), KILL_SWITCH_OFF makes it UP")
  void warnFromAgentEvent() throws Exception {
    AgentTokens.IssuedToken token = stack.token("state-warn");
    try (FakeAgent a = stack.agent(token, "state-warn", "host-w:8080", Duration.ZERO)) {
      assertThat(a.connect().accepted()).isTrue();
      int id = a.instanceId();
      a.sendEvent(AgentEvent.newBuilder().setType(AgentEventType.KILL_SWITCH_ON).build());
      Awaitility.await()
          .atMost(10, TimeUnit.SECONDS)
          .until(() -> stack.state(id) == InstanceState.WARN);
      assertThat(a.heartbeatRound(Duration.ofSeconds(5)).orElseThrow().getState())
          .isEqualTo(io.argos.proto.v1.InstanceState.WARN);
      stack.flush();
      assertThat(stack.stored(id).status()).isEqualTo("WARN");
      assertThat(stack.stored(id).warnFlags()).containsExactly("kill_switch");
      assertThat(stack.restState(token.appId(), id)).isEqualTo("WARN");
      assertThat(gauge("WARN")).isGreaterThanOrEqualTo(1);
      a.sendEvent(AgentEvent.newBuilder().setType(AgentEventType.KILL_SWITCH_OFF).build());
      Awaitility.await()
          .atMost(10, TimeUnit.SECONDS)
          .until(() -> stack.state(id) == InstanceState.UP);
      stack.flush();
      assertThat(stack.stored(id).status()).isEqualTo("UP");
      assertThat(stack.stored(id).warnFlags()).isEmpty();
      assertThat(stack.events(id))
          .filteredOn(e -> e.type().equals("state"))
          .extracting(e -> e.from() + ">" + e.to())
          .containsExactly("DOWN>UP", "UP>WARN", "WARN>UP");
      assertThat(stack.events(id))
          .filteredOn(e -> !e.type().equals("state"))
          .extracting(StateStack.Event::type)
          .containsExactly("start");
    }
  }

  @Test
  @DisplayName(
      "T-SV-023 AgentBye then a reconnect after 4:59: no DOWN (no state event to DOWN, no down"
          + " transition); without a reconnect DOWN at 5:00 (agent_bye)")
  @Tag("req:F-S25")
  @Tag("req:S-17")
  void byeGrace() throws Exception {
    AgentTokens.IssuedToken token = stack.token("state-bye");
    int id;
    try (FakeAgent a = stack.agent(token, "state-bye", "host-b:8080", Duration.ZERO)) {
      assertThat(a.connect().accepted()).isTrue();
      id = a.instanceId();
      assertThat(a.heartbeatRound(Duration.ofSeconds(5))).isPresent();
      a.sendBye(ByeReason.SHUTDOWN);
      a.completeSession();
      Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> stopEvents(id) == 1);
      a.cancelSession();
      Awaitility.await()
          .atMost(10, TimeUnit.SECONDS)
          .until(() -> stack.server.bean(SessionRegistry.class).find(id).isEmpty());
    }
    for (int s = 0; s < 29; s++) {
      CLOCK.advance(Duration.ofSeconds(10));
      stack.tick();
    }
    CLOCK.advance(Duration.ofSeconds(9));
    stack.tick();
    assertThat(stack.state(id)).as("4:59 after the Bye").isEqualTo(InstanceState.UP);
    try (FakeAgent again = stack.agent(token, "state-bye", "host-b:8080", Duration.ZERO)) {
      assertThat(again.connect().accepted()).isTrue();
      assertThat(again.instanceId()).isEqualTo(id);
      // 5 s heartbeats (C-320): the monitor also ticks on its own every second, so the clock
      // never moves past the 12 s suspicion between two heartbeats.
      for (int s = 0; s < 24; s++) {
        CLOCK.advance(Duration.ofSeconds(5));
        assertThat(again.heartbeatRound(Duration.ofSeconds(5))).isPresent();
        stack.tick();
      }
      assertThat(stack.state(id)).isEqualTo(InstanceState.UP);
      stack.flush();
      assertThat(stack.events(id))
          .as("no DOWN, no STALE across the restart")
          .noneMatch(e -> "DOWN".equals(e.to()) || "STALE".equals(e.to()));
      assertThat(CHANGES)
          .filteredOn(c -> c.instanceId() == id)
          .extracting(InstanceStateChange::to)
          .containsExactly(InstanceState.UP);

      again.sendBye(ByeReason.SHUTDOWN);
      Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> stopEvents(id) == 2);
      again.cancelSession();
      Awaitility.await()
          .atMost(10, TimeUnit.SECONDS)
          .until(() -> stack.server.bean(SessionRegistry.class).find(id).isEmpty());
    }
    CLOCK.advance(Duration.ofSeconds(299));
    stack.tick();
    assertThat(stack.state(id)).isEqualTo(InstanceState.UP);
    CLOCK.advance(Duration.ofSeconds(1));
    stack.tick();
    assertThat(stack.state(id)).isEqualTo(InstanceState.DOWN);
    stack.flush();
    assertThat(stack.stored(id).status()).isEqualTo("DOWN");
    assertThat(stack.events(id))
        .filteredOn(e -> e.type().equals("state"))
        .extracting(e -> e.from() + ">" + e.to() + ":" + e.reason())
        .containsExactly("DOWN>UP:recovered", "UP>DOWN:agent_bye");
  }

  private static int stopEvents(int instanceId) throws Exception {
    stack.flush();
    return (int) stack.events(instanceId).stream().filter(e -> e.type().equals("stop")).count();
  }
}
