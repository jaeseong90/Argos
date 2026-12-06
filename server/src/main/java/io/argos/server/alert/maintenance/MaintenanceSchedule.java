/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.maintenance;

import io.argos.server.alert.maintenance.MaintenanceWindow.Kind;
import io.argos.server.alert.maintenance.MaintenanceWindow.Schedule;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Optional;

/**
 * The time arithmetic of maintenance windows (ADR-0010 C-285 (2)). A one-off window is active in
 * {@code [starts_at, ends_at)}. A weekly window has one occurrence per listed day: it starts at the
 * local {@code start_time} of that day in the server's display time zone ({@code
 * argos.server.timezone}) and lasts {@code duration_minutes} of real time, so an occurrence may run
 * past midnight into the next day; a start time that does not exist on a daylight saving day moves
 * forward by the gap ({@link ZonedDateTime#of}), an ambiguous one takes the earlier offset. The
 * last day an occurrence starts is {@code until} (inclusive). After an early end a weekly window is
 * not active before {@code skip_until} (the end of the occurrence that was ended).
 */
public final class MaintenanceSchedule {

  /** Days a weekly search looks ahead or back (a week and a day). */
  static final int SEARCH_DAYS = 8;

  private MaintenanceSchedule() {}

  /**
   * One active period of a window.
   *
   * @param start inclusive
   * @param end exclusive
   */
  public record Occurrence(Instant start, Instant end) {

    /** Whether {@code t} is inside. */
    public boolean contains(Instant t) {
      return !t.isBefore(start) && t.isBefore(end);
    }
  }

  /** The occurrence active at {@code t}, if any. */
  public static Optional<Occurrence> activeAt(MaintenanceWindow w, Instant t, ZoneId zone) {
    Schedule s = w.schedule();
    if (s.kind() == Kind.ONCE) {
      Occurrence o = new Occurrence(s.startsAt(), s.endsAt());
      return o.contains(t) ? Optional.of(o) : Optional.empty();
    }
    if (w.skipUntil() != null && t.isBefore(w.skipUntil())) {
      return Optional.empty();
    }
    LocalDate today = t.atZone(zone).toLocalDate();
    // An occurrence lasts at most 24 hours: one that covers t started today or yesterday (two days
    // back covers a 24-hour occurrence across a daylight saving change).
    Occurrence best = null;
    for (int back = 2; back >= 0; back--) {
      Occurrence o = occurrence(s, today.minusDays(back), zone);
      if (o != null && o.contains(t)) {
        best = o;
      }
    }
    return Optional.ofNullable(best);
  }

  /** The first occurrence that starts after {@code t} (strictly), if any. */
  public static Optional<Occurrence> next(MaintenanceWindow w, Instant t, ZoneId zone) {
    Schedule s = w.schedule();
    if (s.kind() == Kind.ONCE) {
      return s.startsAt().isAfter(t)
          ? Optional.of(new Occurrence(s.startsAt(), s.endsAt()))
          : Optional.empty();
    }
    LocalDate today = t.atZone(zone).toLocalDate();
    for (int ahead = 0; ahead <= SEARCH_DAYS; ahead++) {
      Occurrence o = occurrence(s, today.plusDays(ahead), zone);
      if (o != null && o.start().isAfter(t)) {
        return Optional.of(o);
      }
    }
    return Optional.empty();
  }

  /**
   * The latest occurrence that ended at or before {@code t} (within the last week for a weekly
   * window), with its real end (an early end), if any.
   */
  public static Optional<Occurrence> lastEnded(MaintenanceWindow w, Instant t, ZoneId zone) {
    Schedule s = w.schedule();
    if (s.kind() == Kind.ONCE) {
      return s.endsAt().isAfter(t)
          ? Optional.empty()
          : Optional.of(new Occurrence(s.startsAt(), s.endsAt()));
    }
    LocalDate today = t.atZone(zone).toLocalDate();
    for (int back = 0; back <= SEARCH_DAYS; back++) {
      Occurrence o = occurrence(s, today.minusDays(back), zone);
      if (o == null) {
        continue;
      }
      Instant end = realEnd(w, o);
      if (!end.isAfter(t)) {
        return Optional.of(new Occurrence(o.start(), end));
      }
    }
    return Optional.empty();
  }

  /** Whether the window is never active at or after {@code t}. */
  public static boolean finished(MaintenanceWindow w, Instant t, ZoneId zone) {
    Schedule s = w.schedule();
    if (s.kind() == Kind.ONCE) {
      return !s.endsAt().isAfter(t);
    }
    if (s.until() == null) {
      return false;
    }
    return activeAt(w, t, zone).isEmpty() && next(w, t, zone).isEmpty();
  }

  /**
   * When the window was or will be finished: the end of a one-off window, the end of the last
   * occurrence of a weekly window with {@code until}, or null when it never finishes.
   */
  public static Instant finishedAt(MaintenanceWindow w, ZoneId zone) {
    Schedule s = w.schedule();
    if (s.kind() == Kind.ONCE) {
      return s.endsAt();
    }
    if (s.until() == null) {
      return null;
    }
    for (int back = 0; back < 7; back++) {
      Occurrence o = occurrence(s, s.until().minusDays(back), zone);
      if (o != null) {
        return o.end();
      }
    }
    return null;
  }

  /**
   * The real end of an occurrence: the early end when the window was ended during it, else its
   * scheduled end.
   */
  public static Instant realEnd(MaintenanceWindow w, Occurrence o) {
    Instant early = w.endedEarlyAt();
    if (early != null && !early.isBefore(o.start()) && early.isBefore(o.end())) {
      return early;
    }
    return o.end();
  }

  /** The longest time the window runs without a break, for the health check (7 days). */
  public static Duration longestRun(MaintenanceWindow w) {
    Schedule s = w.schedule();
    if (s.kind() == Kind.ONCE) {
      return Duration.between(s.startsAt(), s.endsAt());
    }
    if (s.durationMinutes() >= 24 * 60 && s.days().size() == 7 && s.until() == null) {
      return Duration.ofDays(3650);
    }
    // Consecutive days of 24-hour occurrences chain into one run.
    if (s.durationMinutes() < 24 * 60) {
      return Duration.ofMinutes(s.durationMinutes());
    }
    int longest = 0;
    int run = 0;
    for (int i = 0; i < 14; i++) {
      java.time.DayOfWeek d = java.time.DayOfWeek.of(i % 7 + 1);
      run = s.days().contains(d) ? run + 1 : 0;
      longest = Math.max(longest, run);
    }
    return Duration.ofDays(Math.min(longest, 7));
  }

  /** The occurrence of a weekly schedule that starts on {@code day}, or null. */
  static Occurrence occurrence(Schedule s, LocalDate day, ZoneId zone) {
    if (!s.days().contains(day.getDayOfWeek())) {
      return null;
    }
    if (s.until() != null && day.isAfter(s.until())) {
      return null;
    }
    Instant start = ZonedDateTime.of(day, s.startTime(), zone).toInstant();
    return new Occurrence(start, start.plus(Duration.ofMinutes(s.durationMinutes())));
  }
}
