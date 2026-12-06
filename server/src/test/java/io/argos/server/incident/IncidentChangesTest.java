/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.incident;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.incident.IncidentChanges.Change;
import io.argos.server.storage.postgres.incident.IncidentSourceRepository.AlertTransitionRow;
import io.argos.server.storage.postgres.incident.IncidentSourceRepository.EventRow;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * T-SV-092a {@link IncidentChanges} (ADR-0010 C-285 (8)): only concrete changes before the start,
 * nearest first; symptoms (any other alert), server starts and stops, agent stops and state changes
 * other than DOWN are never offered.
 */
class IncidentChangesTest {

  private static final Instant START = Instant.parse("2026-12-06T10:00:00Z");

  private static EventRow event(int minutesBefore, String type, Integer instance, String to) {
    return new EventRow(
        UUID.randomUUID(),
        START.minusSeconds(minutesBefore * 60L),
        3,
        instance,
        instance == null ? null : "shop-" + instance,
        type,
        "a title that never shows",
        "deploy".equals(type) ? "1.4.0" : "ignored",
        to,
        "alice");
  }

  private static AlertTransitionRow alert(int minutesBefore, String metric, String to) {
    return new AlertTransitionRow(
        UUID.randomUUID(),
        START.minusSeconds(minutesBefore * 60L),
        UUID.randomUUID(),
        "Disk almost full",
        metric,
        3,
        "prod",
        "instance",
        12L,
        "shop-12",
        "PENDING",
        to,
        "warn",
        "condition");
  }

  @Test
  @DisplayName("T-SV-092a the kinds of change, nearest first, with the seconds before the start")
  void kinds() {
    List<Change> out =
        IncidentChanges.of(
            List.of(
                event(50, "deploy", null, null),
                event(40, "config", null, null),
                event(30, "kill_switch", null, null),
                event(20, "start", 12, null),
                event(10, "state", 12, "DOWN"),
                new EventRow(
                    UUID.randomUUID(),
                    START.minusSeconds(300),
                    null,
                    null,
                    null,
                    "retention_emergency",
                    "t",
                    null,
                    null,
                    null)),
            List.of(alert(2, "system_disk_usage_ratio", "FIRING")),
            START);
    assertThat(out)
        .extracting(Change::kind)
        .containsExactly(
            "disk",
            "retention_emergency",
            "instance_down",
            "agent_restart",
            "kill_switch",
            "config",
            "deploy");
    assertThat(out.get(0).secondsBefore()).isEqualTo(120);
    assertThat(out.get(0).instanceId()).isEqualTo(12);
    assertThat(out.get(0).ruleName()).isEqualTo("Disk almost full");
    Change deploy = out.get(6);
    assertThat(deploy.version()).isEqualTo("1.4.0");
    assertThat(deploy.actor()).isEqualTo("alice");
    assertThat(out.get(5).version()).as("only deploys carry a version").isNull();
  }

  @Test
  @DisplayName(
      "T-SV-092b symptoms and non-changes are left out: other alert metrics, server start and"
          + " stop, agent stop, state other than DOWN, crashes, changes after the start")
  void symptomsLeftOut() {
    List<Change> out =
        IncidentChanges.of(
            List.of(
                event(10, "start", null, null),
                event(10, "stop", 12, null),
                event(10, "state", 12, "STALE"),
                event(10, "crash", 12, null),
                event(10, "apdex_t_change", null, null),
                event(-1, "deploy", null, null)),
            List.of(
                alert(5, "error_rate", "FIRING"),
                alert(5, "response_time_p95_ms", "FIRING"),
                alert(5, "system_disk_usage_ratio", "RESOLVED")),
            START);
    assertThat(out).isEmpty();
    assertThat(IncidentChanges.DISK_METRICS)
        .containsExactlyInAnyOrder("system_disk_usage_ratio", "argos_server_disk_usage_ratio");
  }

  @Test
  @DisplayName("T-SV-092c at most 200 changes, the nearest kept")
  void cap() {
    List<EventRow> events = new ArrayList<>();
    for (int i = 0; i < IncidentChanges.MAX_CHANGES + 20; i++) {
      events.add(
          new EventRow(
              UUID.randomUUID(),
              START.minusSeconds(i + 1L),
              3,
              null,
              null,
              "config",
              null,
              null,
              null,
              null));
    }
    List<Change> out = IncidentChanges.of(events, List.of(), START);
    assertThat(out).hasSize(IncidentChanges.MAX_CHANGES);
    assertThat(out.get(0).secondsBefore()).isEqualTo(1);
  }
}
