/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.capture;

import io.argos.server.alert.rule.RuleSpec;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * One request of the alert engine to capture evidence for an alert episode that just became
 * critical FIRING (ADR-0010 C-285 (6)).
 *
 * @param eventId the episode's FIRING event ({@code alert_events.id})
 * @param eventTs its time
 * @param ruleId the rule
 * @param appId the application
 * @param instanceId the unit's instance for an instance unit, null for an application, service or
 *     host unit (the server picks up to 3 UP instances with the most active transactions)
 * @param instanceName that instance's name, or null
 * @param mode what to capture (never {@link RuleSpec.Capture#NONE})
 * @param heldByMaintenance whether a maintenance window holds the alert's notifications (the
 *     capture is skipped with reason {@code maintenance})
 */
public record FireCapture(
    UUID eventId,
    Instant eventTs,
    UUID ruleId,
    Integer appId,
    Integer instanceId,
    String instanceName,
    RuleSpec.Capture mode,
    boolean heldByMaintenance) {

  /** Validates. */
  public FireCapture {
    Objects.requireNonNull(eventId, "eventId");
    Objects.requireNonNull(eventTs, "eventTs");
    Objects.requireNonNull(ruleId, "ruleId");
    Objects.requireNonNull(mode, "mode");
  }
}
