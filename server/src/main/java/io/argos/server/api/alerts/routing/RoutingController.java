/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.alerts.routing;

import io.argos.server.alert.routing.RoutingService;
import io.argos.server.api.Envelope;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosAudit;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.api.openapi.ArgosSource;
import io.argos.server.api.query.QueryLimits;
import io.argos.server.auth.AppAccessPolicy;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.ObjectAccessPolicy;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * Alert label routing and inhibition: {@code /api/v1/alerts/routing/*} (14 §4.13, ADR-0010 C-274).
 * Viewers read the notification policies, the inhibition rules, their change history and the
 * preview; operators create, change, delete and reorder (16 §7.10, as for rules and their channel
 * choice). No audit event: every change is recorded in {@code alert_policy_history} (C-274 (6)).
 * The two lists are global objects (not per application): every handler needs the {@code all}
 * application scope (ADR-0010 C-276; a {@code listed} user gets 403 {@code forbidden}, {@code
 * app_access: all_required}).
 */
@RestController
@RequestMapping("/api/v1/alerts/routing")
public class RoutingController {

  /** Bytes a body may have (14 §7.2). */
  static final int MAX_BODY_BYTES = QueryLimits.MAX_JSON_BODY_BYTES;

  private static final String NO_AUDIT =
      "Routing changes are recorded in alert_policy_history, not audited (ADR-0010 C-274 (6))";

  private final RoutingService routing;
  private final AppAccessPolicy access;

  public RoutingController(RoutingService routing, AppAccessPolicy access) {
    this.access = access;
    this.routing = routing;
  }

  // --- policies -------------------------------------------------------------------------------

  /** The notification policies in evaluation order. */
  @GetMapping("/policies")
  @RequiresRole(Role.VIEWER)
  @Operation(
      operationId = "alerts_routing_policies_list",
      summary = "Notification policies",
      description =
          "Every notification policy (at most 100) in evaluation order: the engine evaluates the"
              + " enabled ones from position 0 and stops at the first match unless it continues;"
              + " a notification goes to its rule's channels plus those of every matched policy"
              + " (each channel once), and to its teams (by their notification settings) and users"
              + " (by e-mail), ADR-0010 C-284 (5).")
  @ArgosLimits(rowsMax = RoutingService.MAX_POLICIES)
  @ArgosSource({"postgres:notification_policies"})
  public Envelope<List<RoutingDtos.Policy>> policies() {
    access.requireAll(principal());
    return Envelope.of(routing.policies().stream().map(RoutingDtos.Policy::of).toList());
  }

  /** Creates a policy at the end of the list. */
  @PostMapping("/policies")
  @ResponseStatus(HttpStatus.CREATED)
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(none = NO_AUDIT)
  @Operation(
      operationId = "alerts_routing_policies_create",
      summary = "Create a notification policy",
      description =
          "Appended after the last policy. 400 invalid_request with one detail per invalid field"
              + " (matchers at most 8, in values at most 20, channels at most 10, group_by at"
              + " most 10, teams at most 10, users at most 20, glob 1 to 64 characters with * and ?"
              + " only), channels/channel_not_found, teams/team_not_found, users/user_not_found"
              + " for an unknown channel, 400 limit_exceeded (policies/max_100) at 100 policies.")
  public Envelope<RoutingDtos.Policy> createPolicy(
      @io.swagger.v3.oas.annotations.parameters.RequestBody(
              required = true,
              content =
                  @Content(schema = @Schema(implementation = RoutingDtos.PolicyRequest.class)))
          @RequestBody(required = false)
          JsonNode body,
      HttpServletRequest request) {
    access.requireAll(principal());
    checkBody(body, request);
    return Envelope.of(RoutingDtos.Policy.of(routing.createPolicy(body, principal().userId())));
  }

  /** Replaces a policy. */
  @PutMapping("/policies/{policyId}")
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(none = NO_AUDIT)
  @Operation(
      operationId = "alerts_routing_policies_update",
      summary = "Replace a notification policy",
      description = "The whole policy; its position stays (see the order operation).")
  public Envelope<RoutingDtos.Policy> updatePolicy(
      @PathVariable("policyId") String policyId,
      @io.swagger.v3.oas.annotations.parameters.RequestBody(
              required = true,
              content =
                  @Content(schema = @Schema(implementation = RoutingDtos.PolicyRequest.class)))
          @RequestBody(required = false)
          JsonNode body,
      HttpServletRequest request) {
    access.requireAll(principal());
    UUID id = id(policyId, "policyId");
    checkBody(body, request);
    return Envelope.of(RoutingDtos.Policy.of(routing.updatePolicy(id, body, principal().userId())));
  }

  /** Deletes a policy. */
  @DeleteMapping("/policies/{policyId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(none = NO_AUDIT)
  @Operation(
      operationId = "alerts_routing_policies_delete",
      summary = "Delete a notification policy",
      description = "The policies after it move up one position.")
  public void deletePolicy(@PathVariable("policyId") String policyId) {
    access.requireAll(principal());
    routing.deletePolicy(id(policyId, "policyId"), principal().userId());
  }

  /** Sets the evaluation order. */
  @PutMapping("/policies/order")
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(none = NO_AUDIT)
  @Operation(
      operationId = "alerts_routing_policies_reorder",
      summary = "Reorder the notification policies",
      description =
          "policy_ids names every policy once, in the new order. 409 invalid_state"
              + " (policy_ids/not_current) when they are not exactly the stored policies.")
  @ArgosLimits(rowsMax = RoutingService.MAX_POLICIES)
  @ArgosSource({"postgres:notification_policies"})
  public Envelope<List<RoutingDtos.Policy>> reorder(
      @io.swagger.v3.oas.annotations.parameters.RequestBody(
              required = true,
              content = @Content(schema = @Schema(implementation = RoutingDtos.OrderRequest.class)))
          @RequestBody(required = false)
          JsonNode body,
      HttpServletRequest request) {
    access.requireAll(principal());
    checkBody(body, request);
    return Envelope.of(
        routing.reorder(body, principal().userId()).stream().map(RoutingDtos.Policy::of).toList());
  }

  // --- inhibition rules -----------------------------------------------------------------------

  /** The inhibition rules. */
  @GetMapping("/inhibitions")
  @RequiresRole(Role.VIEWER)
  @Operation(
      operationId = "alerts_routing_inhibitions_list",
      summary = "Inhibition rules",
      description =
          "Every inhibition rule (at most 50), oldest first. While an alert matching source is"
              + " FIRING or ACKED, the notifications of the alerts matching target with the same"
              + " value of every equal label are held; their states and history are kept.")
  @ArgosLimits(rowsMax = RoutingService.MAX_INHIBITIONS)
  @ArgosSource({"postgres:inhibition_rules"})
  public Envelope<List<RoutingDtos.Inhibition>> inhibitions() {
    access.requireAll(principal());
    return Envelope.of(routing.inhibitions().stream().map(RoutingDtos.Inhibition::of).toList());
  }

  /** Creates an inhibition rule. */
  @PostMapping("/inhibitions")
  @ResponseStatus(HttpStatus.CREATED)
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(none = NO_AUDIT)
  @Operation(
      operationId = "alerts_routing_inhibitions_create",
      summary = "Create an inhibition rule",
      description =
          "400 invalid_request with one detail per invalid field (source and target 1 to 8"
              + " conditions, equal at most 10 labels), 400 limit_exceeded (inhibitions/max_50) at"
              + " 50 rules.")
  public Envelope<RoutingDtos.Inhibition> createInhibition(
      @io.swagger.v3.oas.annotations.parameters.RequestBody(
              required = true,
              content =
                  @Content(schema = @Schema(implementation = RoutingDtos.InhibitionRequest.class)))
          @RequestBody(required = false)
          JsonNode body,
      HttpServletRequest request) {
    access.requireAll(principal());
    checkBody(body, request);
    return Envelope.of(
        RoutingDtos.Inhibition.of(routing.createInhibition(body, principal().userId())));
  }

  /** Replaces an inhibition rule. */
  @PutMapping("/inhibitions/{inhibitionId}")
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(none = NO_AUDIT)
  @Operation(
      operationId = "alerts_routing_inhibitions_update",
      summary = "Replace an inhibition rule")
  public Envelope<RoutingDtos.Inhibition> updateInhibition(
      @PathVariable("inhibitionId") String inhibitionId,
      @io.swagger.v3.oas.annotations.parameters.RequestBody(
              required = true,
              content =
                  @Content(schema = @Schema(implementation = RoutingDtos.InhibitionRequest.class)))
          @RequestBody(required = false)
          JsonNode body,
      HttpServletRequest request) {
    access.requireAll(principal());
    UUID id = id(inhibitionId, "inhibitionId");
    checkBody(body, request);
    return Envelope.of(
        RoutingDtos.Inhibition.of(routing.updateInhibition(id, body, principal().userId())));
  }

  /** Deletes an inhibition rule. */
  @DeleteMapping("/inhibitions/{inhibitionId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(none = NO_AUDIT)
  @Operation(
      operationId = "alerts_routing_inhibitions_delete",
      summary = "Delete an inhibition rule")
  public void deleteInhibition(@PathVariable("inhibitionId") String inhibitionId) {
    access.requireAll(principal());
    routing.deleteInhibition(id(inhibitionId, "inhibitionId"), principal().userId());
  }

  // --- history and preview --------------------------------------------------------------------

  /** The newest changes of the policies, the inhibition rules and the order. */
  @GetMapping("/history")
  @RequiresRole(Role.VIEWER)
  @Operation(
      operationId = "alerts_routing_history_list",
      summary = "Routing change history",
      description =
          "The newest changes (alert_policy_history), newest first: created, updated, deleted"
              + " and reordered, with the user's name.")
  @ArgosLimits(rowsMax = 200)
  @ArgosSource({"postgres:alert_policy_history"})
  public Envelope<List<RoutingDtos.Change>> history(
      @Parameter(description = "Rows, 1 to 200 (default 50)")
          @RequestParam(value = "limit", required = false)
          Integer limit) {
    access.requireAll(principal());
    int n = limit == null ? 50 : limit;
    if (n < 1 || n > 200) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED).detail("limit", "out_of_range");
    }
    return Envelope.of(routing.history(n).stream().map(RoutingDtos.Change::of).toList());
  }

  /** The teams and users a notification policy can name. */
  @GetMapping("/recipients")
  @RequiresRole(Role.VIEWER)
  @Operation(
      operationId = "alerts_routing_recipients_list",
      summary = "Policy recipients",
      description =
          "The teams (at most 200, with member count and notification settings) and the enabled"
              + " users (at most 2,000 by name, truncated beyond) that a notification policy can"
              + " name (ADR-0010 C-284 (5)). has_email tells whether a user can get an e-mail; no"
              + " address is returned.")
  @ArgosLimits(rowsMax = RoutingService.MAX_DIRECTORY_USERS)
  @ArgosSource({"postgres:teams", "postgres:team_notification_settings", "postgres:users"})
  public Envelope<RoutingDtos.Recipients> recipients() {
    access.requireAll(principal());
    RoutingService.Directory d = routing.directory();
    return Envelope.of(RoutingDtos.Recipients.of(d), d.truncated());
  }

  /** Where a rule's or a label set's notifications would go now. */
  @PostMapping("/preview")
  @RequiresRole(Role.VIEWER)
  @ArgosAudit(none = "A preview reads the routing and changes nothing")
  @Operation(
      operationId = "alerts_routing_preview",
      summary = "Preview the routing",
      description =
          "For a rule (need not be saved; validated as POST /alerts/rules) one result per"
              + " severity of its condition, for a label set one result: the labels evaluated"
              + " (instance, service and host depend on the unit and are absent unless given in"
              + " labels), the matched policies in order, the final channels with their source"
              + " (rule, policy or team), the teams and users that receive it (ADR-0010 C-284"
              + " (5), (6): policy targets, the teams owning the rule's application and the"
              + " personal subscriptions, each user once; the send checks access again), the"
              + " inhibition rules that have these labels as a target and the active alert that"
              + " would hold the notification now. Nothing is stored or sent.")
  @ArgosLimits(rowsMax = RoutingService.MAX_POLICIES)
  @ArgosSource({
    "postgres:notification_policies",
    "postgres:inhibition_rules",
    "postgres:team_notification_settings",
    "postgres:user_alert_subscriptions",
    "memory:alerts"
  })
  public Envelope<RoutingDtos.Preview> preview(
      @io.swagger.v3.oas.annotations.parameters.RequestBody(
              required = true,
              content =
                  @Content(schema = @Schema(implementation = RoutingDtos.PreviewRequest.class)))
          @RequestBody(required = false)
          JsonNode body,
      HttpServletRequest request) {
    access.requireAll(principal());
    checkBody(body, request);
    return Envelope.of(
        new RoutingDtos.Preview(
            routing.preview(body).stream().map(RoutingDtos.PreviewResult::of).toList()));
  }

  private static void checkBody(JsonNode body, HttpServletRequest request) {
    if (request.getContentLengthLong() > MAX_BODY_BYTES) {
      throw new ApiException(ErrorCode.PAYLOAD_TOO_LARGE, "The body exceeds 256 KB")
          .detail("body", "too_large");
    }
    if (body == null || !body.isObject()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "The body must be a JSON object")
          .detail("body", "required");
    }
  }

  private static UUID id(String text, String field) {
    return ObjectAccessPolicy.requireUuidV4(text, field);
  }

  private static ArgosPrincipal principal() {
    return ArgosPrincipal.current().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
  }
}
