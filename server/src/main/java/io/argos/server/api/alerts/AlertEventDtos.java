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
          @Nullable String recipientUserId) {

    static Delivery of(DeliveryRow d) {
      return new Delivery(
          d.channelId() == null ? null : d.channelId().toString(),
          d.status(),
          d.attempts(),
          d.lastErrorCode(),
          d.policyId() == null ? null : d.policyId().toString(),
          d.targetKind() == null ? "channel" : d.targetKind(),
          d.targetId() == null ? null : d.targetId().toString(),
          d.recipientUserId() == null ? null : d.recipientUserId().toString());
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
                "data_returned"
              },
              description =
                  "Why the transition happened; null for events stored before the reason was"
                      + " recorded")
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
          @Nullable InhibitedBy inhibitedBy) {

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
                  showInhibitor ? e.inhibitedByRuleName() : null));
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
      @ArgosUntrusted @Nullable String note) {}

  /** {@code POST /alerts/events/{eventId}/ack}. */
  @Schema(name = "AlertAckRequest")
  record AckRequest(
      @Schema(description = "A note, at most 1 KB (UTF-8) and 512 characters")
          @Nullable String note) {}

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
