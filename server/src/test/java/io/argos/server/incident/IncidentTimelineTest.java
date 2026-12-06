/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.incident;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.auth.VisibleApps;
import io.argos.server.incident.IncidentTimeline.Entry;
import io.argos.server.incident.IncidentTimeline.Sources;
import io.argos.server.storage.postgres.incident.IncidentRepository.TimelineRow;
import io.argos.server.storage.postgres.incident.IncidentSourceRepository.AlertTransitionRow;
import io.argos.server.storage.postgres.incident.IncidentSourceRepository.CaptureRow;
import io.argos.server.storage.postgres.incident.IncidentSourceRepository.CommandRow;
import io.argos.server.storage.postgres.incident.IncidentSourceRepository.EventRow;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SV-091a {@link IncidentTimeline#merge} (ADR-0010 C-285 (8)): every source in time order, what a
 * {@code listed} caller may not see left out (hidden applications' alerts, events, commands and
 * evidence, server alerts, automatic rows naming a hidden application's alert; the hidden ids of an
 * application change), the server's own events kept, commander names resolved, the entry cap.
 */
@Tag("req:SEC-50")
class IncidentTimelineTest {

  private static final Instant T0 = Instant.parse("2026-12-06T09:00:00Z");
  private static final UUID USER = UUID.fromString("11111111-1111-4111-8111-111111111111");
  private static final UUID OTHER = UUID.fromString("22222222-2222-4222-8222-222222222222");

  private static Instant at(int minutes) {
    return T0.plusSeconds(minutes * 60L);
  }

  private static TimelineRow own(int minute, String kind, String body, String detail) {
    return new TimelineRow(UUID.randomUUID(), at(minute), kind, body, detail, USER, "alice");
  }

  private static AlertTransitionRow alert(int minute, Integer app, String to) {
    return new AlertTransitionRow(
        UUID.randomUUID(),
        at(minute),
        UUID.randomUUID(),
        "High error rate",
        "error_rate",
        app,
        "prod",
        "instance",
        12L,
        "shop-1",
        "PENDING",
        to,
        "critical",
        "condition");
  }

  private static EventRow event(int minute, Integer app, String type) {
    return new EventRow(
        UUID.randomUUID(), at(minute), app, null, null, type, "Title", "1.2.3", null, null);
  }

  private static Sources sources(
      List<TimelineRow> own,
      List<AlertTransitionRow> alerts,
      List<EventRow> events,
      List<CommandRow> commands,
      List<CaptureRow> captures) {
    return new Sources(own, alerts, events, commands, captures, Map.of(OTHER, "bob"));
  }

  @Test
  @DisplayName("T-SV-091a every source merged in time order with its type and kind")
  void mergedInOrder() {
    UUID command = UUID.randomUUID();
    List<Entry> out =
        IncidentTimeline.merge(
            sources(
                List.of(
                    own(5, "note", "Rolled back", null),
                    own(0, "declared", null, "{\"severity\":\"SEV2\"}")),
                List.of(alert(1, 3, "FIRING")),
                List.of(event(-10, 3, "deploy"), event(2, null, "retention_emergency")),
                List.of(
                    new CommandRow(command, at(3), 3, 12, "shop-1", "thread_dump", null, "DONE")),
                List.of(
                    new CaptureRow(
                        UUID.randomUUID(), at(4), 3, 12, "shop-1", command, "thread_dump", null))),
            VisibleApps.ALL);
    assertThat(out)
        .extracting(Entry::type)
        .containsExactly("event", "incident", "alert", "event", "command", "evidence", "note");
    assertThat(out.get(1).kind()).isEqualTo("declared");
    assertThat(out.get(1).detail()).containsEntry("severity", "SEV2");
    assertThat(out.get(2).kind()).isEqualTo("firing");
    assertThat(out.get(2).instanceId()).isEqualTo(12);
    assertThat(out.get(2).detail()).containsEntry("reason", "condition");
    assertThat(out.get(4).commandId()).isEqualTo(command);
    assertThat(out.get(4).actor()).as("a command of the server").isNull();
    assertThat(out.get(6).text()).isEqualTo("Rolled back");
    assertThat(out.get(6).actor()).isEqualTo("alice");
  }

  @Test
  @DisplayName(
      "T-SV-091b a listed caller sees only its applications' rows: hidden alerts, events,"
          + " commands, evidence and server alerts are dropped, server events stay")
  void visibility() {
    VisibleApps listed = VisibleApps.only(Set.of(3));
    List<Entry> out =
        IncidentTimeline.merge(
            sources(
                List.of(
                    own(
                        1,
                        "alert_attached",
                        null,
                        "{\"app_id\":4,\"event_id\":\"" + UUID.randomUUID() + "\"}"),
                    own(2, "alert_attached", null, "{\"event_id\":\"" + UUID.randomUUID() + "\"}"),
                    own(3, "apps", null, "{\"added\":[3,4],\"removed\":[5]}"),
                    own(4, "note", "visible", null)),
                List.of(alert(1, 3, "FIRING"), alert(1, 4, "FIRING"), alert(1, null, "FIRING")),
                List.of(event(2, 4, "deploy"), event(2, null, "stop")),
                List.of(
                    new CommandRow(
                        UUID.randomUUID(), at(3), 4, 40, "pay-1", "thread_dump", "bob", "DONE")),
                List.of(
                    new CaptureRow(
                        UUID.randomUUID(),
                        at(4),
                        4,
                        40,
                        "pay-1",
                        null,
                        "thread_dump",
                        "cooldown"))),
            listed);
    assertThat(out).extracting(Entry::type).containsExactly("alert", "event", "incident", "note");
    assertThat(out.get(0).appId()).isEqualTo(3);
    assertThat(out.get(1).appId()).as("the server's own event").isNull();
    assertThat(out.get(2).kind()).isEqualTo("apps");
    assertThat(out.get(2).detail()).containsEntry("added", "3").containsEntry("removed", "");
    List<Entry> all =
        IncidentTimeline.merge(
            sources(
                List.of(
                    own(2, "alert_attached", null, "{\"event_id\":\"" + UUID.randomUUID() + "\"}")),
                List.of(alert(1, null, "FIRING")),
                List.of(),
                List.of(),
                List.of()),
            VisibleApps.ALL);
    assertThat(all).hasSize(2);
  }

  @Test
  @DisplayName("T-SV-091c commander changes carry the users' names, notes keep their line breaks")
  void commanderNames() {
    List<Entry> out =
        IncidentTimeline.merge(
            sources(
                List.of(
                    own(
                        1,
                        "commander",
                        null,
                        "{\"from\":\"" + USER + "\",\"to\":\"" + OTHER + "\"}"),
                    own(2, "note", "line 1\nline 2", null)),
                List.of(),
                List.of(),
                List.of(),
                List.of()),
            VisibleApps.ALL);
    assertThat(out.get(0).detail()).containsEntry("to_name", "bob").doesNotContainKey("from_name");
    assertThat(out.get(1).text()).isEqualTo("line 1\nline 2");
    assertThat(
            IncidentTimeline.namedUsers(
                List.of(
                    own(
                        1,
                        "commander",
                        null,
                        "{\"from\":\"" + USER + "\",\"to\":\"" + OTHER + "\"}"))))
        .containsExactlyInAnyOrder(USER, OTHER);
  }

  @Test
  @DisplayName("T-SV-091d at most 5,000 entries; broken detail JSON is an empty detail")
  void cap() {
    List<TimelineRow> rows = new ArrayList<>();
    for (int i = 0; i < IncidentTimeline.MAX_ENTRIES + 10; i++) {
      rows.add(own(i, "note", "n" + i, null));
    }
    rows.add(own(-1, "status", null, "{not json"));
    List<Entry> out =
        IncidentTimeline.merge(
            sources(rows, List.of(), List.of(), List.of(), List.of()), VisibleApps.ALL);
    assertThat(out).hasSize(IncidentTimeline.MAX_ENTRIES);
    assertThat(out.get(0).kind()).isEqualTo("status");
    assertThat(out.get(0).detail()).isEmpty();
  }
}
