/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.stats;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.Envelope;
import io.argos.server.api.apps.AppScope;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosAudit;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import org.jspecify.annotations.Nullable;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Error issue status (15 §9.7, 14 §4.8, ADR-0010 C-266): operators and administrators mark an error
 * group open, resolved (optionally in a version) or ignored; viewers read the status in the error
 * group list and detail only (16 §7.10). The write takes the session cookie and the CSRF header
 * like every other write (14 §2.2).
 *
 * <p>A status changes how the error list is filtered and labelled and changes neither collection,
 * alerting nor access, so it writes no audit event ({@code x-argos-audit: none}; the 16 §11.1
 * catalogue is closed, C-238 (5)). Who changed what and when is kept in {@code error_issue_history}
 * and shown in the group detail.
 */
@RestController
@RequiresRole(Role.OPERATOR)
public class ErrorIssuesController {

  private static final String NO_AUDIT =
      "An issue status labels and filters error groups and changes neither collection, alerting nor"
          + " access (16 §11.1 closed catalogue, ADR-0010 C-266); the changes are kept in"
          + " error_issue_history";

  private final ErrorIssueService issues;
  private final AppScope scope;

  public ErrorIssuesController(ErrorIssueService issues, AppScope scope) {
    this.issues = issues;
    this.scope = scope;
  }

  /**
   * {@code PUT /apps/{appId}/errors/groups/{groupId}/status}.
   *
   * @param status {@code open}, {@code resolved} or {@code ignored}
   * @param resolvedInVersion with {@code resolved} only: the version that carries the fix (1 to 128
   *     characters)
   * @param note at most 500 characters, line breaks allowed
   */
  @Schema(name = "ErrorIssueStatusRequest")
  public record StatusRequest(
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              allowableValues = {"open", "resolved", "ignored"})
          @Nullable String status,
      @Schema(
              description =
                  "With resolved only: the application version that carries the fix (1 to 128"
                      + " characters). Then only occurrences in this version or a later one count"
                      + " as a regression.")
          @JsonProperty("resolved_in_version")
          @Nullable String resolvedInVersion,
      @Schema(description = "At most 500 characters, line breaks allowed") @Nullable String note) {}

  /** Sets the status of an error group. */
  @PutMapping("/api/v1/apps/{appId}/errors/groups/{groupId}/status")
  @ArgosAudit(none = NO_AUDIT)
  @Operation(
      operationId = "error_groups_status_put",
      summary = "Set an error group's issue status",
      description =
          "Operators and administrators. status open, resolved or ignored; resolved_in_version"
              + " (resolved only, 1 to 128 characters) limits the regression to occurrences in that"
              + " version or a later one; note at most 500 characters. Every change is kept in the"
              + " group's history (latest 100). A resolved group that occurs again after the change"
              + " reads as regressed and open in the list and detail until a new status is set."
              + " 400 invalid_request with a detail per field (status required or invalid,"
              + " resolved_in_version not_allowed, too_long, control_character; note too_long,"
              + " control_character); 404 for an application or a group it never had.")
  public Envelope<StatsViews.ErrorIssueStatus> setStatus(
      @PathVariable("appId") int appId,
      @Parameter(description = "Group key (unsigned decimal)") @PathVariable("groupId")
          String groupId,
      @RequestBody(required = false) @Nullable StatusRequest body) {
    if (body == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("status", "required");
    }
    long id = StatsSupport.key(groupId);
    int app = scope.app(appId).id();
    ArgosPrincipal p =
        ArgosPrincipal.current().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
    return Envelope.of(
        issues.set(app, id, body.status(), body.resolvedInVersion(), body.note(), p.userId()));
  }
}
