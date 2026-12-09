/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.session.InstanceStateMachine.Decision;
import io.argos.server.session.InstanceStateMachine.Facts;
import io.argos.server.session.InstanceStateMachine.WarnFacts;
import io.argos.server.session.api.InstanceState;
import io.argos.server.testing.auth.MutableClock;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * The 12 §4.2 rules of {@link InstanceStateMachine} on a fake clock (liveness of ADR-0011 C-320,
 * user-approved 2026-12-08): the 12/20 s silence edges, the stream end (STALE at once, DOWN after
 * 15 s), BUSY with evidence (DOWN after 60 s), the startup grace, the Bye grace and every WARN
 * condition entering and clearing.
 */
@Tag("req:F-S28")
@Tag("req:C-8")
@Tag("req:C-320")
class InstanceStateMachineTest {

  private final MutableClock clock = new MutableClock();
  private final InstanceStateMachine machine = new InstanceStateMachine(clock);
  private final long t0 = clock.millis();

  private static Facts live(long lastHeartbeatMs, WarnFacts warn) {
    return new Facts(
        InstanceState.UP, Set.of(), lastHeartbeatMs, InstanceStateMachine.NEVER, true, warn);
  }

  private static Facts busyEvidence(long lastHeartbeatMs, String evidence) {
    return new Facts(
        InstanceState.UP,
        Set.of(),
        null,
        lastHeartbeatMs,
        InstanceStateMachine.NEVER,
        true,
        InstanceStateMachine.NEVER,
        InstanceStateMachine.NEVER,
        evidence,
        WarnFacts.NONE);
  }

  private static Facts closed(InstanceState current, long lastHeartbeatMs, long closedAtMs) {
    return new Facts(
        current,
        Set.of(),
        null,
        lastHeartbeatMs,
        InstanceStateMachine.NEVER,
        false,
        closedAtMs,
        InstanceStateMachine.NEVER,
        null,
        WarnFacts.NONE);
  }

  private Decision after(Duration silence, WarnFacts warn) {
    return machine.next(live(t0, warn), t0 + silence.toMillis());
  }

  @ParameterizedTest(name = "T-SV-386c,d {0} ms without a heartbeat (no evidence) -> {1}")
  @CsvSource({"0, UP", "11999, UP", "12000, STALE", "19999, STALE", "20000, DOWN", "900000, DOWN"})
  void silenceEdges(long silenceMs, InstanceState expected) {
    Decision d = after(Duration.ofMillis(silenceMs), WarnFacts.NONE);
    assertThat(d.state()).isEqualTo(expected);
    if (expected != InstanceState.UP) {
      assertThat(d.reasons()).containsExactly(InstanceStateMachine.SESSION_LOST);
      assertThat(d.cause()).isEqualTo(InstanceStateMachine.HEARTBEAT_MISSED);
    } else {
      assertThat(d.reasons()).isEmpty();
      assertThat(d.cause()).isNull();
    }
  }

  @Test
  @DisplayName("T-SV-386c,d the 11/12/19/20 s edges hold on the configured clock as well")
  void secondEdges() {
    assertThat(after(Duration.ofSeconds(11), WarnFacts.NONE).state()).isEqualTo(InstanceState.UP);
    assertThat(after(Duration.ofSeconds(12), WarnFacts.NONE).state())
        .isEqualTo(InstanceState.STALE);
    assertThat(after(Duration.ofSeconds(19), WarnFacts.NONE).state())
        .isEqualTo(InstanceState.STALE);
    assertThat(after(Duration.ofSeconds(20), WarnFacts.NONE).state()).isEqualTo(InstanceState.DOWN);
    clock.advance(Duration.ofSeconds(12));
    assertThat(machine.next(live(t0, WarnFacts.NONE)).state()).isEqualTo(InstanceState.STALE);
  }

  @Test
  @DisplayName(
      "T-SV-386c,d without a live session and no known stream end a fresh heartbeat holds the"
          + " current state; silence still rules (12 s STALE, 20 s DOWN)")
  void heldWithoutSession() {
    Facts stale =
        new Facts(
            InstanceState.WARN,
            Set.of(InstanceStateMachine.CLOCK_SKEW),
            t0,
            InstanceStateMachine.NEVER,
            false,
            WarnFacts.NONE);
    Decision held = machine.next(stale, t0 + 6_000);
    assertThat(held.state()).isEqualTo(InstanceState.WARN);
    assertThat(held.reasons()).containsExactly(InstanceStateMachine.CLOCK_SKEW);
    assertThat(machine.next(stale, t0 + 12_000).state()).isEqualTo(InstanceState.STALE);
    assertThat(machine.next(stale, t0 + 20_000).state()).isEqualTo(InstanceState.DOWN);
  }

  @Test
  @DisplayName(
      "T-SV-386a,b a stream end without Bye is STALE (stream_closed) at once and DOWN 15 s later;"
          + " a close never delays the 20 s silence rule")
  void streamClosed() {
    long close = t0 + 2_000;
    Decision now = machine.next(closed(InstanceState.UP, t0, close), close);
    assertThat(now.state()).isEqualTo(InstanceState.STALE);
    assertThat(now.reasons()).containsExactly(InstanceStateMachine.SESSION_LOST);
    assertThat(now.cause()).isEqualTo(InstanceStateMachine.STREAM_CLOSED);
    assertThat(machine.next(closed(InstanceState.STALE, t0, close), close + 14_999).state())
        .isEqualTo(InstanceState.STALE);
    Decision down = machine.next(closed(InstanceState.STALE, t0, close), close + 15_000);
    assertThat(down.state()).isEqualTo(InstanceState.DOWN);
    assertThat(down.cause()).isEqualTo(InstanceStateMachine.STREAM_CLOSED);
    // closed 18 s after the last heartbeat: the silence rule (20 s) comes first
    long late = t0 + 18_000;
    Decision silence = machine.next(closed(InstanceState.STALE, t0, late), t0 + 20_000);
    assertThat(silence.state()).isEqualTo(InstanceState.DOWN);
    assertThat(silence.cause()).isEqualTo(InstanceStateMachine.HEARTBEAT_MISSED);
    // a DOWN without a session is held until a Hello
    assertThat(machine.next(closed(InstanceState.DOWN, t0, close), close + 600_000).state())
        .isEqualTo(InstanceState.DOWN);
  }

  @Test
  @DisplayName(
      "T-SV-386e,f with busy evidence 12 s of silence is BUSY (cause = the evidence) and 60 s DOWN"
          + " (busy_timeout); without evidence the same silence is STALE then DOWN at 20 s")
  void busy() {
    for (String evidence :
        List.of(
            InstanceStateMachine.GC_PRESSURE,
            InstanceStateMachine.STALL,
            InstanceStateMachine.COMMAND)) {
      assertThat(machine.next(busyEvidence(t0, evidence), t0 + 11_999).state())
          .isEqualTo(InstanceState.UP);
      Decision b = machine.next(busyEvidence(t0, evidence), t0 + 12_000);
      assertThat(b.state()).as(evidence).isEqualTo(InstanceState.BUSY);
      assertThat(b.reasons()).containsExactly(InstanceStateMachine.BUSY);
      assertThat(b.cause()).isEqualTo(evidence);
      assertThat(machine.next(busyEvidence(t0, evidence), t0 + 59_999).state())
          .as("no DOWN at 20 s while busy")
          .isEqualTo(InstanceState.BUSY);
      Decision d = machine.next(busyEvidence(t0, evidence), t0 + 60_000);
      assertThat(d.state()).isEqualTo(InstanceState.DOWN);
      assertThat(d.reasons()).containsExactly(InstanceStateMachine.SESSION_LOST);
      assertThat(d.cause()).isEqualTo(InstanceStateMachine.BUSY_TIMEOUT);
    }
  }

  @Test
  @DisplayName(
      "T-SV-386g a stream end while BUSY is STALE (stream_closed) at once, DOWN 15 s later")
  void busyThenStreamClosed() {
    long close = t0 + 30_000;
    Facts f =
        new Facts(
            InstanceState.BUSY,
            Set.of(InstanceStateMachine.BUSY),
            InstanceStateMachine.GC_PRESSURE,
            t0,
            InstanceStateMachine.NEVER,
            false,
            close,
            InstanceStateMachine.NEVER,
            InstanceStateMachine.GC_PRESSURE,
            WarnFacts.NONE);
    Decision d = machine.next(f, close);
    assertThat(d.state()).isEqualTo(InstanceState.STALE);
    assertThat(d.cause()).isEqualTo(InstanceStateMachine.STREAM_CLOSED);
    assertThat(machine.next(f, close + 15_000).state()).isEqualTo(InstanceState.DOWN);
  }

  @Test
  @DisplayName(
      "T-SV-386h,i a heartbeat after STALE or BUSY is UP at once, or WARN with a WARN condition;"
          + " the WARN reason liveness_flap holds until its end")
  void recovery() {
    long now = t0 + 40_000;
    for (InstanceState from : List.of(InstanceState.STALE, InstanceState.BUSY)) {
      Facts f =
          new Facts(
              from,
              Set.of(InstanceStateMachine.SESSION_LOST),
              InstanceStateMachine.HEARTBEAT_MISSED,
              now,
              InstanceStateMachine.NEVER,
              true,
              InstanceStateMachine.NEVER,
              InstanceStateMachine.NEVER,
              InstanceStateMachine.GC_PRESSURE,
              WarnFacts.NONE);
      Decision d = machine.next(f, now);
      assertThat(d.state()).as(from.name()).isEqualTo(InstanceState.UP);
      assertThat(d.cause()).isNull();
    }
    WarnFacts flap =
        new WarnFacts(
            0L,
            InstanceStateMachine.NEVER,
            false,
            Set.of(),
            false,
            false,
            InstanceStateMachine.NEVER,
            now + 600_000);
    Decision warn = machine.next(live(now, flap), now);
    assertThat(warn.state()).isEqualTo(InstanceState.WARN);
    assertThat(warn.reasons()).containsExactly(InstanceStateMachine.LIVENESS_FLAP);
    assertThat(machine.next(live(now + 600_000, flap), now + 600_000).state())
        .isEqualTo(InstanceState.UP);
  }

  @Test
  @DisplayName(
      "T-SV-389a,b an instance restored at the server start keeps its stored state for 60 s without"
          + " a judgement and is DOWN (no_reconnect_after_restart) after, never STALE first")
  void startupGrace() {
    for (InstanceState stored :
        List.of(InstanceState.UP, InstanceState.WARN, InstanceState.STALE, InstanceState.BUSY)) {
      Facts f =
          new Facts(
              stored,
              Set.of(),
              null,
              t0,
              InstanceStateMachine.NEVER,
              false,
              InstanceStateMachine.NEVER,
              t0,
              null,
              WarnFacts.NONE);
      assertThat(machine.next(f, t0 + 59_999).state()).as(stored.name()).isEqualTo(stored);
      Decision d = machine.next(f, t0 + 60_000);
      assertThat(d.state()).isEqualTo(InstanceState.DOWN);
      assertThat(d.cause()).isEqualTo(InstanceStateMachine.NO_RECONNECT_AFTER_RESTART);
      assertThat(d.reasons()).containsExactly(InstanceStateMachine.SESSION_LOST);
    }
  }

  @Test
  @DisplayName(
      "T-SV-390a,b the defaults of 12 §4.2; the machine refuses suspect >= down and down >="
          + " busy-max")
  void refusesBadDurations() {
    InstanceStateMachine.Liveness d = InstanceStateMachine.Liveness.DEFAULTS;
    assertThat(d.suspectAfter()).isEqualTo(Duration.ofSeconds(12));
    assertThat(d.downAfter()).isEqualTo(Duration.ofSeconds(20));
    assertThat(d.downAfterClose()).isEqualTo(Duration.ofSeconds(15));
    assertThat(d.busyMax()).isEqualTo(Duration.ofSeconds(60));
    assertThat(d.busyEvidenceWindow()).isEqualTo(Duration.ofMinutes(10));
    assertThat(d.byeGrace()).isEqualTo(Duration.ofMinutes(5));
    assertThat(d.startupGrace()).isEqualTo(Duration.ofSeconds(60));
    assertThatThrownBy(
            () ->
                new InstanceStateMachine(
                    clock,
                    new InstanceStateMachine.Liveness(
                        Duration.ofSeconds(20),
                        Duration.ofSeconds(20),
                        d.downAfterClose(),
                        d.busyMax(),
                        d.busyEvidenceWindow(),
                        d.byeGrace(),
                        d.startupGrace()),
                    InstanceStateMachine.SKEW_WARN_MS))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                new InstanceStateMachine(
                    clock,
                    new InstanceStateMachine.Liveness(
                        d.suspectAfter(),
                        Duration.ofSeconds(60),
                        d.downAfterClose(),
                        Duration.ofSeconds(60),
                        d.busyEvidenceWindow(),
                        d.byeGrace(),
                        d.startupGrace()),
                    InstanceStateMachine.SKEW_WARN_MS))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  @DisplayName(
      "T-SV-023 after an AgentBye: no STALE during the grace, the state is held; DOWN at exactly 5:00")
  void byeGrace() {
    long bye = t0 + 10_000;
    Facts f = new Facts(InstanceState.UP, Set.of(), t0, bye, false, WarnFacts.NONE);
    assertThat(machine.next(f, bye + Duration.ofMinutes(2).toMillis()).state())
        .as("no STALE at 2 minutes of silence after a Bye")
        .isEqualTo(InstanceState.UP);
    assertThat(machine.next(f, bye + Duration.ofSeconds(299).toMillis()).state())
        .isEqualTo(InstanceState.UP);
    assertThat(machine.next(f, bye + Duration.ofMillis(299_999).toMillis()).state())
        .isEqualTo(InstanceState.UP);
    Decision down = machine.next(f, bye + Duration.ofMinutes(5).toMillis());
    assertThat(down.state()).isEqualTo(InstanceState.DOWN);
    assertThat(down.reasons()).containsExactly(InstanceStateMachine.AGENT_BYE);
  }

  @ParameterizedTest(name = "T-SV-022 clock offset {0} ms -> WARN clock_skew: {1}")
  @CsvSource({"0, false", "999, false", "-999, false", "1000, true", "-1000, true", "3000, true"})
  void clockSkew(long offset, boolean warn) {
    Decision d = after(Duration.ZERO, warn(w -> with(w, offset, null, null, null, null, null)));
    assertThat(d.state()).isEqualTo(warn ? InstanceState.WARN : InstanceState.UP);
    assertThat(d.reasons().contains(InstanceStateMachine.CLOCK_SKEW)).isEqualTo(warn);
  }

  @Test
  @DisplayName("T-SV-022 drops: WARN while the last drop is under 5 minutes old, UP at 5:00")
  void drops() {
    long now = t0 + 30_000;
    WarnFacts recent = new WarnFacts(0L, now - 299_999, false, Set.of(), false, false, never());
    WarnFacts old = new WarnFacts(0L, now - 300_000, false, Set.of(), false, false, never());
    Decision warn = machine.next(live(now, recent), now);
    assertThat(warn.state()).isEqualTo(InstanceState.WARN);
    assertThat(warn.reasons()).containsExactly(InstanceStateMachine.DROPS);
    assertThat(machine.next(live(now, old), now).state()).isEqualTo(InstanceState.UP);
  }

  @Test
  @DisplayName("T-SV-022 context leak: WARN while the last growth is under 5 minutes old")
  void contextLeak() {
    long now = t0 + 30_000;
    WarnFacts recent = new WarnFacts(0L, never(), false, Set.of(), false, false, now - 1);
    WarnFacts old = new WarnFacts(0L, never(), false, Set.of(), false, false, now - 300_000);
    Decision warn = machine.next(live(now, recent), now);
    assertThat(warn.reasons()).containsExactly(InstanceStateMachine.CONTEXT_LEAK);
    assertThat(machine.next(live(now, old), now).state()).isEqualTo(InstanceState.UP);
  }

  @Test
  @DisplayName(
      "T-SV-022 old version, disabled module, kill switch, config drift, liveness flap each enter"
          + " WARN and clear to UP")
  void flagConditions() {
    long now = t0;
    WarnFacts none = new WarnFacts(0L, never(), false, Set.of(), false, false, never());
    assertThat(machine.next(live(now, none), now).state()).isEqualTo(InstanceState.UP);
    assertWarn(
        new WarnFacts(0L, never(), true, Set.of(), false, false, never()),
        InstanceStateMachine.OLD_VERSION);
    assertWarn(
        new WarnFacts(0L, never(), false, Set.of("jdbc"), false, false, never()),
        InstanceStateMachine.MODULE_DISABLED);
    assertWarn(
        new WarnFacts(0L, never(), false, Set.of(), true, false, never()),
        InstanceStateMachine.KILL_SWITCH);
    assertWarn(
        new WarnFacts(0L, never(), false, Set.of(), false, true, never()),
        InstanceStateMachine.CONFIG_DRIFT);
    assertWarn(
        new WarnFacts(0L, never(), false, Set.of(), false, false, never(), now + 1),
        InstanceStateMachine.LIVENESS_FLAP);
    WarnFacts all = new WarnFacts(5_000L, now, true, Set.of("jdbc"), true, true, now, now + 1);
    Decision d = machine.next(live(now, all), now);
    assertThat(d.state()).isEqualTo(InstanceState.WARN);
    assertThat(d.reasons()).containsExactlyInAnyOrderElementsOf(InstanceStateMachine.WARN_FLAGS);
  }

  @Test
  @DisplayName(
      "T-SV-386i WARN needs UP: a stale instance with a WARN condition is STALE (12 s, C-320)")
  void warnOnlyWhileUp() {
    WarnFacts skewed = new WarnFacts(5_000L, never(), false, Set.of(), false, false, never());
    assertThat(after(Duration.ofSeconds(13), skewed).state()).isEqualTo(InstanceState.STALE);
  }

  @Test
  @DisplayName(
      "12 §4.2 old_version: only the lowest accepted minor of a server that accepts several")
  void lowerBound() {
    AgentVersionRange r = new AgentVersionRange("1.4.0");
    assertThat(r.atLowerBound("1.2.7")).isTrue();
    assertThat(r.atLowerBound("1.3.0")).isFalse();
    assertThat(r.atLowerBound("1.4.0")).isFalse();
    assertThat(r.atLowerBound("1.1.0")).as("refused, not WARN").isFalse();
    assertThat(r.atLowerBound("garbage")).isFalse();
    assertThat(new AgentVersionRange("0.0.0-SNAPSHOT").atLowerBound("0.0.0")).isFalse();
    assertThat(new AgentVersionRange("unknown").atLowerBound("1.0.0")).isFalse();
  }

  private void assertWarn(WarnFacts w, String reason) {
    Decision d = machine.next(live(t0, w), t0);
    assertThat(d.state()).isEqualTo(InstanceState.WARN);
    assertThat(d.reasons()).containsExactly(reason);
  }

  private static long never() {
    return InstanceStateMachine.NEVER;
  }

  private static WarnFacts warn(UnaryOperator<WarnFacts> f) {
    return f.apply(WarnFacts.NONE);
  }

  private static WarnFacts with(
      WarnFacts w,
      Long offset,
      Long lastDrop,
      Boolean old,
      Set<String> modules,
      Boolean kill,
      Boolean drift) {
    return new WarnFacts(
        offset != null ? offset : w.clockOffsetMs(),
        lastDrop != null ? lastDrop : w.lastDropMs(),
        old != null ? old : w.oldVersion(),
        modules != null ? modules : w.modulesDisabled(),
        kill != null ? kill : w.killSwitch(),
        drift != null ? drift : w.configDrift(),
        w.lastLeakMs());
  }
}
