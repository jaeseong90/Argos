/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.incident;

import io.argos.server.alert.api.AlertTransition;
import io.argos.server.alert.api.AlertTransitionListener;
import org.springframework.stereotype.Component;

/**
 * The alert engine's hook of incidents (ADR-0010 C-285 (8)): every stored alert transition goes to
 * {@link IncidentService#onAlertTransition}, which attaches new FIRING alerts to the open incidents
 * of their application and declares an incident for a critical firing of a rule with {@code
 * declare_incident = on_critical} when its application has none open. Called off the evaluation
 * thread; never throws.
 */
@Component
public class IncidentAlertListener implements AlertTransitionListener {

  private final IncidentService incidents;

  public IncidentAlertListener(IncidentService incidents) {
    this.incidents = incidents;
  }

  @Override
  public void onTransition(AlertTransition t) {
    if (t == null) {
      return;
    }
    incidents.onAlertTransition(
        t.eventId(),
        t.ts(),
        t.ruleId(),
        t.ruleName(),
        t.appId(),
        t.fromState(),
        t.toState(),
        t.severity(),
        t.declareIncident());
  }
}
