/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.report;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The periods, due times and trend buckets of reports (ADR-0010 C-275 (1), (4)), pure functions of
 * the display time zone ({@code argos.server.timezone}) and the clock:
 *
 * <ul>
 *   <li>a daily period is one local day, 00:00 to the next 00:00 (23 or 25 hours on a daylight
 *       saving day); a weekly period is Monday 00:00 to the next Monday 00:00;
 *   <li>the comparison period is the one of equal length right before ({@link Period#previous()}),
 *       as the dashboard's {@code prev} basis;
 *   <li>a schedule is due at its {@code send_time} (every day, or on its weekday) and then reports
 *       the last complete period: the previous day, or the previous Monday-to-Sunday week;
 *   <li>trend buckets are local hours (daily) or local days (weekly). The rollups bucket on the UTC
 *       epoch grid, so the builder reads the trend at the largest {@link #FINE_STEPS step} that
 *       every bucket edge is a multiple of (1 hour for a whole-hour offset, 30 or 15 minutes for
 *       zones such as Asia/Kolkata or Asia/Kathmandu) and adds the fine buckets up: counts and sums
 *       stay exact at every offset and on daylight saving days.
 * </ul>
 */
public final class ReportPeriods {

  /** A due send missed while the server was down is sent if the server runs within this time. */
  public static final Duration CATCH_UP = Duration.ofHours(24);

  /** The steps the trend may be read at, largest first (all are steps of the query API). */
  public static final List<Duration> FINE_STEPS =
      List.of(
          Duration.ofHours(1),
          Duration.ofMinutes(30),
          Duration.ofMinutes(15),
          Duration.ofMinutes(5),
          Duration.ofMinutes(1));

  /** Most fine buckets of one read (the query API's bucket limit). */
  public static final int MAX_FINE_BUCKETS = 720;

  private ReportPeriods() {}

  /**
   * A period {@code [from, to)} in UTC.
   *
   * @param from start
   * @param to end (exclusive)
   */
  public record Period(Instant from, Instant to) {

    public Period {
      Objects.requireNonNull(from, "from");
      Objects.requireNonNull(to, "to");
      if (!to.isAfter(from)) {
        throw new IllegalArgumentException("a period ends after it starts");
      }
    }

    /** Its length. */
    public Duration length() {
      return Duration.between(from, to);
    }

    /** The period of equal length that ends where this one starts. */
    public Period previous() {
      return new Period(from.minus(length()), from);
    }
  }

  /**
   * A due send of a schedule.
   *
   * @param at when it is due
   * @param period the period it reports
   */
  public record Due(Instant at, Period period) {}

  /** The first day of the period of {@code kind} that contains {@code date}. */
  public static LocalDate firstDayOf(ReportKind kind, LocalDate date) {
    return kind == ReportKind.DAILY
        ? date
        : date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
  }

  /** The period of {@code kind} that contains the local day {@code date}. */
  public static Period period(ReportKind kind, LocalDate date, ZoneId zone) {
    LocalDate first = firstDayOf(kind, date);
    LocalDate next = kind == ReportKind.DAILY ? first.plusDays(1) : first.plusWeeks(1);
    return new Period(first.atStartOfDay(zone).toInstant(), next.atStartOfDay(zone).toInstant());
  }

  /** The last complete period before the local day of {@code now}: yesterday, or last week. */
  public static Period lastComplete(ReportKind kind, Instant now, ZoneId zone) {
    LocalDate today = now.atZone(zone).toLocalDate();
    return kind == ReportKind.DAILY
        ? period(kind, today.minusDays(1), zone)
        : period(kind, firstDayOf(kind, today).minusWeeks(1), zone);
  }

  /** The local day a period starts on. */
  public static LocalDate firstDay(Period p, ZoneId zone) {
    return p.from().atZone(zone).toLocalDate();
  }

  /** The last local day a period covers (inclusive). */
  public static LocalDate lastDay(Period p, ZoneId zone) {
    return p.to().minusMillis(1).atZone(zone).toLocalDate();
  }

  /**
   * The latest due time at or before {@code now} of a schedule and the period it reports.
   *
   * @param weekday the weekday of a weekly schedule (ignored for daily)
   */
  public static Due latestDue(
      ReportKind kind, LocalTime sendTime, DayOfWeek weekday, Instant now, ZoneId zone) {
    LocalDate today = now.atZone(zone).toLocalDate();
    if (kind == ReportKind.DAILY) {
      // Two days back at most: a send time in a daylight saving gap moves later, never a day.
      for (int back = 0; back <= 2; back++) {
        LocalDate day = today.minusDays(back);
        Instant at = at(day, sendTime, zone);
        if (!at.isAfter(now)) {
          return new Due(at, period(kind, day.minusDays(1), zone));
        }
      }
      throw new IllegalStateException("no due time in three days");
    }
    LocalDate day = today.with(TemporalAdjusters.previousOrSame(weekday));
    Instant at = at(day, sendTime, zone);
    if (at.isAfter(now)) {
      day = day.minusWeeks(1);
      at = at(day, sendTime, zone);
    }
    return new Due(at, period(kind, firstDayOf(kind, day).minusWeeks(1), zone));
  }

  /** The first due time after {@code now} of a schedule and the period it will report. */
  public static Due nextDue(
      ReportKind kind, LocalTime sendTime, DayOfWeek weekday, Instant now, ZoneId zone) {
    LocalDate today = now.atZone(zone).toLocalDate();
    if (kind == ReportKind.DAILY) {
      for (int ahead = 0; ahead <= 2; ahead++) {
        LocalDate day = today.plusDays(ahead);
        Instant at = at(day, sendTime, zone);
        if (at.isAfter(now)) {
          return new Due(at, period(kind, day.minusDays(1), zone));
        }
      }
      throw new IllegalStateException("no due time in three days");
    }
    LocalDate day = today.with(TemporalAdjusters.nextOrSame(weekday));
    Instant at = at(day, sendTime, zone);
    if (!at.isAfter(now)) {
      day = day.plusWeeks(1);
      at = at(day, sendTime, zone);
    }
    return new Due(at, period(kind, firstDayOf(kind, day).minusWeeks(1), zone));
  }

  /**
   * The edges of the trend buckets of a period: its start, then every hour (daily) or every local
   * midnight (weekly), and its end. A daily period on a daylight saving day has 23 or 25 buckets.
   */
  public static List<Instant> bucketEdges(ReportKind kind, Period p, ZoneId zone) {
    List<Instant> edges = new ArrayList<>();
    if (kind == ReportKind.DAILY) {
      Instant t = p.from();
      while (t.isBefore(p.to())) {
        edges.add(t);
        t = t.plus(Duration.ofHours(1));
      }
    } else {
      LocalDate day = firstDay(p, zone);
      Instant t = p.from();
      while (t.isBefore(p.to())) {
        edges.add(t);
        day = day.plusDays(1);
        t = day.atStartOfDay(zone).toInstant();
      }
    }
    edges.add(p.to());
    return List.copyOf(edges);
  }

  /**
   * The largest step of {@link #FINE_STEPS} that every edge is a multiple of (from the epoch) and
   * that covers the edges' span with at most {@value #MAX_FINE_BUCKETS} buckets; empty when none
   * does (no zone in use today needs more).
   */
  public static Optional<Duration> fineStep(List<Instant> edges) {
    if (edges.size() < 2) {
      return Optional.empty();
    }
    long span = Duration.between(edges.get(0), edges.get(edges.size() - 1)).toSeconds();
    for (Duration step : FINE_STEPS) {
      long s = step.toSeconds();
      boolean aligned = true;
      for (Instant edge : edges) {
        if (edge.getNano() != 0 || Math.floorMod(edge.getEpochSecond(), s) != 0) {
          aligned = false;
          break;
        }
      }
      if (aligned) {
        return span / s <= MAX_FINE_BUCKETS ? Optional.of(step) : Optional.empty();
      }
    }
    return Optional.empty();
  }

  /** The index of the bucket of {@code edges} that contains {@code t}, or -1 outside them. */
  public static int bucketOf(List<Instant> edges, Instant t) {
    if (edges.size() < 2 || t.isBefore(edges.get(0)) || !t.isBefore(edges.get(edges.size() - 1))) {
      return -1;
    }
    int lo = 0;
    int hi = edges.size() - 2;
    while (lo < hi) {
      int mid = (lo + hi + 1) >>> 1;
      if (edges.get(mid).isAfter(t)) {
        hi = mid - 1;
      } else {
        lo = mid;
      }
    }
    return lo;
  }

  private static Instant at(LocalDate day, LocalTime time, ZoneId zone) {
    return ZonedDateTime.of(day, time, zone).toInstant();
  }
}
