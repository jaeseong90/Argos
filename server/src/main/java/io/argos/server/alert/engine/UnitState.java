/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.engine;

import io.argos.server.alert.api.AlertNotification.Severity;
import io.argos.server.alert.rule.RuleSpec.TargetType;
import java.util.Objects;
import java.util.UUID;

/**
 * The mutable state of one rule and evaluation unit (12 §5.4 {@code AlertState}), owned by the
 * alert engine's thread. Times are epoch milliseconds, -1 when unset.
 */
public final class UnitState {

  final UUID ruleId;
  final String unitKey;
  Integer appId;
  String env;
  TargetType targetType;
  Long targetId;
  String targetName;

  AlertState state = AlertState.OK;
  Severity severity;
  long stateSinceMs;
  long pendingSinceMs = -1;
  long firingSinceMs = -1;
  long recoverSinceMs = -1;
  long lastNotifiedMs = -1;
  Severity deescalateTo;
  AlertState beforeNoData;
  Severity severityBeforeNoData;
  UUID eventId;
  long eventTsMs = -1;
  Double value;
  Double threshold;
  UUID ackedBy;
  String ackedByName;
  long ackedAtMs = -1;
  String ackNote;

  /**
   * The source firing ({@code alert_events.id}) that holds this unit's notifications now (ADR-0010
   * C-274 (3)), or null.
   */
  UUID inhibitedBy;

  /**
   * False while the current firing's notification has not been sent because an inhibition held it:
   * its RESOLVED is then held too, and the release after the source resolves sends it once.
   */
  boolean firingNotified = true;

  /**
   * The maintenance window that covers the current firing (ADR-0010 C-285 (2)), or null: when it no
   * longer covers a still FIRING unit, the unit gets one "still firing after maintenance" notice.
   */
  UUID maintenanceId;

  /** When the current acknowledgement expires (C-285 (4)), -1: never. */
  long ackExpiresMs = -1;

  /** Where the escalation clock of the current firing started (C-285 (3)), -1: not firing. */
  long escalationBaseMs = -1;

  /**
   * The escalation steps sent for the current firing ({@code p:<policy>:<n>}, {@code
   * t:<team>:<n>}).
   */
  final java.util.Set<String> escalationSent = new java.util.LinkedHashSet<>();

  /** Renotifications sent for the current firing (the "repeat #n"). */
  int renotifyCount;

  /** Whether the current firing already started its evidence capture (C-285 (6)). */
  boolean captured;

  /**
   * The group-by values of a {@code metric_query} unit (ADR-0011 C-295 (3)), in the rule's group-by
   * order; empty for every other unit.
   */
  java.util.Map<String, String> group = java.util.Map.of();

  /**
   * When the group was last in a result of its {@code metric_query} rule (ADR-0011 C-295 (3)), -1
   * for other units; a group missing for 24 hours while others report is dropped.
   */
  long groupSeenMs = -1;

  /**
   * A unit in state OK.
   *
   * @param ruleId the rule
   * @param unitKey the unit ({@code app}, {@code instance:<id>}, ...)
   */
  public UnitState(UUID ruleId, String unitKey) {
    this.ruleId = Objects.requireNonNull(ruleId, "ruleId");
    this.unitKey = Objects.requireNonNull(unitKey, "unitKey");
  }

  /** The rule. */
  public UUID ruleId() {
    return ruleId;
  }

  /** The unit key. */
  public String unitKey() {
    return unitKey;
  }

  /** The state. */
  public AlertState state() {
    return state;
  }

  /** The severity, null while OK. */
  public Severity severity() {
    return severity;
  }

  /** The event of the current firing, or null. */
  public UUID eventId() {
    return eventId;
  }

  /** The last value. */
  public Double value() {
    return value;
  }

  /** The threshold of the severity. */
  public Double threshold() {
    return threshold;
  }

  /** The FIRING transition time, -1 when not firing. */
  public long firingSinceMs() {
    return firingSinceMs;
  }

  /** The time the condition was first true, -1 when OK. */
  public long pendingSinceMs() {
    return pendingSinceMs;
  }

  /** The time of the last notification, -1 when none. */
  public long lastNotifiedMs() {
    return lastNotifiedMs;
  }

  /** The severity the next renotify applies, or null. */
  public Severity deescalateTo() {
    return deescalateTo;
  }

  /** The source firing that holds this unit's notifications, or null (C-274 (3)). */
  public UUID inhibitedBy() {
    return inhibitedBy;
  }

  /** Whether the current firing's notification has been sent (not held). */
  public boolean firingNotified() {
    return firingNotified;
  }

  /** The maintenance window that covers the current firing, or null (C-285 (2)). */
  public UUID maintenanceId() {
    return maintenanceId;
  }

  /** When the acknowledgement expires, -1: never (C-285 (4)). */
  public long ackExpiresMs() {
    return ackExpiresMs;
  }

  /** Where the escalation clock started, -1: not firing (C-285 (3)). */
  public long escalationBaseMs() {
    return escalationBaseMs;
  }

  /** The escalation steps sent for the current firing (C-285 (3)). */
  public java.util.Set<String> escalationSent() {
    return java.util.Set.copyOf(escalationSent);
  }

  /** Renotifications sent for the current firing. */
  public int renotifyCount() {
    return renotifyCount;
  }

  /** Whether the current firing started its evidence capture. */
  public boolean captured() {
    return captured;
  }

  /** The group-by values of a {@code metric_query} unit, empty otherwise (ADR-0011 C-295 (3)). */
  public java.util.Map<String, String> group() {
    return group;
  }

  /** The instance id of an {@code instance:<id>} unit, or null. */
  public Integer instanceId() {
    return unitKey.startsWith("instance:") ? Integer.valueOf(unitKey.substring(9)) : null;
  }
}
