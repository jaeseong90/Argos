/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.maintenance;

import io.argos.server.alert.maintenance.MaintenanceSchedule.Occurrence;
import io.argos.server.alert.maintenance.MaintenanceWindow.Kind;
import io.argos.server.alert.maintenance.MaintenanceWindow.Origin;
import io.argos.server.alert.maintenance.MaintenanceWindow.Schedule;
import io.argos.server.alert.maintenance.MaintenanceWindow.Scope;
import io.argos.server.alert.routing.Audience;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.storage.postgres.alert.maintenance.MaintenanceRepository;
import io.argos.server.storage.postgres.alert.maintenance.MaintenanceRepository.EventInsert;
import io.argos.server.storage.postgres.alert.maintenance.MaintenanceRepository.WindowRow;
import io.argos.server.storage.postgres.alert.rule.AlertRuleRepository;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Maintenance windows (ADR-0010 C-285 (2), 14 §4.13 {@code /alerts/maintenance*}): at most {@value
 * #MAX_WINDOWS} rows (one-off windows that ended more than {@value #KEEP_DAYS} days ago and weekly
 * windows past their last day for as long are deleted by {@link #housekeeping}). Validation of the
 * name (1 to 100 characters), the reason (at most 512), the scope (at least one application, an
 * application group, a team or every application; each list at most {@value #MAX_LIST}) and the
 * schedule (one-off: end after start, at most 30 days, ending in the future; weekly: days, a start
 * time, 5 minutes to 24 hours, an optional last day). The application scope rules of the caller
 * ({@code all} for {@code all_apps}, every application in scope visible) are the controller's.
 *
 * <p>The engine reads the windows at every evaluation, so a change applies within one evaluation
 * interval; the end of a window (natural, early or by deletion) is noticed there too.
 */
public class MaintenanceService {

  /** Windows at most (C-285 (2)). */
  public static final int MAX_WINDOWS = 200;

  /** Entries of each scope list at most. */
  public static final int MAX_LIST = 50;

  /** Characters of a name at most. */
  public static final int MAX_NAME_CHARS = 100;

  /** Characters of a reason at most. */
  public static final int MAX_REASON_CHARS = 512;

  /** Days a one-off window lasts at most. */
  public static final int MAX_DAYS = 30;

  /** Days a finished window is kept (the "recent past" of the screen). */
  public static final int KEEP_DAYS = 30;

  /** Applications an {@code all_apps} window writes events for at most. */
  static final int MAX_EVENT_APPS = 500;

  private static final Logger LOG = LoggerFactory.getLogger(MaintenanceService.class);
  private static final Pattern ENV = Pattern.compile("[A-Za-z0-9._-]{1,32}");

  private final MaintenanceRepository store;
  private final AlertRuleRepository rules;
  private final Clock clock;
  private final ZoneId zone;
  private final Supplier<Audience> audience;

  /**
   * The service.
   *
   * @param zone the server's display time zone of weekly windows ({@code argos.server.timezone})
   * @param audience the teams (team scope), never null (an empty audience without teams)
   */
  public MaintenanceService(
      MaintenanceRepository store,
      AlertRuleRepository rules,
      Clock clock,
      ZoneId zone,
      Supplier<Audience> audience) {
    this.store = store;
    this.rules = rules;
    this.clock = clock;
    this.zone = zone;
    this.audience = audience;
  }

  /** The display time zone of weekly windows. */
  public ZoneId zone() {
    return zone;
  }

  /** The time now. */
  public Instant now() {
    return clock.instant();
  }

  /**
   * A create or update request; scope lists may be null (empty).
   *
   * @param name the name
   * @param reason the reason, or null
   * @param allApps every application
   * @param appIds applications
   * @param appGroups application groups
   * @param teamIds teams (ids as text)
   * @param envs environments
   * @param instanceIds instances
   * @param ruleIds rules (ids as text)
   * @param kind {@code once} or {@code weekly}
   * @param startsAt once: start
   * @param endsAt once: end
   * @param days weekly: {@code mon} .. {@code sun}
   * @param startTime weekly: {@code HH:mm}
   * @param durationMinutes weekly: 5 to 1,440
   * @param until weekly: {@code yyyy-MM-dd}, or null
   */
  public record Command(
      String name,
      String reason,
      boolean allApps,
      List<Integer> appIds,
      List<String> appGroups,
      List<String> teamIds,
      List<String> envs,
      List<Integer> instanceIds,
      List<String> ruleIds,
      String kind,
      Instant startsAt,
      Instant endsAt,
      List<String> days,
      String startTime,
      Integer durationMinutes,
      String until) {}

  /** Every window, by start. */
  public List<MaintenanceWindow> list() {
    return store.all().stream().map(MaintenanceService::window).toList();
  }

  /** The window {@code id}, or 404. */
  public MaintenanceWindow get(UUID id) {
    return store
        .find(id)
        .map(MaintenanceService::window)
        .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
  }

  /** The window {@code id}, if any. */
  public Optional<MaintenanceWindow> find(UUID id) {
    return store.find(id).map(MaintenanceService::window);
  }

  /** Validates and creates a maintenance window (origin {@code maintenance}). */
  public MaintenanceWindow create(Command c, UUID actor) {
    MaintenanceWindow w = validate(UUID.randomUUID(), c, Origin.MAINTENANCE, actor, null, true);
    if (!store.insertAll(List.of(row(w)), MAX_WINDOWS)) {
      throw limit();
    }
    return get(w.id());
  }

  /**
   * Validates and replaces a window's fields.
   *
   * @param expectedVersion the version the caller saw, or null: the current one
   * @throws ApiException 404, 400, 409 {@code invalid_state} (version moved)
   */
  public MaintenanceWindow update(UUID id, Command c, Integer expectedVersion, UUID actor) {
    MaintenanceWindow before = get(id);
    int version = expectedVersion == null ? before.version() : expectedVersion;
    if (version != before.version()) {
      throw new ApiException(ErrorCode.INVALID_STATE, "The window was changed meanwhile")
          .detail("version", "not_current");
    }
    MaintenanceWindow w = validate(id, c, before.origin(), actor, before, false);
    boolean sameSchedule = w.schedule().equals(before.schedule());
    WindowRow r = row(w);
    WindowRow keep =
        new WindowRow(
            r.id(),
            r.name(),
            r.reason(),
            r.origin(),
            r.allApps(),
            r.appIds(),
            r.appGroups(),
            r.teamIds(),
            r.envs(),
            r.instanceIds(),
            r.ruleIds(),
            r.scheduleKind(),
            r.startsAt(),
            r.endsAt(),
            r.weekdays(),
            r.startTime(),
            r.durationMinutes(),
            r.untilDate(),
            sameSchedule ? before.endedEarlyAt() : null,
            sameSchedule ? before.skipUntil() : null,
            null,
            null,
            before.createdBy(),
            null,
            actor,
            null,
            version);
    if (!store.update(keep, version)) {
      throw new ApiException(ErrorCode.INVALID_STATE, "The window was changed meanwhile")
          .detail("version", "not_current");
    }
    return get(id);
  }

  /**
   * Ends an active window now: a one-off window ends at this moment, a weekly window skips the rest
   * of its current occurrence (the next ones stay).
   *
   * @throws ApiException 404, 409 {@code invalid_state} ({@code state: not_active})
   */
  public MaintenanceWindow endNow(UUID id, UUID actor) {
    MaintenanceWindow w = get(id);
    Instant now = clock.instant();
    Optional<Occurrence> occ = MaintenanceSchedule.activeAt(w, now, zone);
    if (occ.isEmpty()) {
      throw new ApiException(ErrorCode.INVALID_STATE, "The window is not active")
          .detail("state", "not_active");
    }
    WindowRow r = row(w);
    Instant endsAt = r.endsAt();
    Instant skip = r.skipUntil();
    if (w.schedule().kind() == Kind.ONCE) {
      endsAt = now.isAfter(r.startsAt()) ? now : r.startsAt().plusMillis(1);
    } else {
      skip = occ.get().end();
    }
    WindowRow ended =
        new WindowRow(
            r.id(),
            r.name(),
            r.reason(),
            r.origin(),
            r.allApps(),
            r.appIds(),
            r.appGroups(),
            r.teamIds(),
            r.envs(),
            r.instanceIds(),
            r.ruleIds(),
            r.scheduleKind(),
            r.startsAt(),
            endsAt,
            r.weekdays(),
            r.startTime(),
            r.durationMinutes(),
            r.untilDate(),
            now,
            skip,
            null,
            null,
            r.createdBy(),
            null,
            actor,
            null,
            w.version());
    if (!store.update(ended, w.version())) {
      throw new ApiException(ErrorCode.INVALID_STATE, "The window was changed meanwhile")
          .detail("version", "not_current");
    }
    return get(id);
  }

  /**
   * Deletes a window; an active one first gets its {@code maintenance} end events (the engine will
   * not see it again).
   *
   * @return the deleted window
   */
  public MaintenanceWindow delete(UUID id) {
    MaintenanceWindow w = get(id);
    Instant now = clock.instant();
    if (w.startEventFor() != null && !w.startEventFor().equals(w.endEventFor())) {
      try {
        store.insertEvents(events(w, "end", now));
      } catch (RuntimeException e) {
        LOG.warn("The maintenance end events could not be written: {}", e.toString());
      }
    }
    if (!store.delete(id)) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    return w;
  }

  /**
   * Creates the one-off window of a mute ({@code POST /alerts/mutes}, origin {@code mute}): the
   * application is the target's own, else the application of its instance or rule, else every
   * application.
   *
   * @param ownerApp the application of the target's instance or rule when the target names none, or
   *     null
   */
  public MaintenanceWindow createMute(
      String name,
      Integer appId,
      Integer ownerApp,
      String env,
      Integer instanceId,
      UUID ruleId,
      Instant from,
      Instant to,
      String reason,
      UUID actor) {
    Integer app = appId != null ? appId : ownerApp;
    Scope scope =
        new Scope(
            app == null,
            app == null ? List.of() : List.of(app),
            List.of(),
            List.of(),
            env == null ? List.of() : List.of(env),
            instanceId == null ? List.of() : List.of(instanceId),
            ruleId == null ? List.of() : List.of(ruleId));
    MaintenanceWindow w =
        new MaintenanceWindow(
            UUID.randomUUID(),
            clip(name == null || name.isBlank() ? "Mute" : name.strip(), MAX_NAME_CHARS),
            reason,
            Origin.MUTE,
            scope,
            Schedule.once(from, to),
            null,
            null,
            null,
            null,
            actor,
            null,
            actor,
            null,
            1);
    if (!store.insertAll(List.of(row(w)), MAX_WINDOWS)) {
      throw limit();
    }
    return get(w.id());
  }

  /**
   * Creates several mute windows in one transaction under the limit.
   *
   * @return false when the limit would be exceeded (nothing created)
   */
  public boolean createMutes(List<MaintenanceWindow> windows) {
    List<WindowRow> rows = new ArrayList<>(windows.size());
    for (MaintenanceWindow w : windows) {
      rows.add(row(w));
    }
    return store.insertAll(rows, MAX_WINDOWS);
  }

  /** Deletes the windows finished more than {@value #KEEP_DAYS} days ago; the number deleted. */
  public int housekeeping() {
    Instant cutoff = clock.instant().minus(Duration.ofDays(KEEP_DAYS));
    return store.deleteFinishedBefore(cutoff, cutoff.atZone(zone).toLocalDate());
  }

  /** The applications in a window's scope now (every application for {@code all_apps}). */
  public Set<Integer> resolvedApps(MaintenanceWindow w) {
    if (w.scope().allApps()) {
      return new LinkedHashSet<>(store.allAppIds(MAX_EVENT_APPS));
    }
    Audience a = audience.get();
    return MaintenanceCoverage.resolvedApps(
        w.scope(), store::appsOfGroup, a == null ? Map.of() : a.teams());
  }

  /** The {@code maintenance} events of a window's occurrence for every application in scope. */
  public List<EventInsert> events(MaintenanceWindow w, String phase, Instant ts) {
    List<EventInsert> out = new ArrayList<>();
    String detail =
        "{\"phase\":\""
            + phase
            + "\",\"window_id\":\""
            + w.id()
            + "\",\"origin\":\""
            + w.origin().wire()
            + "\"}";
    for (Integer app : resolvedApps(w)) {
      if (out.size() >= MAX_EVENT_APPS) {
        break;
      }
      out.add(new EventInsert(app, ts, w.name(), detail));
    }
    return out;
  }

  // --- validation -----------------------------------------------------------------------------

  private MaintenanceWindow validate(
      UUID id, Command c, Origin origin, UUID actor, MaintenanceWindow before, boolean creating) {
    if (c == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "The body must be a JSON object")
          .detail("body", "required");
    }
    ApiException e = null;
    String name = c.name() == null ? "" : c.name().strip();
    if (name.isEmpty() || name.codePointCount(0, name.length()) > MAX_NAME_CHARS) {
      e = add(e, "name", "length");
    } else if (control(name)) {
      e = add(e, "name", "control_character");
    }
    String reason = c.reason() == null || c.reason().isBlank() ? null : c.reason().strip();
    if (reason != null && reason.length() > MAX_REASON_CHARS) {
      e = add(e, "reason", "too_long");
    }
    List<Integer> appIds = distinct(c.appIds());
    List<String> groups = distinctText(c.appGroups());
    List<String> envs = distinctText(c.envs());
    List<Integer> instances = distinct(c.instanceIds());
    List<UUID> teams = new ArrayList<>();
    List<UUID> ruleIds = new ArrayList<>();
    e = size(e, "scope.app_ids", appIds);
    e = size(e, "scope.app_groups", groups);
    e = size(e, "scope.envs", envs);
    e = size(e, "scope.instance_ids", instances);
    e = size(e, "scope.team_ids", c.teamIds());
    e = size(e, "scope.rule_ids", c.ruleIds());
    e = uuids(e, "scope.team_ids", c.teamIds(), teams);
    e = uuids(e, "scope.rule_ids", c.ruleIds(), ruleIds);
    for (String g : groups) {
      if (g.isBlank() || g.length() > 64 || control(g)) {
        e = add(e, "scope.app_groups", "invalid");
        break;
      }
    }
    for (String env : envs) {
      if (!ENV.matcher(env).matches()) {
        e = add(e, "scope.envs", "invalid");
        break;
      }
    }
    Scope scope = new Scope(c.allApps(), appIds, groups, teams, envs, instances, ruleIds);
    if (scope.empty()) {
      e = add(e, "scope", "empty");
    }
    Schedule schedule = null;
    String kind = c.kind() == null ? "" : c.kind();
    Instant now = clock.instant();
    switch (kind) {
      case "once" -> {
        if (c.startsAt() == null) {
          e = add(e, "schedule.starts_at", "required");
        } else if (c.endsAt() == null) {
          e = add(e, "schedule.ends_at", "required");
        } else if (!c.endsAt().isAfter(c.startsAt())) {
          e = add(e, "schedule.ends_at", "not_after_starts_at");
        } else if (Duration.between(c.startsAt(), c.endsAt()).compareTo(Duration.ofDays(MAX_DAYS))
            > 0) {
          e = add(e, "schedule.ends_at", "longer_than_30_days");
        } else if (!c.endsAt().isAfter(now)
            && (creating || before == null || !c.endsAt().equals(before.schedule().endsAt()))) {
          e = add(e, "schedule.ends_at", "in_the_past");
        } else {
          schedule = Schedule.once(c.startsAt(), c.endsAt());
        }
      }
      case "weekly" -> {
        Set<DayOfWeek> days = new LinkedHashSet<>();
        if (c.days() == null || c.days().isEmpty()) {
          e = add(e, "schedule.days", "required");
        } else {
          for (String d : c.days()) {
            DayOfWeek dow = day(d);
            if (dow == null) {
              e = add(e, "schedule.days", "invalid");
              break;
            }
            days.add(dow);
          }
        }
        LocalTime start = time(c.startTime());
        if (start == null) {
          e = add(e, "schedule.start_time", "invalid");
        }
        int duration = c.durationMinutes() == null ? 0 : c.durationMinutes();
        if (duration < 5 || duration > 24 * 60) {
          e = add(e, "schedule.duration_minutes", "out_of_range");
        }
        LocalDate until = null;
        if (c.until() != null && !c.until().isBlank()) {
          try {
            until = LocalDate.parse(c.until().strip());
          } catch (RuntimeException ex) {
            e = add(e, "schedule.until", "invalid");
          }
        }
        if (until != null && creating && until.isBefore(now.atZone(zone).toLocalDate())) {
          e = add(e, "schedule.until", "in_the_past");
        }
        if (e == null) {
          schedule = Schedule.weekly(days, start, duration, until);
        }
      }
      default -> e = add(e, "schedule.kind", "unsupported_value");
    }
    if (e == null) {
      for (Integer app : appIds) {
        if (app == null || !rules.appExists(app)) {
          e = add(e, "scope.app_ids", "not_found");
          break;
        }
      }
      if (!teams.isEmpty() && store.existingTeams(teams).size() != teams.size()) {
        e = add(e, "scope.team_ids", "not_found");
      }
      for (UUID r : ruleIds) {
        if (rules.findAny(r).isEmpty()) {
          e = add(e, "scope.rule_ids", "not_found");
          break;
        }
      }
    }
    if (e != null) {
      throw e;
    }
    return new MaintenanceWindow(
        id,
        name,
        reason,
        origin,
        scope,
        schedule,
        null,
        null,
        null,
        null,
        before == null ? actor : before.createdBy(),
        before == null ? null : before.createdAt(),
        actor,
        null,
        before == null ? 1 : before.version());
  }

  private static ApiException add(ApiException e, String field, String reason) {
    ApiException out =
        e != null
            ? e
            : new ApiException(ErrorCode.INVALID_REQUEST, "The maintenance window is invalid");
    return out.detail(field, reason);
  }

  private static ApiException size(ApiException e, String field, Collection<?> values) {
    return values != null && values.size() > MAX_LIST ? add(e, field, "too_many") : e;
  }

  private static ApiException uuids(ApiException e, String field, List<String> in, List<UUID> out) {
    if (in == null) {
      return e;
    }
    for (String s : in) {
      try {
        UUID id = UUID.fromString(s == null ? "" : s.strip());
        if (!out.contains(id)) {
          out.add(id);
        }
      } catch (IllegalArgumentException ex) {
        return add(e, field, "invalid");
      }
    }
    return e;
  }

  private static List<Integer> distinct(List<Integer> in) {
    if (in == null) {
      return List.of();
    }
    List<Integer> out = new ArrayList<>();
    for (Integer v : in) {
      if (v != null && !out.contains(v)) {
        out.add(v);
      }
    }
    return out;
  }

  private static List<String> distinctText(List<String> in) {
    if (in == null) {
      return List.of();
    }
    List<String> out = new ArrayList<>();
    for (String v : in) {
      String t = v == null ? null : v.strip();
      if (t != null && !out.contains(t)) {
        out.add(t);
      }
    }
    return out;
  }

  private static boolean control(String s) {
    return s.chars().anyMatch(Character::isISOControl);
  }

  private static ApiException limit() {
    return new ApiException(ErrorCode.LIMIT_EXCEEDED, "At most 200 maintenance windows")
        .detail("maintenance", "limit_exceeded");
  }

  private static String clip(String s, int max) {
    return s.length() <= max ? s : s.substring(0, max);
  }

  /** The day of {@code mon} .. {@code sun}, or null. */
  static DayOfWeek day(String d) {
    if (d == null) {
      return null;
    }
    return switch (d.strip().toLowerCase(java.util.Locale.ROOT)) {
      case "mon" -> DayOfWeek.MONDAY;
      case "tue" -> DayOfWeek.TUESDAY;
      case "wed" -> DayOfWeek.WEDNESDAY;
      case "thu" -> DayOfWeek.THURSDAY;
      case "fri" -> DayOfWeek.FRIDAY;
      case "sat" -> DayOfWeek.SATURDAY;
      case "sun" -> DayOfWeek.SUNDAY;
      default -> null;
    };
  }

  /** The API name of a day ({@code mon} .. {@code sun}). */
  public static String dayName(DayOfWeek d) {
    return d.name().substring(0, 3).toLowerCase(java.util.Locale.ROOT);
  }

  private static LocalTime time(String s) {
    if (s == null || !s.strip().matches("([01][0-9]|2[0-3]):[0-5][0-9]")) {
      return null;
    }
    return LocalTime.parse(s.strip());
  }

  // --- rows -----------------------------------------------------------------------------------

  /** The window of a stored row. */
  public static MaintenanceWindow window(WindowRow r) {
    Schedule schedule =
        "weekly".equals(r.scheduleKind())
            ? Schedule.weekly(
                Schedule.days(r.weekdays() == null ? 0 : r.weekdays()),
                r.startTime() == null ? LocalTime.MIDNIGHT : r.startTime(),
                r.durationMinutes() == null ? 0 : r.durationMinutes(),
                r.untilDate())
            : Schedule.once(r.startsAt(), r.endsAt());
    return new MaintenanceWindow(
        r.id(),
        r.name(),
        r.reason(),
        Origin.of(r.origin()),
        new Scope(
            r.allApps(),
            r.appIds(),
            r.appGroups(),
            r.teamIds(),
            r.envs(),
            r.instanceIds(),
            r.ruleIds()),
        schedule,
        r.endedEarlyAt(),
        r.skipUntil(),
        r.startEventFor(),
        r.endEventFor(),
        r.createdBy(),
        r.createdAt(),
        r.updatedBy(),
        r.updatedAt(),
        r.version());
  }

  /** The stored row of a window. */
  public static WindowRow row(MaintenanceWindow w) {
    Schedule s = w.schedule();
    boolean weekly = s.kind() == Kind.WEEKLY;
    return new WindowRow(
        w.id(),
        w.name(),
        w.reason(),
        w.origin().wire(),
        w.scope().allApps(),
        w.scope().appIds(),
        w.scope().appGroups(),
        w.scope().teamIds(),
        w.scope().envs(),
        w.scope().instanceIds(),
        w.scope().ruleIds(),
        s.kind().wire(),
        weekly ? null : s.startsAt(),
        weekly ? null : s.endsAt(),
        weekly ? s.weekdayMask() : null,
        weekly ? s.startTime() : null,
        weekly ? s.durationMinutes() : null,
        weekly ? s.until() : null,
        w.endedEarlyAt(),
        w.skipUntil(),
        w.startEventFor(),
        w.endEventFor(),
        w.createdBy(),
        w.createdAt(),
        w.updatedBy(),
        w.updatedAt(),
        w.version());
  }
}
