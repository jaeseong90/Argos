/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.maintenance;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * One maintenance window (ADR-0010 C-285 (2), PostgreSQL V025 {@code maintenance_windows}).
 *
 * @param id the window id
 * @param name operator text, 1 to 100 characters
 * @param reason operator text, at most 512 characters, or null
 * @param origin where it was made
 * @param scope the alerts it covers
 * @param schedule when it is active
 * @param endedEarlyAt when an operator ended it early, or null
 * @param skipUntil a weekly window is not active before this time (an occurrence ended early), or
 *     null
 * @param startEventFor the occurrence start whose {@code maintenance} start events were written, or
 *     null
 * @param endEventFor the occurrence start whose end events were written, or null
 * @param createdBy the user who made it, or null
 * @param createdAt when
 * @param updatedBy the user of the last change, or null
 * @param updatedAt when
 * @param version raised by every change
 */
public record MaintenanceWindow(
    UUID id,
    String name,
    String reason,
    Origin origin,
    Scope scope,
    Schedule schedule,
    Instant endedEarlyAt,
    Instant skipUntil,
    Instant startEventFor,
    Instant endEventFor,
    UUID createdBy,
    Instant createdAt,
    UUID updatedBy,
    Instant updatedAt,
    int version) {

  /** Validates. */
  public MaintenanceWindow {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(origin, "origin");
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(schedule, "schedule");
  }

  /** Where a window was made. */
  public enum Origin {
    /** The maintenance screen. */
    MAINTENANCE,
    /** {@code POST /alerts/mutes}: the quick mute of an alert row and the V007 mutes. */
    MUTE;

    /** The stored value. */
    public String wire() {
      return this == MUTE ? "mute" : "maintenance";
    }

    /** The origin of a stored value (maintenance for anything else). */
    public static Origin of(String wire) {
      return "mute".equals(wire) ? MUTE : MAINTENANCE;
    }
  }

  /**
   * The alerts a window covers: an alert of an application in scope (or any alert with {@code
   * allApps}) that passes every non-empty narrowing list.
   *
   * @param allApps every application and the server's own rules
   * @param appIds applications
   * @param appGroups application groups (every application of the group at the time)
   * @param teamIds teams (the services of each team at the time)
   * @param envs environments, empty: any
   * @param instanceIds instances, empty: any
   * @param ruleIds rules, empty: any
   */
  public record Scope(
      boolean allApps,
      List<Integer> appIds,
      List<String> appGroups,
      List<UUID> teamIds,
      List<String> envs,
      List<Integer> instanceIds,
      List<UUID> ruleIds) {

    /** Copies. */
    public Scope {
      appIds = appIds == null ? List.of() : List.copyOf(appIds);
      appGroups = appGroups == null ? List.of() : List.copyOf(appGroups);
      teamIds = teamIds == null ? List.of() : List.copyOf(teamIds);
      envs = envs == null ? List.of() : List.copyOf(envs);
      instanceIds = instanceIds == null ? List.of() : List.copyOf(instanceIds);
      ruleIds = ruleIds == null ? List.of() : List.copyOf(ruleIds);
    }

    /** Whether no application is in scope (refused when saved). */
    public boolean empty() {
      return !allApps && appIds.isEmpty() && appGroups.isEmpty() && teamIds.isEmpty();
    }
  }

  /** The kind of schedule. */
  public enum Kind {
    /** One period. */
    ONCE,
    /** Every week on some days. */
    WEEKLY;

    /** The stored value. */
    public String wire() {
      return this == ONCE ? "once" : "weekly";
    }
  }

  /**
   * When a window is active.
   *
   * @param kind once or weekly
   * @param startsAt once: the start
   * @param endsAt once: the end (exclusive)
   * @param days weekly: the days an occurrence starts
   * @param startTime weekly: the start time in the server's display time zone
   * @param durationMinutes weekly: the length of an occurrence (5 to 1,440)
   * @param until weekly: the last day an occurrence starts (inclusive), or null
   */
  public record Schedule(
      Kind kind,
      Instant startsAt,
      Instant endsAt,
      Set<DayOfWeek> days,
      LocalTime startTime,
      int durationMinutes,
      LocalDate until) {

    /** Validates and copies. */
    public Schedule {
      Objects.requireNonNull(kind, "kind");
      days =
          days == null || days.isEmpty()
              ? Set.of()
              : java.util.Collections.unmodifiableSet(EnumSet.copyOf(days));
    }

    /** A one-off schedule. */
    public static Schedule once(Instant startsAt, Instant endsAt) {
      return new Schedule(Kind.ONCE, startsAt, endsAt, Set.of(), null, 0, null);
    }

    /** A weekly schedule. */
    public static Schedule weekly(
        Set<DayOfWeek> days, LocalTime startTime, int durationMinutes, LocalDate until) {
      return new Schedule(Kind.WEEKLY, null, null, days, startTime, durationMinutes, until);
    }

    /** The days as the stored bit mask (bit 0 Monday .. bit 6 Sunday). */
    public int weekdayMask() {
      int m = 0;
      for (DayOfWeek d : days) {
        m |= 1 << (d.getValue() - 1);
      }
      return m;
    }

    /** The days of a stored bit mask. */
    public static Set<DayOfWeek> days(int mask) {
      Set<DayOfWeek> out = EnumSet.noneOf(DayOfWeek.class);
      for (DayOfWeek d : DayOfWeek.values()) {
        if ((mask & (1 << (d.getValue() - 1))) != 0) {
          out.add(d);
        }
      }
      return out;
    }
  }
}
