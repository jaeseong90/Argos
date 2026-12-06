/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.api;

import java.time.Instant;
import java.util.UUID;

/**
 * One stored state transition of an alert (ADR-0010 C-285), handed to every {@link
 * AlertTransitionListener} after the {@code alert_events} row is written.
 *
 * @param eventId {@code alert_events.id} of the transition row
 * @param ts {@code alert_events.ts} of the transition row
 * @param ruleId the rule's id
 * @param ruleName the rule's name (operator text)
 * @param appId the application id, {@code null} for server self rules
 * @param env the environment of the alert unit, {@code null} when the rule has none
 * @param targetKind {@code app}, {@code instance}, {@code service} or {@code server}
 * @param targetId the target id ({@code instance_id} or service id), {@code null} for app and
 *     server
 * @param targetName the target's display name, {@code null} when not known
 * @param fromState the previous state ({@code OK}, {@code PENDING}, {@code FIRING}, {@code ACKED},
 *     {@code RESOLVED}, {@code NO_DATA})
 * @param toState the new state
 * @param severity {@code warn} or {@code critical}
 * @param declareIncident whether the rule's option {@code declare_incident} is {@code on_critical}
 */
public record AlertTransition(
    UUID eventId,
    Instant ts,
    UUID ruleId,
    String ruleName,
    Integer appId,
    String env,
    String targetKind,
    Long targetId,
    String targetName,
    String fromState,
    String toState,
    String severity,
    boolean declareIncident) {}
