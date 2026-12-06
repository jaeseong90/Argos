/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.health;

import io.argos.server.alert.api.AlertNotification;
import io.argos.server.alert.api.AlertNotification.Severity;
import io.argos.server.alert.engine.ActiveAlert;
import io.argos.server.alert.engine.AlertEngine;
import io.argos.server.alert.maintenance.MaintenanceSchedule;
import io.argos.server.alert.maintenance.MaintenanceWindow;
import io.argos.server.alert.metric.AlertMetric;
import io.argos.server.alert.routing.AlertLabels;
import io.argos.server.alert.routing.Audience;
import io.argos.server.alert.routing.EscalationStep;
import io.argos.server.alert.routing.NotificationPolicy;
import io.argos.server.alert.routing.RoutingConfig;
import io.argos.server.alert.rule.RuleCodec;
import io.argos.server.alert.rule.RuleSpec;
import io.argos.server.storage.postgres.alert.channel.ChannelRow;
import io.argos.server.storage.postgres.alert.rule.AlertRuleRepository.AlertRuleRow;
import io.argos.server.storage.query.lookup.AppDirectory.AppInfo;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The alert setup health check (ADR-0010 C-285 (5), {@code GET /alerts/health}): the settings that
 * would keep an alert from reaching anyone during an outage. Each finding has a kind, a severity
 * ({@code critical}, {@code warn}, {@code info}), its target and the UI path that fixes it. Global
 * objects (channels, policies, teams, the SMTP server) are marked {@code global}: only users of the
 * {@code all} application scope see them (the controller filters).
 *
 * <p>Kinds: {@code rule_no_recipients} (an enabled rule whose alert reaches no channel, team or
 * user), {@code rule_no_data} (an enabled rule without a value an hour after its creation, or
 * NO_DATA for more than 24 hours), {@code alert_unacked} (FIRING for more than 24 hours without an
 * acknowledgement), {@code channel_failing}, {@code channel_never_succeeded}, {@code
 * channel_unused}, {@code team_no_recipients} (a team with services that reaches nobody), {@code
 * team_members_without_email} (member e-mail on, some members without an address), {@code
 * smtp_missing} (e-mail targets but no SMTP server), {@code maintenance_long} (a window that runs
 * for more than 7 days without a break), {@code app_no_rules} (an application without an enabled
 * rule) and {@code escalation_step_empty}.
 */
public class AlertHealthService {

  /** A rule this old without a value is reported. */
  static final Duration NO_VALUE_AFTER = Duration.ofHours(1);

  /** NO_DATA or FIRING without an acknowledgement this long is reported. */
  static final Duration LONG = Duration.ofHours(24);

  /** A maintenance window running longer than this without a break is reported. */
  static final Duration LONG_MAINTENANCE = Duration.ofDays(7);

  /** Findings at most (the rest is counted). */
  public static final int MAX_FINDINGS = 500;

  /**
   * One finding.
   *
   * @param kind what is wrong
   * @param severity {@code critical}, {@code warn} or {@code info}
   * @param targetType {@code rule}, {@code alert}, {@code channel}, {@code team}, {@code policy},
   *     {@code maintenance}, {@code app} or {@code server}
   * @param targetId the target's id, or null
   * @param targetName the target's name (operator text or an application name), or null
   * @param appId the application the finding belongs to, or null
   * @param global whether it is about a global object (users of the {@code all} scope only)
   * @param link the UI path that fixes it
   */
  public record Finding(
      String kind,
      String severity,
      String targetType,
      String targetId,
      String targetName,
      Integer appId,
      boolean global,
      String link) {}

  /**
   * What the check reads, as suppliers (one snapshot per request).
   *
   * @param rules the live rules
   * @param ruleHealth the engine's evaluation state per rule
   * @param active the active alerts
   * @param routing the notification policies
   * @param audience the teams and subscriptions
   * @param channels the channels (not deleted)
   * @param channelUsed whether a rule, policy, team or escalation step uses a channel
   * @param smtpConfigured whether the server can send e-mail
   * @param windows the maintenance windows
   * @param apps every application
   * @param memberCounts per team: members and members with an address
   */
  public record Sources(
      Supplier<List<AlertRuleRow>> rules,
      Supplier<Map<UUID, AlertEngine.RuleHealth>> ruleHealth,
      Supplier<List<ActiveAlert>> active,
      Supplier<RoutingConfig> routing,
      Supplier<Audience> audience,
      Supplier<List<ChannelRow>> channels,
      Function<UUID, Boolean> channelUsed,
      BooleanSupplier smtpConfigured,
      Supplier<List<MaintenanceWindow>> windows,
      Supplier<List<AppInfo>> apps,
      Function<UUID, int[]> memberCounts) {}

  private final Sources sources;
  private final Clock clock;
  private final java.time.ZoneId zone;

  public AlertHealthService(Sources sources, Clock clock, java.time.ZoneId zone) {
    this.sources = sources;
    this.clock = clock;
    this.zone = zone;
  }

  /** Every finding now, most severe first. */
  public List<Finding> check() {
    Instant now = clock.instant();
    List<Finding> out = new ArrayList<>();
    RoutingConfig routing = sources.routing().get();
    Audience audience = sources.audience().get();
    List<AppInfo> apps = sources.apps().get();
    Map<Integer, AppInfo> appById = new HashMap<>();
    for (AppInfo a : apps) {
      appById.put(a.appId(), a);
    }
    Map<UUID, AlertEngine.RuleHealth> health = sources.ruleHealth().get();
    Set<Integer> appsWithRules = new HashSet<>();
    boolean anyEmailTarget = false;
    for (AlertRuleRow row : sources.rules().get()) {
      RuleSpec spec;
      try {
        spec = RuleCodec.parseStored(row.specJson());
      } catch (RuntimeException e) {
        continue;
      }
      if (!spec.enabled()) {
        continue;
      }
      Integer appId = spec.target().appId();
      if (appId != null) {
        appsWithRules.add(appId);
      }
      AppInfo app = appId == null ? null : appById.get(appId);
      String link = "/alerts/rules/" + row.id();
      AlertMetric metric = AlertMetric.of(spec.metric());
      boolean selfChannelRule = metric == AlertMetric.ARGOS_NOTIFICATION_FAILURES_TOTAL;
      if (!selfChannelRule) {
        Severity sev = spec.condition().critical() != null ? Severity.CRITICAL : Severity.WARN;
        RoutingConfig.PeopleRoute route =
            routing.route(
                labels(spec, app, sev),
                sev == Severity.CRITICAL ? spec.channels().critical() : spec.channels().warn(),
                audience,
                appId,
                app == null ? null : app.appGroup(),
                sev,
                AlertNotification.Kind.FIRING);
        if (route.recipients().isEmpty()) {
          out.add(
              new Finding(
                  "rule_no_recipients",
                  "warn",
                  "rule",
                  row.id().toString(),
                  spec.name(),
                  appId,
                  false,
                  link));
        }
        for (RoutingConfig.Recipient r : route.recipients()) {
          if (r.user()) {
            anyEmailTarget = true;
          }
        }
      }
      AlertEngine.RuleHealth h = health.get(row.id());
      boolean evaluated = metric != null && metric.source() != AlertMetric.Source.EVENT;
      if (evaluated && h != null && !selfChannelRule) {
        boolean old = row.createdAt() != null && row.createdAt().plus(NO_VALUE_AFTER).isBefore(now);
        boolean longNoData =
            h.noDataSinceMs() >= 0 && now.toEpochMilli() - h.noDataSinceMs() > LONG.toMillis();
        if ((old && !h.valued()) || longNoData) {
          out.add(
              new Finding(
                  "rule_no_data",
                  "warn",
                  "rule",
                  row.id().toString(),
                  spec.name(),
                  appId,
                  false,
                  link));
        }
      }
    }
    for (ActiveAlert a : sources.active().get()) {
      if ("FIRING".equals(a.state())
          && a.ts() != null
          && Duration.between(a.ts(), now).compareTo(LONG) > 0) {
        out.add(
            new Finding(
                "alert_unacked",
                "warn",
                "alert",
                a.eventId() == null ? null : a.eventId().toString(),
                a.ruleName(),
                a.appId(),
                false,
                "/alerts?alert=" + a.eventId()));
      }
    }
    for (ChannelRow c : sources.channels().get()) {
      String link = "/alerts/channels?channel=" + c.id();
      if (c.enabled() && "failing".equals(c.status())) {
        out.add(
            new Finding(
                "channel_failing",
                "critical",
                "channel",
                c.id().toString(),
                c.name(),
                null,
                true,
                link));
      } else if (c.enabled() && c.lastSuccessAt() == null) {
        out.add(
            new Finding(
                "channel_never_succeeded",
                "warn",
                "channel",
                c.id().toString(),
                c.name(),
                null,
                true,
                link));
      }
      if (!Boolean.TRUE.equals(sources.channelUsed().apply(c.id()))) {
        out.add(
            new Finding(
                "channel_unused",
                "info",
                "channel",
                c.id().toString(),
                c.name(),
                null,
                true,
                link));
      }
    }
    for (Audience.Team t : audience.teams().values()) {
      String link = "/admin/teams?team=" + t.id() + "&tab=notifications";
      boolean hasServices = !t.appIds().isEmpty() || !t.appGroups().isEmpty();
      if (hasServices && !t.reachesAnyone()) {
        out.add(
            new Finding(
                "team_no_recipients",
                "warn",
                "team",
                t.id().toString(),
                t.name(),
                null,
                true,
                link));
      }
      if (t.memberEmail()) {
        anyEmailTarget |= !t.members().isEmpty();
        int[] counts = sources.memberCounts().apply(t.id());
        if (counts != null && counts[1] < counts[0]) {
          out.add(
              new Finding(
                  "team_members_without_email",
                  "info",
                  "team",
                  t.id().toString(),
                  t.name(),
                  null,
                  true,
                  link));
        }
      }
      for (EscalationStep st : t.escalation()) {
        if (st.empty()) {
          out.add(
              new Finding(
                  "escalation_step_empty",
                  "warn",
                  "team",
                  t.id().toString(),
                  t.name(),
                  null,
                  true,
                  link));
          break;
        }
      }
    }
    for (NotificationPolicy p : routing.policies()) {
      if (!p.users().isEmpty()) {
        anyEmailTarget = true;
      }
      for (EscalationStep st : p.escalation()) {
        if (!st.users().isEmpty()) {
          anyEmailTarget = true;
        }
        if (st.empty()) {
          out.add(
              new Finding(
                  "escalation_step_empty",
                  "warn",
                  "policy",
                  p.id().toString(),
                  p.name(),
                  null,
                  true,
                  "/alerts/routing?policy=" + p.id()));
          break;
        }
      }
    }
    if (!audience.subscriptions().isEmpty()) {
      anyEmailTarget = true;
    }
    if (anyEmailTarget && !sources.smtpConfigured().getAsBoolean()) {
      out.add(
          new Finding(
              "smtp_missing", "critical", "server", null, null, null, true, "/admin/settings"));
    }
    for (MaintenanceWindow w : sources.windows().get()) {
      if (MaintenanceSchedule.finished(w, now, zone)) {
        continue;
      }
      if (MaintenanceSchedule.longestRun(w).compareTo(LONG_MAINTENANCE) > 0) {
        out.add(
            new Finding(
                "maintenance_long",
                "warn",
                "maintenance",
                w.id().toString(),
                w.name(),
                w.scope().appIds().size() == 1 ? w.scope().appIds().get(0) : null,
                w.scope().allApps(),
                "/alerts/maintenance?window=" + w.id()));
      }
    }
    for (AppInfo a : apps) {
      if (!appsWithRules.contains(a.appId())) {
        out.add(
            new Finding(
                "app_no_rules",
                "warn",
                "app",
                Integer.toString(a.appId()),
                a.name(),
                a.appId(),
                false,
                "/alerts/rules?app=" + a.appId()));
      }
    }
    out.sort(
        Comparator.comparingInt((Finding f) -> rank(f.severity()))
            .thenComparing(Finding::kind)
            .thenComparing(f -> Objects.toString(f.targetName(), "")));
    return out.size() > MAX_FINDINGS ? List.copyOf(out.subList(0, MAX_FINDINGS)) : out;
  }

  private static int rank(String severity) {
    return switch (severity) {
      case "critical" -> 0;
      case "warn" -> 1;
      default -> 2;
    };
  }

  /** The labels of a rule's notification as far as they are known without a unit. */
  private static Map<String, String> labels(RuleSpec spec, AppInfo app, Severity sev) {
    Map<String, String> b = new HashMap<>();
    if (app != null) {
      b.put("app", app.name());
      b.put("app_group", app.appGroup());
      b.put("env", app.env());
    } else if (spec.target().env() != null) {
      b.put("env", spec.target().env());
    }
    b.put("severity", sev.wire());
    b.put("rule", spec.name());
    b.put("metric", spec.metric());
    b.put("target_type", spec.target().type().wire());
    return AlertLabels.of(b, spec.labels());
  }
}
