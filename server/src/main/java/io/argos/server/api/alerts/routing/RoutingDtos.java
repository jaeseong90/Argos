/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.alerts.routing;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.alert.engine.AlertEngine;
import io.argos.server.alert.routing.InhibitionRule;
import io.argos.server.alert.routing.LabelMatcher;
import io.argos.server.alert.routing.NotificationPolicy;
import io.argos.server.alert.routing.RoutingConfig;
import io.argos.server.alert.routing.RoutingService;
import io.argos.server.alert.rule.RuleDurations;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.argos.server.storage.postgres.alert.routing.RoutingRepository.HistoryRow;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Bodies of {@code /alerts/routing/*} (14 §4.13, ADR-0010 C-274). Requests are read as JSON and
 * validated by {@code RoutingCodec} (unknown fields and wrong types answer {@code 400
 * invalid_request} with one detail per field); the {@code *Request} records here only document
 * them. Request and response records are separate. Names, matcher labels and values are operator
 * text (untrusted on output).
 */
final class RoutingDtos {

  private RoutingDtos() {}

  // --- requests -------------------------------------------------------------------------------

  /** One label condition of a request. */
  @Schema(name = "AlertLabelMatcherRequest")
  record MatcherRequest(
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description = "A label key, [a-z_][a-z0-9_]{0,31}")
          String label,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              allowableValues = {"=", "!=", "in", "glob"})
          String op,
      @Schema(
              description =
                  "The value of =, != (1 to 256 characters) and glob (1 to 64 characters: * any"
                      + " run, ? one character; no regular expressions)")
          @Nullable String value,
      @Schema(description = "The values of in: 1 to 20 of 1 to 256 characters")
          @Nullable List<String> values) {}

  /** {@code POST} and {@code PUT /alerts/routing/policies}. */
  @Schema(name = "AlertPolicyRequest")
  record PolicyRequest(
      @Schema(requiredMode = RequiredMode.REQUIRED, maxLength = 128) String name,
      @Nullable Boolean enabled,
      @Schema(description = "AND of at most 8 conditions; none: every notification")
          @Nullable List<MatcherRequest> matchers,
      @Schema(description = "Notification channel ids, at most 10") @Nullable List<String> channels,
      @Schema(
              description =
                  "Team ids, at most 10 (ADR-0010 C-284 (5)): each team is notified by its"
                      + " notification settings")
          @Nullable List<String> teams,
      @Schema(
              description =
                  "User ids, at most 20 (C-284 (5)): each user gets an e-mail when it has an"
                      + " address and may see the alert's application at the send")
          @Nullable List<String> users,
      @Schema(description = "Evaluate the policies after this one too (default false)")
          @JsonProperty("continue")
          @Nullable Boolean continueMatching,
      @Schema(description = "Grouping labels, at most 10; null: app, env, severity")
          @JsonProperty("group_by")
          @Nullable List<String> groupBy,
      @Schema(
              description =
                  "Renotify interval of this policy's channels instead of the rule's (0s: never,"
                      + " else at least 5m); null: the rule's")
          @JsonProperty("renotify_interval")
          @Nullable String renotifyInterval,
      @Schema(
              description =
                  "Renotifications of this policy's own interval per firing at most, 0 (default):"
                      + " unlimited, at most 100 (ADR-0010 C-285 (3))")
          @JsonProperty("renotify_max")
          @Nullable Integer renotifyMax,
      @Schema(
              description =
                  "Escalation steps, at most 3 with rising after_minutes (ADR-0010 C-285 (3))")
          @Nullable List<EscalationStepRequest> escalation) {}

  /** {@code PUT /alerts/routing/policies/order}. */
  @Schema(name = "AlertPolicyOrderRequest")
  record OrderRequest(
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "Every policy id once, in order")
          @JsonProperty("policy_ids")
          List<String> policyIds) {}

  /** {@code POST} and {@code PUT /alerts/routing/inhibitions}. */
  @Schema(name = "AlertInhibitionRequest")
  record InhibitionRequest(
      @Schema(requiredMode = RequiredMode.REQUIRED, maxLength = 128) String name,
      @Nullable Boolean enabled,
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "1 to 8 conditions")
          List<MatcherRequest> source,
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "1 to 8 conditions")
          List<MatcherRequest> target,
      @Schema(description = "Labels with the same value on both alerts, at most 10")
          @Nullable List<String> equal) {}

  /** {@code POST /alerts/routing/preview}: a rule (need not be saved) or a label set, or both. */
  @Schema(name = "AlertRoutingPreviewRequest")
  record PreviewRequest(
      @Schema(description = "An alert rule as POST /alerts/rules takes it")
          @Nullable Map<String, Object> rule,
      @Schema(
              description =
                  "Labels to add to or replace those of the rule (at most 20), or the whole label"
                      + " set without a rule")
          @Nullable Map<String, String> labels) {}

  // --- responses ------------------------------------------------------------------------------

  /** One label condition. */
  @Schema(name = "AlertLabelMatcher")
  record Matcher(
      @ArgosUntrusted String label,
      @Schema(allowableValues = {"=", "!=", "in", "glob"}) String op,
      @ArgosUntrusted @Nullable String value,
      @ArgosUntrusted @Nullable List<String> values) {

    static Matcher of(LabelMatcher m) {
      boolean in = m.op() == LabelMatcher.Op.IN;
      return new Matcher(
          m.label(), m.op().symbol(), in ? null : m.values().get(0), in ? m.values() : null);
    }

    static List<Matcher> of(List<LabelMatcher> ms) {
      return ms.stream().map(Matcher::of).toList();
    }
  }

  /** A notification policy. */
  @Schema(name = "AlertPolicy")
  record Policy(
      @JsonProperty("policy_id") String policyId,
      int position,
      @ArgosUntrusted String name,
      boolean enabled,
      List<Matcher> matchers,
      List<String> channels,
      @Schema(description = "Team targets (ADR-0010 C-284 (5))") List<String> teams,
      @Schema(description = "User targets (ADR-0010 C-284 (5))") List<String> users,
      @JsonProperty("continue") boolean continueMatching,
      @Schema(description = "Grouping labels; null: app, env, severity") @JsonProperty("group_by")
          @Nullable List<String> groupBy,
      @Schema(description = "Duration such as 30m; null: the rule's")
          @JsonProperty("renotify_interval")
          @Nullable String renotifyInterval,
      @Schema(description = "Renotify limit per firing, 0: unlimited (ADR-0010 C-285 (3))")
          @JsonProperty("renotify_max")
          int renotifyMax,
      @Schema(description = "Escalation steps (ADR-0010 C-285 (3))")
          List<EscalationStepDto> escalation,
      int version,
      @JsonProperty("created_at") @Nullable Instant createdAt,
      @JsonProperty("updated_at") @Nullable Instant updatedAt,
      @JsonProperty("updated_by_name") @ArgosUntrusted @Nullable String updatedByName) {

    static Policy of(RoutingService.PolicyView v) {
      NotificationPolicy p = v.policy();
      return new Policy(
          p.id().toString(),
          p.position(),
          p.name(),
          p.enabled(),
          Matcher.of(p.matchers()),
          p.channels().stream().map(UUID::toString).toList(),
          p.teams().stream().map(UUID::toString).toList(),
          p.users().stream().map(UUID::toString).toList(),
          p.continueMatching(),
          p.groupBy(),
          p.renotifyInterval() == null ? null : RuleDurations.format(p.renotifyInterval()),
          p.renotifyMax(),
          p.escalation().stream().map(EscalationStepDto::of).toList(),
          v.version(),
          millis(v.createdAt()),
          millis(v.updatedAt()),
          v.updatedByName());
    }
  }

  /** An inhibition rule. */
  @Schema(name = "AlertInhibition")
  record Inhibition(
      @JsonProperty("inhibition_id") String inhibitionId,
      @ArgosUntrusted String name,
      boolean enabled,
      List<Matcher> source,
      List<Matcher> target,
      List<String> equal,
      int version,
      @JsonProperty("created_at") @Nullable Instant createdAt,
      @JsonProperty("updated_at") @Nullable Instant updatedAt,
      @JsonProperty("updated_by_name") @ArgosUntrusted @Nullable String updatedByName) {

    static Inhibition of(RoutingService.InhibitionView v) {
      InhibitionRule r = v.rule();
      return new Inhibition(
          r.id().toString(),
          r.name(),
          r.enabled(),
          Matcher.of(r.source()),
          Matcher.of(r.target()),
          r.equal(),
          v.version(),
          millis(v.createdAt()),
          millis(v.updatedAt()),
          v.updatedByName());
    }
  }

  /** One change of the routing objects ({@code alert_policy_history}). */
  @Schema(name = "AlertRoutingChange")
  record Change(
      String id,
      @Schema(allowableValues = {"policy", "inhibition", "policy_order"})
          @JsonProperty("object_kind")
          String objectKind,
      @JsonProperty("object_id") @Nullable String objectId,
      @ArgosUntrusted @Nullable String name,
      @Nullable Integer version,
      @Schema(allowableValues = {"created", "updated", "deleted", "reordered"}) String action,
      @JsonProperty("changed_by_name") @ArgosUntrusted @Nullable String changedByName,
      @JsonProperty("changed_at") @Nullable Instant changedAt) {

    static Change of(HistoryRow h) {
      return new Change(
          h.id().toString(),
          h.objectKind(),
          h.objectId() == null ? null : h.objectId().toString(),
          h.name(),
          h.version(),
          h.action(),
          h.changedByName(),
          millis(h.changedAt()));
    }
  }

  /** A matched policy of a preview. */
  @Schema(name = "AlertRoutingMatchedPolicy")
  record MatchedPolicy(
      @JsonProperty("policy_id") String policyId,
      @ArgosUntrusted String name,
      int position,
      @JsonProperty("continue") boolean continueMatching) {}

  /** A channel of a preview. */
  @Schema(name = "AlertRoutingChannel")
  record PreviewChannel(
      @JsonProperty("channel_id") String channelId,
      @Schema(
              allowableValues = {"rule", "policy", "team"},
              description =
                  "rule: the rule's own channel; policy: a policy's channel (or a channel of a"
                      + " team a policy names, then team_id is set); team: a channel of a team"
                      + " that owns the application")
          String source,
      @JsonProperty("policy_id") @Nullable String policyId,
      @Schema(description = "The team the channel was added for (ADR-0010 C-284 (5))")
          @JsonProperty("team_id")
          @Nullable String teamId) {}

  /** A team of a preview (ADR-0010 C-284 (5)). */
  @Schema(name = "AlertRoutingTeam")
  record PreviewTeam(
      @JsonProperty("team_id") String teamId,
      @ArgosUntrusted String name,
      @Schema(
              allowableValues = {"policy", "owner"},
              description = "policy: named by a matched policy; owner: owns the application")
          String source,
      @JsonProperty("policy_id") @Nullable String policyId,
      @Schema(description = "The team's channels") List<String> channels,
      @JsonProperty("member_email") boolean memberEmail,
      @Schema(description = "Members (enabled users) of the team") int members) {}

  /** A user of a preview (ADR-0010 C-284 (5), (6)); never an address. */
  @Schema(name = "AlertRoutingUser")
  record PreviewUser(
      @Schema(description = "The user (users.id)") String id,
      @ArgosUntrusted @Nullable String name,
      @Schema(
              allowableValues = {"policy", "team", "subscription"},
              description =
                  "policy: a matched policy's user (team_id set when it is a member of a team"
                      + " the policy names); team: a member of a team that owns the application;"
                      + " subscription: the user's own subscription")
          String source,
      @JsonProperty("policy_id") @Nullable String policyId,
      @JsonProperty("team_id") @Nullable String teamId) {}

  /** An inhibition rule that has the previewed labels as a target. */
  @Schema(name = "AlertRoutingInhibitionRef")
  record InhibitionRef(
      @JsonProperty("inhibition_id") String inhibitionId, @ArgosUntrusted String name) {}

  /** The active alert that would hold the previewed notification now. */
  @Schema(name = "AlertRoutingInhibitedBy")
  record InhibitedBy(
      @JsonProperty("event_id") String eventId,
      @JsonProperty("rule_id") String ruleId,
      @JsonProperty("rule_name") @ArgosUntrusted @Nullable String ruleName,
      @JsonProperty("inhibition_id") String inhibitionId,
      @JsonProperty("inhibition_name") @ArgosUntrusted String inhibitionName) {

    static InhibitedBy of(AlertEngine.InhibitionView v) {
      return new InhibitedBy(
          v.eventId().toString(),
          v.ruleId().toString(),
          v.ruleName(),
          v.inhibitionId().toString(),
          v.inhibitionName());
    }
  }

  /** One severity of a preview. */
  @Schema(name = "AlertRoutingPreviewResult")
  record PreviewResult(
      @Schema(allowableValues = {"warn", "critical"}) @Nullable String severity,
      @ArgosUntrusted Map<String, String> labels,
      @JsonProperty("matched_policies") List<MatchedPolicy> matchedPolicies,
      List<PreviewChannel> channels,
      @JsonProperty("inhibition_rules") List<InhibitionRef> inhibitionRules,
      @JsonProperty("inhibited_by") @Nullable InhibitedBy inhibitedBy,
      @Schema(
              description =
                  "The teams that receive the notification (ADR-0010 C-284 (5)); owning teams"
                      + " only for a rule with an application")
          List<PreviewTeam> teams,
      @Schema(
              description =
                  "The users that get an e-mail, each once, at most 100 (C-284 (5), (6)); the send"
                      + " checks again that each is enabled, has an address and may see the"
                      + " application")
          List<PreviewUser> users,
      @JsonProperty("users_omitted") int usersOmitted) {

    static PreviewResult of(RoutingService.PreviewResult r) {
      return new PreviewResult(
          r.severity(),
          r.labels(),
          r.matched().stream()
              .map(
                  p ->
                      new MatchedPolicy(
                          p.id().toString(), p.name(), p.position(), p.continueMatching()))
              .toList(),
          r.recipients().stream().filter(t -> !t.user()).map(RoutingDtos::channel).toList(),
          r.inhibitionRules().stream()
              .map(i -> new InhibitionRef(i.id().toString(), i.name()))
              .toList(),
          r.inhibitedBy().map(InhibitedBy::of).orElse(null),
          r.teams().stream()
              .map(
                  t ->
                      new PreviewTeam(
                          t.team().id().toString(),
                          r.teamNames().getOrDefault(t.team().id(), t.team().name()),
                          t.policyId() == null ? "owner" : "policy",
                          t.policyId() == null ? null : t.policyId().toString(),
                          t.team().channels().stream().map(UUID::toString).toList(),
                          t.team().memberEmail(),
                          t.team().members().size()))
              .toList(),
          r.recipients().stream()
              .filter(RoutingConfig.Recipient::user)
              .map(
                  u ->
                      new PreviewUser(
                          u.id().toString(),
                          r.userNames().get(u.id()),
                          u.policyId() != null
                              ? "policy"
                              : u.teamId() != null ? "team" : "subscription",
                          u.policyId() == null ? null : u.policyId().toString(),
                          u.teamId() == null ? null : u.teamId().toString()))
              .toList(),
          r.usersOmitted());
    }
  }

  /** {@code POST /alerts/routing/preview}. */
  @Schema(name = "AlertRoutingPreview")
  record Preview(List<PreviewResult> results) {}

  /** A team a policy can name. */
  @Schema(name = "AlertRoutingRecipientTeam")
  record RecipientTeam(
      @JsonProperty("team_id") String teamId,
      @ArgosUntrusted String name,
      @Schema(description = "Enabled members") int members,
      @Schema(description = "The team's channels") List<String> channels,
      @JsonProperty("member_email") boolean memberEmail) {}

  /** A user a policy can name; never an address. */
  @Schema(name = "AlertRoutingRecipientUser")
  record RecipientUser(
      @Schema(description = "The user (users.id)") String id,
      @ArgosUntrusted String name,
      @Schema(description = "Whether the user has an e-mail address") @JsonProperty("has_email")
          boolean hasEmail) {}

  /** {@code GET /alerts/routing/recipients}. */
  @Schema(name = "AlertRoutingRecipients")
  record Recipients(List<RecipientTeam> teams, List<RecipientUser> users) {

    static Recipients of(RoutingService.Directory d) {
      return new Recipients(
          d.teams().stream()
              .map(
                  t ->
                      new RecipientTeam(
                          t.id().toString(),
                          t.name(),
                          t.members().size(),
                          t.channels().stream().map(UUID::toString).toList(),
                          t.memberEmail()))
              .toList(),
          d.users().stream()
              .map(u -> new RecipientUser(u.id().toString(), u.name(), u.hasEmail()))
              .toList());
    }
  }

  private static Instant millis(Instant i) {
    return i == null ? null : i.truncatedTo(ChronoUnit.MILLIS);
  }

  /** The channel of a routing target. */
  private static PreviewChannel channel(RoutingConfig.Recipient t) {
    String source = t.policyId() != null ? "policy" : t.teamId() != null ? "team" : "rule";
    return new PreviewChannel(
        t.id().toString(),
        source,
        t.policyId() == null ? null : t.policyId().toString(),
        t.teamId() == null ? null : t.teamId().toString());
  }
}
