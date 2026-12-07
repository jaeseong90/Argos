/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.alerts;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.alerts.AlertViews.AlertApp;
import io.argos.server.api.alerts.AlertViews.AlertRuleRef;
import io.argos.server.api.alerts.AlertViews.AlertTarget;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.argos.server.storage.postgres.alert.rule.AlertQueryRepository.DeliveryRow;
import io.argos.server.storage.postgres.alert.rule.AlertQueryRepository.EventRow;
import io.argos.server.storage.postgres.alert.rule.AlertQueryRepository.RuleStatsRow;
import io.argos.server.storage.postgres.alert.rule.MuteRepository.MuteRow;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Bodies of {@code /alerts/events*}, {@code /alerts/mutes*} and {@code /alerts/stats} (14 §4.13).
 * Request and response records are separate.
 */
final class AlertEventDtos {

  private AlertEventDtos() {}

  /**
   * The delivery of an event to one target (F-S27; ADR-0010 C-284 (7): a channel, or the e-mail to
   * one user, never with an address).
   *
   * @param channelId the channel, or null for an e-mail to a user
   * @param status {@code pending}, {@code sent}, {@code failed} or {@code dropped}
   * @param attempts attempts so far
   * @param lastErrorCode the error code of the last attempt (never a response body), or null
   * @param policyId the notification policy the channel came from (ADR-0010 C-274 (5)), null for
   *     the rule's own channels
   * @param targetKind {@code channel}, {@code team} or {@code user}
   * @param targetId the channel, team or user
   * @param recipientUserId the user of an e-mail delivery, or null for a channel
   */
  @Schema(name = "AlertDelivery")
  record Delivery(
      @Schema(description = "The channel; null for an e-mail to a user (ADR-0010 C-284 (7))")
          @JsonProperty("channel_id")
          @Nullable String channelId,
      @Schema(allowableValues = {"pending", "sent", "failed", "dropped"}) String status,
      int attempts,
      @JsonProperty("last_error_code") @Nullable String lastErrorCode,
      @Schema(description = "The notification policy of the channel; null: the rule's own channel")
          @JsonProperty("policy_id")
          @Nullable String policyId,
      @Schema(
              allowableValues = {"channel", "team", "user"},
              description =
                  "channel: a channel of the rule or of a policy; team: a team's channel or the"
                      + " e-mail to one of its members; user: the e-mail to a user (a policy's user"
                      + " target or a personal subscription). Addresses are never recorded")
          @JsonProperty("target_kind")
          String targetKind,
      @Schema(description = "The channel, team or user of the target") @JsonProperty("target_id")
          @Nullable String targetId,
      @Schema(description = "The user (users.id) of an e-mail delivery; null for a channel")
          @JsonProperty("recipient_user_id")
          @Nullable String recipientUserId,
      @Schema(
              description =
                  "The escalation step (1 to 3) this delivery belongs to (ADR-0010 C-285 (3)); null"
                      + " for every other notification")
          @JsonProperty("escalation_step")
          @Nullable Integer escalationStep) {

    static Delivery of(DeliveryRow d) {
      return new Delivery(
          d.channelId() == null ? null : d.channelId().toString(),
          d.status(),
          d.attempts(),
          d.lastErrorCode(),
          d.policyId() == null ? null : d.policyId().toString(),
          d.targetKind() == null ? "channel" : d.targetKind(),
          d.targetId() == null ? null : d.targetId().toString(),
          d.recipientUserId() == null ? null : d.recipientUserId().toString(),
          d.escalationStep());
    }
  }

  /**
   * The active alert whose inhibition held the notification of a transition (ADR-0010 C-274 (3)).
   *
   * @param eventId the source firing
   * @param ruleId its rule, or null when the source event is gone (retention)
   * @param ruleName that rule's name, or null
   */
  @Schema(name = "AlertInhibitedBy")
  record InhibitedBy(
      @JsonProperty("event_id") String eventId,
      @JsonProperty("rule_id") @Nullable String ruleId,
      @JsonProperty("rule_name") @ArgosUntrusted @Nullable String ruleName) {}

  /**
   * One state transition of the history (14 §4.13 event schema).
   *
   * @param eventId the event
   * @param ts the transition time
   * @param app the application, null for a server self alert
   * @param env the environment, or null
   * @param target what it is about
   * @param rule the rule
   * @param severity warn, critical or null
   * @param state the state the transition led to
   * @param fromState the state before
   * @param reason why the transition happened (C-227 (3)), null for events stored before it
   * @param value the value at the transition, or null
   * @param threshold the threshold, or null
   * @param durationS seconds the condition held (FIRING) or the alert fired (RESOLVED), or null
   * @param deliveries the notifications of this event, one per channel
   * @param ackedBy the acknowledging user's name (ACKED), or null
   * @param ackedAt the acknowledgement time (ACKED: the transition time), or null
   * @param note the acknowledgement note, or null
   * @param deeplink the 14 §6 deep link around the transition
   * @param inhibitedBy the source firing whose inhibition held this transition's notification
   *     (C-274 (3)), or null
   * @param group the group-by values of a metric query unit (ADR-0011 C-295 (3)), or null
   */
  @Schema(name = "AlertEvent")
  record Event(
      @JsonProperty("event_id") String eventId,
      Instant ts,
      @Nullable AlertApp app,
      @ArgosUntrusted @Nullable String env,
      AlertTarget target,
      AlertRuleRef rule,
      @Schema(allowableValues = {"warn", "critical"}) @Nullable String severity,
      @Schema(allowableValues = {"OK", "PENDING", "FIRING", "ACKED", "RESOLVED", "NO_DATA"})
          String state,
      @Schema(allowableValues = {"OK", "PENDING", "FIRING", "ACKED", "RESOLVED", "NO_DATA"})
          @JsonProperty("from_state")
          @Nullable String fromState,
      @Schema(
              allowableValues = {
                "condition",
                "cleared",
                "escalated",
                "acked",
                "resolved",
                "target_gone",
                "rule_disabled",
                "rule_deleted",
                "no_data",
                "data_returned",
                "unacked",
                "ack_expired"
              },
              description =
                  "Why the transition happened; null for events stored before the reason was"
                      + " recorded. target_gone also ends a metric query group missing for 24 hours"
                      + " while other groups report (ADR-0011 C-295 (3))")
          @Nullable String reason,
      @Nullable Double value,
      @Nullable Double threshold,
      @JsonProperty("duration_s") @Nullable Integer durationS,
      List<Delivery> deliveries,
      @JsonProperty("acked_by") @ArgosUntrusted @Nullable String ackedBy,
      @JsonProperty("acked_at") @Nullable Instant ackedAt,
      @ArgosUntrusted @Nullable String note,
      String deeplink,
      @Schema(
              description =
                  "The active alert whose inhibition held this transition's notification (state"
                      + " and history are kept); null: not held")
          @JsonProperty("inhibited_by")
          @Nullable InhibitedBy inhibitedBy,
      @Schema(
              description =
                  "The maintenance window that held this transition's notification (ADR-0010"
                      + " C-285 (2)); evaluation and history went on. null: not held by maintenance")
          @JsonProperty("held_by_maintenance")
          AlertViews.@Nullable HeldByMaintenance heldByMaintenance,
      @Schema(description = "On an ACKED event, when the acknowledgement expires; null: never")
          @JsonProperty("ack_expires_at")
          @Nullable Instant ackExpiresAt,
      @Schema(
              description =
                  "The group of a metric query unit (ADR-0011 C-295 (3)): its group-by key values"
                      + " in the rule's group-by order (entity tags and series labels, shown as"
                      + " text; they were the notification's routing labels); null for every other"
                      + " unit")
          @ArgosUntrusted
          @Nullable Map<String, String> group) {

    static Event of(EventRow e, List<DeliveryRow> deliveries, String deeplink) {
      return of(e, deliveries, deeplink, true);
    }

    /**
     * An event; {@code showInhibitor} false keeps the holding firing's id but not its rule (a rule
     * of an application the user may not see, ADR-0010 C-276).
     */
    static Event of(
        EventRow e, List<DeliveryRow> deliveries, String deeplink, boolean showInhibitor) {
      boolean acked = "ACKED".equals(e.toState());
      String ackedBy =
          e.ackedByName() != null
              ? e.ackedByName()
              : e.ackedBy() == null ? null : e.ackedBy().toString();
      return new Event(
          e.id().toString(),
          AlertViews.millis(e.ts()),
          e.appId() == null ? null : new AlertApp(e.appId(), e.appName()),
          e.env(),
          new AlertTarget(
              e.targetKind() == null ? "server" : e.targetKind(),
              e.targetId() == null ? null : Long.toUnsignedString(e.targetId()),
              e.targetName()),
          AlertRuleRef.of(e.ruleId().toString(), e.ruleName(), e.ruleMetric()),
          e.severity(),
          e.toState(),
          e.fromState(),
          e.reason(),
          e.value(),
          e.threshold(),
          e.durationS(),
          deliveries.stream().map(Delivery::of).toList(),
          ackedBy,
          acked ? AlertViews.millis(e.ts()) : null,
          e.ackNote(),
          deeplink,
          e.inhibitedBy() == null
              ? null
              : new InhibitedBy(
                  e.inhibitedBy().toString(),
                  !showInhibitor || e.inhibitedByRuleId() == null
                      ? null
                      : e.inhibitedByRuleId().toString(),
                  showInhibitor ? e.inhibitedByRuleName() : null),
          e.maintenanceId() == null
              ? null
              : new AlertViews.HeldByMaintenance(e.maintenanceId().toString(), e.maintenanceName()),
          AlertViews.millis(e.ackExpiresAt()),
          e.groupValues().isEmpty() ? null : e.groupValues());
    }
  }

  /**
   * The answer of an acknowledgement.
   *
   * @param eventId the acknowledged firing
   * @param state {@code ACKED}
   * @param ackedBy the acknowledging user's name
   * @param ackedAt when
   * @param note the note, or null
   */
  @Schema(name = "AlertAck")
  record Acked(
      @JsonProperty("event_id") String eventId,
      @Schema(allowableValues = {"ACKED"}) String state,
      @JsonProperty("acked_by") @ArgosUntrusted String ackedBy,
      @JsonProperty("acked_at") Instant ackedAt,
      @ArgosUntrusted @Nullable String note,
      @Schema(description = "When the acknowledgement expires (ADR-0010 C-285 (4)); null: never")
          @JsonProperty("expires_at")
          @Nullable Instant expiresAt) {}

  /** {@code POST /alerts/events/{eventId}/ack}. */
  @Schema(name = "AlertAckRequest")
  record AckRequest(
      @Schema(description = "A note, at most 1 KB (UTF-8) and 512 characters")
          @Nullable String note,
      @Schema(
              description =
                  "Hours until the acknowledgement expires: 1, 4, 8 or 24 (ADR-0010 C-285 (4));"
                      + " when it expires and the alert still fires, it becomes FIRING again with"
                      + " an ACK expired notice. Absent: never")
          @JsonProperty("expires_in_hours")
          @Nullable Integer expiresInHours) {}

  /** The answer of {@code POST /alerts/events/{eventId}/unack}. */
  @Schema(name = "AlertUnack")
  record Unacked(
      @JsonProperty("event_id") String eventId,
      @Schema(allowableValues = {"FIRING"}) String state) {}

  /** {@code POST /alerts/events/bulk-ack} (ADR-0010 C-285 (4)). */
  @Schema(name = "AlertBulkAckRequest")
  record BulkAckRequest(
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description = "Event ids of active alerts, 1 to 100")
          @JsonProperty("event_ids")
          List<String> eventIds,
      @Schema(description = "A note for every alert, at most 1 KB") @Nullable String note,
      @Schema(description = "1, 4, 8 or 24 hours; absent: never") @JsonProperty("expires_in_hours")
          @Nullable Integer expiresInHours) {}

  /** {@code POST /alerts/events/bulk-mute} (ADR-0010 C-285 (4)). */
  @Schema(name = "AlertBulkMuteRequest")
  record BulkMuteRequest(
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description = "Event ids of active alerts, 1 to 100")
          @JsonProperty("event_ids")
          List<String> eventIds,
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "ISO-8601 UTC, in the future")
          String to,
      @Schema(description = "ISO-8601 UTC; absent: now") @Nullable String from,
      @Schema(description = "At most 1 KB (UTF-8) and 512 characters") @Nullable String reason) {}

  /**
   * The result of one item of a bulk request.
   *
   * @param eventId the event
   * @param result the outcome: acked, muted, not_found (unknown or not visible), not_firing (not
   *     FIRING), duplicate (same target as an earlier item) or limit_exceeded (200 maintenance
   *     windows)
   * @param muteId the mute of an item that got one (also the earlier mute of a duplicate), else
   *     null
   */
  @Schema(name = "AlertBulkItemResult")
  record BulkItemResult(
      @JsonProperty("event_id") String eventId,
      @Schema(
              allowableValues = {
                "acked",
                "muted",
                "not_found",
                "not_firing",
                "duplicate",
                "limit_exceeded"
              })
          String result,
      @JsonProperty("mute_id") @Nullable String muteId) {}

  /** The answer of a bulk request: one result per requested event, in request order. */
  @Schema(name = "AlertBulkResult")
  record BulkResult(List<BulkItemResult> items) {}

  /**
   * One automatic evidence capture of an alert episode (ADR-0010 C-285 (6)).
   *
   * @param captureId the capture row
   * @param kind {@code thread_dump} or {@code heap_histogram}
   * @param instanceId the instance, or null (no instance could be picked)
   * @param instanceName its name at the time, or null
   * @param commandId the command the server issued as actor system, or null when skipped
   * @param commandStatus that command's status, or null
   * @param skipReason why it was not issued, or null
   * @param createdAt when
   */
  @Schema(name = "AlertCapture")
  record Capture(
      @JsonProperty("capture_id") String captureId,
      @Schema(allowableValues = {"thread_dump", "heap_histogram"}) String kind,
      @JsonProperty("instance_id") @Nullable Integer instanceId,
      @JsonProperty("instance_name") @ArgosUntrusted @Nullable String instanceName,
      @JsonProperty("command_id") @Nullable String commandId,
      @Schema(allowableValues = {"queued", "sent", "done", "failed", "expired", "rejected"})
          @JsonProperty("command_status")
          @Nullable String commandStatus,
      @Schema(
              allowableValues = {
                "no_instance",
                "server_cap",
                "in_flight",
                "rate_limited",
                "cooldown",
                "instance_offline",
                "secret_unavailable",
                "maintenance",
                "error"
              })
          @JsonProperty("skip_reason")
          @Nullable String skipReason,
      @JsonProperty("created_at") Instant createdAt) {}

  /** {@code target} of a mute request; every field optional (absent: any). */
  @Schema(name = "AlertMuteTargetRequest")
  record MuteTargetRequest(
      @Nullable Integer app,
      @Nullable String env,
      @Nullable Integer instance,
      @Schema(format = "uuid") @Nullable String rule) {}

  /** {@code POST /alerts/mutes}: at most 30 days, ending in the future. */
  @Schema(name = "AlertMuteRequest")
  record MuteRequest(
      @Nullable MuteTargetRequest target,
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "ISO-8601 UTC") String from,
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "ISO-8601 UTC") String to,
      @Schema(description = "At most 1 KB (UTF-8) and 512 characters") @Nullable String reason) {}

  /** {@code target} of a mute. */
  @Schema(name = "AlertMuteTarget")
  record MuteTarget(
      @Nullable Integer app,
      @ArgosUntrusted @Nullable String env,
      @Nullable Integer instance,
      @Nullable String rule) {}

  /** A one-off mute. */
  @Schema(name = "AlertMute")
  record Mute(
      @JsonProperty("mute_id") String muteId,
      MuteTarget target,
      Instant from,
      Instant to,
      @ArgosUntrusted @Nullable String reason,
      @JsonProperty("created_by") @Nullable String createdBy,
      @JsonProperty("created_at") @Nullable Instant createdAt) {

    static Mute of(MuteRow m) {
      return new Mute(
          m.id().toString(),
          new MuteTarget(
              m.appId(),
              m.env(),
              m.instanceId(),
              m.ruleId() == null ? null : m.ruleId().toString()),
          AlertViews.millis(m.startsAt()),
          AlertViews.millis(m.endsAt()),
          m.reason(),
          m.createdBy() == null ? null : m.createdBy().toString(),
          AlertViews.millis(m.createdAt()));
    }
  }

  /** The statistics of one rule (14 §4.13 {@code /alerts/stats}). */
  @Schema(name = "AlertRuleStats")
  record RuleStats(
      @JsonProperty("rule_id") String ruleId,
      @ArgosUntrusted String name,
      long firings,
      @JsonProperty("avg_duration_s") @Nullable Double avgDurationS,
      @JsonProperty("avg_time_to_ack_s") @Nullable Double avgTimeToAckS,
      @JsonProperty("avg_time_to_resolve_s") @Nullable Double avgTimeToResolveS) {

    static RuleStats of(RuleStatsRow r) {
      return new RuleStats(
          r.ruleId().toString(),
          r.name(),
          r.firings(),
          round(r.avgDurationS()),
          round(r.avgTimeToAckS()),
          round(r.avgTimeToResolveS()));
    }

    private static Double round(Double v) {
      return v == null ? null : Math.round(v * 10.0) / 10.0;
    }
  }
}
