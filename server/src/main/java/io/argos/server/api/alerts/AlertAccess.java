/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.alerts;

import io.argos.server.alert.AlertStatusService;
import io.argos.server.alert.engine.ActiveAlert;
import io.argos.server.alert.maintenance.MaintenanceWindow;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.auth.AppAccessPolicy;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.VisibleApps;
import io.argos.server.auth.teams.TeamDirectory;
import io.argos.server.storage.postgres.alert.rule.AlertEventRepository;
import io.argos.server.storage.postgres.alert.rule.AlertRuleRepository;
import io.argos.server.storage.postgres.alert.rule.AlertRuleRepository.AlertRuleRow;
import io.argos.server.storage.postgres.alert.rule.MuteRepository.MuteRow;
import io.argos.server.storage.postgres.catalog.CatalogRepository;
import io.argos.server.storage.postgres.incident.IncidentRepository;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

/**
 * The application scope of the alert objects (ADR-0010 C-276, 16 §7.11): a rule, an alert event and
 * a mute belong to the application of their target. A rule of no application (a server self rule)
 * and a mute of no application need the {@code all} scope; for a {@code listed} user they are
 * absent from the lists and 404 by id, and creating one is 403 ({@code app_access: all_required}).
 * An object of an application the user may not see is 404 (as if it did not exist).
 *
 * <p>One exception (ADR-0011 C-339 (8)): an alert event of no application that is linked to an
 * incident of no application assigned to one of the user's teams (the incidents the user sees by
 * team visibility, C-337) is visible to that user, who may open it and, as an operator, acknowledge
 * it.
 */
@Component
public class AlertAccess {

  private final AppAccessPolicy policy;
  private final AlertRuleRepository rules;
  private final CatalogRepository catalog;
  private final AlertStatusService status;
  private final AlertEventRepository events;
  private final IncidentRepository incidents;
  private final TeamDirectory teams;

  public AlertAccess(
      AppAccessPolicy policy,
      AlertRuleRepository rules,
      CatalogRepository catalog,
      AlertStatusService status,
      AlertEventRepository events,
      IncidentRepository incidents,
      TeamDirectory teams) {
    this.policy = policy;
    this.rules = rules;
    this.catalog = catalog;
    this.status = status;
    this.events = events;
    this.incidents = incidents;
    this.teams = teams;
  }

  /** Whether the user may see the alert event {@code eventId} (false when it does not exist). */
  boolean visibleEvent(UUID eventId) {
    if (seesAll()) {
      return events.find(eventId).isPresent();
    }
    return events
        .find(eventId)
        .map(
            e ->
                visible(e.appId())
                    || (e.appId() == null
                        && incidentTeamEvents(List.of(eventId), null).contains(eventId)))
        .orElse(false);
  }

  /**
   * The alert events of no application among {@code eventIds} that the user sees through an
   * incident of one of their teams (ADR-0011 C-339 (8)); a {@code team} filter (a team id or {@code
   * mine}, {@link TeamDirectory#parse}) keeps the incidents of that team. Only the teams the user
   * belongs to count, except that a user with the {@code all} scope may name any team.
   */
  public Set<UUID> incidentTeamEvents(Collection<UUID> eventIds, @Nullable String team) {
    if (eventIds.isEmpty()) {
      return Set.of();
    }
    return incidents.teamVisibleAlertEvents(eventIds, incidentTeams(team));
  }

  /**
   * The teams whose incidents of no application show their alert events to the user (ADR-0011 C-339
   * (8)): the user's teams, narrowed by a {@code team} filter (a team id or {@code mine}).
   */
  public List<UUID> incidentTeams(@Nullable String team) {
    ArgosPrincipal p = principal();
    List<UUID> mine = teams.teamsOf(p.userId());
    UUID filter = TeamDirectory.parse(team);
    if (filter == null) {
      return mine;
    }
    return policy.seesAll(p) || mine.contains(filter) ? List.of(filter) : List.of();
  }

  /**
   * Whether the user sees a maintenance window (ADR-0010 C-285 (2)): every window with the {@code
   * all} scope; otherwise a window that is not {@code all_apps}, whose applications in scope now
   * ({@code resolved}) are all visible, and whose instances and rules are visible.
   */
  public boolean visibleWindow(MaintenanceWindow w, Set<Integer> resolved) {
    if (seesAll()) {
      return true;
    }
    if (w.scope().allApps()) {
      return false;
    }
    for (Integer app : resolved) {
      if (!visible(app)) {
        return false;
      }
    }
    for (Integer inst : w.scope().instanceIds()) {
      Integer owner = catalog.instance(inst).map(i -> i.appId()).orElse(null);
      if (owner != null && !visible(owner)) {
        return false;
      }
    }
    for (UUID rule : w.scope().ruleIds()) {
      Integer owner = rules.findAny(rule).map(AlertRuleRow::appId).orElse(null);
      if (!visible(owner)) {
        return false;
      }
    }
    return true;
  }

  /**
   * The scope of a new or changed window (ADR-0010 C-285 (2)): {@code all_apps} needs the {@code
   * all} scope (403); every application in scope, instance and rule must be visible (404).
   */
  public void checkWindowScope(MaintenanceWindow.Scope scope, Set<Integer> resolved) {
    if (seesAll()) {
      return;
    }
    if (scope.allApps()) {
      policy.requireAll(principal());
    }
    for (Integer app : scope.appIds()) {
      checkApp(app);
    }
    for (Integer app : resolved) {
      if (!visible(app)) {
        throw new ApiException(ErrorCode.NOT_FOUND);
      }
    }
    for (Integer inst : scope.instanceIds()) {
      if (!visibleTarget(null, inst, null)) {
        throw new ApiException(ErrorCode.NOT_FOUND);
      }
    }
    for (UUID rule : scope.ruleIds()) {
      if (!visibleTarget(null, null, rule)) {
        throw new ApiException(ErrorCode.NOT_FOUND);
      }
    }
  }

  /** The requesting user (401 without one). */
  static ArgosPrincipal principal() {
    return ArgosPrincipal.current().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
  }

  /** Whether the user sees every application (then nothing here restricts). */
  boolean seesAll() {
    return policy.seesAll(principal());
  }

  /** The applications the user sees. */
  VisibleApps visibility() {
    return policy.visibility(principal());
  }

  /** 404 unless the user sees the application. */
  void checkApp(long appId) {
    policy.check(principal(), appId);
  }

  /** Whether an object of {@code appId} (null: of no application) is visible. */
  boolean visible(@Nullable Integer appId) {
    ArgosPrincipal p = principal();
    if (policy.seesAll(p)) {
      return true;
    }
    return appId != null && policy.canSee(p, appId);
  }

  /** 404 unless an existing object of {@code appId} (null: of no application) is visible. */
  void checkExisting(@Nullable Integer appId) {
    if (!visible(appId)) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
  }

  /**
   * The target of a new object: an application the user sees (else 404); no application needs the
   * {@code all} scope (else 403).
   */
  void checkNew(@Nullable Integer appId) {
    ArgosPrincipal p = principal();
    if (appId == null) {
      policy.requireAll(p);
    } else {
      policy.check(p, appId);
    }
  }

  /** The rule {@code id} if the user may see it; 404 when it does not exist or is hidden. */
  void checkRule(UUID id) {
    if (seesAll()) {
      return;
    }
    AlertRuleRow row = rules.find(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
    checkExisting(row.appId());
  }

  /** Whether the user may see the rule {@code id} (a deleted rule counts with its application). */
  boolean visibleRule(UUID id) {
    if (seesAll()) {
      return true;
    }
    return rules.findAny(id).map(r -> visible(r.appId())).orElse(false);
  }

  /**
   * The acknowledgement target {@code eventId}: for a {@code listed} user it must be an active
   * alert of a visible application, or an active alert of no application linked to an incident of
   * one of the user's teams (ADR-0011 C-339 (8)); 404 otherwise, as an unknown event.
   */
  void checkActiveEvent(UUID eventId) {
    if (seesAll()) {
      return;
    }
    Integer appId = null;
    boolean found = false;
    for (ActiveAlert a : status.active()) {
      if (eventId.equals(a.eventId())) {
        appId = a.appId();
        found = true;
        break;
      }
    }
    if (!found) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    if (appId == null && incidentTeamEvents(List.of(eventId), null).contains(eventId)) {
      return;
    }
    checkExisting(appId);
  }

  /** Whether the user sees a mute (one of no application only with the {@code all} scope). */
  boolean visibleMute(MuteRow mute) {
    if (seesAll()) {
      return true;
    }
    if (mute.appId() == null && mute.instanceId() == null && mute.ruleId() == null) {
      return false;
    }
    return visibleTarget(mute.appId(), mute.instanceId(), mute.ruleId());
  }

  /**
   * The target of a new mute: each of its application, instance and rule must be visible (404); a
   * mute without any of them covers every application and needs the {@code all} scope (403).
   */
  void checkMuteTarget(
      @Nullable Integer appId, @Nullable Integer instanceId, @Nullable UUID ruleId) {
    if (seesAll()) {
      return;
    }
    if (appId == null && instanceId == null && ruleId == null) {
      policy.requireAll(principal());
    }
    if (!visibleTarget(appId, instanceId, ruleId)) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
  }

  private boolean visibleTarget(
      @Nullable Integer appId, @Nullable Integer instanceId, @Nullable UUID ruleId) {
    if (appId != null && !visible(appId)) {
      return false;
    }
    if (instanceId != null) {
      Integer owner = catalog.instance(instanceId).map(i -> i.appId()).orElse(null);
      if (!visible(owner)) {
        return false;
      }
    }
    if (ruleId != null) {
      Integer owner = rules.findAny(ruleId).map(AlertRuleRow::appId).orElse(null);
      if (!visible(owner)) {
        return false;
      }
    }
    return true;
  }
}
