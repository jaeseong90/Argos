/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.incident;

import io.argos.server.alert.api.AlertTransition;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.audit.AuditResult;
import io.argos.server.audit.AuditService;
import io.argos.server.audit.Target;
import io.argos.server.auth.AppAccessPolicy;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.Role;
import io.argos.server.auth.VisibleApps;
import io.argos.server.auth.teams.TeamDirectory;
import io.argos.server.config.ArgosProperties;
import io.argos.server.entity.EntityCatalog;
import io.argos.server.entity.api.EntityView;
import io.argos.server.incident.IncidentChanges.Change;
import io.argos.server.incident.IncidentRules.Severity;
import io.argos.server.incident.IncidentRules.Status;
import io.argos.server.incident.IncidentRules.Window;
import io.argos.server.incident.IncidentTimeline.Entry;
import io.argos.server.storage.postgres.incident.IncidentRepository;
import io.argos.server.storage.postgres.incident.IncidentRepository.AlertEventRef;
import io.argos.server.storage.postgres.incident.IncidentRepository.AlertLink;
import io.argos.server.storage.postgres.incident.IncidentRepository.AppRef;
import io.argos.server.storage.postgres.incident.IncidentRepository.ApplyResult;
import io.argos.server.storage.postgres.incident.IncidentRepository.AttachResult;
import io.argos.server.storage.postgres.incident.IncidentRepository.EntityRef;
import io.argos.server.storage.postgres.incident.IncidentRepository.Filter;
import io.argos.server.storage.postgres.incident.IncidentRepository.IncidentRow;
import io.argos.server.storage.postgres.incident.IncidentRepository.LinkedAlertRow;
import io.argos.server.storage.postgres.incident.IncidentRepository.NewIncident;
import io.argos.server.storage.postgres.incident.IncidentRepository.Patch;
import io.argos.server.storage.postgres.incident.IncidentRepository.Stats;
import io.argos.server.storage.postgres.incident.IncidentRepository.TimelineInsert;
import io.argos.server.storage.postgres.incident.IncidentRepository.TimelineRow;
import io.argos.server.storage.postgres.incident.IncidentRepository.UserRef;
import io.argos.server.storage.postgres.incident.IncidentSourceRepository;
import io.argos.server.storage.postgres.incident.IncidentSourceRepository.AlertTransitionRow;
import io.argos.server.storage.postgres.incident.IncidentSourceRepository.EventRow;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Incidents (ADR-0010 C-285 (8); 12 §5.11, 14 §4.22, 16 §7.10): who sees and changes which
 * incident, the declaration (by hand, from an alert, automatically by the rule option {@code
 * declare_incident = on_critical}), status, severity and commander changes, notes, linked alerts,
 * the merged timeline, "what changed", the postmortem and the list statistics.
 *
 * <ul>
 *   <li>Visibility (C-276): an incident is visible to a user who may see at least one of its
 *       applications; one without an application to users of the {@code all} scope only. Anything
 *       else answers 404 {@code not_found}, as an incident that does not exist. Hidden applications
 *       of a visible incident are counted, never named, and their alerts, events, commands and
 *       evidence stay out of every response.
 *   <li>Roles: viewers read, operators declare, change and write notes, administrators delete.
 *   <li>Every declaration, change and deletion writes its audit event (texts as lengths only).
 *   <li>While an incident is not resolved, new FIRING alerts of its applications attach to it
 *       (flagged automatic, detachable); the rule option attaches a critical firing to the newest
 *       such incident of the application instead of declaring a second one.
 * </ul>
 */
@Service
public class IncidentService {

  /** Default rows of a list page. */
  public static final int DEFAULT_PAGE = 50;

  /** Rows of a list page at most. */
  public static final int MAX_PAGE = 200;

  /** Linked alert transitions a timeline reads at most. */
  static final int MAX_ALERT_TRANSITIONS = 1_000;

  /** Events a timeline reads at most. */
  static final int MAX_EVENTS = 1_000;

  /** Commands a timeline reads at most. */
  static final int MAX_COMMANDS = 500;

  /** Captured evidence a timeline reads at most. */
  static final int MAX_CAPTURES = 500;

  /** Own timeline rows a timeline reads at most (notes and automatic rows). */
  static final int MAX_OWN_ROWS = IncidentRules.MAX_NOTES + IncidentRules.MAX_AUTO_ROWS;

  /** Users of the commander list at most. */
  public static final int MAX_COMMANDERS = 2_000;

  private static final Logger LOG = LoggerFactory.getLogger(IncidentService.class);

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final IncidentRepository incidents;
  private final IncidentSourceRepository sources;
  private final AppAccessPolicy access;
  private final TeamDirectory teams;
  private final AuditService audit;
  private final IncidentNotifier notifier;
  private final MeterRegistry meters;
  private final Clock clock;
  private final ZoneId zone;
  private final ReentrantLock alertLock = new ReentrantLock();

  /**
   * The entity catalog (ADR-0011 C-337): names and visibility of affected entities; null while the
   * entity lane's beans are absent (no entities then).
   */
  private volatile @Nullable EntityCatalog entities;

  /** The most characters of the title of an incident declared from an alert without application. */
  static final int MAX_APPLESS_TITLE = 128;

  public IncidentService(
      IncidentRepository incidents,
      IncidentSourceRepository sources,
      AppAccessPolicy access,
      TeamDirectory teams,
      AuditService audit,
      IncidentNotifier notifier,
      MeterRegistry meters,
      Clock clock,
      ArgosProperties properties) {
    this.incidents = incidents;
    this.sources = sources;
    this.access = access;
    this.teams = teams;
    this.audit = audit;
    this.notifier = notifier;
    this.meters = meters;
    this.clock = clock;
    this.zone = properties.server() == null ? ZoneId.of("UTC") : properties.server().timezone();
  }

  /** The entity catalog of affected entities (ADR-0011 C-337); set once when the server starts. */
  @Autowired(required = false)
  public void entityCatalog(@Nullable EntityCatalog catalog) {
    this.entities = catalog;
  }

  // --- views
  // --------------------------------------------------------------------------------------

  /**
   * An incident as the caller sees it.
   *
   * @param row the incident (texts only in a detail)
   * @param apps the linked applications the caller may see
   * @param restrictedApps linked applications the caller may not see
   * @param channels the picked channels with their names (deleted ones left out)
   * @param teams the incident's teams with their names (ADR-0011 C-337; only in a detail)
   * @param entities the affected entities the caller may see (ADR-0011 C-337; only in a detail)
   */
  public record View(
      IncidentRow row,
      List<AppRef> apps,
      int restrictedApps,
      Map<UUID, String> channels,
      Map<UUID, String> teams,
      List<EntityRef> entities) {

    public View {
      teams = teams == null ? Map.of() : teams;
      entities = entities == null ? List.of() : List.copyOf(entities);
    }

    /** A view without teams or entities (the list). */
    public View(
        IncidentRow row, List<AppRef> apps, int restrictedApps, Map<UUID, String> channels) {
      this(row, apps, restrictedApps, channels, Map.of(), List.of());
    }
  }

  /**
   * One list page.
   *
   * @param items the incidents
   * @param nextCursor the cursor of the next page, or null on the last
   */
  public record Page(List<View> items, @Nullable String nextCursor) {}

  /**
   * A list query.
   *
   * @param statuses statuses ({@code open} is active and stable), empty for all
   * @param severity one severity, or null
   * @param appId one application (checked by the caller of the service), or null
   * @param team a team filter value ({@code mine} or a team id), or null
   * @param startedFrom incidents started at or after, or null
   * @param startedTo incidents started before, or null
   * @param eventId incidents linking this alert event, or null
   * @param cursor the cursor of a previous page, or null
   * @param limit rows of the page
   */
  public record ListQuery(
      Set<String> statuses,
      @Nullable String severity,
      @Nullable Integer appId,
      @Nullable String team,
      @Nullable Instant startedFrom,
      @Nullable Instant startedTo,
      @Nullable UUID eventId,
      @Nullable String cursor,
      int limit) {}

  /**
   * A declaration.
   *
   * @param title the title (defaults to the alert's rule name when declared from an alert)
   * @param severity the severity (defaults from the alert: critical SEV2, warn SEV3)
   * @param appIds the linked applications (defaults to the alert's application)
   * @param commanderId the commander (defaults to the caller)
   * @param startedAt the start (defaults to the alert's time, else now)
   * @param impact the impact text, or null
   * @param customerImpactStart the customer impact start, or null
   * @param customerImpactEnd the customer impact end, or null
   * @param channelIds the channels to notify (at most 10)
   * @param alertEventId the alert event it is declared from, or null
   */
  public record Declaration(
      @Nullable String title,
      @Nullable String severity,
      @Nullable List<Integer> appIds,
      @Nullable UUID commanderId,
      @Nullable Instant startedAt,
      @Nullable String impact,
      @Nullable Instant customerImpactStart,
      @Nullable Instant customerImpactEnd,
      @Nullable List<UUID> channelIds,
      @Nullable UUID alertEventId) {}

  /**
   * A change; a null field keeps its value. An empty text clears it; {@code clear*} empties an
   * optional time.
   *
   * @param title the new title
   * @param severity the new severity
   * @param status the new status
   * @param commanderId the new commander
   * @param startedAt the new start
   * @param impact the new impact text
   * @param customerImpactStart the new customer impact start
   * @param clearCustomerImpactStart empties it
   * @param customerImpactEnd the new customer impact end
   * @param clearCustomerImpactEnd empties it
   * @param summary the new summary
   * @param rootCause the new root cause
   * @param postmortem the new postmortem
   * @param appIds the new visible applications (the hidden ones stay), or null
   * @param channelIds the new channels, or null
   */
  public record Update(
      @Nullable String title,
      @Nullable String severity,
      @Nullable String status,
      @Nullable UUID commanderId,
      @Nullable Instant startedAt,
      @Nullable String impact,
      @Nullable Instant customerImpactStart,
      boolean clearCustomerImpactStart,
      @Nullable Instant customerImpactEnd,
      boolean clearCustomerImpactEnd,
      @Nullable String summary,
      @Nullable String rootCause,
      @Nullable String postmortem,
      @Nullable List<Integer> appIds,
      @Nullable List<UUID> channelIds) {}

  /**
   * A linked alert as the caller sees it.
   *
   * @param row the linked alert
   * @param appName its application's name, or null (a server alert)
   */
  public record LinkedAlert(LinkedAlertRow row, @Nullable String appName) {}

  /**
   * A merged timeline.
   *
   * @param entries the entries in time order
   * @param window the window of the read-only sources
   * @param truncated whether a source or the merge hit its limit
   * @param appNames names of the applications the entries name
   */
  public record TimelineView(
      List<Entry> entries, Window window, boolean truncated, Map<Integer, String> appNames) {}

  /**
   * "What changed".
   *
   * @param changes nearest first
   * @param window the 60 minutes before the start
   * @param truncated whether the list hit its limit
   * @param appNames names of the applications the changes name
   */
  public record ChangesView(
      List<Change> changes, Window window, boolean truncated, Map<Integer, String> appNames) {}

  // --- reads
  // --------------------------------------------------------------------------------------

  /** A page of the incidents {@code p} may see, newest start first. */
  public Page list(ArgosPrincipal p, ListQuery q) {
    Filter f = filter(p, q.team(), q);
    IncidentRepository.Key after = decodeCursor(q.cursor());
    List<IncidentRow> rows = incidents.list(f, after, q.limit() + 1);
    boolean more = rows.size() > q.limit();
    List<IncidentRow> page = more ? rows.subList(0, q.limit()) : rows;
    Set<Integer> ids = new TreeSet<>();
    page.forEach(r -> ids.addAll(r.appIds()));
    Map<Integer, AppRef> apps = incidents.apps(ids);
    VisibleApps visible = access.visibility(p);
    List<View> out = new ArrayList<>(page.size());
    for (IncidentRow r : page) {
      out.add(view(r, apps, visible, Map.of()));
    }
    String next = null;
    if (more && !page.isEmpty()) {
      IncidentRow last = page.get(page.size() - 1);
      next = encodeCursor(new IncidentRepository.Key(last.startedAt(), last.id()));
    }
    return new Page(out, next);
  }

  /** The list header numbers of the incidents {@code p} may see (with a team filter). */
  public Stats stats(ArgosPrincipal p, @Nullable String team) {
    return incidents.stats(
        filter(p, team, new ListQuery(Set.of(), null, null, team, null, null, null, null, 1)),
        clock.instant());
  }

  /**
   * The incidents {@code p} may see that are active and stable now (the shell count; no team
   * filter, so that a filtered view never hides an outage).
   *
   * @return {active, stable}
   */
  public int[] openCounts(ArgosPrincipal p) {
    return incidents.openCounts(
        filter(p, null, new ListQuery(Set.of(), null, null, null, null, null, null, null, 1)));
  }

  /** One incident with its texts; 404 when it does not exist or is not visible. */
  public View get(ArgosPrincipal p, UUID id) {
    IncidentRow row = visibleRow(p, id);
    Map<Integer, AppRef> apps = incidents.apps(row.appIds());
    VisibleApps visible = access.visibility(p);
    View v = view(row, apps, visible, incidents.liveChannels(row.channelIds()));
    return new View(
        v.row(),
        v.apps(),
        v.restrictedApps(),
        v.channels(),
        incidents.teamNames(row.teamIds()),
        visibleEntities(p, visible, incidents.entities(id)));
  }

  /**
   * The affected entities {@code p} may see (ADR-0011 C-337): those the entity catalog shows it; an
   * entity the catalog no longer has only to users who see every application.
   */
  private List<EntityRef> visibleEntities(
      ArgosPrincipal p, VisibleApps visible, List<EntityRef> all) {
    if (all.isEmpty()) {
      return List.of();
    }
    EntityCatalog catalog = entities;
    List<EntityRef> out = new ArrayList<>();
    for (EntityRef e : all) {
      boolean known = catalog != null && catalog.kindOf(e.entityId()).isPresent();
      if (known ? catalog.canSee(p, e.entityId()) : visible.all()) {
        out.add(e);
      }
    }
    return out;
  }

  /** The users who may lead an incident. */
  public List<UserRef> commanders() {
    return incidents.commanders(MAX_COMMANDERS);
  }

  /** The linked alerts {@code p} may see, oldest first. */
  public List<LinkedAlert> alerts(ArgosPrincipal p, UUID id) {
    IncidentRow row = visibleRow(p, id);
    VisibleApps visible = access.visibility(p);
    boolean serverAlerts = visible.all() || teamVisible(p, row);
    List<LinkedAlertRow> rows = incidents.linkedAlerts(id, IncidentRules.MAX_ALERTS);
    Set<Integer> appIds = new TreeSet<>();
    rows.forEach(
        r -> {
          if (r.appId() != null) {
            appIds.add(r.appId());
          }
        });
    Map<Integer, AppRef> apps = incidents.apps(appIds);
    List<LinkedAlert> out = new ArrayList<>();
    for (LinkedAlertRow r : rows) {
      if (r.appId() == null ? !serverAlerts : !visible.contains(r.appId())) {
        continue;
      }
      AppRef app = r.appId() == null ? null : apps.get(r.appId());
      out.add(new LinkedAlert(r, app == null ? null : app.name()));
    }
    return out;
  }

  /** The merged timeline {@code p} may see. */
  public TimelineView timeline(ArgosPrincipal p, UUID id) {
    IncidentRow row = visibleRow(p, id);
    VisibleApps visible = access.visibility(p);
    Instant now = clock.instant();
    Window w = IncidentRules.timelineWindow(row.startedAt(), row.resolvedAt(), now);
    List<Integer> apps = visibleApps(row, visible);
    List<TimelineRow> own = incidents.timeline(id, MAX_OWN_ROWS);
    List<AlertTransitionRow> alerts =
        sources.linkedAlertTransitions(id, w.from(), w.to(), MAX_ALERT_TRANSITIONS);
    List<EventRow> events =
        sources.events(apps, true, Set.of(), w.from(), w.to(), false, MAX_EVENTS);
    var commands = sources.commands(apps, w.from(), w.to(), MAX_COMMANDS);
    List<UUID> linked = new ArrayList<>();
    for (LinkedAlertRow a : incidents.linkedAlerts(id, IncidentRules.MAX_ALERTS)) {
      linked.add(a.eventId());
    }
    var captures = sources.captures(linked, MAX_CAPTURES);
    Map<UUID, String> names = incidents.userNames(IncidentTimeline.namedUsers(own));
    List<Entry> entries =
        IncidentTimeline.merge(
            new IncidentTimeline.Sources(own, alerts, events, commands, captures, names),
            visible,
            teamVisible(p, row));
    boolean truncated =
        own.size() >= MAX_OWN_ROWS
            || alerts.size() >= MAX_ALERT_TRANSITIONS
            || events.size() >= MAX_EVENTS
            || commands.size() >= MAX_COMMANDS
            || captures.size() >= MAX_CAPTURES
            || entries.size() >= IncidentTimeline.MAX_ENTRIES;
    Set<Integer> named = new TreeSet<>();
    entries.forEach(
        e -> {
          if (e.appId() != null) {
            named.add(e.appId());
          }
        });
    return new TimelineView(entries, w, truncated, names(named));
  }

  /** "What changed" in the hour before the incident's start, as {@code p} may see it. */
  public ChangesView changes(ArgosPrincipal p, UUID id) {
    IncidentRow row = visibleRow(p, id);
    VisibleApps visible = access.visibility(p);
    Window w = IncidentRules.changesWindow(row.startedAt());
    List<Integer> apps = visibleApps(row, visible);
    // The window end is inclusive for changes at the very start: read up to one millisecond after.
    Instant end = w.to().plusMillis(1);
    List<EventRow> events =
        sources.events(
            apps,
            true,
            IncidentChanges.EVENT_TYPES,
            w.from(),
            end,
            true,
            IncidentChanges.MAX_CHANGES * 4);
    List<EventRow> kept = new ArrayList<>();
    for (EventRow e : events) {
      // Server rows: only the emergency retention is a change for the incident.
      if (e.appId() == null && !"retention_emergency".equals(e.type())) {
        continue;
      }
      kept.add(e);
    }
    List<AlertTransitionRow> disks =
        sources.firingOfMetrics(
            apps,
            visible.all(),
            IncidentChanges.DISK_METRICS,
            w.from(),
            end,
            IncidentChanges.MAX_CHANGES);
    List<Change> changes = IncidentChanges.of(kept, disks, w.to());
    Set<Integer> named = new TreeSet<>();
    changes.forEach(
        c -> {
          if (c.appId() != null) {
            named.add(c.appId());
          }
        });
    return new ChangesView(changes, w, changes.size() >= IncidentChanges.MAX_CHANGES, names(named));
  }

  /** The postmortem draft (plain text with Markdown headings) for the editor. */
  public String postmortemDraft(ArgosPrincipal p, UUID id) {
    return PostmortemWriter.draft(postmortemInput(p, id));
  }

  /** The Markdown document of the incident. */
  public String postmortemMarkdown(ArgosPrincipal p, UUID id) {
    return PostmortemWriter.markdown(postmortemInput(p, id));
  }

  /** The {@code INC-<n>} name of a visible incident (download file names). */
  public String name(ArgosPrincipal p, UUID id) {
    return IncidentRules.name(visibleRow(p, id).number());
  }

  private PostmortemWriter.Input postmortemInput(ArgosPrincipal p, UUID id) {
    View v = get(p, id);
    TimelineView t = timeline(p, id);
    List<LinkedAlert> alerts = alerts(p, id);
    ChangesView c = changes(p, id);
    Map<Integer, String> appNames = new LinkedHashMap<>(t.appNames());
    appNames.putAll(c.appNames());
    v.apps().forEach(a -> appNames.put(a.id(), a.name()));
    for (LinkedAlert a : alerts) {
      if (a.row().appId() != null && a.appName() != null) {
        appNames.put(a.row().appId(), a.appName());
      }
    }
    return new PostmortemWriter.Input(
        v.row(),
        v.apps(),
        v.restrictedApps(),
        t.entries(),
        alerts.stream().map(LinkedAlert::row).toList(),
        c.changes(),
        appNames,
        zone,
        clock.instant());
  }

  // --- declaration
  // --------------------------------------------------------------------------------

  /**
   * Declares an incident.
   *
   * @throws ApiException 400 {@code invalid_request} for an invalid field, 404 {@code not_found}
   *     for an application or alert event the caller may not see, 403 {@code forbidden} for an
   *     incident without an application by a caller without every application, 400 {@code
   *     limit_exceeded} ({@code incidents: too_many_open}) at {@value IncidentRules#MAX_OPEN}
   *     incidents that are not resolved
   */
  public View declare(ArgosPrincipal p, Actor actor, Declaration d) {
    Instant now = clock.instant();
    AlertEventRef event = null;
    if (d.alertEventId() != null) {
      event = incidents.alertEvent(d.alertEventId()).orElseThrow(this::notFound);
      if (!access.visibility(p).containsOrAll(event.appId())) {
        throw notFound();
      }
    }
    String title =
        IncidentRules.title(
            d.title() != null ? d.title() : event == null ? null : event.ruleName());
    Severity severity;
    if (d.severity() != null) {
      severity = Severity.parse("severity", d.severity());
    } else if (event != null) {
      severity = Severity.ofAlert(event.severity());
    } else {
      throw invalid("severity", "required");
    }
    List<Integer> appIds = new ArrayList<>();
    if (d.appIds() != null) {
      appIds.addAll(new LinkedHashSet<>(d.appIds()));
    }
    if (appIds.isEmpty() && event != null && event.appId() != null) {
      appIds.add(event.appId());
    }
    checkApps(p, appIds);
    if (appIds.isEmpty()) {
      access.requireAll(p);
    }
    UUID commander = d.commanderId() != null ? d.commanderId() : p.userId();
    checkCommander(commander, appIds);
    List<UUID> channels = channels(d.channelIds());
    Instant startedAt =
        IncidentRules.startedAt(
            d.startedAt() != null ? d.startedAt() : event != null ? event.ts() : now, now);
    if (startedAt.isAfter(now)) {
      startedAt = now;
    }
    String impact = emptyToNull(IncidentRules.text("impact", d.impact(), IncidentRules.MAX_IMPACT));
    checkCustomerImpact(d.customerImpactStart(), d.customerImpactEnd());
    UUID id = UUID.randomUUID();
    ObjectNode declared = JSON.createObjectNode();
    declared.put("severity", severity.name());
    declared.put("source", event == null ? "manual" : "alert");
    if (event != null) {
      declared.put("event_id", event.id().toString());
    }
    AlertLink link =
        event == null
            ? null
            : new AlertLink(
                event.id(), event.ts(), event.ruleId(), event.appId(), false, p.userId());
    NewIncident n =
        new NewIncident(
            id,
            title,
            severity.name(),
            commander,
            p.userId(),
            event == null ? "manual" : "alert",
            event == null ? null : event.id(),
            startedAt,
            impact,
            d.customerImpactStart(),
            d.customerImpactEnd(),
            appIds,
            channels,
            new TimelineInsert(
                UUID.randomUUID(), now, "declared", null, json(declared), p.userId()),
            link);
    long number =
        incidents
            .insert(n, IncidentRules.MAX_OPEN)
            .orElseThrow(
                () ->
                    new ApiException(
                            ErrorCode.LIMIT_EXCEEDED, "At most 100 incidents can be open at a time")
                        .detail("incidents", "too_many_open"));
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("severity", severity.name());
    after.put("source", event == null ? "manual" : "alert");
    after.put("app_ids", appIds);
    after.put("commander_id", commander.toString());
    after.put("channel_ids", channels.stream().map(UUID::toString).toList());
    after.put("title_chars", title.length());
    if (event != null) {
      after.put("alert_event_id", event.id().toString());
    }
    audit.record(
        AuditEvent.INCIDENT_DECLARED,
        actor,
        target(id, number),
        AuditResult.success(),
        null,
        after);
    notifier.submit(id, IncidentNotifier.Reason.DECLARED, null);
    counter("declared", event == null ? "manual" : "alert").increment();
    return get(p, id);
  }

  // --- changes
  // ------------------------------------------------------------------------------------

  /**
   * Changes an incident.
   *
   * @throws ApiException 404 when it does not exist or is not visible (or a new application is not
   *     visible), 400 {@code invalid_request} for an invalid field, 409 {@code invalid_state}
   *     ({@code status: not_allowed}, {@code reopen_window_passed}, {@code conflict}), 400 {@code
   *     limit_exceeded} ({@code incidents: too_many_open}) for a reopening at the limit
   */
  public View update(ArgosPrincipal p, Actor actor, UUID id, Update c) {
    IncidentRow row = visibleRow(p, id);
    Instant now = clock.instant();
    VisibleApps visible = access.visibility(p);
    Map<String, Object> before = new LinkedHashMap<>();
    Map<String, Object> after = new LinkedHashMap<>();
    List<TimelineInsert> rows = new ArrayList<>();
    String title = null;
    if (c.title() != null) {
      String t = IncidentRules.title(c.title());
      if (!t.equals(row.title())) {
        title = t;
        before.put("title_chars", row.title().length());
        after.put("title_chars", t.length());
      }
    }
    String severity = null;
    if (c.severity() != null) {
      Severity s = Severity.parse("severity", c.severity());
      if (!s.name().equals(row.severity())) {
        severity = s.name();
        before.put("severity", row.severity());
        after.put("severity", severity);
        rows.add(auto(now, "severity", row.severity(), severity, p.userId()));
      }
    }
    String status = null;
    Instant stableAt = null;
    Instant resolvedAt = null;
    boolean clearResolved = false;
    if (c.status() != null) {
      Status from = Status.of(row.status());
      Status to = Status.parse("status", c.status());
      switch (IncidentRules.transition(from, to, row.resolvedAt(), now)) {
        case SAME -> {}
        case NOT_ALLOWED ->
            throw new ApiException(
                    ErrorCode.INVALID_STATE, "A resolved incident can only be reopened (active)")
                .detail("status", "not_allowed");
        case REOPEN_WINDOW_PASSED ->
            throw new ApiException(
                    ErrorCode.INVALID_STATE,
                    "A resolved incident can be reopened within 7 days of its resolution")
                .detail("status", "reopen_window_passed");
        case ALLOWED -> {
          status = to.wire();
          if (to == Status.STABLE) {
            stableAt = now;
          } else if (to == Status.RESOLVED) {
            resolvedAt = now;
          } else if (from == Status.RESOLVED) {
            clearResolved = true;
          }
          before.put("status", row.status());
          after.put("status", status);
          rows.add(auto(now, "status", row.status(), status, p.userId()));
        }
      }
    }
    UUID commander = null;
    if (c.commanderId() != null && !c.commanderId().equals(row.commanderId())) {
      checkCommander(c.commanderId(), row.appIds());
      commander = c.commanderId();
      before.put("commander_id", row.commanderId() == null ? null : row.commanderId().toString());
      after.put("commander_id", commander.toString());
      rows.add(
          auto(
              now,
              "commander",
              row.commanderId() == null ? null : row.commanderId().toString(),
              commander.toString(),
              p.userId()));
    }
    Instant startedAt = null;
    if (c.startedAt() != null && !c.startedAt().equals(row.startedAt())) {
      startedAt = IncidentRules.startedAt(c.startedAt(), now);
      Instant end = resolvedAt != null ? resolvedAt : clearResolved ? null : row.resolvedAt();
      if (end != null && startedAt.isAfter(end)) {
        throw invalid("started_at", "after_resolution");
      }
      before.put("started_at", row.startedAt().toString());
      after.put("started_at", startedAt.toString());
    }
    String impact =
        changedText("impact", c.impact(), row.impact(), IncidentRules.MAX_IMPACT, before, after);
    String summary =
        changedText(
            "summary", c.summary(), row.summary(), IncidentRules.MAX_LONG_TEXT, before, after);
    String rootCause =
        changedText(
            "root_cause",
            c.rootCause(),
            row.rootCause(),
            IncidentRules.MAX_LONG_TEXT,
            before,
            after);
    String postmortem =
        changedText(
            "postmortem",
            c.postmortem(),
            row.postmortem(),
            IncidentRules.MAX_LONG_TEXT,
            before,
            after);
    Instant cis = c.clearCustomerImpactStart() ? null : c.customerImpactStart();
    Instant cie = c.clearCustomerImpactEnd() ? null : c.customerImpactEnd();
    Instant newStart =
        c.clearCustomerImpactStart() ? null : cis != null ? cis : row.customerImpactStart();
    Instant newEnd =
        c.clearCustomerImpactEnd() ? null : cie != null ? cie : row.customerImpactEnd();
    if (!Objects.equals(newStart, row.customerImpactStart())
        || !Objects.equals(newEnd, row.customerImpactEnd())) {
      checkCustomerImpact(newStart, newEnd);
      before.put("customer_impact", row.customerImpactStart() + "/" + row.customerImpactEnd());
      after.put("customer_impact", newStart + "/" + newEnd);
    }
    List<Integer> appIds = null;
    if (c.appIds() != null) {
      Set<Integer> requested = new LinkedHashSet<>(c.appIds());
      List<Integer> hidden = new ArrayList<>();
      for (Integer app : row.appIds()) {
        if (!visible.contains(app)) {
          hidden.add(app);
        }
      }
      List<Integer> added = new ArrayList<>();
      for (Integer app : requested) {
        if (!row.appIds().contains(app)) {
          added.add(app);
        }
      }
      checkApps(p, added);
      List<Integer> next = new ArrayList<>(hidden);
      for (Integer app : requested) {
        if (!next.contains(app)) {
          next.add(app);
        }
      }
      if (next.size() > IncidentRules.MAX_APPS) {
        throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "At most 20 applications")
            .detail("app_ids", "too_many");
      }
      if (next.isEmpty()) {
        access.requireAll(p);
      }
      List<Integer> removed = new ArrayList<>();
      for (Integer app : row.appIds()) {
        if (!next.contains(app)) {
          removed.add(app);
        }
      }
      if (!added.isEmpty() || !removed.isEmpty()) {
        appIds = next.stream().sorted().toList();
        before.put("app_ids", row.appIds());
        after.put("app_ids", appIds);
        ObjectNode d = JSON.createObjectNode();
        ArrayNode a = d.putArray("added");
        added.forEach(a::add);
        ArrayNode r = d.putArray("removed");
        removed.forEach(r::add);
        rows.add(new TimelineInsert(UUID.randomUUID(), now, "apps", null, json(d), p.userId()));
      }
    }
    List<UUID> channelIds = null;
    if (c.channelIds() != null) {
      List<UUID> next = channels(c.channelIds());
      if (!next.equals(row.channelIds())) {
        channelIds = next;
        before.put("channel_ids", row.channelIds().stream().map(UUID::toString).toList());
        after.put("channel_ids", next.stream().map(UUID::toString).toList());
      }
    }
    if (after.isEmpty()) {
      return get(p, id);
    }
    Patch patch =
        new Patch(
            title,
            severity,
            status,
            commander,
            startedAt,
            stableAt,
            resolvedAt,
            clearResolved,
            impact,
            cis,
            c.clearCustomerImpactStart(),
            cie,
            c.clearCustomerImpactEnd(),
            summary,
            rootCause,
            postmortem,
            appIds,
            channelIds);
    ApplyResult r =
        incidents.apply(
            id,
            row.status(),
            patch,
            p.userId(),
            now,
            rows,
            IncidentRules.MAX_OPEN,
            IncidentRules.MAX_AUTO_ROWS);
    switch (r) {
      case NOT_FOUND -> throw notFound();
      case CONFLICT ->
          throw new ApiException(
                  ErrorCode.INVALID_STATE,
                  "The incident was changed by someone else; reload it and try again")
              .detail("status", "conflict");
      case OPEN_LIMIT ->
          throw new ApiException(
                  ErrorCode.LIMIT_EXCEEDED, "At most 100 incidents can be open at a time")
              .detail("incidents", "too_many_open");
      default -> {}
    }
    audit.record(
        AuditEvent.INCIDENT_UPDATED,
        actor,
        target(id, row.number()),
        AuditResult.success(),
        before,
        after);
    if (status != null) {
      notifier.submit(id, IncidentNotifier.Reason.STATUS, row.status());
    } else if (severity != null) {
      notifier.submit(id, IncidentNotifier.Reason.SEVERITY, row.severity());
    }
    return get(p, id);
  }

  /** Deletes an incident (administrators); 404 when it does not exist. */
  public void delete(ArgosPrincipal p, Actor actor, UUID id) {
    IncidentRow row = visibleRow(p, id);
    if (!incidents.delete(id)) {
      throw notFound();
    }
    Map<String, Object> before = new LinkedHashMap<>();
    before.put("severity", row.severity());
    before.put("status", row.status());
    before.put("app_ids", row.appIds());
    before.put("alerts", row.alertCount());
    before.put("notes", row.noteCount());
    audit.record(
        AuditEvent.INCIDENT_DELETED,
        actor,
        target(id, row.number()),
        AuditResult.success(),
        before,
        null);
  }

  // --- notes
  // --------------------------------------------------------------------------------------

  /**
   * Adds a note.
   *
   * @param ts the note's time, or null for now
   * @throws ApiException 404, 400 {@code invalid_request}, 400 {@code limit_exceeded} ({@code
   *     notes: too_many})
   */
  public TimelineRow addNote(
      ArgosPrincipal p, Actor actor, UUID id, String text, @Nullable Instant ts) {
    IncidentRow row = visibleRow(p, id);
    Instant now = clock.instant();
    String note = IncidentRules.note(text);
    Instant at = ts == null ? now : IncidentRules.noteTime(ts, row.startedAt(), now);
    TimelineInsert insert =
        new TimelineInsert(UUID.randomUUID(), at, "note", note, null, p.userId());
    switch (incidents.addNote(id, insert, IncidentRules.MAX_NOTES)) {
      case NOT_FOUND -> throw notFound();
      case LIMIT ->
          throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "At most 1,000 notes per incident")
              .detail("notes", "too_many");
      default -> {}
    }
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("change", "note_added");
    after.put("note_chars", note.length());
    audit.record(
        AuditEvent.INCIDENT_UPDATED,
        actor,
        target(id, row.number()),
        AuditResult.success(),
        null,
        after);
    return incidents.timelineRow(id, insert.id()).orElseThrow(this::notFound);
  }

  /**
   * Deletes a note (its author or an administrator).
   *
   * @throws ApiException 404 when the incident or the note does not exist, 403 {@code not_owner}
   */
  public void deleteNote(ArgosPrincipal p, Actor actor, UUID id, UUID noteId) {
    IncidentRow row = visibleRow(p, id);
    TimelineRow note =
        incidents
            .timelineRow(id, noteId)
            .filter(n -> "note".equals(n.kind()))
            .orElseThrow(this::notFound);
    if (!p.hasRole(Role.ADMIN) && !p.userId().equals(note.authorId())) {
      throw new ApiException(
          ErrorCode.NOT_OWNER, "Only its author or an administrator deletes a note");
    }
    if (!incidents.deleteNote(id, noteId)) {
      throw notFound();
    }
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("change", "note_deleted");
    audit.record(
        AuditEvent.INCIDENT_UPDATED,
        actor,
        target(id, row.number()),
        AuditResult.success(),
        null,
        after);
  }

  // --- linked alerts
  // ------------------------------------------------------------------------------

  /**
   * Links an alert (idempotent).
   *
   * @throws ApiException 404 for an incident or alert event the caller may not see, 400 {@code
   *     limit_exceeded} ({@code alerts: too_many})
   */
  public void attach(ArgosPrincipal p, Actor actor, UUID id, UUID eventId) {
    IncidentRow row = visibleRow(p, id);
    AlertEventRef event = incidents.alertEvent(eventId).orElseThrow(this::notFound);
    if (!access.visibility(p).containsOrAll(event.appId())) {
      throw notFound();
    }
    Instant now = clock.instant();
    AttachResult r =
        incidents.attach(
            id,
            new AlertLink(event.id(), event.ts(), event.ruleId(), event.appId(), false, p.userId()),
            attachRow(now, event, false, p.userId()),
            IncidentRules.MAX_ALERTS,
            IncidentRules.MAX_AUTO_ROWS);
    switch (r) {
      case NOT_FOUND -> throw notFound();
      case LIMIT ->
          throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "At most 500 alerts per incident")
              .detail("alerts", "too_many");
      case ALREADY -> {
        return;
      }
      default -> {}
    }
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("change", "alert_attached");
    after.put("event_id", eventId.toString());
    audit.record(
        AuditEvent.INCIDENT_UPDATED,
        actor,
        target(id, row.number()),
        AuditResult.success(),
        null,
        after);
  }

  /** Unlinks an alert; 404 when it is not linked or not visible. */
  public void detach(ArgosPrincipal p, Actor actor, UUID id, UUID eventId) {
    IncidentRow row = visibleRow(p, id);
    VisibleApps visible = access.visibility(p);
    LinkedAlertRow linked =
        incidents.linkedAlerts(id, IncidentRules.MAX_ALERTS).stream()
            .filter(a -> a.eventId().equals(eventId))
            .findFirst()
            .orElseThrow(this::notFound);
    if (!visible.containsOrAll(linked.appId())) {
      throw notFound();
    }
    Instant now = clock.instant();
    ObjectNode d = JSON.createObjectNode();
    d.put("event_id", eventId.toString());
    d.put("rule_id", linked.ruleId().toString());
    if (linked.appId() != null) {
      d.put("app_id", linked.appId());
    }
    if (!incidents.detach(
        id,
        eventId,
        new TimelineInsert(UUID.randomUUID(), now, "alert_detached", null, json(d), p.userId()),
        IncidentRules.MAX_AUTO_ROWS)) {
      throw notFound();
    }
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("change", "alert_detached");
    after.put("event_id", eventId.toString());
    audit.record(
        AuditEvent.INCIDENT_UPDATED,
        actor,
        target(id, row.number()),
        AuditResult.success(),
        null,
        after);
  }

  // --- the alert engine
  // ---------------------------------------------------------------------------

  /**
   * One alert transition from the engine (called off its evaluation thread; never throws). An alert
   * of an application follows {@link #onAlertTransition(UUID, Instant, UUID, String, Integer,
   * String, String, String, boolean)}. An alert without an application (ADR-0011 C-337, docs/27
   * section 3.4: a {@code metric_query} rule about a host, a Kafka cluster, a network device, a
   * database, or a server rule that does not watch Argos itself):
   *
   * <ul>
   *   <li>a new FIRING attaches to the newest open incident without application that links an alert
   *       of the same rule (three brokers down under one rule make one incident), adding the teams
   *       the engine sent it to and the entities its group names;
   *   <li>else a critical firing of a rule with {@code declare_incident = on_critical} declares an
   *       incident (SEV2, source {@code auto}, title {@code <rule name>: <group>} of at most 128
   *       characters) with the channels and teams the engine sent it to and the affected entities;
   *   <li>a firing an inhibition held joins the open incidents of the firing that inhibits it and
   *       declares nothing; one a maintenance window held does nothing; Argos's own rules ({@code
   *       argos_*}, agent token expiry) never do anything.
   * </ul>
   */
  public void onAlertTransition(AlertTransition t) {
    if (t == null) {
      return;
    }
    if (t.appId() != null) {
      onAlertTransition(
          t.eventId(),
          t.ts(),
          t.ruleId(),
          t.ruleName(),
          t.appId(),
          t.fromState(),
          t.toState(),
          t.severity(),
          t.declareIncident());
      return;
    }
    if (t.selfRule() || !"FIRING".equals(t.toState()) || t.maintenanceId() != null) {
      return;
    }
    boolean newFiring = t.fromState() == null || !Set.of("FIRING", "ACKED").contains(t.fromState());
    boolean declare = t.declareIncident() && "critical".equals(t.severity()) && t.heldBy() == null;
    if (!newFiring && !declare) {
      return;
    }
    alertLock.lock();
    try {
      Instant now = clock.instant();
      AlertEventRef event =
          new AlertEventRef(
              t.eventId(), t.ts(), t.ruleId(), t.ruleName(), null, t.severity(), "FIRING");
      List<EntityRef> affected = entityRefs(t.entityIds());
      List<UUID> open =
          t.heldBy() != null
              ? incidents.openWithEvent(t.heldBy())
              : incidents.openWithRule(t.ruleId());
      if (!open.isEmpty()) {
        if (!newFiring) {
          // An escalation of an alert that fired before: its FIRING event is the linked one.
          return;
        }
        UUID incident = open.get(0);
        AttachResult r =
            incidents.attach(
                incident,
                new AlertLink(t.eventId(), t.ts(), t.ruleId(), null, true, null),
                attachRow(now, event, true, null, t.group(), affected),
                IncidentRules.MAX_ALERTS,
                IncidentRules.MAX_AUTO_ROWS);
        if (r == AttachResult.ATTACHED) {
          incidents.addAffected(incident, incidentTeams(t.teamIds(), affected), affected);
        }
        return;
      }
      if (declare) {
        autoDeclareAppless(event, t, affected, now);
      }
    } catch (RuntimeException e) {
      LOG.warn(
          "The alert transition {} was not applied to incidents: {}",
          t.eventId(),
          e.getClass().getSimpleName());
    } finally {
      alertLock.unlock();
    }
  }

  /** Declares an incident from an alert without an application (ADR-0011 C-337). */
  private void autoDeclareAppless(
      AlertEventRef event, AlertTransition t, List<EntityRef> affected, Instant now) {
    String title = applessTitle(t.ruleName(), t.group(), t.targetName());
    UUID id = UUID.randomUUID();
    ObjectNode declared = JSON.createObjectNode();
    declared.put("severity", Severity.SEV2.name());
    declared.put("source", "auto");
    declared.put("event_id", event.id().toString());
    affectedDetail(declared, t.group(), affected);
    // The channels the engine sent the firing to that still exist, at most 10 (C-337).
    List<UUID> teams = incidentTeams(t.teamIds(), affected);
    Map<UUID, String> live = incidents.liveChannels(t.channelIds());
    List<UUID> channels = new ArrayList<>();
    for (UUID c : t.channelIds()) {
      if (live.containsKey(c)
          && !channels.contains(c)
          && channels.size() < IncidentRules.MAX_CHANNELS) {
        channels.add(c);
      }
    }
    Instant startedAt = event.ts().isAfter(now) ? now : event.ts();
    NewIncident n =
        new NewIncident(
            id,
            title,
            Severity.SEV2.name(),
            null,
            null,
            "auto",
            event.id(),
            startedAt,
            null,
            null,
            null,
            List.of(),
            channels,
            new TimelineInsert(UUID.randomUUID(), now, "declared", null, json(declared), null),
            new AlertLink(event.id(), event.ts(), event.ruleId(), null, true, null),
            teams,
            affected);
    Optional<Long> number = incidents.insert(n, IncidentRules.MAX_OPEN);
    if (number.isEmpty()) {
      LOG.warn(
          "No incident was declared for alert {}: {} incidents are open",
          event.id(),
          IncidentRules.MAX_OPEN);
      counter("declare_skipped", "auto").increment();
      return;
    }
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("severity", Severity.SEV2.name());
    after.put("source", "auto");
    after.put("app_ids", List.of());
    after.put("team_ids", teams.stream().map(UUID::toString).toList());
    after.put("channel_count", channels.size());
    after.put("entity_count", affected.size());
    after.put("alert_event_id", event.id().toString());
    after.put("title_chars", title.length());
    audit.record(
        AuditEvent.INCIDENT_DECLARED,
        Actor.system(),
        target(id, number.get()),
        AuditResult.success(),
        null,
        after);
    notifier.submit(id, IncidentNotifier.Reason.DECLARED, null);
    counter("declared", "auto").increment();
  }

  /**
   * The title of an incident declared from an alert without application: {@code <rule name>:
   * <group>} ({@code k=v, k=v}), the rule's name alone without a group, at most {@value
   * #MAX_APPLESS_TITLE} characters, control characters dropped.
   */
  static String applessTitle(
      @Nullable String ruleName, Map<String, String> group, @Nullable String targetName) {
    String rule = ruleName == null || ruleName.isBlank() ? "Alert" : ruleName.strip();
    StringBuilder g = new StringBuilder();
    for (Map.Entry<String, String> e : group.entrySet()) {
      if (g.length() > 0) {
        g.append(", ");
      }
      g.append(e.getKey()).append('=').append(e.getValue());
    }
    if (g.length() == 0 && targetName != null && !targetName.isBlank()) {
      g.append(targetName.strip());
    }
    String text = g.length() == 0 ? rule : rule + ": " + g;
    StringBuilder out = new StringBuilder();
    text.codePoints()
        .filter(c -> !Character.isISOControl(c))
        .limit(MAX_APPLESS_TITLE)
        .forEach(out::appendCodePoint);
    String title = out.toString().strip();
    return title.isEmpty() ? "Alert" : title;
  }

  /**
   * The teams of an incident without an application (ADR-0011 C-337, docs/27 section 3.4, SEC-144):
   * those the engine sent the firing to, then the teams that own the affected entities (assigned to
   * them directly or through an application running on them) even when their notification settings
   * do not take this severity, so that they see the incident; at most {@link
   * IncidentRepository#MAX_TEAMS}.
   */
  private List<UUID> incidentTeams(List<UUID> notified, List<EntityRef> affected) {
    Set<UUID> teams = new LinkedHashSet<>(notified);
    EntityCatalog catalog = entities;
    if (catalog != null) {
      for (EntityRef e : affected) {
        catalog.teamsOf(e.entityId()).stream().sorted().forEach(teams::add);
      }
    }
    List<UUID> out = new ArrayList<>(teams);
    return out.size() > IncidentRepository.MAX_TEAMS
        ? List.copyOf(out.subList(0, IncidentRepository.MAX_TEAMS))
        : out;
  }

  /**
   * The affected entities of entity ids (kind and name from the catalog; unknown ones left out).
   */
  private List<EntityRef> entityRefs(List<Long> ids) {
    EntityCatalog catalog = entities;
    if (ids.isEmpty() || catalog == null) {
      return List.of();
    }
    Map<Long, EntityView> views = catalog.findAll(ids);
    List<EntityRef> out = new ArrayList<>();
    for (Long id : ids) {
      EntityView v = views.get(id);
      if (v != null) {
        out.add(new EntityRef(id, v.kind().key(), v.name()));
      }
    }
    return out;
  }

  /** The group text and entity ids of a timeline row (ADR-0011 C-337, docs/27 section 3.4.5). */
  private static void affectedDetail(
      ObjectNode d, Map<String, String> group, List<EntityRef> affected) {
    if (!group.isEmpty()) {
      StringBuilder g = new StringBuilder();
      for (Map.Entry<String, String> e : group.entrySet()) {
        if (g.length() > 0) {
          g.append(", ");
        }
        g.append(e.getKey()).append('=').append(e.getValue());
      }
      d.put("group", g.length() > 512 ? g.substring(0, 512) : g.toString());
    }
    if (!affected.isEmpty()) {
      ArrayNode ids = d.putArray("entity_ids");
      for (EntityRef e : affected) {
        ids.add(Long.toUnsignedString(e.entityId()));
      }
    }
  }

  /**
   * Whether {@code p} sees an incident without an application through one of its teams (ADR-0011
   * C-337, SEC-144).
   */
  private boolean teamVisible(@Nullable ArgosPrincipal p, IncidentRow row) {
    if (p == null || !row.appIds().isEmpty() || row.teamIds().isEmpty()) {
      return false;
    }
    List<UUID> mine = teams.teamsOf(p.userId());
    for (UUID t : row.teamIds()) {
      if (mine.contains(t)) {
        return true;
      }
    }
    return false;
  }

  /**
   * The teams whose incidents without an application {@code p} sees in a list (ADR-0011 C-337):
   * none to add for a caller who sees every application without a team filter (it sees all of
   * them); its own teams otherwise ({@code mine} too); a team id narrows to that team, for a member
   * or a caller who sees every application.
   */
  private Set<UUID> applessTeams(@Nullable ArgosPrincipal p, @Nullable String team) {
    if (p == null) {
      return Set.of();
    }
    boolean filtered = team != null && !team.isBlank();
    boolean all = access.visibility(p).all();
    if (!filtered && all) {
      return Set.of();
    }
    UUID teamId = filtered ? TeamDirectory.parse(team) : null;
    if (teamId != null && all) {
      return Set.of(teamId);
    }
    Set<UUID> mine = new LinkedHashSet<>(teams.teamsOf(p.userId()));
    if (teamId != null) {
      return mine.contains(teamId) ? Set.of(teamId) : Set.of();
    }
    return mine;
  }

  /**
   * One alert transition from the engine (called off its evaluation thread). A new FIRING alert of
   * an application attaches to every incident of that application that is not resolved (flagged
   * automatic); with {@code declareIncident} a critical firing attaches to the newest such incident
   * or, when there is none, declares one (source {@code auto}, SEV2, the rule's name, no
   * commander). Server alerts (no application) are left alone. Never throws.
   */
  public void onAlertTransition(
      UUID eventId,
      Instant ts,
      UUID ruleId,
      String ruleName,
      @Nullable Integer appId,
      @Nullable String fromState,
      String toState,
      @Nullable String severity,
      boolean declareIncident) {
    if (appId == null || !"FIRING".equals(toState)) {
      return;
    }
    boolean newFiring = fromState == null || !Set.of("FIRING", "ACKED").contains(fromState);
    boolean declare = declareIncident && "critical".equals(severity);
    if (!newFiring && !declare) {
      return;
    }
    alertLock.lock();
    try {
      List<UUID> open = incidents.openWithApp(appId);
      Instant now = clock.instant();
      AlertEventRef event =
          new AlertEventRef(eventId, ts, ruleId, ruleName, appId, severity, toState);
      if (!open.isEmpty()) {
        if (!newFiring) {
          // An escalation of an alert that fired before: its FIRING event is the linked one.
          return;
        }
        List<UUID> targets = declare ? List.of(open.get(0)) : open;
        for (UUID incident : targets) {
          incidents.attach(
              incident,
              new AlertLink(eventId, ts, ruleId, appId, true, null),
              attachRow(now, event, true, null),
              IncidentRules.MAX_ALERTS,
              IncidentRules.MAX_AUTO_ROWS);
        }
        return;
      }
      if (declare) {
        autoDeclare(event, now);
      }
    } catch (RuntimeException e) {
      LOG.warn(
          "The alert transition {} was not applied to incidents: {}",
          eventId,
          e.getClass().getSimpleName());
    } finally {
      alertLock.unlock();
    }
  }

  private void autoDeclare(AlertEventRef event, Instant now) {
    String title;
    try {
      title = IncidentRules.title(event.ruleName());
    } catch (ApiException e) {
      title = "Alert";
    }
    UUID id = UUID.randomUUID();
    ObjectNode declared = JSON.createObjectNode();
    declared.put("severity", Severity.SEV2.name());
    declared.put("source", "auto");
    declared.put("event_id", event.id().toString());
    Instant startedAt = event.ts().isAfter(now) ? now : event.ts();
    NewIncident n =
        new NewIncident(
            id,
            title,
            Severity.SEV2.name(),
            null,
            null,
            "auto",
            event.id(),
            startedAt,
            null,
            null,
            null,
            List.of(Objects.requireNonNull(event.appId())),
            List.of(),
            new TimelineInsert(UUID.randomUUID(), now, "declared", null, json(declared), null),
            new AlertLink(event.id(), event.ts(), event.ruleId(), event.appId(), true, null));
    Optional<Long> number = incidents.insert(n, IncidentRules.MAX_OPEN);
    if (number.isEmpty()) {
      LOG.warn(
          "No incident was declared for alert {}: {} incidents are open",
          event.id(),
          IncidentRules.MAX_OPEN);
      counter("declare_skipped", "auto").increment();
      return;
    }
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("severity", Severity.SEV2.name());
    after.put("source", "auto");
    after.put("app_ids", n.appIds());
    after.put("alert_event_id", event.id().toString());
    after.put("title_chars", title.length());
    audit.record(
        AuditEvent.INCIDENT_DECLARED,
        Actor.system(),
        target(id, number.get()),
        AuditResult.success(),
        null,
        after);
    notifier.submit(id, IncidentNotifier.Reason.DECLARED, null);
    counter("declared", "auto").increment();
  }

  // --- helpers
  // ------------------------------------------------------------------------------------

  /** The list filter of {@code p}: its visibility narrowed by a team filter, and the query. */
  private Filter filter(ArgosPrincipal p, @Nullable String team, ListQuery q) {
    VisibleApps visible = teams.visibility(p, team);
    boolean filtered = team != null && !team.isBlank();
    Set<String> statuses = new TreeSet<>();
    for (String s : q.statuses()) {
      if ("open".equals(s)) {
        statuses.add("active");
        statuses.add("stable");
      } else {
        statuses.add(s);
      }
    }
    return new Filter(
        visible.all() ? null : visible.ids(),
        visible.all() && !filtered,
        statuses,
        q.severity(),
        q.appId(),
        q.startedFrom(),
        q.startedTo(),
        q.eventId(),
        q.appId() == null ? applessTeams(p, team) : Set.of());
  }

  private IncidentRow visibleRow(ArgosPrincipal p, UUID id) {
    if (p == null) {
      throw new ApiException(ErrorCode.UNAUTHENTICATED);
    }
    IncidentRow row = incidents.find(id).orElseThrow(this::notFound);
    if (!IncidentRules.visible(access.visibility(p), row.appIds()) && !teamVisible(p, row)) {
      throw notFound();
    }
    return row;
  }

  private View view(
      IncidentRow r, Map<Integer, AppRef> apps, VisibleApps visible, Map<UUID, String> channels) {
    List<AppRef> shown = new ArrayList<>();
    int restricted = 0;
    for (Integer id : r.appIds()) {
      AppRef a = apps.get(id);
      if (a != null && visible.contains(id)) {
        shown.add(a);
      } else {
        restricted++;
      }
    }
    return new View(r, shown, restricted, channels);
  }

  private static List<Integer> visibleApps(IncidentRow row, VisibleApps visible) {
    List<Integer> out = new ArrayList<>();
    for (Integer app : row.appIds()) {
      if (visible.contains(app)) {
        out.add(app);
      }
    }
    return out;
  }

  private Map<Integer, String> names(Set<Integer> ids) {
    Map<Integer, String> out = new LinkedHashMap<>();
    incidents.apps(ids).forEach((id, a) -> out.put(id, a.name()));
    return out;
  }

  /**
   * The applications of a declaration or change: at most {@value IncidentRules#MAX_APPS}, each one
   * the caller may see (404 otherwise, C-276) and that exists and is not deleted (400).
   */
  private void checkApps(ArgosPrincipal p, List<Integer> appIds) {
    if (appIds.size() > IncidentRules.MAX_APPS) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "At most 20 applications")
          .detail("app_ids", "too_many");
    }
    for (Integer app : appIds) {
      if (app == null) {
        throw invalid("app_ids", "invalid_value");
      }
      access.check(p, app);
    }
    if (appIds.isEmpty()) {
      return;
    }
    Map<Integer, AppRef> found = incidents.apps(appIds);
    for (Integer app : appIds) {
      AppRef a = found.get(app);
      if (a == null || a.deleted()) {
        throw invalid("app_ids", "not_found");
      }
    }
  }

  /**
   * A commander: an enabled, not deleted operator or administrator who may see the incident (one of
   * its applications, or every application for an incident without one).
   */
  private void checkCommander(UUID userId, List<Integer> appIds) {
    UserRef u = incidents.user(userId).orElseThrow(() -> invalid("commander_id", "not_found"));
    if (!u.active()) {
      throw invalid("commander_id", "inactive");
    }
    if (!"ADMIN".equals(u.role()) && !"OPERATOR".equals(u.role())) {
      throw invalid("commander_id", "role_too_low");
    }
    boolean sees =
        appIds.isEmpty()
            ? u.seesAll()
            : u.seesAll() || appIds.stream().anyMatch(a -> access.canUserSeeApp(userId, a));
    if (!sees) {
      throw invalid("commander_id", "no_access");
    }
  }

  private List<UUID> channels(@Nullable List<UUID> ids) {
    if (ids == null || ids.isEmpty()) {
      return List.of();
    }
    List<UUID> distinct = new ArrayList<>(new LinkedHashSet<>(ids));
    if (distinct.size() > IncidentRules.MAX_CHANNELS) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "At most 10 channels")
          .detail("channel_ids", "too_many");
    }
    if (distinct.contains(null) || incidents.liveChannels(distinct).size() != distinct.size()) {
      throw invalid("channel_ids", "not_found");
    }
    return distinct;
  }

  private static void checkCustomerImpact(@Nullable Instant start, @Nullable Instant end) {
    if (start != null && end != null && end.isBefore(start)) {
      throw invalid("customer_impact_end", "before_start");
    }
  }

  /** A text change: the new value (empty: cleared) when it differs, else null. */
  private static @Nullable String changedText(
      String field,
      @Nullable String value,
      @Nullable String current,
      int max,
      Map<String, Object> before,
      Map<String, Object> after) {
    String v = IncidentRules.text(field, value, max);
    if (v == null) {
      return null;
    }
    String cur = current == null ? "" : current;
    if (v.equals(cur)) {
      return null;
    }
    before.put(field + "_chars", cur.length());
    after.put(field + "_chars", v.length());
    return v;
  }

  private static TimelineInsert auto(
      Instant now, String kind, @Nullable String from, String to, @Nullable UUID actor) {
    ObjectNode d = JSON.createObjectNode();
    if (from != null) {
      d.put("from", from);
    }
    d.put("to", to);
    return new TimelineInsert(UUID.randomUUID(), now, kind, null, json(d), actor);
  }

  private static TimelineInsert attachRow(
      Instant now, AlertEventRef event, boolean auto, @Nullable UUID actor) {
    return attachRow(now, event, auto, actor, Map.of(), List.of());
  }

  /** The {@code alert_attached} row with the group and affected entities (ADR-0011 C-337). */
  private static TimelineInsert attachRow(
      Instant now,
      AlertEventRef event,
      boolean auto,
      @Nullable UUID actor,
      Map<String, String> group,
      List<EntityRef> affected) {
    ObjectNode d = JSON.createObjectNode();
    d.put("event_id", event.id().toString());
    d.put("rule_id", event.ruleId().toString());
    if (event.appId() != null) {
      d.put("app_id", event.appId());
    }
    if (event.severity() != null) {
      d.put("severity", event.severity());
    }
    d.put("auto", auto);
    affectedDetail(d, group, affected);
    return new TimelineInsert(UUID.randomUUID(), now, "alert_attached", null, json(d), actor);
  }

  private static String json(ObjectNode node) {
    return JSON.writeValueAsString(node);
  }

  private static @Nullable String emptyToNull(@Nullable String s) {
    return s == null || s.isEmpty() ? null : s;
  }

  private static Target target(UUID id, long number) {
    return new Target("incident", id.toString(), IncidentRules.name(number));
  }

  private ApiException notFound() {
    return new ApiException(ErrorCode.NOT_FOUND);
  }

  private static ApiException invalid(String field, String reason) {
    return new ApiException(ErrorCode.INVALID_REQUEST, "The incident is invalid")
        .detail(field, reason);
  }

  private Counter counter(String what, String source) {
    return Counter.builder("argos.incidents")
        .description("Incident declarations by source (ADR-0010 C-285 (8))")
        .tag("event", what)
        .tag("source", source)
        .register(meters);
  }

  /** The cursor of a list page: the start and id of its last row, base64url. */
  static String encodeCursor(IncidentRepository.Key k) {
    String raw = k.startedAt().toString() + "|" + k.id();
    return Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(raw.getBytes(StandardCharsets.UTF_8));
  }

  /**
   * The position of a cursor, or null without one.
   *
   * @throws ApiException 400 {@code invalid_request} ({@code cursor: invalid})
   */
  static IncidentRepository.@Nullable Key decodeCursor(@Nullable String cursor) {
    if (cursor == null || cursor.isBlank()) {
      return null;
    }
    try {
      String raw =
          new String(Base64.getUrlDecoder().decode(cursor.strip()), StandardCharsets.UTF_8);
      int bar = raw.indexOf('|');
      if (bar < 0) {
        throw new IllegalArgumentException("no separator");
      }
      return new IncidentRepository.Key(
          Instant.parse(raw.substring(0, bar)), UUID.fromString(raw.substring(bar + 1)));
    } catch (IllegalArgumentException | DateTimeParseException e) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "The cursor is invalid")
          .detail("cursor", "invalid");
    }
  }
}
