/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.incident;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorBody;
import io.argos.server.auth.VisibleApps;
import io.argos.server.incident.IncidentRules.Severity;
import io.argos.server.incident.IncidentRules.Status;
import io.argos.server.incident.IncidentRules.Transition;
import io.argos.server.incident.IncidentRules.Window;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SV-090a {@link IncidentRules} (ADR-0010 C-285 (8)): fixed severities and their alert defaults,
 * the status model with the 7-day reopening window, the visibility rule (one visible application,
 * the {@code all} scope for an incident without one), the timeline and "what changed" windows and
 * the text limits.
 */
@Tag("req:SEC-50")
class IncidentRulesTest {

  private static final Instant NOW = Instant.parse("2026-12-06T10:00:00Z");

  @Test
  @DisplayName("T-SV-090a severities are fixed; an alert's critical is SEV2, warn SEV3")
  void severities() {
    assertThat(Severity.values())
        .extracting(Severity::name)
        .containsExactly("SEV1", "SEV2", "SEV3", "SEV4");
    assertThat(Severity.SEV1.meaning()).isEqualTo("total_outage");
    assertThat(Severity.SEV2.meaning()).isEqualTo("major_function_down");
    assertThat(Severity.SEV3.meaning()).isEqualTo("partial_degradation");
    assertThat(Severity.SEV4.meaning()).isEqualTo("minor");
    assertThat(Severity.ofAlert("critical")).isEqualTo(Severity.SEV2);
    assertThat(Severity.ofAlert("warn")).isEqualTo(Severity.SEV3);
    assertThat(Severity.ofAlert(null)).isEqualTo(Severity.SEV3);
    assertThat(Severity.SEV1.critical()).isTrue();
    assertThat(Severity.SEV2.critical()).isTrue();
    assertThat(Severity.SEV3.critical()).isFalse();
    assertThat(Severity.parse("severity", " sev4 ")).isEqualTo(Severity.SEV4);
    assertThatThrownBy(() -> Severity.parse("severity", "SEV5"))
        .isInstanceOf(ApiException.class)
        .satisfies(
            e ->
                assertThat(((ApiException) e).details())
                    .contains(new ErrorBody.Detail("severity", "unsupported_value")));
  }

  @Test
  @DisplayName(
      "T-SV-090a status transitions: active and stable both ways and to resolved, resolved back"
          + " to active within 7 days only, never to stable")
  void transitions() {
    assertThat(IncidentRules.transition(Status.ACTIVE, Status.STABLE, null, NOW))
        .isEqualTo(Transition.ALLOWED);
    assertThat(IncidentRules.transition(Status.STABLE, Status.ACTIVE, null, NOW))
        .isEqualTo(Transition.ALLOWED);
    assertThat(IncidentRules.transition(Status.ACTIVE, Status.RESOLVED, null, NOW))
        .isEqualTo(Transition.ALLOWED);
    assertThat(IncidentRules.transition(Status.STABLE, Status.RESOLVED, null, NOW))
        .isEqualTo(Transition.ALLOWED);
    assertThat(IncidentRules.transition(Status.ACTIVE, Status.ACTIVE, null, NOW))
        .isEqualTo(Transition.SAME);
    Instant resolved = NOW.minus(Duration.ofDays(7));
    assertThat(IncidentRules.transition(Status.RESOLVED, Status.ACTIVE, resolved, NOW))
        .as("exactly 7 days after the resolution")
        .isEqualTo(Transition.ALLOWED);
    assertThat(
            IncidentRules.transition(Status.RESOLVED, Status.ACTIVE, resolved.minusMillis(1), NOW))
        .isEqualTo(Transition.REOPEN_WINDOW_PASSED);
    assertThat(IncidentRules.transition(Status.RESOLVED, Status.STABLE, NOW, NOW))
        .isEqualTo(Transition.NOT_ALLOWED);
    assertThat(IncidentRules.transition(Status.RESOLVED, Status.ACTIVE, null, NOW))
        .isEqualTo(Transition.REOPEN_WINDOW_PASSED);
    assertThat(Status.parse("status", "Stable")).isEqualTo(Status.STABLE);
    assertThatThrownBy(() -> Status.parse("status", "closed")).isInstanceOf(ApiException.class);
  }

  @Test
  @DisplayName(
      "T-SV-090b visibility: one visible application is enough; an incident without one needs"
          + " every application")
  void visibility() {
    VisibleApps listed = VisibleApps.only(Set.of(3));
    assertThat(IncidentRules.visible(listed, List.of(3, 4))).isTrue();
    assertThat(IncidentRules.visible(listed, List.of(4, 5))).isFalse();
    assertThat(IncidentRules.visible(listed, List.of())).isFalse();
    assertThat(IncidentRules.visible(VisibleApps.ALL, List.of())).isTrue();
    assertThat(IncidentRules.visible(VisibleApps.ALL, List.of(9))).isTrue();
    assertThat(IncidentRules.visible(VisibleApps.only(Set.of()), List.of(1))).isFalse();
    assertThat(IncidentRules.visible(null, List.of(1))).isFalse();
  }

  @Test
  @DisplayName(
      "T-SV-090c windows: the timeline is [start - 30 min, resolution (or now) + 10 min], what"
          + " changed the 60 minutes before the start")
  void windows() {
    Instant start = NOW.minus(Duration.ofHours(2));
    Window open = IncidentRules.timelineWindow(start, null, NOW);
    assertThat(open.from()).isEqualTo(start.minus(Duration.ofMinutes(30)));
    assertThat(open.to()).isEqualTo(NOW.plus(Duration.ofMinutes(10)));
    Instant resolved = NOW.minus(Duration.ofHours(1));
    Window closed = IncidentRules.timelineWindow(start, resolved, NOW);
    assertThat(closed.to()).isEqualTo(resolved.plus(Duration.ofMinutes(10)));
    Window future = IncidentRules.timelineWindow(NOW.plusSeconds(30), null, NOW);
    assertThat(future.to()).isEqualTo(NOW.plusSeconds(30).plus(Duration.ofMinutes(10)));
    Window changes = IncidentRules.changesWindow(start);
    assertThat(changes.from()).isEqualTo(start.minus(Duration.ofMinutes(60)));
    assertThat(changes.to()).isEqualTo(start);
  }

  @Test
  @DisplayName(
      "T-SV-090d text limits: title 1 to 200 one line, impact 2,000, long texts 20,000, notes"
          + " 4,000 with line breaks kept, control characters refused")
  void texts() {
    assertThat(IncidentRules.title("  Checkout down ")).isEqualTo("Checkout down");
    assertThat(IncidentRules.title("x".repeat(200))).hasSize(200);
    assertDetail(() -> IncidentRules.title("x".repeat(201)), "title", "too_long");
    assertDetail(() -> IncidentRules.title("  "), "title", "required");
    assertDetail(() -> IncidentRules.title("a\nb"), "title", "invalid_characters");
    assertThat(IncidentRules.text("impact", "line 1\nline 2\t", IncidentRules.MAX_IMPACT))
        .isEqualTo("line 1\nline 2");
    assertThat(IncidentRules.text("impact", "   ", IncidentRules.MAX_IMPACT)).isEmpty();
    assertThat(IncidentRules.text("impact", null, IncidentRules.MAX_IMPACT)).isNull();
    assertDetail(
        () -> IncidentRules.text("impact", "y".repeat(2_001), IncidentRules.MAX_IMPACT),
        "impact",
        "too_long");
    assertThat(IncidentRules.text("summary", "z".repeat(20_000), IncidentRules.MAX_LONG_TEXT))
        .hasSize(20_000);
    assertDetail(
        () -> IncidentRules.text("summary", "z".repeat(20_001), IncidentRules.MAX_LONG_TEXT),
        "summary",
        "too_long");
    assertDetail(
        () -> IncidentRules.text("summary", "bell\u0007", IncidentRules.MAX_LONG_TEXT),
        "summary",
        "invalid_characters");
    assertThat(IncidentRules.note("a\nb")).isEqualTo("a\nb");
    assertDetail(() -> IncidentRules.note(""), "text", "required");
    assertDetail(() -> IncidentRules.note("n".repeat(4_001)), "text", "too_long");
  }

  @Test
  @DisplayName(
      "T-SV-090d times: a start at most 30 days back and not in the future, a note at most 24"
          + " hours before the start")
  void times() {
    assertThat(IncidentRules.startedAt(NOW.minus(Duration.ofDays(30)), NOW))
        .isEqualTo(NOW.minus(Duration.ofDays(30)));
    assertDetail(
        () -> IncidentRules.startedAt(NOW.minus(Duration.ofDays(30)).minusSeconds(1), NOW),
        "started_at",
        "too_old");
    assertDetail(
        () -> IncidentRules.startedAt(NOW.plus(Duration.ofMinutes(2)), NOW),
        "started_at",
        "in_future");
    Instant start = NOW.minus(Duration.ofHours(1));
    assertThat(IncidentRules.noteTime(start.minus(Duration.ofHours(24)), start, NOW))
        .isEqualTo(start.minus(Duration.ofHours(24)));
    assertDetail(
        () -> IncidentRules.noteTime(start.minus(Duration.ofHours(24)).minusSeconds(1), start, NOW),
        "ts",
        "too_old");
    assertDetail(
        () -> IncidentRules.noteTime(NOW.plus(Duration.ofMinutes(5)), start, NOW),
        "ts",
        "in_future");
    assertThat(IncidentRules.name(42)).isEqualTo("INC-42");
  }

  @Test
  @DisplayName("T-SV-090e the limits of C-285 (8)")
  void limits() {
    assertThat(IncidentRules.MAX_OPEN).isEqualTo(100);
    assertThat(IncidentRules.MAX_APPS).isEqualTo(20);
    assertThat(IncidentRules.MAX_CHANNELS).isEqualTo(10);
    assertThat(IncidentRules.MAX_ALERTS).isEqualTo(500);
    assertThat(IncidentRules.MAX_NOTES).isEqualTo(1_000);
    assertThat(IncidentRules.MAX_NOTE).isEqualTo(4_000);
    assertThat(IncidentRules.MAX_TITLE).isEqualTo(200);
    assertThat(IncidentRules.MAX_IMPACT).isEqualTo(2_000);
    assertThat(IncidentRules.MAX_LONG_TEXT).isEqualTo(20_000);
    assertThat(IncidentRules.REOPEN_WINDOW).isEqualTo(Duration.ofDays(7));
  }

  private static void assertDetail(Runnable call, String field, String reason) {
    assertThatThrownBy(call::run)
        .isInstanceOf(ApiException.class)
        .satisfies(
            e ->
                assertThat(((ApiException) e).details())
                    .contains(new ErrorBody.Detail(field, reason)));
  }
}
