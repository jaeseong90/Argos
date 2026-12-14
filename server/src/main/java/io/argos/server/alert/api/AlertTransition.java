/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.api;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * One stored state transition of an alert (ADR-0010 C-285), handed to every {@link
 * AlertTransitionListener} after the {@code alert_events} row is written.
 *
 * <p>Since ADR-0011 C-337 a transition also carries who the engine notified of a FIRING and what
 * the unit is about, so an alert without an application can become an incident with the right
 * audience: the channels and teams of that notification, the group-by values of a {@code
 * metric_query} unit and the entities they name.
 *
 * @param eventId {@code alert_events.id} of the transition row
 * @param ts {@code alert_events.ts} of the transition row
 * @param ruleId the rule's id
 * @param ruleName the rule's name (operator text)
 * @param appId the application id, {@code null} for server and {@code metric_query} rules
 * @param env the environment of the alert unit, {@code null} when the rule has none
 * @param targetKind {@code app}, {@code instance}, {@code service}, {@code server} or {@code
 *     metric}
 * @param targetId the target id ({@code instance_id} or service id), {@code null} for app and
 *     server
 * @param targetName the target's display name, {@code null} when not known
 * @param fromState the previous state ({@code OK}, {@code PENDING}, {@code FIRING}, {@code ACKED},
 *     {@code RESOLVED}, {@code NO_DATA})
 * @param toState the new state
 * @param severity {@code warn} or {@code critical}
 * @param declareIncident whether the rule's option {@code declare_incident} is {@code on_critical}
 * @param selfRule whether the rule watches Argos itself ({@code argos_*} metrics, agent token
 *     expiry): such alerts never become incidents (C-337)
 * @param channelIds the channels the engine sent this FIRING to (rule channels, matched routing
 *     policies, the teams' channels), in routing order; empty for other transitions and for a held
 *     (inhibited or maintenance) firing
 * @param teamIds the teams the FIRING went to (matched policies' teams and the owning teams of the
 *     application or of the unit's entities that receive it); empty like {@code channelIds}
 * @param group the group-by values of a {@code metric_query} unit in the rule's order; empty for
 *     every other unit
 * @param entityIds the entities the group names (the most specific ones: a broker rather than its
 *     cluster), at most 10; empty when none is known
 * @param heldBy the firing ({@code alert_events.id}) whose inhibition held this one, or null
 * @param maintenanceId the maintenance window that held this one, or null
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
    boolean declareIncident,
    boolean selfRule,
    List<UUID> channelIds,
    List<UUID> teamIds,
    Map<String, String> group,
    List<Long> entityIds,
    UUID heldBy,
    UUID maintenanceId) {

  /** The most entities one transition names. */
  public static final int MAX_ENTITIES = 10;

  /** Copies the lists and the group (null: empty). */
  public AlertTransition {
    channelIds = channelIds == null ? List.of() : List.copyOf(channelIds);
    teamIds = teamIds == null ? List.of() : List.copyOf(teamIds);
    group =
        group == null
            ? Map.of()
            : java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(group));
    entityIds =
        entityIds == null
            ? List.of()
            : List.copyOf(entityIds.subList(0, Math.min(entityIds.size(), MAX_ENTITIES)));
  }

  /** A transition without audience, group or entities (the form before C-337). */
  public AlertTransition(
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
      boolean declareIncident) {
    this(
        eventId,
        ts,
        ruleId,
        ruleName,
        appId,
        env,
        targetKind,
        targetId,
        targetName,
        fromState,
        toState,
        severity,
        declareIncident,
        false,
        List.of(),
        List.of(),
        Map.of(),
        List.of(),
        null,
        null);
  }

  /** Whether the notification of this transition was held (inhibition or maintenance). */
  public boolean held() {
    return heldBy != null || maintenanceId != null;
  }
}
