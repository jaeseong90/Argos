/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.alerts.audience;

import io.argos.server.alert.audience.SubscriptionService;
import io.argos.server.api.Envelope;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosAudit;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.api.openapi.ArgosSource;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * "My notifications": {@code GET|PUT /api/v1/account/notifications} (ADR-0010 C-284 (6); 14 §4.14),
 * every signed-in user for itself.
 */
@RestController
@RequiresRole(Role.VIEWER)
public class AccountNotificationsController {

  private final SubscriptionService service;

  public AccountNotificationsController(SubscriptionService service) {
    this.service = service;
  }

  /** The caller's alert subscriptions. */
  @GetMapping("/api/v1/account/notifications")
  @Operation(
      operationId = "account_notifications_get",
      summary = "My notifications",
      description =
          "The alerts the caller receives by e-mail (ADR-0010 C-284 (6)): subscriptions to"
              + " applications, application groups and the services of the caller's teams, each"
              + " with a lowest severity and resolved notices. accessible is false for an entry"
              + " whose application the caller may no longer see (it sends nothing);"
              + " smtp_configured and has_email tell whether a mail can be sent at all.")
  @ArgosLimits(rowsMax = SubscriptionService.MAX_SUBSCRIPTIONS)
  @ArgosSource({"postgres:user_alert_subscriptions"})
  public Envelope<AudienceDtos.Subscriptions> get() {
    return Envelope.of(AudienceDtos.Subscriptions.of(service.get(principal())));
  }

  /** Replaces the caller's alert subscriptions. */
  @PutMapping("/api/v1/account/notifications")
  @ArgosAudit(AuditEvent.USER_SUBSCRIPTIONS_CHANGED)
  @Operation(
      operationId = "account_notifications_update",
      summary = "Change my notifications",
      description =
          "subscriptions is the complete new list (400 limit_exceeded above 50). 400"
              + " invalid_request with one detail per entry: kind required or invalid, app_id"
              + " required or not_found (also for an application the caller may not see),"
              + " app_group required, invalid or not_found (no application of the group is"
              + " visible), min_severity invalid, duplicate. Records USER_SUBSCRIPTIONS_CHANGED"
              + " with before and after when something changed.")
  public Envelope<AudienceDtos.Subscriptions> update(
      @RequestBody(required = false) AudienceDtos.SubscriptionsRequest body,
      HttpServletRequest request) {
    if (body == null || body.subscriptions() == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "The subscriptions are required")
          .detail("subscriptions", "required");
    }
    ArgosPrincipal principal = principal();
    List<SubscriptionService.Command> commands =
        body.subscriptions().stream()
            .map(
                s ->
                    s == null
                        ? null
                        : new SubscriptionService.Command(
                            s.kind(),
                            s.appId(),
                            s.appGroup(),
                            s.minSeverity(),
                            s.includeResolved()))
            .toList();
    return Envelope.of(
        AudienceDtos.Subscriptions.of(
            service.replace(principal, commands, Actor.user(principal, request))));
  }

  private static ArgosPrincipal principal() {
    return ArgosPrincipal.current().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
  }
}
