/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.incidents;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.argos.server.incident.IncidentChanges.Change;
import io.argos.server.incident.IncidentRules;
import io.argos.server.incident.IncidentService;
import io.argos.server.incident.IncidentTimeline.Entry;
import io.argos.server.storage.postgres.incident.IncidentRepository.AppRef;
import io.argos.server.storage.postgres.incident.IncidentRepository.IncidentRow;
import io.argos.server.storage.postgres.incident.IncidentRepository.LinkedAlertRow;
import io.argos.server.storage.postgres.incident.IncidentRepository.SeverityCount;
import io.argos.server.storage.postgres.incident.IncidentRepository.Stats;
import io.argos.server.storage.postgres.incident.IncidentRepository.TimelineRow;
import io.argos.server.storage.postgres.incident.IncidentRepository.UserRef;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Bodies of {@code /api/v1/incidents*} (14 §4.22, ADR-0010 C-285 (8)). Request and response records
 * are separate. Operator text (titles, notes, impact, summary, root cause, postmortem) is plain
 * text: clients render it as text with its line breaks, never as HTML.
 */
final class IncidentDtos {

  private IncidentDtos() {}

  private static final String SEVERITY_TEXT =
      "SEV1 total outage, SEV2 major function down, SEV3 partial degradation, SEV4 minor";

  // --- responses ---------------------------------------------------------------------------------

  /** A linked application the caller may see. */
  @Schema(name = "IncidentApp")
  record App(
      @JsonProperty("app_id") int appId,
      @ArgosUntrusted String name,
      @ArgosUntrusted String env,
      boolean deleted) {

    static App of(AppRef a) {
      return new App(a.id(), a.name(), a.env(), a.deleted());
    }
  }

  /** A picked channel. */
  @Schema(name = "IncidentChannel")
  record Channel(@JsonProperty("channel_id") String channelId, String name) {}

  /** A team of the incident (ADR-0011 C-337). */
  @Schema(name = "IncidentTeam")
  record Team(@JsonProperty("team_id") String teamId, @ArgosUntrusted String name) {}

  /** An affected entity (ADR-0011 C-337, docs/27 section 3.4). */
  @Schema(name = "IncidentAffectedEntity")
  record AffectedEntity(
      @Schema(description = "The entity id, unsigned decimal") @JsonProperty("entity_id")
          String entityId,
      @Schema(description = "The entity kind (host, kafka_cluster, kafka_broker, ...)") String kind,
      @ArgosUntrusted String name) {}

  /** One incident of the list. */
  @Schema(name = "IncidentSummary")
  record Summary(
      @JsonProperty("incident_id") String incidentId,
      long number,
      @Schema(description = "INC-<number>") String name,
      String title,
      @Schema(
              allowableValues = {"SEV1", "SEV2", "SEV3", "SEV4"},
              description = SEVERITY_TEXT)
          String severity,
      @Schema(allowableValues = {"active", "stable", "resolved"}) String status,
      @JsonProperty("commander_id") @Nullable String commanderId,
      @JsonProperty("commander_name") @Nullable String commanderName,
      @Schema(allowableValues = {"manual", "alert", "auto"}) String source,
      @JsonProperty("started_at") Instant startedAt,
      @JsonProperty("stable_at") @Nullable Instant stableAt,
      @JsonProperty("resolved_at") @Nullable Instant resolvedAt,
      @JsonProperty("updated_at") Instant updatedAt,
      List<App> apps,
      @Schema(description = "Linked applications the caller may not see (never named)")
          @JsonProperty("restricted_apps")
          int restrictedApps,
      @JsonProperty("alert_count") int alertCount,
      @JsonProperty("note_count") int noteCount) {

    static Summary of(IncidentService.View v) {
      IncidentRow r = v.row();
      return new Summary(
          r.id().toString(),
          r.number(),
          IncidentRules.name(r.number()),
          r.title(),
          r.severity(),
          r.status(),
          r.commanderId() == null ? null : r.commanderId().toString(),
          r.commanderName(),
          r.source(),
          r.startedAt(),
          r.stableAt(),
          r.resolvedAt(),
          r.updatedAt(),
          v.apps().stream().map(App::of).toList(),
          v.restrictedApps(),
          r.alertCount(),
          r.noteCount());
    }
  }

  /** One incident with its texts. */
  @Schema(name = "Incident")
  record Detail(
      @JsonProperty("incident_id") String incidentId,
      long number,
      @Schema(description = "INC-<number>") String name,
      String title,
      @Schema(
              allowableValues = {"SEV1", "SEV2", "SEV3", "SEV4"},
              description = SEVERITY_TEXT)
          String severity,
      @Schema(allowableValues = {"active", "stable", "resolved"}) String status,
      @JsonProperty("commander_id") @Nullable String commanderId,
      @JsonProperty("commander_name") @Nullable String commanderName,
      @JsonProperty("declared_by") @Nullable String declaredBy,
      @JsonProperty("declared_by_name") @Nullable String declaredByName,
      @Schema(allowableValues = {"manual", "alert", "auto"}) String source,
      @JsonProperty("source_event_id") @Nullable String sourceEventId,
      @JsonProperty("started_at") Instant startedAt,
      @JsonProperty("stable_at") @Nullable Instant stableAt,
      @JsonProperty("resolved_at") @Nullable Instant resolvedAt,
      @Schema(description = "Until when a resolved incident may be reopened; null otherwise")
          @JsonProperty("reopen_until")
          @Nullable Instant reopenUntil,
      @Nullable String impact,
      @JsonProperty("customer_impact_start") @Nullable Instant customerImpactStart,
      @JsonProperty("customer_impact_end") @Nullable Instant customerImpactEnd,
      @Nullable String summary,
      @JsonProperty("root_cause") @Nullable String rootCause,
      @Nullable String postmortem,
      List<App> apps,
      @JsonProperty("restricted_apps") int restrictedApps,
      List<Channel> channels,
      @JsonProperty("alert_count") int alertCount,
      @JsonProperty("note_count") int noteCount,
      @JsonProperty("created_at") Instant createdAt,
      @JsonProperty("updated_at") Instant updatedAt,
      @JsonProperty("updated_by_name") @Nullable String updatedByName,
      @Schema(
              description =
                  "The incident's teams: for an incident without an application, the teams the"
                      + " alert was sent to; their members see it")
          List<Team> teams,
      @Schema(
              description =
                  "The entities the linked alerts without an application name (a host, a Kafka"
                      + " cluster, broker or consumer group, ...), the ones the caller may see")
          @JsonProperty("affected_entities")
          List<AffectedEntity> affectedEntities) {

    static Detail of(IncidentService.View v) {
      IncidentRow r = v.row();
      List<Channel> channels = new ArrayList<>();
      for (var id : r.channelIds()) {
        String n = v.channels().get(id);
        if (n != null) {
          channels.add(new Channel(id.toString(), n));
        }
      }
      return new Detail(
          r.id().toString(),
          r.number(),
          IncidentRules.name(r.number()),
          r.title(),
          r.severity(),
          r.status(),
          r.commanderId() == null ? null : r.commanderId().toString(),
          r.commanderName(),
          r.declaredBy() == null ? null : r.declaredBy().toString(),
          r.declaredByName(),
          r.source(),
          r.sourceEventId() == null ? null : r.sourceEventId().toString(),
          r.startedAt(),
          r.stableAt(),
          r.resolvedAt(),
          r.resolvedAt() == null ? null : r.resolvedAt().plus(IncidentRules.REOPEN_WINDOW),
          r.impact(),
          r.customerImpactStart(),
          r.customerImpactEnd(),
          r.summary(),
          r.rootCause(),
          r.postmortem(),
          v.apps().stream().map(App::of).toList(),
          v.restrictedApps(),
          channels,
          r.alertCount(),
          r.noteCount(),
          r.createdAt(),
          r.updatedAt(),
          r.updatedByName(),
          v.teams().entrySet().stream()
              .map(e -> new Team(e.getKey().toString(), e.getValue()))
              .toList(),
          v.entities().stream()
              .map(e -> new AffectedEntity(Long.toUnsignedString(e.entityId()), e.kind(), e.name()))
              .toList());
    }
  }

  /** The incidents of one severity in the statistics windows. */
  @Schema(name = "IncidentSeverityCount")
  record SeverityStats(
      @Schema(allowableValues = {"SEV1", "SEV2", "SEV3", "SEV4"}) String severity,
      @JsonProperty("last_30d") int last30d,
      @JsonProperty("last_90d") int last90d) {}

  /** The list header numbers. */
  @Schema(name = "IncidentStats")
  record StatsView(
      List<SeverityStats> severities,
      @JsonProperty("resolved_30d") int resolved30d,
      @Schema(description = "Mean seconds from start to resolution, null without any")
          @JsonProperty("mttr_30d_s")
          @Nullable Long mttr30dS,
      @JsonProperty("resolved_90d") int resolved90d,
      @JsonProperty("mttr_90d_s") @Nullable Long mttr90dS,
      int active,
      int stable) {

    static StatsView of(Stats s) {
      List<SeverityStats> list = new ArrayList<>();
      for (SeverityCount c : s.counts()) {
        list.add(new SeverityStats(c.severity(), c.last30(), c.last90()));
      }
      return new StatsView(
          list,
          s.resolved30(),
          s.mttrSeconds30(),
          s.resolved90(),
          s.mttrSeconds90(),
          s.active(),
          s.stable());
    }
  }

  /** The open incidents the caller may see (the shell count). */
  @Schema(name = "IncidentOpenCount")
  record OpenCount(int active, int stable) {}

  /** A user who may lead an incident. */
  @Schema(name = "IncidentCommander")
  record Commander(@Schema(description = "The user (users.id)") String id, String name) {

    static Commander of(UserRef u) {
      return new Commander(u.id().toString(), u.name());
    }
  }

  /** One entry of the merged timeline. */
  @Schema(name = "IncidentTimelineEntry")
  record TimelineEntry(
      @JsonProperty("entry_id") String entryId,
      Instant ts,
      @Schema(
              allowableValues = {
                "note",
                "incident",
                "alert",
                "event",
                "command",
                "evidence",
                "database"
              })
          String type,
      @Schema(
              description =
                  "incident: declared, status, severity, commander, apps, alert_attached,"
                      + " alert_detached or notification; alert: the state led to (lower case);"
                      + " event: the stored event type; command: the command type; evidence: what"
                      + " was captured; database: role_change, plan_cost_change, aws_event,"
                      + " setting_change, deadlock or alert (docs/26 section 2.4)")
          String kind,
      @Schema(description = "The note text (operator text, plain); null for other types")
          @Nullable String text,
      @JsonProperty("author_id") @Nullable String authorId,
      @Schema(description = "The user's name; null for the server") @ArgosUntrusted
          @Nullable String actor,
      @JsonProperty("app_id") @Nullable Integer appId,
      @JsonProperty("app_name") @ArgosUntrusted @Nullable String appName,
      @JsonProperty("instance_id") @Nullable Integer instanceId,
      @JsonProperty("instance_name") @ArgosUntrusted @Nullable String instanceName,
      @JsonProperty("rule_id") @Nullable String ruleId,
      @JsonProperty("rule_name") @ArgosUntrusted @Nullable String ruleName,
      @Schema(allowableValues = {"warn", "critical"}) @Nullable String severity,
      @JsonProperty("from_state") @Nullable String fromState,
      @JsonProperty("to_state") @Nullable String toState,
      @JsonProperty("event_id") @Nullable String eventId,
      @JsonProperty("command_id") @Nullable String commandId,
      @Schema(description = "A command's status (QUEUED, SENT, DONE, FAILED, EXPIRED)")
          @Nullable String status,
      @Schema(description = "An event's title") @ArgosUntrusted @Nullable String title,
      @Schema(description = "A deploy's version") @ArgosUntrusted @Nullable String version,
      @Schema(
              description =
                  "Values of an automatic row or a capture: ids, enum values and counts (for"
                      + " example from, to, from_name, to_name, added, removed, reason,"
                      + " channels_sent, skip_reason)")
          Map<String, String> detail) {

    /** A note just added. */
    static TimelineEntry note(TimelineRow row) {
      return new TimelineEntry(
          row.id().toString(),
          row.ts(),
          "note",
          "note",
          row.body(),
          row.authorId() == null ? null : row.authorId().toString(),
          row.authorName(),
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          Map.of());
    }

    static TimelineEntry of(Entry e, Map<Integer, String> appNames) {
      return new TimelineEntry(
          e.id(),
          e.ts(),
          e.type(),
          e.kind(),
          e.text(),
          e.authorId() == null ? null : e.authorId().toString(),
          e.actor(),
          e.appId(),
          e.appId() == null ? null : appNames.get(e.appId()),
          e.instanceId(),
          e.instanceName(),
          e.ruleId() == null ? null : e.ruleId().toString(),
          e.ruleName(),
          e.severity(),
          e.fromState(),
          e.toState(),
          e.eventId() == null ? null : e.eventId().toString(),
          e.commandId() == null ? null : e.commandId().toString(),
          e.status(),
          e.title(),
          e.version(),
          e.detail());
    }
  }

  /** A linked alert. */
  @Schema(name = "IncidentLinkedAlert")
  record LinkedAlert(
      @JsonProperty("event_id") String eventId,
      @JsonProperty("event_ts") Instant eventTs,
      @JsonProperty("rule_id") String ruleId,
      @JsonProperty("rule_name") @ArgosUntrusted @Nullable String ruleName,
      @JsonProperty("app_id") @Nullable Integer appId,
      @JsonProperty("app_name") @ArgosUntrusted @Nullable String appName,
      @ArgosUntrusted @Nullable String env,
      @JsonProperty("target_kind") @Nullable String targetKind,
      @JsonProperty("target_name") @ArgosUntrusted @Nullable String targetName,
      @JsonProperty("instance_id") @Nullable Integer instanceId,
      @Schema(allowableValues = {"warn", "critical"}) @Nullable String severity,
      @Schema(description = "Linked by the server (a new firing of a linked application)")
          boolean auto,
      @JsonProperty("attached_at") Instant attachedAt,
      @JsonProperty("attached_by_name") @Nullable String attachedByName,
      @Schema(description = "The state of the last transition of the alert since the event")
          @JsonProperty("current_state")
          @Nullable String currentState,
      @JsonProperty("current_ts") @Nullable Instant currentTs) {

    static LinkedAlert of(IncidentService.LinkedAlert a) {
      LinkedAlertRow r = a.row();
      boolean instance = "instance".equals(r.targetKind()) && r.targetId() != null;
      return new LinkedAlert(
          r.eventId().toString(),
          r.eventTs(),
          r.ruleId().toString(),
          r.ruleName(),
          r.appId(),
          a.appName(),
          r.env(),
          r.targetKind(),
          r.targetName(),
          instance ? Integer.valueOf(r.targetId().intValue()) : null,
          r.severity(),
          r.auto(),
          r.attachedAt(),
          r.attachedByName(),
          r.currentState(),
          r.currentTs());
    }
  }

  /** One change before the incident's start. */
  @Schema(name = "IncidentChange")
  record ChangeView(
      @JsonProperty("change_id") String changeId,
      Instant ts,
      @Schema(
              allowableValues = {
                "deploy",
                "config",
                "kill_switch",
                "agent_restart",
                "instance_down",
                "retention_emergency",
                "disk"
              })
          String kind,
      @JsonProperty("app_id") @Nullable Integer appId,
      @JsonProperty("app_name") @ArgosUntrusted @Nullable String appName,
      @JsonProperty("instance_id") @Nullable Integer instanceId,
      @JsonProperty("instance_name") @ArgosUntrusted @Nullable String instanceName,
      @ArgosUntrusted @Nullable String version,
      @ArgosUntrusted @Nullable String actor,
      @JsonProperty("rule_id") @Nullable String ruleId,
      @JsonProperty("rule_name") @ArgosUntrusted @Nullable String ruleName,
      @JsonProperty("seconds_before") long secondsBefore) {

    static ChangeView of(Change c, Map<Integer, String> appNames) {
      return new ChangeView(
          c.id(),
          c.ts(),
          c.kind(),
          c.appId(),
          c.appId() == null ? null : appNames.get(c.appId()),
          c.instanceId(),
          c.instanceName(),
          c.version(),
          c.actor(),
          c.ruleId() == null ? null : c.ruleId().toString(),
          c.ruleName(),
          c.secondsBefore());
    }
  }

  /** The postmortem draft for the editor. */
  @Schema(name = "IncidentPostmortemDraft")
  record Draft(String text) {}

  // --- requests ----------------------------------------------------------------------------------

  /** A declaration. */
  @Schema(name = "IncidentDeclareRequest")
  record DeclareRequest(
      @Schema(description = "1 to 200 characters; defaults to the alert's rule name")
          @Nullable String title,
      @Schema(
              allowableValues = {"SEV1", "SEV2", "SEV3", "SEV4"},
              description = "Required unless declared from an alert (critical SEV2, warn SEV3)")
          @Nullable String severity,
      @Schema(description = "At most 20; defaults to the alert's application")
          @JsonProperty("app_ids")
          @Nullable List<Integer> appIds,
      @Schema(description = "Defaults to the caller") @JsonProperty("commander_id")
          @Nullable String commanderId,
      @Schema(description = "Defaults to the alert's time, else now; at most 30 days back")
          @JsonProperty("started_at")
          @Nullable String startedAt,
      @Schema(description = "At most 2,000 characters") @Nullable String impact,
      @JsonProperty("customer_impact_start") @Nullable String customerImpactStart,
      @JsonProperty("customer_impact_end") @Nullable String customerImpactEnd,
      @Schema(description = "Channels to notify, at most 10") @JsonProperty("channel_ids")
          @Nullable List<String> channelIds,
      @Schema(description = "The alert event it is declared from (linked to the incident)")
          @JsonProperty("alert_event_id")
          @Nullable String alertEventId) {}

  /** A change; absent fields keep their values. */
  @Schema(name = "IncidentUpdateRequest")
  record UpdateRequest(
      @Nullable String title,
      @Schema(allowableValues = {"SEV1", "SEV2", "SEV3", "SEV4"}) @Nullable String severity,
      @Schema(
              allowableValues = {"active", "stable", "resolved"},
              description = "resolved goes back to active (reopen) within 7 days only")
          @Nullable String status,
      @JsonProperty("commander_id") @Nullable String commanderId,
      @JsonProperty("started_at") @Nullable String startedAt,
      @Schema(description = "Empty string clears it") @Nullable String impact,
      @Schema(description = "Empty string clears it") @JsonProperty("customer_impact_start")
          @Nullable String customerImpactStart,
      @Schema(description = "Empty string clears it") @JsonProperty("customer_impact_end")
          @Nullable String customerImpactEnd,
      @Schema(description = "At most 20,000 characters; empty string clears it")
          @Nullable String summary,
      @JsonProperty("root_cause") @Nullable String rootCause,
      @Nullable String postmortem,
      @Schema(
              description =
                  "The linked applications the caller may see (the hidden ones stay); at most 20")
          @JsonProperty("app_ids")
          @Nullable List<Integer> appIds,
      @JsonProperty("channel_ids") @Nullable List<String> channelIds) {}

  /** A note. */
  @Schema(name = "IncidentNoteRequest")
  record NoteRequest(
      @Schema(description = "1 to 4,000 characters", requiredMode = Schema.RequiredMode.REQUIRED)
          String text,
      @Schema(
              description =
                  "The note's time (defaults to now; at most 24 hours before the incident's start)")
          @Nullable String ts) {}

  /** An alert to link. */
  @Schema(name = "IncidentAttachRequest")
  record AttachRequest(
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) @JsonProperty("event_id")
          String eventId) {}
}
