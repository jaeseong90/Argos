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
      "T-ACC-18a an outage that began before the range starts at its start; an open one (the"
          + " instance still STALE) ends at the range end, or has no end when the range reaches"
          + " now")
  void clipping() {
    // C-345 (4): an open period is a STALE one; a DOWN ends it (T-SV-840)
    List<StateEventRecord> events =
        List.of(
            state(7, FROM.minusSeconds(3600), "DOWN", "unknown_reason"),
            state(7, at(5), "UP", null),
            state(8, at(50), "STALE", null));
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
  @Tag("req:C-345")
  @DisplayName(
      "T-SV-023b an instance 'start' row (agent start, C-240 (1)) never opens an outage and changes"
          + " none it is not inside; after a DOWN it ends the outage at that DOWN (a new process:"
          + " the old one was dead, C-345 (4))")
  void instanceStartRows() {
    List<StateEventRecord> base =
        List.of(
            state(7, at(10), "STALE", null),
            state(7, at(11), "DOWN", null),
            state(7, at(20), "UP", null),
            state(8, at(40), "STALE", null));
    List<StateEventRecord> withStarts =
        List.of(
            new StateEventRecord(7, at(5), "start", null, null),
            state(7, at(10), "STALE", null),
            state(7, at(11), "DOWN", null),
            new StateEventRecord(7, at(15), "start", null, null),
            state(7, at(20), "UP", null),
            new StateEventRecord(8, at(30), "start", null, null),
            state(8, at(40), "STALE", null),
            new StateEventRecord(9, at(50), "start", null, null));
    assertThat(Outages.derive(base, FROM, TO, Set.of(), NOW))
        .containsExactly(
            new Outages.Outage(at(10), at(20), Outages.SESSION_LOST, 7),
            new Outages.Outage(at(40), TO, Outages.SESSION_LOST, 8));
    assertThat(Outages.derive(withStarts, FROM, TO, Set.of(), NOW))
        .containsExactly(
            new Outages.Outage(at(10), at(11), Outages.SESSION_LOST, 7),
            new Outages.Outage(at(40), TO, Outages.SESSION_LOST, 8));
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
    // C-345 (4): the lost session ends at its DOWN (T-SV-840)
    assertThat(Outages.derive(events, FROM, TO, Set.of(), NOW))
        .containsExactly(new Outages.Outage(at(30), at(31), Outages.SESSION_LOST, 8));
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
          + " turned DOWN included) up to the return of the same process, or up to its DOWN when"
          + " it does not return (C-345 (4)); a BUSY-only period is a pause with its cause and max"
          + " pause")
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
            new Outages.Outage(at(30), at(32), Outages.SESSION_LOST, 9));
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

  private static StateEventRecord marker(int instance, Instant ts, String type) {
    return new StateEventRecord(instance, ts, type, null, null);
  }

  @Test
  @Tag("req:C-345")
  @DisplayName(
      "T-SV-840 a dead instance has no data, not missing data (C-345 (4)): an instance that died"
          + " without AgentBye (STALE, then DOWN, nothing after) shades from STALE to its DOWN"
          + " only, in a closed range and in one that reaches now; a DOWN without STALE first"
          + " shades nothing; a DOWN before the range shades nothing in it")
  void deadInstanceEndsAtDown() {
    List<StateEventRecord> events =
        List.of(
            liveness(7, at(10), "STALE", "session_lost", "stream_closed", null),
            liveness(7, at(10).plusSeconds(15), "DOWN", "session_lost", "stream_closed", null),
            liveness(8, at(20), "DOWN", "session_lost", "no_reconnect_after_restart", null),
            liveness(9, FROM.minusSeconds(120), "STALE", "session_lost", "stream_closed", null),
            liveness(9, FROM.minusSeconds(100), "DOWN", "session_lost", "stream_closed", null));
    Outages.Outage dead =
        new Outages.Outage(at(10), at(10).plusSeconds(15), Outages.SESSION_LOST, 7);
    assertThat(Outages.derive(events, FROM, TO, Set.of(), NOW)).containsExactly(dead);
    assertThat(Outages.derive(events, FROM, TO, Set.of(), TO.minusSeconds(1)))
        .containsExactly(dead)
        .allMatch(o -> o.to() != null);
    // the last transition before the range is the DOWN: nothing is going on at the range start
    assertThat(Outages.derive(events, at(30), TO, Set.of(), NOW)).isEmpty();
  }

  @Test
  @Tag("req:C-345")
  @DisplayName(
      "T-SV-841 the same agent process coming back after a DOWN (UP without an agent start row in"
          + " between: a partition) extends the outage to the reconnect; a new process (start row,"
          + " then UP at the same time) keeps it ended at the DOWN; a restart within the STALE"
          + " grace (start row, no DOWN) ends it at the start; a range that ends between the DOWN"
          + " and the reconnect shades like the longer range (the first row after the range)")
  void sameProcessOrNewProcess() {
    Instant t = at(10);
    List<StateEventRecord> events =
        List.of(
            liveness(7, t, "STALE", "session_lost", "stream_closed", null),
            liveness(7, t.plusSeconds(15), "DOWN", "session_lost", "stream_closed", null),
            liveness(7, at(14), "UP", "recovered", null, null),
            liveness(8, t, "STALE", "session_lost", "stream_closed", null),
            liveness(8, t.plusSeconds(15), "DOWN", "session_lost", "stream_closed", null),
            // the UP row first: the reader sorts rows of one time, start before state
            liveness(8, at(14), "UP", "recovered", null, null),
            marker(8, at(14), Outages.AGENT_START),
            liveness(9, t, "STALE", "session_lost", "stream_closed", null),
            marker(9, t.plusSeconds(12), Outages.AGENT_START),
            liveness(9, t.plusSeconds(12), "UP", "recovered", null, null));
    assertThat(Outages.derive(events, FROM, TO, Set.of(), NOW))
        .containsExactly(
            new Outages.Outage(t, at(14), Outages.SESSION_LOST, 7),
            new Outages.Outage(t, t.plusSeconds(15), Outages.SESSION_LOST, 8),
            new Outages.Outage(t, t.plusSeconds(12), Outages.SESSION_LOST, 9));
    // a range that ends between the DOWN and the reconnect: the first row after it (the
    // repository's look-ahead row) decides, so the shading is that of the longer range
    Instant cut = at(12);
    List<StateEventRecord> lookAhead =
        List.of(
            events.get(0),
            events.get(1),
            events.get(2),
            events.get(3),
            events.get(4),
            marker(8, at(14), Outages.AGENT_START));
    assertThat(Outages.derive(lookAhead, FROM, cut, Set.of(), NOW))
        .containsExactly(
            new Outages.Outage(t, cut, Outages.SESSION_LOST, 7),
            new Outages.Outage(t, t.plusSeconds(15), Outages.SESSION_LOST, 8));
    // while the instance is DOWN and has not come back (the range reaches now): ended at the DOWN
    assertThat(Outages.derive(events.subList(0, 2), FROM, at(13), Set.of(), at(13)))
        .containsExactly(new Outages.Outage(t, t.plusSeconds(15), Outages.SESSION_LOST, 7));
  }

  @Test
  @Tag("req:C-345")
  @DisplayName(
      "T-SV-842 an archived instance ends its period at archived_at (archived while STALE: no"
          + " DOWN was ever written), or at its DOWN when it had one; a deleted instance ends it"
          + " at its last state row; markers of instances with nothing going on, and markers"
          + " before the range, add nothing; BUSY ended by the archive is a closed pause")
  void archivedAndDeleted() {
    Instant t = at(10);
    List<StateEventRecord> events =
        List.of(
            liveness(7, t, "STALE", "session_lost", "stream_closed", null),
            marker(7, t.plusSeconds(11), Outages.ARCHIVED),
            liveness(8, t, "STALE", "session_lost", "stream_closed", null),
            liveness(8, t.plusSeconds(15), "DOWN", "session_lost", "stream_closed", null),
            marker(8, at(30), Outages.ARCHIVED),
            liveness(9, t, "STALE", "session_lost", "heartbeat_missed", null),
            marker(9, t, Outages.DELETED),
            liveness(10, at(20), "UP", "recovered", null, null),
            marker(10, at(25), Outages.ARCHIVED),
            liveness(11, at(40), "BUSY", "busy", "gc_pressure", null),
            marker(11, at(41), Outages.ARCHIVED),
            marker(12, FROM.minusSeconds(60), Outages.ARCHIVED));
    Outages.Spans spans =
        Outages.spans(events, FROM, TO, Set.of(), TO.minusSeconds(1), Outages.DEFAULT_OUTAGE_MIN);
    assertThat(spans.outages())
        .containsExactly(
            new Outages.Outage(t, t.plusSeconds(11), Outages.SESSION_LOST, 7),
            new Outages.Outage(t, t.plusSeconds(15), Outages.SESSION_LOST, 8));
    assertThat(spans.pauses())
        .containsExactly(new Outages.Pause(11, at(40), at(41), "gc_pressure", null));
  }
}
