/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.alerts;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.alert.health.AlertHealthService;
import io.argos.server.api.Envelope;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.api.openapi.ArgosSource;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The alert setup health check (ADR-0010 C-285 (5)): {@code GET /api/v1/alerts/health}. Findings
 * about global objects (channels, policies, teams, the SMTP server) only for users of the {@code
 * all} application scope; the others only for applications the user may see.
 */
@RestController
public class AlertHealthController {

  private final AlertHealthService health;
  private final AlertAccess access;

  public AlertHealthController(AlertHealthService health, AlertAccess access) {
    this.health = health;
    this.access = access;
  }

  /**
   * One finding.
   *
   * @param kind what is wrong
   * @param severity critical, warn or info
   * @param targetType what it is about
   * @param targetId the target's id, or null
   * @param targetName its name, or null
   * @param appId its application, or null
   * @param link the UI path that fixes it
   */
  @Schema(name = "AlertHealthFinding")
  record Finding(
      @Schema(
              allowableValues = {
                "rule_no_recipients",
                "rule_no_data",
                "alert_unacked",
                "channel_failing",
                "channel_never_succeeded",
                "channel_unused",
                "team_no_recipients",
                "team_members_without_email",
                "smtp_missing",
                "maintenance_long",
                "app_no_rules",
                "escalation_step_empty"
              })
          String kind,
      @Schema(allowableValues = {"critical", "warn", "info"}) String severity,
      @Schema(
              allowableValues = {
                "rule",
                "alert",
                "channel",
                "team",
                "policy",
                "maintenance",
                "app",
                "server"
              })
          @JsonProperty("target_type")
          String targetType,
      @JsonProperty("target_id") @Nullable String targetId,
      @JsonProperty("target_name") @ArgosUntrusted @Nullable String targetName,
      @JsonProperty("app_id") @Nullable Integer appId,
      @Schema(description = "The UI path of the screen that fixes it") String link) {}

  /**
   * The answer.
   *
   * @param findings most severe first
   * @param critical critical findings
   * @param warn warn findings
   * @param info info findings
   */
  @Schema(name = "AlertHealth")
  record Report(List<Finding> findings, int critical, int warn, int info) {}

  /** The findings the user may see. */
  @GetMapping("/api/v1/alerts/health")
  @RequiresRole(Role.VIEWER)
  @Operation(
      operationId = "alerts_health_get",
      summary = "Alert setup health",
      description =
          "ADR-0010 C-285 (5): the settings that would keep an alert from reaching anyone during"
              + " an outage: enabled rules without a recipient, rules without data (an hour after"
              + " their creation, or NO_DATA for more than 24 hours), alerts FIRING for more than"
              + " 24 hours without an acknowledgement, failing, never successful or unused"
              + " channels, teams that reach nobody, members without an e-mail address, e-mail"
              + " targets without an SMTP server, maintenance windows running more than 7 days,"
              + " applications without an enabled rule and empty escalation steps. Each finding"
              + " has the UI path that fixes it. Global objects only for the 'all' scope; at most"
              + " 500 findings.")
  @ArgosLimits(rowsMax = AlertHealthService.MAX_FINDINGS)
  @ArgosSource({
    "postgres:alert_rules",
    "postgres:notification_channels",
    "postgres:notification_policies",
    "postgres:teams",
    "postgres:maintenance_windows"
  })
  public Envelope<Report> get() {
    boolean all = access.seesAll();
    List<Finding> out =
        health.check().stream()
            .filter(f -> all || (!f.global() && f.appId() != null && access.visible(f.appId())))
            .map(
                f ->
                    new Finding(
                        f.kind(),
                        f.severity(),
                        f.targetType(),
                        f.targetId(),
                        f.targetName(),
                        f.appId(),
                        f.link()))
            .toList();
    int critical = 0;
    int warn = 0;
    int info = 0;
    for (Finding f : out) {
      switch (f.severity()) {
        case "critical" -> critical++;
        case "warn" -> warn++;
        default -> info++;
      }
    }
    return Envelope.of(new Report(out, critical, warn, info));
  }
}
