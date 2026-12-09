/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.engine;

import io.argos.server.alert.metric.AlertMetric;
import java.time.Instant;
import java.util.Locale;
import java.util.UUID;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The event object of one {@code alert} push (docs/14 §5.3, the §4.13 event schema): what the alert
 * engine hands to {@link io.argos.server.realtime.RealtimeBus#publishAlert} for every stored
 * transition. Every push carries the transition's {@code reason}, the same value as its {@code
 * alert_events.reason} row (ADR-0010 C-228 (2)); null only if a transition had none.
 *
 * @param eventId the transition's {@code alert_events.id}
 * @param tsMs server time of the transition
 * @param appId the application, null for a server self alert
 * @param appName the application name, null when unknown
 * @param env the environment, null for a server self alert
 * @param targetType the evaluation unit's target type ({@code instance}, {@code service}, ...)
 * @param targetId the target id (unsigned for a service), null for an application unit
 * @param targetName the target's name, null when unknown
 * @param ruleId the rule
 * @param ruleName the rule's name
 * @param ruleMetric the rule's metric (F-S31 wire name); the push names it and its unit like the
 *     REST {@code AlertRuleRef} (ADR-0010 C-230 (5), C-227 (4))
 * @param severity {@code warn} or {@code critical}, null when the transition has none
 * @param state the state after the transition
 * @param value the evaluated value, null without one (no data, target gone)
 * @param threshold the threshold of the severity, null without one
 * @param durationS seconds the alert fired, 0 when not applicable
 * @param reason the closed-list reason ({@code condition}, {@code cleared}, ...), as stored
 * @param deeplink the screen link of the alert
 * @param fromState the state before the transition (as {@code alert_events.from_state}), null when
 *     unknown
 * @param heldByMaintenance the maintenance window that holds the transition's notification (as
 *     {@code alert_events.maintenance_id}, ADR-0010 C-285 (2)), or null
 * @param inhibitedBy the firing that inhibits the transition's notification (as {@code
 *     alert_events.inhibited_by}, ADR-0010 C-274), or null. The browser neither sounds nor notifies
 *     a held transition (ADR-0011 C-313, 12 §5.14.3).
 */
public record AlertPushEvent(
    UUID eventId,
    long tsMs,
    Integer appId,
    String appName,
    String env,
    String targetType,
    Long targetId,
    String targetName,
    UUID ruleId,
    String ruleName,
    String ruleMetric,
    String severity,
    String state,
    Double value,
    Double threshold,
    int durationS,
    String reason,
    String deeplink,
    String fromState,
    HeldByMaintenance heldByMaintenance,
    InhibitedBy inhibitedBy) {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  /**
   * The maintenance window of a held notification.
   *
   * @param id the window
   * @param name its name while it is active, else null
   */
  public record HeldByMaintenance(UUID id, String name) {}

  /**
   * The firing that inhibits a notification.
   *
   * @param eventId the inhibiting alert's FIRING event
   * @param ruleId its rule, null when no longer known
   * @param ruleName the rule's name, null when no longer known
   */
  public record InhibitedBy(UUID eventId, UUID ruleId, String ruleName) {}

  /** A push without the previous state and without a hold. */
  public AlertPushEvent(
      UUID eventId,
      long tsMs,
      Integer appId,
      String appName,
      String env,
      String targetType,
      Long targetId,
      String targetName,
      UUID ruleId,
      String ruleName,
      String ruleMetric,
      String severity,
      String state,
      Double value,
      Double threshold,
      int durationS,
      String reason,
      String deeplink) {
    this(
        eventId,
        tsMs,
        appId,
        appName,
        env,
        targetType,
        targetId,
        targetName,
        ruleId,
        ruleName,
        ruleMetric,
        severity,
        state,
        value,
        threshold,
        durationS,
        reason,
        deeplink,
        null,
        null,
        null);
  }

  /** The event as the JSON object of the push ({@code {"event": <this>}} is added by the bus). */
  public String toJson() {
    ObjectNode e = JSON.createObjectNode();
    e.put("event_id", eventId.toString());
    e.put("ts", Instant.ofEpochMilli(tsMs).toString());
    if (appId == null) {
      e.putNull("app");
    } else {
      ObjectNode a = e.putObject("app");
      a.put("id", appId.intValue());
      a.put("name", appName);
    }
    e.put("env", env);
    ObjectNode t = e.putObject("target");
    t.put("type", targetType);
    t.put("id", targetId == null ? null : Long.toUnsignedString(targetId));
    t.put("name", targetName);
    ObjectNode rule = e.putObject("rule");
    rule.put("id", ruleId.toString());
    rule.put("name", ruleName);
    rule.put("metric", ruleMetric);
    rule.put("unit", unit(ruleMetric));
    e.put("severity", severity);
    e.put("from_state", fromState);
    e.put("state", state);
    if (value == null) {
      e.putNull("value");
    } else {
      e.put("value", value.doubleValue());
    }
    if (threshold == null) {
      e.putNull("threshold");
    } else {
      e.put("threshold", threshold.doubleValue());
    }
    e.put("duration_s", durationS);
    e.put("reason", reason);
    if (heldByMaintenance == null) {
      e.putNull("held_by_maintenance");
    } else {
      ObjectNode h = e.putObject("held_by_maintenance");
      h.put("id", heldByMaintenance.id().toString());
      h.put("name", heldByMaintenance.name());
    }
    if (inhibitedBy == null) {
      e.putNull("inhibited_by");
    } else {
      ObjectNode i = e.putObject("inhibited_by");
      i.put("event_id", inhibitedBy.eventId().toString());
      i.put("rule_id", inhibitedBy.ruleId() == null ? null : inhibitedBy.ruleId().toString());
      i.put("rule_name", inhibitedBy.ruleName());
    }
    e.put("deeplink", deeplink);
    return JSON.writeValueAsString(e);
  }

  /**
   * The unit of a rule's value and threshold, as the REST {@code AlertRuleRef} names it ({@code
   * AlertViews.unit}): the lower-case {@link AlertMetric.Unit}; null for an unknown metric.
   */
  static String unit(String metric) {
    AlertMetric m = AlertMetric.of(metric);
    return m == null ? null : m.unit().name().toLowerCase(Locale.ROOT);
  }
}
