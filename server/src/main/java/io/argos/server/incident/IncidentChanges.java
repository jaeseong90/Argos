/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.incident;

import io.argos.server.storage.postgres.incident.IncidentSourceRepository.AlertTransitionRow;
import io.argos.server.storage.postgres.incident.IncidentSourceRepository.EventRow;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * "What changed" before an incident (ADR-0010 C-285 (8)): only concrete changes of the 60 minutes
 * before its start, nearest first: deployments, configuration changes, kill switches, agent
 * restarts, instances that went DOWN, emergency retention drops and disk alerts. Symptoms (response
 * time, errors, any other alert) are never offered as a cause.
 */
public final class IncidentChanges {

  /** Changes of a list at most. */
  public static final int MAX_CHANGES = 200;

  /** The stored {@code events} types that can be a change. */
  public static final Set<String> EVENT_TYPES =
      Set.of("deploy", "config", "kill_switch", "start", "state", "retention_emergency");

  /** The alert metrics that are a change (a disk filling up), not a symptom. */
  public static final Set<String> DISK_METRICS =
      Set.of("system_disk_usage_ratio", "argos_server_disk_usage_ratio");

  /** The change kinds, in no particular order. */
  public static final List<String> KINDS =
      List.of(
          "deploy",
          "config",
          "kill_switch",
          "agent_restart",
          "instance_down",
          "retention_emergency",
          "disk");

  private IncidentChanges() {}

  /**
   * One change.
   *
   * @param id the source row ({@code events.id} or {@code alert_events.id})
   * @param ts its time
   * @param kind one of {@link #KINDS}
   * @param appId the application, or null (the server)
   * @param instanceId the instance, or null
   * @param instanceName the instance's name (collected), or null
   * @param version the deployed version (collected), or null
   * @param actor the user who made it, or null (automatic)
   * @param ruleId the disk alert's rule, or null
   * @param ruleName that rule's name, or null
   * @param secondsBefore seconds between the change and the incident's start
   */
  public record Change(
      String id,
      Instant ts,
      String kind,
      @Nullable Integer appId,
      @Nullable Integer instanceId,
      @Nullable String instanceName,
      @Nullable String version,
      @Nullable String actor,
      @Nullable UUID ruleId,
      @Nullable String ruleName,
      long secondsBefore) {}

  /**
   * The changes among {@code events} and {@code diskAlerts} before {@code startedAt}, nearest
   * first, at most {@link #MAX_CHANGES}. Events of other types, server starts and stops, agent
   * stops, state changes other than to DOWN and alerts of other metrics are left out.
   */
  public static List<Change> of(
      List<EventRow> events, List<AlertTransitionRow> diskAlerts, Instant startedAt) {
    List<Change> out = new ArrayList<>();
    for (EventRow e : events) {
      String kind = kind(e);
      if (kind == null || e.ts().isAfter(startedAt)) {
        continue;
      }
      out.add(
          new Change(
              e.id().toString(),
              e.ts(),
              kind,
              e.appId(),
              e.instanceId(),
              e.instanceName(),
              "deploy".equals(kind) ? e.version() : null,
              e.actorName(),
              null,
              null,
              seconds(e.ts(), startedAt)));
    }
    for (AlertTransitionRow a : diskAlerts) {
      if (!"FIRING".equals(a.toState())
          || a.metric() == null
          || !DISK_METRICS.contains(a.metric())
          || a.ts().isAfter(startedAt)) {
        continue;
      }
      boolean instance = "instance".equals(a.targetKind()) && a.targetId() != null;
      out.add(
          new Change(
              a.eventId().toString(),
              a.ts(),
              "disk",
              a.appId(),
              instance ? Integer.valueOf(a.targetId().intValue()) : null,
              instance ? a.targetName() : null,
              null,
              null,
              a.ruleId(),
              a.ruleName(),
              seconds(a.ts(), startedAt)));
    }
    out.sort(Comparator.comparing(Change::ts).reversed().thenComparing(Change::id));
    return out.size() > MAX_CHANGES ? List.copyOf(out.subList(0, MAX_CHANGES)) : out;
  }

  /** The change kind of an event, or null when it is not a change. */
  static @Nullable String kind(EventRow e) {
    return switch (e.type()) {
      case "deploy" -> "deploy";
      case "config" -> "config";
      case "kill_switch" -> "kill_switch";
      // An agent start (a new agent process); a server start has no instance.
      case "start" -> e.instanceId() != null ? "agent_restart" : null;
      case "state" -> "DOWN".equals(e.stateTo()) && e.instanceId() != null ? "instance_down" : null;
      case "retention_emergency" -> "retention_emergency";
      default -> null;
    };
  }

  private static long seconds(Instant ts, Instant startedAt) {
    return Math.max(0, Duration.between(ts, startedAt).toSeconds());
  }
}
