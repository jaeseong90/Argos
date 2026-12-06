/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.alerts.audience;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.alert.audience.SubscriptionService;
import io.argos.server.alert.audience.TeamNotificationService;
import io.argos.server.api.alerts.routing.EscalationStepDto;
import io.argos.server.api.alerts.routing.EscalationStepRequest;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Bodies of {@code /admin/teams/{teamId}/notifications} and {@code /account/notifications} (14
 * §4.14, ADR-0010 C-284 (5), (6)). Request and response records are separate. No body ever holds an
 * e-mail address.
 */
final class AudienceDtos {

  private AudienceDtos() {}

  /** {@code PUT /admin/teams/{teamId}/notifications}: a field that is absent keeps its value. */
  @Schema(name = "TeamNotificationsRequest")
  record TeamNotificationsRequest(
      @Schema(description = "Alert channel ids, at most 10") @Nullable List<String> channels,
      @Schema(description = "Send each member an e-mail to its address (default false)")
          @JsonProperty("member_email")
          @Nullable Boolean memberEmail,
      @Schema(
              allowableValues = {"warn", "critical"},
              description = "The lowest severity the team receives (default warn)")
          @JsonProperty("min_severity")
          @Nullable String minSeverity,
      @Schema(description = "Also send the resolved notices (default true)")
          @JsonProperty("include_resolved")
          @Nullable Boolean includeResolved,
      @Schema(
              description =
                  "Escalation steps, at most 2 with rising after_minutes (ADR-0010 C-285 (3));"
                      + " absent keeps them, [] removes them")
          @Nullable List<EscalationStepRequest> escalation) {}

  /** A team's notification settings. */
  @Schema(name = "TeamNotifications")
  record TeamNotifications(
      @JsonProperty("team_id") String teamId,
      @JsonProperty("team_name") @ArgosUntrusted String teamName,
      List<String> channels,
      @JsonProperty("member_email") boolean memberEmail,
      @Schema(allowableValues = {"warn", "critical"}) @JsonProperty("min_severity")
          String minSeverity,
      @JsonProperty("include_resolved") boolean includeResolved,
      @JsonProperty("updated_at") @Nullable Instant updatedAt,
      @JsonProperty("updated_by_name") @ArgosUntrusted @Nullable String updatedByName,
      @Schema(description = "Enabled members of the team") int members,
      @Schema(description = "Members with an e-mail address (only those get member e-mail)")
          @JsonProperty("members_with_email")
          int membersWithEmail,
      @Schema(
              description =
                  "Whether the server has an SMTP server (argos.alert.smtp.host); without it no"
                      + " e-mail is sent")
          @JsonProperty("smtp_configured")
          boolean smtpConfigured,
      @Schema(description = "Escalation steps (ADR-0010 C-285 (3))")
          List<EscalationStepDto> escalation) {

    static TeamNotifications of(TeamNotificationService.View v) {
      return new TeamNotifications(
          v.teamId().toString(),
          v.teamName(),
          v.channels().stream().map(UUID::toString).toList(),
          v.memberEmail(),
          v.minSeverity(),
          v.includeResolved(),
          v.updatedAt() == null ? null : v.updatedAt().truncatedTo(ChronoUnit.MILLIS),
          v.updatedByName(),
          v.members(),
          v.membersWithEmail(),
          v.smtpConfigured(),
          v.escalation().stream().map(EscalationStepDto::of).toList());
    }
  }

  /** One requested subscription. */
  @Schema(name = "AlertSubscriptionRequest")
  record SubscriptionRequest(
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              allowableValues = {"app", "group", "my_teams"})
          String kind,
      @Schema(description = "The application of kind app (one the caller may see)")
          @JsonProperty("app_id")
          @Nullable Integer appId,
      @Schema(description = "The application group of kind group, 1 to 64 characters")
          @JsonProperty("app_group")
          @Nullable String appGroup,
      @Schema(
              allowableValues = {"warn", "critical"},
              description = "Default warn")
          @JsonProperty("min_severity")
          @Nullable String minSeverity,
      @Schema(description = "Default true") @JsonProperty("include_resolved")
          @Nullable Boolean includeResolved) {}

  /** {@code PUT /account/notifications}: the complete new list. */
  @Schema(name = "AlertSubscriptionsRequest")
  record SubscriptionsRequest(
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "At most 50, each target once")
          List<SubscriptionRequest> subscriptions) {}

  /** One subscription. */
  @Schema(name = "AlertSubscription")
  record Subscription(
      @Schema(allowableValues = {"app", "group", "my_teams"}) String kind,
      @JsonProperty("app_id") @Nullable Integer appId,
      @JsonProperty("app_group") @ArgosUntrusted @Nullable String appGroup,
      @Schema(allowableValues = {"warn", "critical"}) @JsonProperty("min_severity")
          String minSeverity,
      @JsonProperty("include_resolved") boolean includeResolved,
      @Schema(
              description =
                  "Whether the caller may see the application (a group: one of its applications)"
                      + " now; an inaccessible subscription sends nothing")
          boolean accessible) {

    static Subscription of(SubscriptionService.Entry e) {
      return new Subscription(
          e.kind(), e.appId(), e.appGroup(), e.minSeverity(), e.includeResolved(), e.accessible());
    }
  }

  /** "My notifications". */
  @Schema(name = "AlertSubscriptions")
  record Subscriptions(
      List<Subscription> subscriptions,
      @Schema(description = "Whether the server can send e-mail") @JsonProperty("smtp_configured")
          boolean smtpConfigured,
      @Schema(description = "Whether the caller has an e-mail address (PUT /account/email)")
          @JsonProperty("has_email")
          boolean hasEmail,
      @Schema(description = "The caller's teams (\"my teams' services\")") @JsonProperty("team_ids")
          List<String> teamIds) {

    static Subscriptions of(SubscriptionService.View v) {
      return new Subscriptions(
          v.subscriptions().stream().map(Subscription::of).toList(),
          v.smtpConfigured(),
          v.hasEmail(),
          v.teamIds().stream().map(UUID::toString).toList());
    }
  }
}
