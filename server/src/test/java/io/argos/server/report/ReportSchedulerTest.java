/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.report;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.report.ReportPeriods.Due;
import io.argos.server.storage.postgres.report.ReportRepository.ScheduleRow;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SV-061d: when a schedule sends (ADR-0010 C-275 (4)): once per period, a missed send within 24
 * hours after its due time (a restart), never later, and a failed build again after 10 minutes.
 */
@Tag("req:F-S12")
class ReportSchedulerTest {

  private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
  private static final LocalTime EIGHT = LocalTime.of(8, 0);

  private static ScheduleRow schedule(
      @Nullable Instant lastPeriodFrom, @Nullable String lastStatus, @Nullable Instant lastRunAt) {
    return new ScheduleRow(
        UUID.randomUUID(),
        "daily shop",
        3,
        "shop",
        false,
        null,
        "daily",
        "08:00",
        1,
        List.of(UUID.randomUUID()),
        true,
        lastPeriodFrom,
        lastRunAt,
        lastStatus,
        null,
        null,
        Instant.parse("2026-11-01T00:00:00Z"),
        null,
        null,
        Instant.parse("2026-11-01T00:00:00Z"));
  }

  private static Due due(Instant now) {
    return ReportPeriods.latestDue(ReportKind.DAILY, EIGHT, DayOfWeek.MONDAY, now, SEOUL);
  }

  @Test
  @DisplayName("T-SV-061d a due period not claimed yet runs at the send time")
  void dueRuns() {
    Instant now = Instant.parse("2026-12-02T23:00:30Z"); // 08:00:30 Seoul
    Due d = due(now);
    Instant claimedBefore = d.period().previous().from();
    assertThat(ReportScheduler.shouldRun(schedule(claimedBefore, "ok", null), d, now)).isTrue();
  }

  @Test
  @DisplayName("T-SV-061d a claimed period is not sent again (once per schedule and period)")
  void oncePerPeriod() {
    Instant now = Instant.parse("2026-12-03T05:00:00Z");
    Due d = due(now);
    assertThat(ReportScheduler.shouldRun(schedule(d.period().from(), "ok", now), d, now)).isFalse();
  }

  @Test
  @DisplayName(
      "T-SV-061d after a restart a missed send goes out within 24 hours of its due time, not later")
  void catchUp() {
    Instant due = Instant.parse("2026-12-02T23:00:00Z");
    // The server was down from 07:00 to 06:59 the next day (23 h 59 min after the due time).
    Instant late = due.plus(Duration.ofHours(23).plusMinutes(59));
    Due d = due(late);
    assertThat(d.at()).isEqualTo(due);
    Instant previous = d.period().previous().from();
    assertThat(ReportScheduler.shouldRun(schedule(previous, "ok", null), d, late)).isTrue();
    // 24 h 1 min after: the period is skipped (the next one is sent at the next due time).
    Instant tooLate = due.plus(Duration.ofHours(24).plusMinutes(1));
    Due d2 = ReportPeriods.latestDue(ReportKind.DAILY, EIGHT, DayOfWeek.MONDAY, tooLate, SEOUL);
    assertThat(d2.at()).isEqualTo(due.plus(Duration.ofDays(1)));
    Instant days = Instant.parse("2026-12-03T23:00:00Z").minus(Duration.ofDays(2));
    Due old = new Due(due, d.period());
    assertThat(ReportScheduler.shouldRun(schedule(days, "ok", null), old, tooLate)).isFalse();
  }

  @Test
  @DisplayName("T-SV-061d a failed build is tried again after 10 minutes, within the window")
  void retryAfterFailedBuild() {
    Instant now = Instant.parse("2026-12-03T00:00:00Z");
    Due d = due(now);
    Instant previous = d.period().previous().from();
    assertThat(
            ReportScheduler.shouldRun(
                schedule(previous, "build_failed", now.minus(Duration.ofMinutes(9))), d, now))
        .isFalse();
    assertThat(
            ReportScheduler.shouldRun(
                schedule(previous, "build_failed", now.minus(Duration.ofMinutes(10))), d, now))
        .isTrue();
  }

  @Test
  @DisplayName("T-SV-061d a new schedule never claimed runs for its latest due period")
  void neverClaimed() {
    Instant now = Instant.parse("2026-12-03T00:00:00Z");
    assertThat(ReportScheduler.shouldRun(schedule(null, null, null), due(now), now)).isTrue();
  }
}
