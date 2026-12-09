/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.session;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.proto.v1.CloseReason;
import io.argos.proto.v1.Heartbeat;
import io.argos.proto.v1.ServerMessage;
import io.argos.proto.v1.SessionClose;
import io.argos.server.session.InstanceStateStore.EventRow;
import io.argos.server.session.api.InstanceState;
import io.argos.server.session.api.InstanceStateChange;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The liveness rules of the {@link InstanceStateTracker} (12 §4.2, ADR-0011 C-320 and C-321) on a
 * fake clock: the stream end, the busy evidence E1 to E5 and its 10-minute window, the {@code
 * LIVENESS_TIMEOUT} close, flapping, the hourly cap of state events and the server stop.
 */
@Tag("req:F-S28")
@Tag("req:C-320")
class LivenessTrackerTest {

  private final TrackerFixture f = new TrackerFixture();

  @AfterEach
  void close() {
    f.close();
  }

  private AgentSession up(int instance) {
    return f.connect(f.session(instance, 1, "1.4.0", "0123456789abcdef"));
  }

  private void heartbeat(AgentSession s, Heartbeat hb) {
    f.tracker.onHeartbeat(s, f.clock.millis(), hb);
  }

  private void silence(Duration d) {
    f.clock.advance(d);
    f.tracker.tick();
  }

  private List<EventRow> stateEvents(int instance) {
    return f.events().stream()
        .filter(e -> e.type().equals("state") && e.instanceId() == instance)
        .toList();
  }

  @Test
  @DisplayName(
      "T-SV-386a,b a stream end without Bye is STALE (stream_closed) before the hook returns and"
          + " DOWN 15 s later; the state row carries status_cause")
  void streamEnd() {
    AgentSession s = up(71);
    f.clock.advance(Duration.ofSeconds(3));
    f.registry.unregister(s);
    f.tracker.onSessionEnd(s);
    assertThat(f.tracker.state(71)).isEqualTo(InstanceState.STALE);
    assertThat(f.tracker.liveness(71).cause()).isEqualTo("stream_closed");
    assertThat(f.rows().get(f.rows().size() - 1).statusCause()).isEqualTo("stream_closed");
    silence(Duration.ofSeconds(14));
    assertThat(f.tracker.state(71)).isEqualTo(InstanceState.STALE);
    silence(Duration.ofSeconds(1));
    assertThat(f.tracker.state(71)).as("tracked no longer").isEqualTo(InstanceState.DOWN);
    InstanceStateChange down = f.changes.get(f.changes.size() - 1);
    assertThat(down.to()).isEqualTo(InstanceState.DOWN);
    assertThat(down.cause()).isEqualTo("stream_closed");
  }

  @Test
  @DisplayName(
      "T-SV-386a an AgentBye then the stream end is no suspicion (S-17); a server stop (every"
          + " session closed) decides nothing")
  void byeAndServerStopAreNoSuspicion() {
    AgentSession s = up(72);
    f.tracker.onBye(s, io.argos.proto.v1.ByeReason.SHUTDOWN);
    f.registry.unregister(s);
    f.tracker.onSessionEnd(s);
    silence(Duration.ofSeconds(30));
    assertThat(f.tracker.state(72)).isEqualTo(InstanceState.UP);

    AgentSession other = up(73);
    f.registry.closeAll(
        SessionClose.newBuilder().setReason(CloseReason.SERVER_SHUTDOWN).build(),
        io.grpc.Status.UNAVAILABLE,
        new io.grpc.Metadata());
    f.tracker.onSessionEnd(other);
    silence(Duration.ofSeconds(30));
    assertThat(f.tracker.state(73)).as("held while the server stops").isEqualTo(InstanceState.UP);
  }

  @Test
  @DisplayName(
      "T-SV-387a E1 a single GC pause >= 2,000 ms (heartbeat) makes the silence BUSY gc_pressure;"
          + " 1,999 ms does not")
  void e1Pause() {
    AgentSession s = up(74);
    heartbeat(s, Heartbeat.newBuilder().setGcPauseMaxMs(1_999).build());
    silence(Duration.ofSeconds(12));
    assertThat(f.tracker.state(74)).isEqualTo(InstanceState.STALE);
    heartbeat(s, Heartbeat.newBuilder().setGcPauseMaxMs(2_000).build());
    silence(Duration.ofSeconds(12));
    assertThat(f.tracker.state(74)).isEqualTo(InstanceState.BUSY);
    assertThat(f.tracker.liveness(74).cause()).isEqualTo("gc_pressure");
    silence(Duration.ofSeconds(47));
    assertThat(f.tracker.state(74)).as("59 s silent").isEqualTo(InstanceState.BUSY);
    silence(Duration.ofSeconds(1));
    assertThat(f.tracker.state(74)).isEqualTo(InstanceState.DOWN);
    assertThat(f.changes.get(f.changes.size() - 1).cause()).isEqualTo("busy_timeout");
  }

  @Test
  @DisplayName("T-SV-387b E2 a watch tick delay >= 2,000 ms makes the silence BUSY stall")
  void e2Stall() {
    AgentSession s = up(75);
    heartbeat(s, Heartbeat.newBuilder().setStallMaxMs(2_500).build());
    silence(Duration.ofSeconds(12));
    assertThat(f.tracker.state(75)).isEqualTo(InstanceState.BUSY);
    assertThat(f.tracker.liveness(75).cause()).isEqualTo("stall");
    assertThat(f.tracker.liveness(75).stallMax10mMs()).isEqualTo(2_500L);
  }

  @Test
  @DisplayName(
      "T-SV-387c E3 heap after GC >= 90% in 2 consecutive heartbeats is evidence; one is not")
  void e3HeapFull() {
    AgentSession s = up(76);
    heartbeat(s, Heartbeat.newBuilder().setHeapAfterGcPermille(950).build());
    silence(Duration.ofSeconds(12));
    assertThat(f.tracker.state(76)).as("one report").isEqualTo(InstanceState.STALE);
    heartbeat(s, Heartbeat.newBuilder().setHeapAfterGcPermille(960).build());
    silence(Duration.ofSeconds(12));
    assertThat(f.tracker.state(76)).isEqualTo(InstanceState.BUSY);
    assertThat(f.tracker.liveness(76).heapAfterGcPct()).isEqualTo(96.0);
  }

  @Test
  @DisplayName(
      "T-SV-387d E4 GC pauses >= 30% of the last minute (heartbeat totals) are evidence; 25% is"
          + " not")
  void e4Ratio() {
    AgentSession s = up(77);
    for (int i = 0; i < 12; i++) {
      f.clock.advance(Duration.ofSeconds(5));
      heartbeat(s, Heartbeat.newBuilder().setGcPauseMaxMs(800).setGcPauseTotalMs(1_250).build());
    }
    silence(Duration.ofSeconds(12));
    assertThat(f.tracker.state(77)).as("15 s of 60").isEqualTo(InstanceState.STALE);
    for (int i = 0; i < 12; i++) {
      f.clock.advance(Duration.ofSeconds(5));
      heartbeat(s, Heartbeat.newBuilder().setGcPauseMaxMs(900).setGcPauseTotalMs(1_500).build());
    }
    silence(Duration.ofSeconds(12));
    assertThat(f.tracker.state(77)).as("18 s of 60").isEqualTo(InstanceState.BUSY);
    assertThat(f.tracker.liveness(77).cause()).isEqualTo("gc_pressure");
  }

  @Test
  @DisplayName(
      "T-SV-387a E1 from the JVM counters every agent sends: a 5 s sample with 2.5 s of pauses")
  void e1Counters() {
    up(78);
    f.tracker.onJvmCounters(78, 2_500, -1, -1);
    silence(Duration.ofSeconds(12));
    assertThat(f.tracker.state(78)).isEqualTo(InstanceState.BUSY);
    assertThat(f.tracker.liveness(78).gcPauseMax10mMs()).isEqualTo(2_500L);
  }

  @Test
  @DisplayName("T-SV-387e E5 a heap dump or GC command in flight makes the silence BUSY command")
  void e5Command() {
    up(79);
    f.tracker.pausingCommands(id -> id == 79);
    silence(Duration.ofSeconds(12));
    assertThat(f.tracker.state(79)).isEqualTo(InstanceState.BUSY);
    assertThat(f.tracker.liveness(79).cause()).isEqualTo("command");
  }

  @Test
  @DisplayName("T-SV-387f evidence older than the 10-minute window no longer counts")
  void windowExpires() {
    AgentSession s = up(80);
    heartbeat(s, Heartbeat.newBuilder().setGcPauseMaxMs(3_000).build());
    f.clock.advance(Duration.ofMinutes(9));
    heartbeat(s, Heartbeat.getDefaultInstance());
    silence(Duration.ofSeconds(12));
    assertThat(f.tracker.state(80)).as("9 min 12 s after").isEqualTo(InstanceState.BUSY);
    heartbeat(s, Heartbeat.getDefaultInstance());
    f.clock.advance(Duration.ofSeconds(36));
    heartbeat(s, Heartbeat.getDefaultInstance());
    silence(Duration.ofSeconds(12));
    assertThat(f.tracker.state(80)).as("10 min after").isEqualTo(InstanceState.STALE);
  }

  @Test
  @DisplayName(
      "T-SV-391a a DOWN from the heartbeat gap of a live session closes it with"
          + " SessionClose{LIVENESS_TIMEOUT} and removes it from the registry")
  void livenessTimeout() {
    RecordingObserver<ServerMessage> out = new RecordingObserver<>();
    f.connect(f.session(81, 1, "1.4.0", "0123456789abcdef", out));
    silence(Duration.ofSeconds(20));
    assertThat(f.tracker.state(81)).isEqualTo(InstanceState.DOWN);
    assertThat(f.registry.find(81)).isEmpty();
    assertThat(out.messages)
        .filteredOn(ServerMessage::hasClose)
        .extracting(m -> m.getClose().getReason())
        .containsExactly(CloseReason.LIVENESS_TIMEOUT);
    assertThat(f.changes.get(f.changes.size() - 1).cause()).isEqualTo("heartbeat_missed");
    silence(Duration.ofSeconds(1));
    assertThat(f.tracker.counts().get(InstanceState.DOWN)).as("no longer tracked").isZero();
  }

  @Test
  @DisplayName(
      "T-SV-391b 5 STALE periods within 10 minutes: the fifth recovery is WARN liveness_flap, held"
          + " 10 minutes; 4 periods are not")
  void flap() {
    AgentSession s = up(82);
    for (int i = 0; i < 4; i++) {
      silence(Duration.ofSeconds(12));
      assertThat(f.tracker.state(82)).isEqualTo(InstanceState.STALE);
      heartbeat(s, Heartbeat.getDefaultInstance());
      assertThat(f.tracker.state(82)).as("period %d", i + 1).isEqualTo(InstanceState.UP);
    }
    silence(Duration.ofSeconds(12));
    heartbeat(s, Heartbeat.getDefaultInstance());
    assertThat(f.tracker.state(82)).isEqualTo(InstanceState.WARN);
    assertThat(f.tracker.reasons(82)).containsExactly(InstanceStateMachine.LIVENESS_FLAP);
    f.clock.advance(Duration.ofMinutes(10).minusSeconds(1));
    heartbeat(s, Heartbeat.getDefaultInstance());
    assertThat(f.tracker.state(82)).isEqualTo(InstanceState.WARN);
    f.clock.advance(Duration.ofSeconds(1));
    heartbeat(s, Heartbeat.getDefaultInstance());
    assertThat(f.tracker.state(82)).isEqualTo(InstanceState.UP);
  }

  @Test
  @DisplayName(
      "T-SV-391c at most 30 state events per instance and hour: further transitions change the"
          + " state and are published but write no event and are counted")
  void eventCap() {
    AgentSession s = up(83);
    for (int i = 0; i < 16; i++) {
      silence(Duration.ofSeconds(12));
      heartbeat(s, Heartbeat.getDefaultInstance());
    }
    assertThat(f.changes).filteredOn(c -> c.instanceId() == 83).hasSize(33);
    assertThat(stateEvents(83)).hasSize(30);
    assertThat(f.tracker.suppressedEvents()).isEqualTo(3);
  }

  @Test
  @DisplayName(
      "T-SV-386h a reconnect after DOWN reports recovered_after_ms and confirmed_cause reconnect,"
          + " also after the instance left tracking")
  void reconnectAfterDown() {
    AgentSession s = up(84);
    f.registry.unregister(s);
    f.tracker.onSessionEnd(s);
    silence(Duration.ofSeconds(15));
    silence(Duration.ofSeconds(1));
    assertThat(f.tracker.counts().get(InstanceState.DOWN)).isZero();
    f.clock.advance(Duration.ofSeconds(4));
    f.connect(f.session(84, 2, "1.4.0", "0123456789abcdef"));
    InstanceStateChange back = f.changes.get(f.changes.size() - 1);
    assertThat(back.to()).isEqualTo(InstanceState.UP);
    assertThat(back.confirmedCause()).isEqualTo("reconnect");
    List<EventRow> events = stateEvents(84);
    assertThat(events.get(events.size() - 1).detailJson())
        .contains("\"recovered_after_ms\":20000")
        .contains("\"confirmed_cause\":\"reconnect\"");
  }
}
