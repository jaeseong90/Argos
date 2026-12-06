/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.alerts.routing;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.alert.routing.EscalationStep;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * One escalation step of a notification policy or a team's notification settings (ADR-0010 C-285
 * (3)): when an alert has been FIRING this long without an acknowledgement or a recovery, its
 * targets get an escalation notice. Used in requests and responses alike (no server-only field).
 *
 * @param afterMinutes minutes since the firing (or since the clock restarted), 5 to 1,440
 * @param includeWarn whether warn alerts escalate too (default false)
 * @param channels channel ids, at most 10
 * @param teams team ids, at most 10
 * @param users user ids, at most 20
 */
@Schema(name = "AlertEscalationStep")
public record EscalationStepDto(
    @Schema(
            requiredMode = RequiredMode.REQUIRED,
            minimum = "5",
            maximum = "1440",
            description = "Minutes since the firing (or since the clock restarted)")
        @JsonProperty("after_minutes")
        int afterMinutes,
    @Schema(description = "Warn alerts escalate too (default false: critical only)")
        @JsonProperty("include_warn")
        @Nullable Boolean includeWarn,
    @Schema(description = "Notification channel ids, at most 10") @Nullable List<String> channels,
    @Schema(description = "Team ids, at most 10 (each by its notification settings)")
        @Nullable List<String> teams,
    @Schema(description = "User ids, at most 20 (an e-mail each)") @Nullable List<String> users) {

  /** The DTO of a step. */
  public static EscalationStepDto of(EscalationStep s) {
    return new EscalationStepDto(
        s.afterMinutes(),
        s.includeWarn(),
        s.channels().stream().map(UUID::toString).toList(),
        s.teams().stream().map(UUID::toString).toList(),
        s.users().stream().map(UUID::toString).toList());
  }
}
