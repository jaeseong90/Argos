/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.incident;

import io.argos.server.auth.VisibleApps;
import io.argos.server.storage.postgres.incident.IncidentRepository.TimelineRow;
import io.argos.server.storage.postgres.incident.IncidentSourceRepository.AlertTransitionRow;
import io.argos.server.storage.postgres.incident.IncidentSourceRepository.CaptureRow;
import io.argos.server.storage.postgres.incident.IncidentSourceRepository.CommandRow;
import io.argos.server.storage.postgres.incident.IncidentSourceRepository.EventRow;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The merged timeline of an incident (ADR-0010 C-285 (8)): the incident's own rows (notes and the
 * automatic rows of its changes) with, read-only, the transitions of its linked alerts, the events
 * of its applications and of the server, the commands sent to their instances (type, actor and
 * status, never a result) and the evidence captured at a critical firing, in time order and as far
 * as the caller may see their applications.
 */
public final class IncidentTimeline {

  /** Entries of a merged timeline at most. */
  public static final int MAX_ENTRIES = 5_000;

  /** The entry types (the filter of the screen). */
  public static final List<String> TYPES =
      List.of("note", "incident", "alert", "event", "command", "evidence", "database");

  private static final JsonMapper JSON = JsonMapper.builder().build();

  /** Detail keys of automatic rows that hold lists of application ids. */
  private static final Set<String> APP_LIST_KEYS = Set.of("added", "removed");

  private IncidentTimeline() {}

  /**
   * One entry.
   *
   * @param id the source row's id
   * @param ts the time
   * @param type {@code note}, {@code incident}, {@code alert}, {@code event}, {@code command},
   *     {@code evidence} or {@code database} (database changes, added by the incident timeline
   *     endpoint, docs/26 section 2.4)
   * @param kind the kind within the type: the automatic row kind ({@code declared}, {@code status},
   *     ...), the alert state led to (lower case), the stored event type, the command type or the
   *     captured kind
   * @param text the note text (operator text), else null
   * @param authorId the note's author or the user of an automatic row, or null
   * @param actor the name of that user, of an event's creator or of a command's requester, or null
   *     (the server)
   * @param appId the application, or null
   * @param instanceId the instance, or null
   * @param instanceName the instance's name (collected), or null
   * @param ruleId the alert rule, or null
   * @param ruleName the rule's name, or null
   * @param severity the alert severity, or null
   * @param fromState the state before (alerts), or null
   * @param toState the state after (alerts), or null
   * @param eventId the alert event, or null
   * @param commandId the command, or null
   * @param status the command status, or null
   * @param title the event title (collected or operator text), or null
   * @param version the deploy version (collected), or null
   * @param detail the values of an automatic row or a capture (ids, enum values, counts)
   */
  public record Entry(
      String id,
      Instant ts,
      String type,
      String kind,
      @Nullable String text,
      @Nullable UUID authorId,
      @Nullable String actor,
      @Nullable Integer appId,
      @Nullable Integer instanceId,
      @Nullable String instanceName,
      @Nullable UUID ruleId,
      @Nullable String ruleName,
      @Nullable String severity,
      @Nullable String fromState,
      @Nullable String toState,
      @Nullable UUID eventId,
      @Nullable UUID commandId,
      @Nullable String status,
      @Nullable String title,
      @Nullable String version,
      Map<String, String> detail) {

    public Entry {
      detail = detail == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(detail));
    }
  }

  /**
   * The rows of every source.
   *
   * @param own the incident's own rows
   * @param alerts the linked alerts' transitions
   * @param events the events of the applications and the server
   * @param commands the commands
   * @param captures the captured evidence
   * @param userNames names of the users that automatic rows name
   */
  public record Sources(
      List<TimelineRow> own,
      List<AlertTransitionRow> alerts,
      List<EventRow> events,
      List<CommandRow> commands,
      List<CaptureRow> captures,
      Map<UUID, String> userNames) {}

  /**
   * Merges the sources in time order (then by type, then by id), keeps what {@code visible} may see
   * and at most {@link #MAX_ENTRIES}.
   *
   * <p>Visibility: alert transitions, commands and captures of an application the caller may not
   * see are dropped, as are server alerts for a caller without every application; events of such
   * applications are dropped too, the server's own events (no application) stay. Automatic rows
   * that name a hidden application (an alert's) are dropped; the application lists of an {@code
   * apps} row keep the visible ids only.
   */
  public static List<Entry> merge(Sources s, VisibleApps visible) {
    return merge(s, visible, false);
  }

  /**
   * {@link #merge(Sources, VisibleApps)} for a caller who may also see the alerts without an
   * application of the incident ({@code serverAlerts}: a member of a team of an incident without an
   * application, ADR-0011 C-337, SEC-144).
   */
  public static List<Entry> merge(Sources s, VisibleApps visible, boolean serverAlerts) {
    List<Entry> out = new ArrayList<>();
    for (TimelineRow r : s.own()) {
      Entry e = own(r, visible, serverAlerts, s.userNames());
      if (e != null) {
        out.add(e);
      }
    }
    for (AlertTransitionRow a : s.alerts()) {
      if (!alertVisible(visible, serverAlerts, a.appId())) {
        continue;
      }
      out.add(
          new Entry(
              a.eventId().toString() + "@" + a.ts().toEpochMilli(),
              a.ts(),
              "alert",
              a.toState().toLowerCase(Locale.ROOT),
              null,
              null,
              null,
              a.appId(),
              "instance".equals(a.targetKind()) && a.targetId() != null
                  ? a.targetId().intValue()
                  : null,
              "instance".equals(a.targetKind()) ? a.targetName() : null,
              a.ruleId(),
              a.ruleName(),
              a.severity(),
              a.fromState(),
              a.toState(),
              a.eventId(),
              null,
              null,
              null,
              null,
              reason(a.reason())));
    }
    for (EventRow ev : s.events()) {
      if (ev.appId() != null && !visible.contains(ev.appId())) {
        continue;
      }
      Map<String, String> detail = new LinkedHashMap<>();
      if (ev.stateTo() != null) {
        detail.put("to", ev.stateTo());
      }
      out.add(
          new Entry(
              ev.id().toString(),
              ev.ts(),
              "event",
              ev.type(),
              null,
              null,
              ev.actorName(),
              ev.appId(),
              ev.instanceId(),
              ev.instanceName(),
              null,
              null,
              null,
              null,
              null,
              null,
              null,
              null,
              ev.title(),
              ev.version(),
              detail));
    }
    for (CommandRow c : s.commands()) {
      if (!visible.contains(c.appId())) {
        continue;
      }
      out.add(
          new Entry(
              c.id().toString(),
              c.ts(),
              "command",
              c.type(),
              null,
              null,
              c.actorName(),
              c.appId(),
              c.instanceId(),
              c.instanceName(),
              null,
              null,
              null,
              null,
              null,
              null,
              c.id(),
              c.status(),
              null,
              null,
              Map.of()));
    }
    for (CaptureRow c : s.captures()) {
      if (!alertVisible(visible, serverAlerts, c.appId())) {
        continue;
      }
      Map<String, String> detail = new LinkedHashMap<>();
      if (c.skipReason() != null) {
        detail.put("skip_reason", c.skipReason());
      }
      out.add(
          new Entry(
              c.eventId() + ":" + c.kind() + ":" + (c.instanceId() == null ? "" : c.instanceId()),
              c.ts(),
              "evidence",
              c.kind(),
              null,
              null,
              null,
              c.appId(),
              c.instanceId(),
              c.instanceName(),
              null,
              null,
              null,
              null,
              null,
              c.eventId(),
              c.commandId(),
              null,
              null,
              null,
              detail));
    }
    out.sort(
        Comparator.comparing(Entry::ts)
            .thenComparingInt(e -> TYPES.indexOf(e.type()))
            .thenComparing(Entry::id));
    return out.size() > MAX_ENTRIES ? List.copyOf(out.subList(0, MAX_ENTRIES)) : out;
  }

  private static Map<String, String> reason(@Nullable String reason) {
    return reason == null ? Map.of() : Map.of("reason", reason);
  }

  /** Whether an alert of {@code appId} (null: none) is visible. */
  private static boolean alertVisible(
      VisibleApps visible, boolean serverAlerts, @Nullable Integer appId) {
    return appId == null ? visible.all() || serverAlerts : visible.contains(appId);
  }

  /** An own row as an entry, or null when it names a hidden application. */
  private static @Nullable Entry own(
      TimelineRow r, VisibleApps visible, boolean serverAlerts, Map<UUID, String> userNames) {
    Map<String, String> detail = detail(r.detailJson());
    String app = detail.get("app_id");
    Integer appId = null;
    if (app != null) {
      appId = parseInt(app);
      if (appId != null && !visible.contains(appId)) {
        return null;
      }
    } else if ("alert_attached".equals(r.kind()) || "alert_detached".equals(r.kind())) {
      // A server alert: every application must be visible (or the incident's team, C-337).
      if (!visible.all() && !serverAlerts) {
        return null;
      }
    }
    for (String key : APP_LIST_KEYS) {
      String list = detail.get(key);
      if (list != null) {
        detail.put(key, visibleList(list, visible));
      }
    }
    for (String key : List.of("from", "to")) {
      if ("commander".equals(r.kind()) && detail.containsKey(key)) {
        UUID user = parseUuid(detail.get(key));
        if (user != null && userNames.containsKey(user)) {
          detail.put(key + "_name", userNames.get(user));
        }
      }
    }
    boolean note = "note".equals(r.kind());
    return new Entry(
        r.id().toString(),
        r.ts(),
        note ? "note" : "incident",
        r.kind(),
        note ? r.body() : null,
        r.authorId(),
        r.authorName(),
        appId,
        null,
        null,
        parseUuid(detail.get("rule_id")),
        null,
        null,
        null,
        null,
        parseUuid(detail.get("event_id")),
        null,
        null,
        null,
        null,
        detail);
  }

  /** The user ids named by automatic rows (commander changes). */
  public static Set<UUID> namedUsers(List<TimelineRow> rows) {
    Set<UUID> out = new java.util.TreeSet<>();
    for (TimelineRow r : rows) {
      if (!"commander".equals(r.kind())) {
        continue;
      }
      Map<String, String> d = detail(r.detailJson());
      for (String key : List.of("from", "to")) {
        UUID u = parseUuid(d.get(key));
        if (u != null) {
          out.add(u);
        }
      }
    }
    return out;
  }

  /** The stored detail as flat text values (nested values as JSON text). */
  static Map<String, String> detail(@Nullable String json) {
    Map<String, String> out = new LinkedHashMap<>();
    if (json == null || json.isBlank()) {
      return out;
    }
    try {
      JsonNode node = JSON.readTree(json);
      if (node == null || !node.isObject()) {
        return out;
      }
      for (Map.Entry<String, JsonNode> e : node.properties()) {
        JsonNode v = e.getValue();
        if (v == null || v.isNull()) {
          continue;
        }
        if (APP_LIST_KEYS.contains(e.getKey()) && v.isArray()) {
          List<String> items = new ArrayList<>();
          v.forEach(item -> items.add(item.asString()));
          out.put(e.getKey(), String.join(",", items));
        } else if (v.isValueNode()) {
          out.put(e.getKey(), v.asString());
        } else {
          out.put(e.getKey(), v.toString());
        }
      }
    } catch (RuntimeException e) {
      return new LinkedHashMap<>();
    }
    return out;
  }

  private static String visibleList(String list, VisibleApps visible) {
    List<String> kept = new ArrayList<>();
    for (String item : list.split(",", -1)) {
      Integer id = parseInt(item.strip());
      if (id != null && visible.contains(id)) {
        kept.add(Integer.toString(id));
      }
    }
    return String.join(",", kept);
  }

  private static @Nullable Integer parseInt(@Nullable String s) {
    if (s == null || s.isBlank()) {
      return null;
    }
    try {
      return Integer.valueOf(s.strip());
    } catch (NumberFormatException e) {
      return null;
    }
  }

  static @Nullable UUID parseUuid(@Nullable String s) {
    if (s == null || s.isBlank()) {
      return null;
    }
    try {
      return UUID.fromString(s.strip());
    } catch (IllegalArgumentException e) {
      return null;
    }
  }
}
