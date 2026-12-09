/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.events;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.storage.postgres.catalog.CatalogRepository.StateEventRecord;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Collection outages from state events (D-18, C-5). */
@Tag("req:D-18")
@Tag("req:C-5")
class OutagesTest {

  private static final Instant FROM = Instant.parse("2026-11-08T00:00:00Z");
  private static final Instant TO = Instant.parse("2026-11-08T01:00:00Z");
  private static final Instant NOW = Instant.parse("2026-11-08T05:00:00Z");

  private static Instant at(int minute) {
    return FROM.plusSeconds(minute * 60L);
  }

  private static StateEventRecord state(int instance, Instant ts, String to, String reason) {
    return new StateEventRecord(instance, ts, "state", to, reason);
  }

  @Test
  @DisplayName("T-ACC-18a a DOWN..UP span is an outage of its instance with its reason")
  void downUp() {
    List<Outages.Outage> out =
        Outages.derive(
            List.of(
                state(7, at(10), "STALE", null),
                state(7, at(11), "DOWN", null),
                state(7, at(20), "UP", null),
                state(8, at(30), "DOWN", "queue_overflow"),
                state(8, at(31), "WARN", null)),
            FROM,
            TO,
            Set.of(),
            NOW);
    assertThat(out)
        .containsExactly(
            new Outages.Outage(at(10), at(20), Outages.SESSION_LOST, 7),
            new Outages.Outage(at(30), at(31), Outages.QUEUE_OVERFLOW, 8));
  }

  @Test
  @DisplayName(
      "T-ACC-18a an outage that began before the range starts at its start; an open one ends at"
          + " the range end, or has no end when the range reaches now")
  void clipping() {
    List<StateEventRecord> events =
        List.of(
            state(7, FROM.minusSeconds(3600), "DOWN", "unknown_reason"),
            state(7, at(5), "UP", null),
            state(8, at(50), "DOWN", null));
    assertThat(Outages.derive(events, FROM, TO, Set.of(), NOW))
        .containsExactly(
            new Outages.Outage(FROM, at(5), Outages.SESSION_LOST, 7),
            new Outages.Outage(at(50), TO, Outages.SESSION_LOST, 8));
    assertThat(Outages.derive(events, FROM, TO, Set.of(), TO.minusSeconds(1)))
        .contains(new Outages.Outage(at(50), null, Outages.SESSION_LOST, 8));
    assertThat(Outages.derive(events, FROM, TO, Set.of(8), NOW))
        .containsExactly(new Outages.Outage(at(50), TO, Outages.SESSION_LOST, 8));
  }

  @Test
  @Tag("req:F-A26")
  @Tag("req:S-17")
  @DisplayName(
      "T-SV-023b an instance 'start' row (agent start, C-240 (1)) changes no outage: it neither"
          + " opens nor ends one, inside or outside a DOWN span")
  void instanceStartRowsIgnored() {
    List<StateEventRecord> base =
        List.of(
            state(7, at(10), "DOWN", null),
            state(7, at(20), "UP", null),
            state(8, at(40), "DOWN", null));
    List<StateEventRecord> withStarts =
        List.of(
            new StateEventRecord(7, at(5), "start", null, null),
            state(7, at(10), "DOWN", null),
            new StateEventRecord(7, at(15), "start", null, null),
            state(7, at(20), "UP", null),
            new StateEventRecord(8, at(45), "start", null, null),
            state(8, at(40), "DOWN", null),
            new StateEventRecord(9, at(50), "start", null, null));
    List<Outages.Outage> expected = Outages.derive(base, FROM, TO, Set.of(), NOW);
    assertThat(expected).hasSize(2);
    assertThat(Outages.derive(withStarts, FROM, TO, Set.of(), NOW)).isEqualTo(expected);
    assertThat(Outages.derive(withStarts, FROM, TO, Set.of(9), NOW)).isEmpty();
  }

  @Test
  @DisplayName("T-ACC-18a a server stop..start span is a server_down outage of every application")
  void serverDown() {
    List<Outages.Outage> out =
        Outages.derive(
            List.of(
                new StateEventRecord(null, at(40), "stop", null, null),
                new StateEventRecord(null, at(45), "start", null, null),
                state(7, at(1), "UP", null)),
            FROM,
            TO,
            Set.of(99),
            NOW);
    assertThat(out).containsExactly(new Outages.Outage(at(40), at(45), Outages.SERVER_DOWN, null));
  }

  @Test
  @DisplayName(
      "T-ACC-18a a DOWN after the AgentBye grace (agent_bye) is a planned stop, not an outage;"
          + " a lost session still is (ADR-0010 C-214)")
  void agentByeIsNoOutage() {
    List<StateEventRecord> events =
        List.of(
            state(7, at(10), "DOWN", "agent_bye"),
            state(7, at(20), "UP", "recovered"),
            state(8, at(30), "STALE", "session_lost"),
            state(8, at(31), "DOWN", "session_lost"),
            state(9, FROM.minusSeconds(600), "DOWN", "agent_bye"));
    assertThat(Outages.derive(events, FROM, TO, Set.of(), NOW))
        .containsExactly(new Outages.Outage(at(30), TO, Outages.SESSION_LOST, 8));
  }

  private static StateEventRecord liveness(
      int instance, Instant ts, String to, String reason, String cause, Long maxPauseMs) {
    return new StateEventRecord(instance, ts, "state", to, reason, cause, maxPauseMs);
  }

  @Test
  @Tag("req:C-321")
  @DisplayName(
      "T-SV-393a a suspected-down period shorter than outage-min (10 s) is no outage; 10 s is")
  void shortSuspicionIsNoOutage() {
    Instant t = at(10);
    List<StateEventRecord> events =
        List.of(
            liveness(7, t, "STALE", "session_lost", "stream_closed", null),
            liveness(7, t.plusMillis(9_999), "UP", "recovered", null, null),
            liveness(8, t, "STALE", "session_lost", "heartbeat_missed", null),
            liveness(8, t.plusSeconds(10), "UP", "recovered", null, null));
    Outages.Spans spans =
        Outages.spans(events, FROM, TO, Set.of(), NOW, Outages.DEFAULT_OUTAGE_MIN);
    assertThat(spans.outages())
        .containsExactly(new Outages.Outage(t, t.plusSeconds(10), Outages.SESSION_LOST, 8));
    assertThat(spans.pauses()).isEmpty();
    assertThat(Outages.derive(events, FROM, TO, Set.of(), NOW)).isEqualTo(spans.outages());
  }

  @Test
  @Tag("req:C-321")
  @DisplayName(
      "T-SV-393b,c a period with STALE or DOWN is a session_lost outage from its start (a BUSY that"
          + " turned DOWN included); a BUSY-only period is a pause with its cause and max pause")
  void busyPeriods() {
    List<StateEventRecord> events =
        List.of(
            liveness(7, at(10), "BUSY", "busy", "gc_pressure", null),
            liveness(7, at(11), "UP", "recovered", null, 41_000L),
            liveness(8, at(20), "BUSY", "busy", "stall", null),
            liveness(8, at(21), "DOWN", "session_lost", "busy_timeout", null),
            liveness(8, at(25), "UP", "recovered", null, null),
            liveness(9, at(30), "BUSY", "busy", "command", null),
            liveness(9, at(31), "STALE", "session_lost", "stream_closed", null),
            liveness(9, at(32), "DOWN", "session_lost", "stream_closed", null),
            liveness(10, at(50), "BUSY", "busy", "gc_pressure", null));
    Outages.Spans spans =
        Outages.spans(events, FROM, TO, Set.of(), NOW, Outages.DEFAULT_OUTAGE_MIN);
    assertThat(spans.outages())
        .containsExactly(
            new Outages.Outage(at(20), at(25), Outages.SESSION_LOST, 8),
            new Outages.Outage(at(30), TO, Outages.SESSION_LOST, 9));
    assertThat(spans.pauses())
        .containsExactly(
            new Outages.Pause(7, at(10), at(11), "gc_pressure", 41_000L),
            new Outages.Pause(10, at(50), TO, "gc_pressure", null));
    Outages.Spans live =
        Outages.spans(events, FROM, TO, Set.of(), TO.minusSeconds(1), Outages.DEFAULT_OUTAGE_MIN);
    assertThat(live.pauses()).contains(new Outages.Pause(10, at(50), null, "gc_pressure", null));
  }

  @Test
  @Tag("req:C-321")
  @DisplayName(
      "T-SV-393d agent_bye is still no outage and server_down is unchanged next to the new rules")
  void byeAndServerUnchanged() {
    List<StateEventRecord> events =
        List.of(
            liveness(7, at(10), "DOWN", "agent_bye", "agent_bye", null),
            liveness(7, at(20), "UP", "recovered", null, null),
            new StateEventRecord(null, at(40), "stop", null, null),
            new StateEventRecord(null, at(45), "start", null, null),
            liveness(8, at(41), "DOWN", "session_lost", "no_reconnect_after_restart", null),
            liveness(8, at(46), "UP", "recovered", null, null));
    Outages.Spans spans =
        Outages.spans(events, FROM, TO, Set.of(), NOW, Outages.DEFAULT_OUTAGE_MIN);
    assertThat(spans.outages())
        .containsExactly(
            new Outages.Outage(at(40), at(45), Outages.SERVER_DOWN, null),
            new Outages.Outage(at(41), at(46), Outages.SESSION_LOST, 8));
    assertThat(spans.pauses()).isEmpty();
  }
}
