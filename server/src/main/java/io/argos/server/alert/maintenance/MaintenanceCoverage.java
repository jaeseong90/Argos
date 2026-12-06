/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.maintenance;

import io.argos.server.alert.maintenance.MaintenanceWindow.Scope;
import io.argos.server.alert.routing.Audience;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/**
 * Which maintenance window covers an alert unit now (ADR-0010 C-285 (2)): an immutable snapshot of
 * the windows active at one time. A window covers an alert when its application is in scope ({@code
 * all_apps}, one of {@code app_ids}, an application of one of {@code app_groups}, or a service of
 * one of {@code team_ids} at the time) and the alert passes every non-empty narrowing list ({@code
 * envs}, {@code instance_ids}, {@code rule_ids}). An alert without an application (a server self
 * rule) is covered by an {@code all_apps} window only.
 */
public final class MaintenanceCoverage {

  /** No window. */
  public static final MaintenanceCoverage NONE =
      new MaintenanceCoverage(List.of(), List.of(), Map.of());

  /**
   * One alert unit.
   *
   * @param ruleId the rule
   * @param appId the application, null for a server self rule
   * @param appGroup the application's group, or null
   * @param env the environment, or null
   * @param instanceId the unit's instance, or null
   */
  public record Unit(UUID ruleId, Integer appId, String appGroup, String env, Integer instanceId) {}

  private final List<MaintenanceWindow> all;
  private final List<MaintenanceWindow> active;
  private final Map<UUID, Audience.Team> teams;

  private MaintenanceCoverage(
      List<MaintenanceWindow> all, List<MaintenanceWindow> active, Map<UUID, Audience.Team> teams) {
    this.all = List.copyOf(all);
    this.active = List.copyOf(active);
    this.teams = Map.copyOf(teams);
  }

  /** The windows of {@code windows} active at {@code now}. */
  public static MaintenanceCoverage of(
      Collection<MaintenanceWindow> windows, Instant now, ZoneId zone, Audience audience) {
    List<MaintenanceWindow> active = new ArrayList<>();
    for (MaintenanceWindow w : windows) {
      if (MaintenanceSchedule.activeAt(w, now, zone).isPresent()) {
        active.add(w);
      }
    }
    return new MaintenanceCoverage(
        List.copyOf(windows), active, audience == null ? Map.of() : audience.teams());
  }

  /** The active windows. */
  public List<MaintenanceWindow> active() {
    return active;
  }

  /** Every window of the snapshot (active or not). */
  public List<MaintenanceWindow> all() {
    return all;
  }

  /** The first active window that covers the unit, or null. */
  public MaintenanceWindow covering(Unit u) {
    for (MaintenanceWindow w : active) {
      if (covers(w.scope(), u, teams)) {
        return w;
      }
    }
    return null;
  }

  /** The active window {@code id}, or null. */
  public MaintenanceWindow activeWindow(UUID id) {
    for (MaintenanceWindow w : active) {
      if (w.id().equals(id)) {
        return w;
      }
    }
    return null;
  }

  /** Whether the scope covers the unit. */
  public static boolean covers(Scope s, Unit u, Map<UUID, Audience.Team> teams) {
    if (!inScope(s, u, teams)) {
      return false;
    }
    if (!s.envs().isEmpty() && (u.env() == null || !s.envs().contains(u.env()))) {
      return false;
    }
    if (!s.instanceIds().isEmpty()
        && (u.instanceId() == null || !s.instanceIds().contains(u.instanceId()))) {
      return false;
    }
    return s.ruleIds().isEmpty() || s.ruleIds().contains(u.ruleId());
  }

  private static boolean inScope(Scope s, Unit u, Map<UUID, Audience.Team> teams) {
    if (s.allApps()) {
      return true;
    }
    if (u.appId() == null) {
      return false;
    }
    if (s.appIds().contains(u.appId())) {
      return true;
    }
    if (u.appGroup() != null && s.appGroups().contains(u.appGroup())) {
      return true;
    }
    for (UUID t : s.teamIds()) {
      Audience.Team team = teams.get(t);
      if (team != null && team.owns(u.appId(), u.appGroup())) {
        return true;
      }
    }
    return false;
  }

  /**
   * The applications in a scope now (not for {@code all_apps}): its applications, the applications
   * of its groups and the services of its teams.
   *
   * @param appsOfGroup the applications of a group
   */
  public static Set<Integer> resolvedApps(
      Scope s, Function<String, List<Integer>> appsOfGroup, Map<UUID, Audience.Team> teams) {
    Set<Integer> out = new LinkedHashSet<>(s.appIds());
    for (String g : s.appGroups()) {
      out.addAll(appsOfGroup.apply(g));
    }
    for (UUID t : s.teamIds()) {
      Audience.Team team = teams.get(t);
      if (team == null) {
        continue;
      }
      out.addAll(team.appIds());
      for (String g : team.appGroups()) {
        out.addAll(appsOfGroup.apply(g));
      }
    }
    return out;
  }
}
