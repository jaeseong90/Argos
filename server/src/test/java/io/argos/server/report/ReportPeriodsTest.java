/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.report;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.report.ReportPeriods.Due;
import io.argos.server.report.ReportPeriods.Period;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SV-061a: report periods, due times and trend buckets in the display time zone (ADR-0010 C-275
 * (1), (4)) for UTC, Asia/Seoul (+09:00), Asia/Kolkata (+05:30), Asia/Kathmandu (+05:45) and a
 * daylight saving zone (America/New_York).
 */
@Tag("req:F-S12")
class ReportPeriodsTest {

  private static final ZoneId UTC = ZoneId.of("UTC");
  private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
  private static final ZoneId KOLKATA = ZoneId.of("Asia/Kolkata");
  private static final ZoneId KATHMANDU = ZoneId.of("Asia/Kathmandu");
  private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");

  @Test
  @DisplayName("T-SV-061a a daily period is one local day: UTC, Seoul, Kolkata and Kathmandu edges")
  void dailyEdges() {
    LocalDate day = LocalDate.of(2026, 12, 3);
    assertThat(ReportPeriods.period(ReportKind.DAILY, day, UTC))
        .isEqualTo(
            new Period(
                Instant.parse("2026-12-03T00:00:00Z"), Instant.parse("2026-12-04T00:00:00Z")));
    assertThat(ReportPeriods.period(ReportKind.DAILY, day, SEOUL))
        .isEqualTo(
            new Period(
                Instant.parse("2026-12-02T15:00:00Z"), Instant.parse("2026-12-03T15:00:00Z")));
    assertThat(ReportPeriods.period(ReportKind.DAILY, day, KOLKATA))
        .isEqualTo(
            new Period(
                Instant.parse("2026-12-02T18:30:00Z"), Instant.parse("2026-12-03T18:30:00Z")));
    assertThat(ReportPeriods.period(ReportKind.DAILY, day, KATHMANDU))
        .isEqualTo(
            new Period(
                Instant.parse("2026-12-02T18:15:00Z"), Instant.parse("2026-12-03T18:15:00Z")));
  }

  @Test
  @DisplayName(
      "T-SV-061a daylight saving days are 23 and 25 hours long with 23 and 25 hourly buckets; the"
          + " previous period has the same length")
  void daylightSaving() {
    Period spring = ReportPeriods.period(ReportKind.DAILY, LocalDate.of(2026, 3, 8), NEW_YORK);
    assertThat(spring.length()).isEqualTo(Duration.ofHours(23));
    assertThat(spring.previous().length()).isEqualTo(Duration.ofHours(23));
    assertThat(spring.previous().to()).isEqualTo(spring.from());
    assertThat(ReportPeriods.bucketEdges(ReportKind.DAILY, spring, NEW_YORK)).hasSize(24);

    Period fall = ReportPeriods.period(ReportKind.DAILY, LocalDate.of(2026, 11, 1), NEW_YORK);
    assertThat(fall.length()).isEqualTo(Duration.ofHours(25));
    List<Instant> edges = ReportPeriods.bucketEdges(ReportKind.DAILY, fall, NEW_YORK);
    assertThat(edges).hasSize(26);
    assertThat(edges.get(0)).isEqualTo(Instant.parse("2026-11-01T04:00:00Z"));
    assertThat(edges.get(25)).isEqualTo(Instant.parse("2026-11-02T05:00:00Z"));

    // A week over the change: 7 local days of 24, 24, ..., 25 hours; the edges are local midnights.
    Period week = ReportPeriods.period(ReportKind.WEEKLY, LocalDate.of(2026, 10, 28), NEW_YORK);
    assertThat(ReportPeriods.firstDay(week, NEW_YORK)).isEqualTo(LocalDate.of(2026, 10, 26));
    assertThat(ReportPeriods.lastDay(week, NEW_YORK)).isEqualTo(LocalDate.of(2026, 11, 1));
    assertThat(week.length()).isEqualTo(Duration.ofHours(7 * 24 + 1));
    List<Instant> days = ReportPeriods.bucketEdges(ReportKind.WEEKLY, week, NEW_YORK);
    assertThat(days).hasSize(8);
    assertThat(days.get(6)).isEqualTo(Instant.parse("2026-11-01T04:00:00Z"));
    assertThat(days.get(7)).isEqualTo(Instant.parse("2026-11-02T05:00:00Z"));
  }

  @Test
  @DisplayName("T-SV-061a a weekly period runs Monday 00:00 to the next Monday 00:00 (local)")
  void weekly() {
    Period week = ReportPeriods.period(ReportKind.WEEKLY, LocalDate.of(2026, 12, 3), SEOUL);
    assertThat(week.from()).isEqualTo(Instant.parse("2026-11-29T15:00:00Z"));
    assertThat(week.to()).isEqualTo(Instant.parse("2026-12-06T15:00:00Z"));
    assertThat(ReportPeriods.firstDay(week, SEOUL)).isEqualTo(LocalDate.of(2026, 11, 30));
    assertThat(ReportPeriods.lastDay(week, SEOUL)).isEqualTo(LocalDate.of(2026, 12, 6));
    assertThat(week.previous().from()).isEqualTo(Instant.parse("2026-11-22T15:00:00Z"));
  }

  @Test
  @DisplayName("T-SV-061a the last complete period is yesterday, or last week (Monday to Sunday)")
  void lastComplete() {
    // Thursday 2026-12-03 01:00 in Seoul is Wednesday 16:00 UTC.
    Instant now = Instant.parse("2026-12-02T16:00:00Z");
    assertThat(
            ReportPeriods.firstDay(ReportPeriods.lastComplete(ReportKind.DAILY, now, SEOUL), SEOUL))
        .isEqualTo(LocalDate.of(2026, 12, 2));
    assertThat(ReportPeriods.firstDay(ReportPeriods.lastComplete(ReportKind.DAILY, now, UTC), UTC))
        .isEqualTo(LocalDate.of(2026, 12, 1));
    Period week = ReportPeriods.lastComplete(ReportKind.WEEKLY, now, SEOUL);
    assertThat(ReportPeriods.firstDay(week, SEOUL)).isEqualTo(LocalDate.of(2026, 11, 23));
    assertThat(ReportPeriods.lastDay(week, SEOUL)).isEqualTo(LocalDate.of(2026, 11, 29));
  }

  @Test
  @DisplayName(
      "T-SV-061a due times: a daily schedule at 08:00 reports the previous day; a weekly one on its"
          + " weekday reports the previous Monday-to-Sunday week")
  void dueTimes() {
    LocalTime eight = LocalTime.of(8, 0);
    // 2026-12-03 07:59 Seoul: the latest due is 2026-12-02 08:00 (for 12-01).
    Instant before = Instant.parse("2026-12-02T22:59:00Z");
    Due d = ReportPeriods.latestDue(ReportKind.DAILY, eight, DayOfWeek.MONDAY, before, SEOUL);
    assertThat(d.at()).isEqualTo(Instant.parse("2026-12-01T23:00:00Z"));
    assertThat(ReportPeriods.firstDay(d.period(), SEOUL)).isEqualTo(LocalDate.of(2026, 12, 1));
    Due next = ReportPeriods.nextDue(ReportKind.DAILY, eight, DayOfWeek.MONDAY, before, SEOUL);
    assertThat(next.at()).isEqualTo(Instant.parse("2026-12-02T23:00:00Z"));
    assertThat(ReportPeriods.firstDay(next.period(), SEOUL)).isEqualTo(LocalDate.of(2026, 12, 2));
    // At 08:00 exactly it is due.
    Due at =
        ReportPeriods.latestDue(
            ReportKind.DAILY,
            eight,
            DayOfWeek.MONDAY,
            Instant.parse("2026-12-02T23:00:00Z"),
            SEOUL);
    assertThat(at.at()).isEqualTo(Instant.parse("2026-12-02T23:00:00Z"));

    // Weekly on Monday 08:00 Kolkata; now Thursday 2026-12-03 12:00 Kolkata.
    Instant thursday = Instant.parse("2026-12-03T06:30:00Z");
    Due w = ReportPeriods.latestDue(ReportKind.WEEKLY, eight, DayOfWeek.MONDAY, thursday, KOLKATA);
    assertThat(w.at()).isEqualTo(Instant.parse("2026-11-30T02:30:00Z"));
    assertThat(ReportPeriods.firstDay(w.period(), KOLKATA)).isEqualTo(LocalDate.of(2026, 11, 23));
    assertThat(ReportPeriods.lastDay(w.period(), KOLKATA)).isEqualTo(LocalDate.of(2026, 11, 29));
    Due wn = ReportPeriods.nextDue(ReportKind.WEEKLY, eight, DayOfWeek.MONDAY, thursday, KOLKATA);
    assertThat(wn.at()).isEqualTo(Instant.parse("2026-12-07T02:30:00Z"));
    assertThat(ReportPeriods.firstDay(wn.period(), KOLKATA)).isEqualTo(LocalDate.of(2026, 11, 30));

    // Weekly on Sunday: the week that ends that day is not complete yet, so the one before.
    Instant sunday = Instant.parse("2026-12-06T01:00:00Z"); // Sunday 10:00 Seoul
    Due s = ReportPeriods.latestDue(ReportKind.WEEKLY, eight, DayOfWeek.SUNDAY, sunday, SEOUL);
    assertThat(ReportPeriods.firstDay(s.period(), SEOUL)).isEqualTo(LocalDate.of(2026, 11, 23));
  }

  @Test
  @DisplayName(
      "T-SV-061a the trend is read at the largest step that every local edge is a multiple of: 1h"
          + " for Seoul, 30m for Kolkata, 15m for Kathmandu; fine buckets fall into one local bucket")
  void fineSteps() {
    Period seoul = ReportPeriods.period(ReportKind.WEEKLY, LocalDate.of(2026, 12, 3), SEOUL);
    assertThat(ReportPeriods.fineStep(ReportPeriods.bucketEdges(ReportKind.WEEKLY, seoul, SEOUL)))
        .contains(Duration.ofHours(1));
    Period kolkata = ReportPeriods.period(ReportKind.DAILY, LocalDate.of(2026, 12, 3), KOLKATA);
    List<Instant> edges = ReportPeriods.bucketEdges(ReportKind.DAILY, kolkata, KOLKATA);
    assertThat(edges).hasSize(25);
    assertThat(edges.get(1)).isEqualTo(Instant.parse("2026-12-02T19:30:00Z"));
    assertThat(ReportPeriods.fineStep(edges)).contains(Duration.ofMinutes(30));
    // 19:00 UTC (00:30 local) is in the first local hour, 19:30 UTC in the second.
    assertThat(ReportPeriods.bucketOf(edges, Instant.parse("2026-12-02T19:00:00Z"))).isZero();
    assertThat(ReportPeriods.bucketOf(edges, Instant.parse("2026-12-02T19:30:00Z"))).isEqualTo(1);
    assertThat(ReportPeriods.bucketOf(edges, Instant.parse("2026-12-03T18:00:00Z"))).isEqualTo(23);
    assertThat(ReportPeriods.bucketOf(edges, Instant.parse("2026-12-03T18:30:00Z"))).isEqualTo(-1);
    assertThat(ReportPeriods.bucketOf(edges, Instant.parse("2026-12-02T18:29:59Z"))).isEqualTo(-1);

    Period kathmandu =
        ReportPeriods.period(ReportKind.WEEKLY, LocalDate.of(2026, 12, 3), KATHMANDU);
    assertThat(
            ReportPeriods.fineStep(
                ReportPeriods.bucketEdges(ReportKind.WEEKLY, kathmandu, KATHMANDU)))
        .contains(Duration.ofMinutes(15));
  }
}
