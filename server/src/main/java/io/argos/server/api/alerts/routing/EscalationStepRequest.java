/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.alerts.routing;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * One escalation step as a request takes it (ADR-0010 C-285 (3)); the response is {@link
 * EscalationStepDto}.
 *
 * @param afterMinutes minutes since the firing (or since the clock restarted), 5 to 1,440, rising
 *     from step to step
 * @param includeWarn whether warn alerts escalate too (default false)
 * @param channels channel ids, at most 10
 * @param teams team ids, at most 10
 * @param users user ids, at most 20
 */
@Schema(name = "AlertEscalationStepRequest")
public record EscalationStepRequest(
    @Schema(requiredMode = RequiredMode.REQUIRED, minimum = "5", maximum = "1440")
        @JsonProperty("after_minutes")
        int afterMinutes,
    @JsonProperty("include_warn") @Nullable Boolean includeWarn,
    @Nullable List<String> channels,
    @Nullable List<String> teams,
    @Nullable List<String> users) {}
