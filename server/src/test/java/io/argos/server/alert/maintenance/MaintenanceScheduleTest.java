/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.maintenance;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.alert.maintenance.MaintenanceSchedule.Occurrence;
import io.argos.server.alert.maintenance.MaintenanceWindow.Schedule;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The schedule arithmetic of maintenance windows (ADR-0010 C-285 (2)): one-off windows, weekly
 * occurrences in the server's display time zone across midnight and daylight saving changes, the
 * last day, the early end and the 7-day run of the health check.
 */
@Tag("req:F-S26")
class MaintenanceScheduleTest {

  private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
  private static final ZoneId BERLIN = ZoneId.of("Europe/Berlin");

  static MaintenanceWindow window(Schedule s, Instant endedEarly, Instant skipUntil) {
    return new MaintenanceWindow(
        UUID.randomUUID(),
        "w",
        null,
        MaintenanceWindow.Origin.MAINTENANCE,
        new MaintenanceWindow.Scope(
            true, List.of(), List.of(), List.of(), List.of(), List.of(), List.of()),
        s,
        endedEarly,
        skipUntil,
        null,
        null,
        null,
        null,
        null,
        null,
        1);
  }

  private static Instant seoul(String local) {
    return ZonedDateTime.of(java.time.LocalDateTime.parse(local), SEOUL).toInstant();
  }

  @Test
  @DisplayName("T-SV-080d one-off: active in [starts_at, ends_at), upcoming before, past after")
  void once() {
    Instant from = Instant.parse("2026-12-07T01:00:00Z");
    MaintenanceWindow w = window(Schedule.once(from, from.plusSeconds(3600)), null, null);
    assertThat(MaintenanceSchedule.activeAt(w, from.minusMillis(1), SEOUL)).isEmpty();
    assertThat(MaintenanceSchedule.activeAt(w, from, SEOUL)).isPresent();
    assertThat(MaintenanceSchedule.activeAt(w, from.plusSeconds(3600), SEOUL))
        .as("end exclusive")
        .isEmpty();
    assertThat(MaintenanceSchedule.next(w, from.minusSeconds(1), SEOUL)).isPresent();
    assertThat(MaintenanceSchedule.finished(w, from.plusSeconds(3600), SEOUL)).isTrue();
    assertThat(MaintenanceSchedule.lastEnded(w, from.plusSeconds(3601), SEOUL)).isPresent();
  }

  @Test
  @DisplayName(
      "T-SV-080d weekly Sunday 23:00 for 2 hours in Asia/Seoul covers Monday 00:30 (across"
          + " midnight), not Monday 01:00; the next occurrence is the following Sunday")
  void weeklyAcrossMidnight() {
    MaintenanceWindow w =
        window(
            Schedule.weekly(EnumSet.of(DayOfWeek.SUNDAY), LocalTime.of(23, 0), 120, null),
            null,
            null);
    // 2026-12-06 is a Sunday.
    assertThat(MaintenanceSchedule.activeAt(w, seoul("2026-12-06T22:59:59"), SEOUL)).isEmpty();
    Occurrence o =
        MaintenanceSchedule.activeAt(w, seoul("2026-12-07T00:30:00"), SEOUL).orElseThrow();
    assertThat(o.start()).isEqualTo(seoul("2026-12-06T23:00:00"));
    assertThat(o.end()).isEqualTo(seoul("2026-12-07T01:00:00"));
    assertThat(MaintenanceSchedule.activeAt(w, seoul("2026-12-07T01:00:00"), SEOUL)).isEmpty();
    assertThat(
            MaintenanceSchedule.next(w, seoul("2026-12-07T01:00:00"), SEOUL).orElseThrow().start())
        .isEqualTo(seoul("2026-12-13T23:00:00"));
    assertThat(MaintenanceSchedule.activeAt(w, seoul("2026-12-07T00:30:00"), ZoneId.of("UTC")))
        .as("the same instant is outside the window in another display time zone")
        .isEmpty();
  }

  @Test
  @DisplayName(
      "T-SV-080d weekly 02:30 on a spring-forward day in Europe/Berlin starts at 03:30 local (the"
          + " gap moves it forward) and lasts its real duration")
  void daylightSaving() {
    MaintenanceWindow w =
        window(
            Schedule.weekly(EnumSet.of(DayOfWeek.SUNDAY), LocalTime.of(2, 30), 60, null),
            null,
            null);
    // 2027-03-28 (Sunday): clocks go from 02:00 to 03:00 in Berlin.
    Instant start = ZonedDateTime.of(2027, 3, 28, 3, 30, 0, 0, BERLIN).toInstant();
    Occurrence o = MaintenanceSchedule.activeAt(w, start.plusSeconds(60), BERLIN).orElseThrow();
    assertThat(o.start()).isEqualTo(start);
    assertThat(Duration.between(o.start(), o.end())).isEqualTo(Duration.ofMinutes(60));
  }

  @Test
  @DisplayName(
      "T-SV-080d weekly until: no occurrence after the last day; an occurrence started on the last"
          + " day still runs past midnight; then finished")
  void until() {
    MaintenanceWindow w =
        window(
            Schedule.weekly(
                EnumSet.allOf(DayOfWeek.class),
                LocalTime.of(23, 0),
                120,
                LocalDate.parse("2026-12-08")),
            null,
            null);
    assertThat(MaintenanceSchedule.activeAt(w, seoul("2026-12-09T00:30:00"), SEOUL))
        .as("the occurrence of the last day")
        .isPresent();
    assertThat(MaintenanceSchedule.activeAt(w, seoul("2026-12-09T23:30:00"), SEOUL)).isEmpty();
    assertThat(MaintenanceSchedule.finished(w, seoul("2026-12-09T01:00:00"), SEOUL)).isTrue();
    assertThat(MaintenanceSchedule.finishedAt(w, SEOUL)).isEqualTo(seoul("2026-12-09T01:00:00"));
  }

  @Test
  @DisplayName(
      "T-SV-080d an early end of a weekly occurrence (skip_until) ends only that occurrence; the"
          + " real end of the occurrence is the early end")
  void earlyEndWeekly() {
    Schedule s = Schedule.weekly(EnumSet.of(DayOfWeek.MONDAY), LocalTime.of(9, 0), 60, null);
    Instant early = seoul("2026-12-07T09:20:00");
    MaintenanceWindow w = window(s, early, seoul("2026-12-07T10:00:00"));
    assertThat(MaintenanceSchedule.activeAt(w, seoul("2026-12-07T09:30:00"), SEOUL)).isEmpty();
    assertThat(MaintenanceSchedule.activeAt(w, seoul("2026-12-14T09:30:00"), SEOUL)).isPresent();
    Occurrence o = new Occurrence(seoul("2026-12-07T09:00:00"), seoul("2026-12-07T10:00:00"));
    assertThat(MaintenanceSchedule.realEnd(w, o)).isEqualTo(early);
  }

  @Test
  @DisplayName(
      "T-SV-085d the longest run: a one-off window's length, a weekly 24-hour window every day"
          + " never ends, shorter weekly occurrences run their duration")
  void longestRun() {
    Instant from = Instant.parse("2026-12-01T00:00:00Z");
    assertThat(
            MaintenanceSchedule.longestRun(
                window(Schedule.once(from, from.plus(Duration.ofDays(8))), null, null)))
        .isEqualTo(Duration.ofDays(8));
    assertThat(
            MaintenanceSchedule.longestRun(
                window(
                    Schedule.weekly(EnumSet.allOf(DayOfWeek.class), LocalTime.MIDNIGHT, 1440, null),
                    null,
                    null)))
        .isGreaterThan(Duration.ofDays(7));
    assertThat(
            MaintenanceSchedule.longestRun(
                window(
                    Schedule.weekly(Set.of(DayOfWeek.MONDAY), LocalTime.MIDNIGHT, 90, null),
                    null,
                    null)))
        .isEqualTo(Duration.ofMinutes(90));
  }
}
