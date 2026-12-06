/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.alerts.maintenance;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.alert.maintenance.MaintenanceSchedule;
import io.argos.server.alert.maintenance.MaintenanceSchedule.Occurrence;
import io.argos.server.alert.maintenance.MaintenanceService;
import io.argos.server.alert.maintenance.MaintenanceWindow;
import io.argos.server.alert.maintenance.MaintenanceWindow.Kind;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Bodies of {@code /alerts/maintenance*} (ADR-0010 C-285 (2), 14 §4.13). Request and response
 * records are separate. Names and reasons are operator text.
 */
final class MaintenanceDtos {

  private MaintenanceDtos() {}

  /** The scope of a request: at least one of all_apps, app_ids, app_groups, team_ids. */
  @Schema(name = "MaintenanceScopeRequest")
  record ScopeRequest(
      @Schema(description = "Every application and the server's own rules ('all' scope only)")
          @JsonProperty("all_apps")
          @Nullable Boolean allApps,
      @Schema(description = "Applications, at most 50") @JsonProperty("app_ids")
          @Nullable List<Integer> appIds,
      @Schema(description = "Application groups, at most 50 (every application of the group)")
          @JsonProperty("app_groups")
          @Nullable List<String> appGroups,
      @Schema(description = "Teams, at most 50 (the services of each team at the time)")
          @JsonProperty("team_ids")
          @Nullable List<String> teamIds,
      @Schema(description = "Optional: environments, at most 50") @Nullable List<String> envs,
      @Schema(description = "Optional: instances, at most 50") @JsonProperty("instance_ids")
          @Nullable List<Integer> instanceIds,
      @Schema(description = "Optional: rules, at most 50") @JsonProperty("rule_ids")
          @Nullable List<String> ruleIds) {}

  /** The schedule of a request. */
  @Schema(name = "MaintenanceScheduleRequest")
  record ScheduleRequest(
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              allowableValues = {"once", "weekly"})
          String kind,
      @Schema(description = "once: ISO-8601 UTC start") @JsonProperty("starts_at")
          @Nullable String startsAt,
      @Schema(description = "once: ISO-8601 UTC end (after the start, at most 30 days later)")
          @JsonProperty("ends_at")
          @Nullable String endsAt,
      @Schema(description = "weekly: mon, tue, wed, thu, fri, sat, sun")
          @Nullable List<String> days,
      @Schema(description = "weekly: HH:mm in the server's display time zone")
          @JsonProperty("start_time")
          @Nullable String startTime,
      @Schema(description = "weekly: 5 to 1,440 minutes") @JsonProperty("duration_minutes")
          @Nullable Integer durationMinutes,
      @Schema(description = "weekly: the last day an occurrence starts (yyyy-MM-dd), optional")
          @Nullable String until) {}

  /** {@code POST} and {@code PUT /alerts/maintenance}. */
  @Schema(name = "MaintenanceWindowRequest")
  record WindowRequest(
      @Schema(requiredMode = RequiredMode.REQUIRED, maxLength = 100) String name,
      @Schema(maxLength = 512) @Nullable String reason,
      @Schema(requiredMode = RequiredMode.REQUIRED) ScopeRequest scope,
      @Schema(requiredMode = RequiredMode.REQUIRED) ScheduleRequest schedule,
      @Schema(description = "PUT: the version the caller saw (409 when it moved); absent: any")
          @Nullable Integer version) {}

  /** The scope of a window. */
  @Schema(name = "MaintenanceScope")
  record Scope(
      @JsonProperty("all_apps") boolean allApps,
      @JsonProperty("app_ids") List<Integer> appIds,
      @JsonProperty("app_groups") @ArgosUntrusted List<String> appGroups,
      @JsonProperty("team_ids") List<String> teamIds,
      @ArgosUntrusted List<String> envs,
      @JsonProperty("instance_ids") List<Integer> instanceIds,
      @JsonProperty("rule_ids") List<String> ruleIds) {}

  /** The schedule of a window. */
  @Schema(name = "MaintenanceSchedule")
  record Schedule(
      @Schema(allowableValues = {"once", "weekly"}) String kind,
      @JsonProperty("starts_at") @Nullable Instant startsAt,
      @JsonProperty("ends_at") @Nullable Instant endsAt,
      @Schema(description = "weekly: mon .. sun") List<String> days,
      @JsonProperty("start_time") @Nullable String startTime,
      @JsonProperty("duration_minutes") @Nullable Integer durationMinutes,
      @Nullable String until,
      @Schema(description = "The time zone of start_time (argos.server.timezone)")
          @JsonProperty("time_zone")
          String timeZone) {}

  /** One active period. */
  @Schema(name = "MaintenanceOccurrence")
  record Period(Instant start, Instant end) {

    static Period of(Occurrence o) {
      return o == null ? null : new Period(millis(o.start()), millis(o.end()));
    }
  }

  /** A maintenance window. */
  @Schema(name = "MaintenanceWindow")
  record Window(
      String id,
      @ArgosUntrusted String name,
      @ArgosUntrusted @Nullable String reason,
      @Schema(
              allowableValues = {"maintenance", "mute"},
              description = "mute: made by POST /alerts/mutes or the quick mute of an alert row")
          String origin,
      Scope scope,
      Schedule schedule,
      @Schema(
              allowableValues = {"active", "upcoming", "recurring", "past"},
              description =
                  "active: an occurrence is running; upcoming: a one-off window that has not"
                      + " started; recurring: a weekly window between occurrences; past: finished")
          String status,
      @Schema(description = "The running occurrence, null when not active")
          @Nullable Period current,
      @Schema(description = "The next occurrence, null when none") @Nullable Period next,
      @Schema(description = "The last occurrence that ended (its real end), null when none")
          @JsonProperty("last")
          @Nullable Period last,
      @JsonProperty("ended_early_at") @Nullable Instant endedEarlyAt,
      @JsonProperty("created_by") @Nullable String createdBy,
      @JsonProperty("created_at") @Nullable Instant createdAt,
      @JsonProperty("updated_at") @Nullable Instant updatedAt,
      int version) {

    static Window of(MaintenanceWindow w, Instant now, ZoneId zone) {
      Occurrence current = MaintenanceSchedule.activeAt(w, now, zone).orElse(null);
      Occurrence next = MaintenanceSchedule.next(w, now, zone).orElse(null);
      Occurrence last = MaintenanceSchedule.lastEnded(w, now, zone).orElse(null);
      String status;
      if (current != null) {
        status = "active";
      } else if (MaintenanceSchedule.finished(w, now, zone)) {
        status = "past";
      } else {
        status = w.schedule().kind() == Kind.ONCE ? "upcoming" : "recurring";
      }
      MaintenanceWindow.Schedule s = w.schedule();
      boolean weekly = s.kind() == Kind.WEEKLY;
      return new Window(
          w.id().toString(),
          w.name(),
          w.reason(),
          w.origin().wire(),
          new Scope(
              w.scope().allApps(),
              w.scope().appIds(),
              w.scope().appGroups(),
              ids(w.scope().teamIds()),
              w.scope().envs(),
              w.scope().instanceIds(),
              ids(w.scope().ruleIds())),
          new Schedule(
              s.kind().wire(),
              weekly ? null : millis(s.startsAt()),
              weekly ? null : millis(s.endsAt()),
              weekly
                  ? java.util.Arrays.stream(DayOfWeek.values())
                      .filter(s.days()::contains)
                      .map(MaintenanceService::dayName)
                      .toList()
                  : List.of(),
              weekly ? s.startTime().toString() : null,
              weekly ? s.durationMinutes() : null,
              weekly && s.until() != null ? s.until().toString() : null,
              zone.getId()),
          status,
          Period.of(current),
          Period.of(next),
          Period.of(last),
          millis(w.endedEarlyAt()),
          w.createdBy() == null ? null : w.createdBy().toString(),
          millis(w.createdAt()),
          millis(w.updatedAt()),
          w.version());
    }
  }

  private static List<String> ids(List<UUID> ids) {
    return ids.stream().map(UUID::toString).toList();
  }

  static Instant millis(Instant i) {
    return i == null ? null : i.truncatedTo(ChronoUnit.MILLIS);
  }
}
