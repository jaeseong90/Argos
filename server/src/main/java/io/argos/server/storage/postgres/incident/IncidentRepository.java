/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.incident;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * {@code incidents}, {@code incident_apps}, {@code incident_channels}, {@code incident_alerts} and
 * {@code incident_timeline} (PostgreSQL V026, ADR-0010 C-285 (8)). The limits that must hold under
 * concurrent requests (incidents not resolved, linked alerts, notes, automatic rows) are checked
 * here inside the writing transaction; every other rule is the service's ({@code
 * io.argos.server.incident.IncidentService}).
 */
@Repository
public class IncidentRepository {

  /** Seconds a statement may take. */
  static final int QUERY_TIMEOUT_SECONDS = 10;

  /** The advisory lock of declarations and reopenings (the limit of incidents not resolved). */
  private static final String OPEN_LOCK =
      "SELECT pg_advisory_xact_lock(hashtext('argos.incidents.open'))";

  /** Columns of an incident, {@code i} the incident, {@code c} its commander. */
  private static final String COLUMNS =
      "i.id, i.number, i.title, i.severity, i.status, i.commander_id,"
          + " COALESCE(c.display_name, c.username), i.declared_by,"
          + " COALESCE(d.display_name, d.username), i.source, i.source_event_id, i.started_at,"
          + " i.stable_at, i.resolved_at, i.impact, i.customer_impact_start,"
          + " i.customer_impact_end, i.created_at, i.updated_at,"
          + " COALESCE(u.display_name, u.username),"
          + " ARRAY(SELECT ia.app_id FROM argos.incident_apps ia WHERE ia.incident_id = i.id"
          + " ORDER BY ia.app_id),"
          + " ARRAY(SELECT ic.channel_id FROM argos.incident_channels ic"
          + " WHERE ic.incident_id = i.id ORDER BY ic.position, ic.channel_id),"
          + " (SELECT count(*) FROM argos.incident_alerts la WHERE la.incident_id = i.id),"
          + " (SELECT count(*) FROM argos.incident_timeline n WHERE n.incident_id = i.id"
          + " AND n.kind = 'note'),"
          // ADR-0011 C-337 (V046): the incident's teams.
          + " ARRAY(SELECT it.team_id FROM argos.incident_teams it WHERE it.incident_id = i.id"
          + " ORDER BY it.added_at, it.team_id)";

  /** The most teams of one incident (ADR-0011 C-337). */
  public static final int MAX_TEAMS = 20;

  /** The most affected entities of one incident (ADR-0011 C-337). */
  public static final int MAX_ENTITIES = 50;

  private static final String TEXT_COLUMNS = ", i.summary, i.root_cause, i.postmortem";

  private static final String FROM =
      " FROM argos.incidents i LEFT JOIN argos.users c ON c.id = i.commander_id"
          + " LEFT JOIN argos.users d ON d.id = i.declared_by"
          + " LEFT JOIN argos.users u ON u.id = i.updated_by";

  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;

  public IncidentRepository(DataSource dataSource) {
    JdbcTemplate t = new JdbcTemplate(dataSource);
    t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
    this.jdbc = t;
    TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    tx.setTimeout(QUERY_TIMEOUT_SECONDS);
    this.transactions = tx;
  }

  // --- rows
  // ---------------------------------------------------------------------------------------

  /**
   * One incident.
   *
   * @param id the incident
   * @param number the number of {@code INC-<number>}
   * @param title the title
   * @param severity {@code SEV1} to {@code SEV4}
   * @param status active, stable or resolved
   * @param commanderId the commander, or null (none, or a hard-deleted user)
   * @param commanderName the commander's display name, else user name, or null
   * @param declaredBy the declaring user, or null (automatic, or hard-deleted)
   * @param declaredByName that user's name, or null
   * @param source {@code manual}, {@code alert} or {@code auto}
   * @param sourceEventId the alert event it was declared from, or null
   * @param startedAt the start
   * @param stableAt when it last became stable, or null
   * @param resolvedAt when it was resolved (set exactly while resolved), or null
   * @param impact the impact description, or null
   * @param customerImpactStart the customer impact start, or null
   * @param customerImpactEnd the customer impact end, or null
   * @param createdAt the declaration
   * @param updatedAt the last change
   * @param updatedByName the name of the user of the last change, or null
   * @param appIds the linked applications, sorted
   * @param channelIds the channels picked at the declaration, in order
   * @param alertCount the linked alerts
   * @param noteCount the notes
   * @param summary the summary, or null (not read by lists)
   * @param rootCause the root cause, or null (not read by lists)
   * @param postmortem the postmortem text, or null (not read by lists)
   */
  public record IncidentRow(
      UUID id,
      long number,
      String title,
      String severity,
      String status,
      @Nullable UUID commanderId,
      @Nullable String commanderName,
      @Nullable UUID declaredBy,
      @Nullable String declaredByName,
      String source,
      @Nullable UUID sourceEventId,
      Instant startedAt,
      @Nullable Instant stableAt,
      @Nullable Instant resolvedAt,
      @Nullable String impact,
      @Nullable Instant customerImpactStart,
      @Nullable Instant customerImpactEnd,
      Instant createdAt,
      Instant updatedAt,
      @Nullable String updatedByName,
      List<Integer> appIds,
      List<UUID> channelIds,
      int alertCount,
      int noteCount,
      @Nullable String summary,
      @Nullable String rootCause,
      @Nullable String postmortem,
      List<UUID> teamIds) {

    public IncidentRow {
      appIds = appIds == null ? List.of() : List.copyOf(appIds);
      channelIds = channelIds == null ? List.of() : List.copyOf(channelIds);
      teamIds = teamIds == null ? List.of() : List.copyOf(teamIds);
    }

    /** An incident without teams (the form before ADR-0011 C-337). */
    public IncidentRow(
        UUID id,
        long number,
        String title,
        String severity,
        String status,
        @Nullable UUID commanderId,
        @Nullable String commanderName,
        @Nullable UUID declaredBy,
        @Nullable String declaredByName,
        String source,
        @Nullable UUID sourceEventId,
        Instant startedAt,
        @Nullable Instant stableAt,
        @Nullable Instant resolvedAt,
        @Nullable String impact,
        @Nullable Instant customerImpactStart,
        @Nullable Instant customerImpactEnd,
        Instant createdAt,
        Instant updatedAt,
        @Nullable String updatedByName,
        List<Integer> appIds,
        List<UUID> channelIds,
        int alertCount,
        int noteCount,
        @Nullable String summary,
        @Nullable String rootCause,
        @Nullable String postmortem) {
      this(
          id,
          number,
          title,
          severity,
          status,
          commanderId,
          commanderName,
          declaredBy,
          declaredByName,
          source,
          sourceEventId,
          startedAt,
          stableAt,
          resolvedAt,
          impact,
          customerImpactStart,
          customerImpactEnd,
          createdAt,
          updatedAt,
          updatedByName,
          appIds,
          channelIds,
          alertCount,
          noteCount,
          summary,
          rootCause,
          postmortem,
          List.of());
    }
  }

  /**
   * An affected entity of an incident (ADR-0011 C-337, V046 {@code incident_entities}).
   *
   * @param entityId the entity
   * @param kind its kind ({@code EntityKind} wire name) when it was added
   * @param name its display name when it was added
   */
  public record EntityRef(long entityId, String kind, String name) {}

  /**
   * A new incident.
   *
   * @param id its id
   * @param title the title
   * @param severity {@code SEV1} to {@code SEV4}
   * @param commanderId the commander, or null
   * @param declaredBy the declaring user, or null (automatic)
   * @param source {@code manual}, {@code alert} or {@code auto}
   * @param sourceEventId the alert event it was declared from, or null
   * @param startedAt the start
   * @param impact the impact description, or null
   * @param customerImpactStart the customer impact start, or null
   * @param customerImpactEnd the customer impact end, or null
   * @param appIds the linked applications
   * @param channelIds the picked channels, in order
   * @param declaredRow the automatic timeline row of the declaration
   * @param alert the alert linked at the declaration, or null
   */
  public record NewIncident(
      UUID id,
      String title,
      String severity,
      @Nullable UUID commanderId,
      @Nullable UUID declaredBy,
      String source,
      @Nullable UUID sourceEventId,
      Instant startedAt,
      @Nullable String impact,
      @Nullable Instant customerImpactStart,
      @Nullable Instant customerImpactEnd,
      List<Integer> appIds,
      List<UUID> channelIds,
      TimelineInsert declaredRow,
      @Nullable AlertLink alert,
      List<UUID> teamIds,
      List<EntityRef> entities) {

    public NewIncident {
      appIds = List.copyOf(appIds);
      channelIds = List.copyOf(channelIds);
      teamIds = teamIds == null ? List.of() : List.copyOf(teamIds);
      entities = entities == null ? List.of() : List.copyOf(entities);
    }

    /** A new incident without teams or affected entities. */
    public NewIncident(
        UUID id,
        String title,
        String severity,
        @Nullable UUID commanderId,
        @Nullable UUID declaredBy,
        String source,
        @Nullable UUID sourceEventId,
        Instant startedAt,
        @Nullable String impact,
        @Nullable Instant customerImpactStart,
        @Nullable Instant customerImpactEnd,
        List<Integer> appIds,
        List<UUID> channelIds,
        TimelineInsert declaredRow,
        @Nullable AlertLink alert) {
      this(
          id,
          title,
          severity,
          commanderId,
          declaredBy,
          source,
          sourceEventId,
          startedAt,
          impact,
          customerImpactStart,
          customerImpactEnd,
          appIds,
          channelIds,
          declaredRow,
          alert,
          List.of(),
          List.of());
    }
  }

  /**
   * A change of an incident: a null field keeps its value; {@code clear*} empties an optional one.
   *
   * @param title the new title
   * @param severity the new severity
   * @param status the new status
   * @param commanderId the new commander
   * @param startedAt the new start
   * @param stableAt the new stable time (with a status change to stable)
   * @param resolvedAt the new resolved time (with a status change to resolved)
   * @param clearResolvedAt empties resolved_at (a reopening)
   * @param impact the new impact text (empty string: cleared)
   * @param customerImpactStart the new customer impact start
   * @param clearCustomerImpactStart empties it
   * @param customerImpactEnd the new customer impact end
   * @param clearCustomerImpactEnd empties it
   * @param summary the new summary (empty string: cleared)
   * @param rootCause the new root cause (empty string: cleared)
   * @param postmortem the new postmortem (empty string: cleared)
   * @param appIds the new linked applications, or null
   * @param channelIds the new picked channels, or null
   */
  public record Patch(
      @Nullable String title,
      @Nullable String severity,
      @Nullable String status,
      @Nullable UUID commanderId,
      @Nullable Instant startedAt,
      @Nullable Instant stableAt,
      @Nullable Instant resolvedAt,
      boolean clearResolvedAt,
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
   * A row to add to {@code incident_timeline}.
   *
   * @param id the row
   * @param ts its time
   * @param kind {@code note}, {@code declared}, {@code status}, {@code severity}, {@code
   *     commander}, {@code apps}, {@code alert_attached}, {@code alert_detached} or {@code
   *     notification}
   * @param body the note text or null
   * @param detailJson ids, enum values and counts as JSON, or null
   * @param authorId the user, or null (the server)
   */
  public record TimelineInsert(
      UUID id,
      Instant ts,
      String kind,
      @Nullable String body,
      @Nullable String detailJson,
      @Nullable UUID authorId) {}

  /**
   * One stored timeline row.
   *
   * @param id the row
   * @param ts its time
   * @param kind the kind ({@link TimelineInsert#kind()})
   * @param body the note text, or null
   * @param detailJson the detail JSON, or null
   * @param authorId the user, or null
   * @param authorName that user's name, or null
   */
  public record TimelineRow(
      UUID id,
      Instant ts,
      String kind,
      @Nullable String body,
      @Nullable String detailJson,
      @Nullable UUID authorId,
      @Nullable String authorName) {}

  /**
   * An alert to link.
   *
   * @param eventId the FIRING event ({@code alert_events.id})
   * @param eventTs its time ({@code alert_events.ts})
   * @param ruleId its rule
   * @param appId its application, or null (a server alert)
   * @param auto whether the server links it
   * @param attachedBy the user, or null (the server)
   */
  public record AlertLink(
      UUID eventId,
      Instant eventTs,
      UUID ruleId,
      @Nullable Integer appId,
      boolean auto,
      @Nullable UUID attachedBy) {}

  /**
   * One linked alert with its current state.
   *
   * @param eventId the linked FIRING event
   * @param eventTs its time
   * @param ruleId its rule
   * @param ruleName the rule's name, or null
   * @param appId its application, or null
   * @param env the environment, or null
   * @param targetKind what the alert is about ({@code app}, {@code instance}, ...), or null
   * @param targetId the target id, or null
   * @param targetName the target's name (collected for instances), or null
   * @param severity {@code warn} or {@code critical}, or null
   * @param auto whether the server linked it
   * @param attachedAt when it was linked
   * @param attachedByName the linking user's name, or null
   * @param currentState the state of the last transition of the same rule and target since the
   *     event, or null
   * @param currentTs that transition's time, or null
   */
  public record LinkedAlertRow(
      UUID eventId,
      Instant eventTs,
      UUID ruleId,
      @Nullable String ruleName,
      @Nullable Integer appId,
      @Nullable String env,
      @Nullable String targetKind,
      @Nullable Long targetId,
      @Nullable String targetName,
      @Nullable String severity,
      boolean auto,
      Instant attachedAt,
      @Nullable String attachedByName,
      @Nullable String currentState,
      @Nullable Instant currentTs) {}

  /**
   * An alert event as a link or a prefill reads it.
   *
   * @param id the event
   * @param ts its time
   * @param ruleId its rule
   * @param ruleName the rule's name
   * @param appId its application, or null
   * @param severity {@code warn} or {@code critical}, or null
   * @param toState the state it led to
   */
  public record AlertEventRef(
      UUID id,
      Instant ts,
      UUID ruleId,
      String ruleName,
      @Nullable Integer appId,
      @Nullable String severity,
      @Nullable String toState) {}

  /**
   * An application as incidents name it.
   *
   * @param id the application
   * @param name its name
   * @param env its environment
   * @param group its group, or null
   * @param deleted whether it was deleted
   */
  public record AppRef(int id, String name, String env, @Nullable String group, boolean deleted) {}

  /**
   * A user as a commander.
   *
   * @param id the user
   * @param name the display name, else user name
   * @param role {@code ADMIN}, {@code OPERATOR} or {@code VIEWER}
   * @param active enabled and not deleted
   * @param seesAll an administrator or of the {@code all} application scope
   */
  public record UserRef(UUID id, String name, String role, boolean active, boolean seesAll) {}

  /**
   * Which incidents a list or a count returns.
   *
   * @param onlyApps the incidents that link one of these applications, or null for every incident
   *     with an application
   * @param includeAppless whether incidents without an application are included
   * @param statuses the statuses, or empty for every status
   * @param severity one severity, or null
   * @param appId incidents that link this application, or null
   * @param startedFrom incidents started at or after, or null
   * @param startedTo incidents started before, or null
   * @param eventId incidents that link this alert event, or null
   */
  public record Filter(
      @Nullable Set<Integer> onlyApps,
      boolean includeAppless,
      Set<String> statuses,
      @Nullable String severity,
      @Nullable Integer appId,
      @Nullable Instant startedFrom,
      @Nullable Instant startedTo,
      @Nullable UUID eventId,
      Set<UUID> applessTeams) {

    public Filter {
      onlyApps = onlyApps == null ? null : Set.copyOf(onlyApps);
      statuses = statuses == null ? Set.of() : Set.copyOf(statuses);
      applessTeams = applessTeams == null ? Set.of() : Set.copyOf(applessTeams);
    }

    /**
     * A filter without the teams that make incidents without an application visible (ADR-0011
     * C-337).
     */
    public Filter(
        @Nullable Set<Integer> onlyApps,
        boolean includeAppless,
        Set<String> statuses,
        @Nullable String severity,
        @Nullable Integer appId,
        @Nullable Instant startedFrom,
        @Nullable Instant startedTo,
        @Nullable UUID eventId) {
      this(
          onlyApps,
          includeAppless,
          statuses,
          severity,
          appId,
          startedFrom,
          startedTo,
          eventId,
          Set.of());
    }

    /** A filter without an alert event. */
    public Filter(
        @Nullable Set<Integer> onlyApps,
        boolean includeAppless,
        Set<String> statuses,
        @Nullable String severity,
        @Nullable Integer appId,
        @Nullable Instant startedFrom,
        @Nullable Instant startedTo) {
      this(onlyApps, includeAppless, statuses, severity, appId, startedFrom, startedTo, null);
    }
  }

  /**
   * The keyset position of a list page.
   *
   * @param startedAt the start of the last row
   * @param id the id of the last row
   */
  public record Key(Instant startedAt, UUID id) {}

  /**
   * The statistics of one severity.
   *
   * @param severity {@code SEV1} to {@code SEV4}
   * @param last30 incidents started in the last 30 days
   * @param last90 incidents started in the last 90 days
   */
  public record SeverityCount(String severity, int last30, int last90) {}

  /**
   * The list header numbers.
   *
   * @param counts per severity, in severity order
   * @param resolved30 incidents started in the last 30 days and resolved
   * @param mttrSeconds30 their mean time from start to resolution, or null without any
   * @param resolved90 incidents started in the last 90 days and resolved
   * @param mttrSeconds90 their mean time to resolution, or null without any
   * @param active incidents with status active now
   * @param stable incidents with status stable now
   */
  public record Stats(
      List<SeverityCount> counts,
      int resolved30,
      @Nullable Long mttrSeconds30,
      int resolved90,
      @Nullable Long mttrSeconds90,
      int active,
      int stable) {}

  // --- incidents
  // ----------------------------------------------------------------------------------

  /** The incident with its texts. */
  public Optional<IncidentRow> find(UUID id) {
    return jdbc
        .query(
            "SELECT " + COLUMNS + TEXT_COLUMNS + FROM + " WHERE i.id = ?",
            (rs, n) -> row(rs, true),
            id)
        .stream()
        .findFirst();
  }

  /** The incident with {@code number}, with its texts. */
  public Optional<IncidentRow> findByNumber(long number) {
    return jdbc
        .query(
            "SELECT " + COLUMNS + TEXT_COLUMNS + FROM + " WHERE i.number = ?",
            (rs, n) -> row(rs, true),
            number)
        .stream()
        .findFirst();
  }

  /** One page of incidents, newest start first, without their texts. */
  public List<IncidentRow> list(Filter f, @Nullable Key after, int limit) {
    StringBuilder sql = new StringBuilder("SELECT " + COLUMNS + FROM + " WHERE TRUE");
    List<Object> args = new ArrayList<>();
    if (!where(f, sql, args)) {
      return List.of();
    }
    if (after != null) {
      sql.append(" AND (i.started_at < ? OR (i.started_at = ? AND i.id < ?))");
      args.add(Timestamp.from(after.startedAt()));
      args.add(Timestamp.from(after.startedAt()));
      args.add(after.id());
    }
    sql.append(" ORDER BY i.started_at DESC, i.id DESC LIMIT ?");
    args.add(limit);
    return jdbc.query(sql.toString(), (rs, n) -> row(rs, false), args.toArray());
  }

  /**
   * The statistics of the incidents of {@code f} (statuses and dates of the filter ignored).
   *
   * @param now the current time
   */
  public Stats stats(Filter f, Instant now) {
    Filter visible = visibilityOnly(f);
    StringBuilder where = new StringBuilder(" WHERE TRUE");
    List<Object> args = new ArrayList<>();
    if (!where(visible, where, args)) {
      List<SeverityCount> none = new ArrayList<>();
      for (String s : List.of("SEV1", "SEV2", "SEV3", "SEV4")) {
        none.add(new SeverityCount(s, 0, 0));
      }
      return new Stats(none, 0, null, 0, null, 0, 0);
    }
    Timestamp d30 = Timestamp.from(now.minusSeconds(30L * 86_400));
    Timestamp d90 = Timestamp.from(now.minusSeconds(90L * 86_400));
    Map<String, int[]> bySeverity = new LinkedHashMap<>();
    for (String s : List.of("SEV1", "SEV2", "SEV3", "SEV4")) {
      bySeverity.put(s, new int[2]);
    }
    List<Object> countArgs = new ArrayList<>();
    countArgs.add(d30);
    countArgs.add(d90);
    countArgs.addAll(args);
    countArgs.add(d90);
    jdbc.query(
        "SELECT i.severity, count(*) FILTER (WHERE i.started_at >= ?), count(*) FILTER (WHERE"
            + " i.started_at >= ?) FROM argos.incidents i"
            + where
            + " AND i.started_at >= ? GROUP BY i.severity",
        rs -> {
          int[] c = bySeverity.get(rs.getString(1));
          if (c != null) {
            c[0] = rs.getInt(2);
            c[1] = rs.getInt(3);
          }
        },
        countArgs.toArray());
    List<SeverityCount> counts = new ArrayList<>();
    bySeverity.forEach((s, c) -> counts.add(new SeverityCount(s, c[0], c[1])));
    long[] mttr = new long[6];
    List<Object> mttrArgs = new ArrayList<>();
    mttrArgs.add(d30);
    mttrArgs.add(d30);
    mttrArgs.add(d90);
    mttrArgs.add(d90);
    mttrArgs.addAll(args);
    jdbc.query(
        "SELECT count(*) FILTER (WHERE i.started_at >= ? AND i.resolved_at IS NOT NULL),"
            + " avg(EXTRACT(EPOCH FROM (i.resolved_at - i.started_at)))"
            + " FILTER (WHERE i.started_at >= ? AND i.resolved_at IS NOT NULL),"
            + " count(*) FILTER (WHERE i.started_at >= ? AND i.resolved_at IS NOT NULL),"
            + " avg(EXTRACT(EPOCH FROM (i.resolved_at - i.started_at)))"
            + " FILTER (WHERE i.started_at >= ? AND i.resolved_at IS NOT NULL),"
            + " count(*) FILTER (WHERE i.status = 'active'),"
            + " count(*) FILTER (WHERE i.status = 'stable')"
            + " FROM argos.incidents i"
            + where,
        rs -> {
          mttr[0] = rs.getLong(1);
          double a30 = rs.getDouble(2);
          mttr[1] = rs.wasNull() ? -1 : Math.round(Math.max(0, a30));
          mttr[2] = rs.getLong(3);
          double a90 = rs.getDouble(4);
          mttr[3] = rs.wasNull() ? -1 : Math.round(Math.max(0, a90));
          mttr[4] = rs.getLong(5);
          mttr[5] = rs.getLong(6);
        },
        mttrArgs.toArray());
    return new Stats(
        counts,
        (int) mttr[0],
        mttr[1] < 0 ? null : mttr[1],
        (int) mttr[2],
        mttr[3] < 0 ? null : mttr[3],
        (int) mttr[4],
        (int) mttr[5]);
  }

  /**
   * The visibility part of {@code f} only (applications, incidents without an application and the
   * teams that make those visible, ADR-0011 C-337), without its statuses, severity, application,
   * dates and event: the statistics and the shell count must count what the list shows.
   */
  static Filter visibilityOnly(Filter f) {
    return new Filter(
        f.onlyApps(), f.includeAppless(), Set.of(), null, null, null, null, null, f.applessTeams());
  }

  /**
   * Adds the conditions of {@code f}; false when the filter selects nothing.
   *
   * <p>Visibility: with {@code onlyApps} an incident must link one of those applications; without
   * it every incident with an application qualifies; incidents without an application only with
   * {@code includeAppless}.
   */
  private static boolean where(Filter f, StringBuilder sql, List<Object> args) {
    // ADR-0011 C-337 (SEC-144): an incident without an application is also visible through one of
    // its teams.
    String teamsVisible =
        f.applessTeams().isEmpty()
            ? null
            : "(NOT EXISTS (SELECT 1 FROM argos.incident_apps w WHERE w.incident_id = i.id)"
                + " AND EXISTS (SELECT 1 FROM argos.incident_teams t WHERE t.incident_id = i.id"
                + " AND t.team_id = ANY (CAST(? AS uuid[]))))";
    if (f.onlyApps() != null) {
      if (f.onlyApps().isEmpty() && teamsVisible == null) {
        return false;
      }
      List<String> any = new ArrayList<>();
      if (!f.onlyApps().isEmpty()) {
        any.add(
            "EXISTS (SELECT 1 FROM argos.incident_apps v WHERE v.incident_id = i.id"
                + " AND v.app_id = ANY (CAST(? AS integer[])))");
        args.add(intArray(f.onlyApps()));
      }
      if (teamsVisible != null) {
        any.add(teamsVisible);
        args.add(uuidArray(f.applessTeams()));
      }
      sql.append(" AND (").append(String.join(" OR ", any)).append(')');
    } else if (!f.includeAppless()) {
      if (teamsVisible == null) {
        sql.append(" AND EXISTS (SELECT 1 FROM argos.incident_apps v WHERE v.incident_id = i.id)");
      } else {
        sql.append(
                " AND (EXISTS (SELECT 1 FROM argos.incident_apps v WHERE v.incident_id = i.id) OR ")
            .append(teamsVisible)
            .append(')');
        args.add(uuidArray(f.applessTeams()));
      }
    }
    if (!f.statuses().isEmpty()) {
      sql.append(" AND i.status = ANY (CAST(? AS text[]))");
      args.add(textArray(f.statuses()));
    }
    if (f.severity() != null) {
      sql.append(" AND i.severity = ?");
      args.add(f.severity());
    }
    if (f.appId() != null) {
      sql.append(
          " AND EXISTS (SELECT 1 FROM argos.incident_apps a WHERE a.incident_id = i.id"
              + " AND a.app_id = ?)");
      args.add(f.appId());
    }
    if (f.startedFrom() != null) {
      sql.append(" AND i.started_at >= ?");
      args.add(Timestamp.from(f.startedFrom()));
    }
    if (f.startedTo() != null) {
      sql.append(" AND i.started_at < ?");
      args.add(Timestamp.from(f.startedTo()));
    }
    if (f.eventId() != null) {
      sql.append(
          " AND EXISTS (SELECT 1 FROM argos.incident_alerts la WHERE la.incident_id = i.id"
              + " AND la.event_id = ?)");
      args.add(f.eventId());
    }
    return true;
  }

  /**
   * Inserts an incident with its applications, channels, {@code declared} row and the alert of the
   * declaration, when fewer than {@code maxOpen} incidents are not resolved.
   *
   * @return the new incident's number, or empty when {@code maxOpen} incidents are not resolved
   */
  public Optional<Long> insert(NewIncident n, int maxOpen) {
    Long number =
        transactions.execute(
            status -> {
              jdbc.execute(OPEN_LOCK);
              if (countOpen() >= maxOpen) {
                return null;
              }
              Long next =
                  jdbc.queryForObject("SELECT nextval('argos.incident_number_seq')", Long.class);
              jdbc.update(
                  "INSERT INTO argos.incidents (id, number, title, severity, status, commander_id,"
                      + " declared_by, source, source_event_id, started_at, impact,"
                      + " customer_impact_start, customer_impact_end, created_at, updated_at,"
                      + " updated_by) VALUES (?, ?, ?, ?, 'active', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,"
                      + " ?)",
                  n.id(),
                  next,
                  n.title(),
                  n.severity(),
                  n.commanderId(),
                  n.declaredBy(),
                  n.source(),
                  n.sourceEventId(),
                  Timestamp.from(n.startedAt()),
                  n.impact(),
                  ts(n.customerImpactStart()),
                  ts(n.customerImpactEnd()),
                  Timestamp.from(n.declaredRow().ts()),
                  Timestamp.from(n.declaredRow().ts()),
                  n.declaredBy());
              replaceApps(n.id(), n.appIds());
              replaceChannels(n.id(), n.channelIds());
              addTeams(n.id(), n.teamIds(), MAX_TEAMS);
              addEntities(n.id(), n.entities(), MAX_ENTITIES);
              insertTimelineRow(n.id(), n.declaredRow());
              if (n.alert() != null) {
                insertAlert(n.id(), n.alert(), n.declaredRow().ts());
              }
              return next;
            });
    return Optional.ofNullable(number);
  }

  /** Incidents that are not resolved. */
  public int countOpen() {
    Integer n =
        jdbc.queryForObject(
            "SELECT count(*) FROM argos.incidents WHERE status <> 'resolved'", Integer.class);
    return n == null ? 0 : n;
  }

  /** The result of {@link #apply}. */
  public enum ApplyResult {
    /** The change was written. */
    APPLIED,
    /** The incident is gone. */
    NOT_FOUND,
    /** Its status is no longer the expected one (another change came first). */
    CONFLICT,
    /** A reopening would exceed the limit of incidents not resolved. */
    OPEN_LIMIT
  }

  /**
   * Applies a change when the incident still has {@code expectedStatus}, with its automatic
   * timeline rows (at most {@code maxAuto} automatic rows per incident: the ones beyond are not
   * written), in one transaction. A reopening ({@code patch.status} active from resolved) is
   * refused when {@code maxOpen} incidents are not resolved.
   */
  public ApplyResult apply(
      UUID id,
      String expectedStatus,
      Patch p,
      @Nullable UUID actor,
      Instant now,
      List<TimelineInsert> rows,
      int maxOpen,
      int maxAuto) {
    ApplyResult result =
        transactions.execute(
            status -> {
              boolean reopening = "resolved".equals(expectedStatus) && p.status() != null;
              if (reopening) {
                jdbc.execute(OPEN_LOCK);
              }
              String current =
                  jdbc.query(
                      "SELECT status FROM argos.incidents WHERE id = ? FOR UPDATE",
                      rs -> rs.next() ? rs.getString(1) : null,
                      id);
              if (current == null) {
                return ApplyResult.NOT_FOUND;
              }
              if (!current.equals(expectedStatus)) {
                return ApplyResult.CONFLICT;
              }
              if (reopening && countOpen() >= maxOpen) {
                return ApplyResult.OPEN_LIMIT;
              }
              List<String> sets = new ArrayList<>();
              List<Object> args = new ArrayList<>();
              set(sets, args, "title", p.title());
              set(sets, args, "severity", p.severity());
              set(sets, args, "status", p.status());
              set(sets, args, "commander_id", p.commanderId());
              set(sets, args, "started_at", ts(p.startedAt()));
              set(sets, args, "stable_at", ts(p.stableAt()));
              if (p.clearResolvedAt()) {
                sets.add("resolved_at = NULL");
              } else {
                set(sets, args, "resolved_at", ts(p.resolvedAt()));
              }
              setText(sets, args, "impact", p.impact());
              if (p.clearCustomerImpactStart()) {
                sets.add("customer_impact_start = NULL");
              } else {
                set(sets, args, "customer_impact_start", ts(p.customerImpactStart()));
              }
              if (p.clearCustomerImpactEnd()) {
                sets.add("customer_impact_end = NULL");
              } else {
                set(sets, args, "customer_impact_end", ts(p.customerImpactEnd()));
              }
              setText(sets, args, "summary", p.summary());
              setText(sets, args, "root_cause", p.rootCause());
              setText(sets, args, "postmortem", p.postmortem());
              sets.add("updated_at = ?");
              args.add(Timestamp.from(now));
              sets.add("updated_by = ?");
              args.add(actor);
              args.add(id);
              jdbc.update(
                  "UPDATE argos.incidents SET " + String.join(", ", sets) + " WHERE id = ?",
                  args.toArray());
              if (p.appIds() != null) {
                replaceApps(id, p.appIds());
              }
              if (p.channelIds() != null) {
                replaceChannels(id, p.channelIds());
              }
              insertAutoRows(id, rows, maxAuto);
              return ApplyResult.APPLIED;
            });
    return result == null ? ApplyResult.NOT_FOUND : result;
  }

  /** Deletes an incident with its rows; false when it does not exist. */
  public boolean delete(UUID id) {
    return jdbc.update("DELETE FROM argos.incidents WHERE id = ?", id) > 0;
  }

  private void replaceApps(UUID id, List<Integer> appIds) {
    jdbc.update("DELETE FROM argos.incident_apps WHERE incident_id = ?", id);
    List<Object[]> args = new ArrayList<>();
    for (Integer app : appIds) {
      args.add(new Object[] {id, app});
    }
    if (!args.isEmpty()) {
      jdbc.batchUpdate(
          "INSERT INTO argos.incident_apps (incident_id, app_id) VALUES (?, ?)"
              + " ON CONFLICT DO NOTHING",
          args);
    }
  }

  private void replaceChannels(UUID id, List<UUID> channelIds) {
    jdbc.update("DELETE FROM argos.incident_channels WHERE incident_id = ?", id);
    List<Object[]> args = new ArrayList<>();
    for (int i = 0; i < channelIds.size(); i++) {
      args.add(new Object[] {id, channelIds.get(i), i});
    }
    if (!args.isEmpty()) {
      jdbc.batchUpdate(
          "INSERT INTO argos.incident_channels (incident_id, channel_id, position)"
              + " VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
          args);
    }
  }

  // --- timeline rows
  // ------------------------------------------------------------------------------

  /** The incident's own timeline rows in time order, at most {@code limit}. */
  public List<TimelineRow> timeline(UUID incidentId, int limit) {
    return jdbc.query(
        "SELECT t.id, t.ts, t.kind, t.body, t.detail::text, t.author_id,"
            + " COALESCE(u.display_name, u.username) FROM argos.incident_timeline t"
            + " LEFT JOIN argos.users u ON u.id = t.author_id WHERE t.incident_id = ?"
            + " ORDER BY t.ts, t.created_at, t.id LIMIT ?",
        (rs, n) ->
            new TimelineRow(
                rs.getObject(1, UUID.class),
                instant(rs.getTimestamp(2)),
                rs.getString(3),
                rs.getString(4),
                rs.getString(5),
                rs.getObject(6, UUID.class),
                rs.getString(7)),
        incidentId,
        limit);
  }

  /** One timeline row of an incident. */
  public Optional<TimelineRow> timelineRow(UUID incidentId, UUID rowId) {
    return jdbc
        .query(
            "SELECT t.id, t.ts, t.kind, t.body, t.detail::text, t.author_id,"
                + " COALESCE(u.display_name, u.username) FROM argos.incident_timeline t"
                + " LEFT JOIN argos.users u ON u.id = t.author_id"
                + " WHERE t.incident_id = ? AND t.id = ?",
            (rs, n) ->
                new TimelineRow(
                    rs.getObject(1, UUID.class),
                    instant(rs.getTimestamp(2)),
                    rs.getString(3),
                    rs.getString(4),
                    rs.getString(5),
                    rs.getObject(6, UUID.class),
                    rs.getString(7)),
            incidentId,
            rowId)
        .stream()
        .findFirst();
  }

  /** The result of {@link #addNote}. */
  public enum NoteResult {
    /** The note was written. */
    ADDED,
    /** The incident is gone. */
    NOT_FOUND,
    /** The incident has {@code maxNotes} notes. */
    LIMIT
  }

  /** Adds a note when the incident has fewer than {@code maxNotes}. */
  public NoteResult addNote(UUID incidentId, TimelineInsert note, int maxNotes) {
    NoteResult r =
        transactions.execute(
            status -> {
              Integer exists =
                  jdbc.query(
                      "SELECT 1 FROM argos.incidents WHERE id = ? FOR UPDATE",
                      rs -> rs.next() ? 1 : null,
                      incidentId);
              if (exists == null) {
                return NoteResult.NOT_FOUND;
              }
              if (countKind(incidentId, "note") >= maxNotes) {
                return NoteResult.LIMIT;
              }
              insertTimelineRow(incidentId, note);
              touch(incidentId, note.authorId(), note.ts());
              return NoteResult.ADDED;
            });
    return r == null ? NoteResult.NOT_FOUND : r;
  }

  /** Deletes a note; false when there is no such note. */
  public boolean deleteNote(UUID incidentId, UUID noteId) {
    return jdbc.update(
            "DELETE FROM argos.incident_timeline WHERE incident_id = ? AND id = ?"
                + " AND kind = 'note'",
            incidentId,
            noteId)
        > 0;
  }

  /** Adds automatic rows (at most {@code maxAuto} automatic rows per incident in all). */
  public void addAutoRows(UUID incidentId, List<TimelineInsert> rows, int maxAuto) {
    if (rows.isEmpty()) {
      return;
    }
    transactions.executeWithoutResult(status -> insertAutoRows(incidentId, rows, maxAuto));
  }

  private void insertAutoRows(UUID incidentId, List<TimelineInsert> rows, int maxAuto) {
    if (rows.isEmpty()) {
      return;
    }
    Integer auto =
        jdbc.queryForObject(
            "SELECT count(*) FROM argos.incident_timeline WHERE incident_id = ? AND kind <> 'note'",
            Integer.class,
            incidentId);
    int room = maxAuto - (auto == null ? 0 : auto);
    for (TimelineInsert row : rows) {
      if (room <= 0) {
        return;
      }
      insertTimelineRow(incidentId, row);
      room--;
    }
  }

  private int countKind(UUID incidentId, String kind) {
    Integer n =
        jdbc.queryForObject(
            "SELECT count(*) FROM argos.incident_timeline WHERE incident_id = ? AND kind = ?",
            Integer.class,
            incidentId,
            kind);
    return n == null ? 0 : n;
  }

  private void insertTimelineRow(UUID incidentId, TimelineInsert row) {
    jdbc.update(
        "INSERT INTO argos.incident_timeline (id, incident_id, ts, kind, body, detail, author_id)"
            + " VALUES (?, ?, ?, ?, ?, CAST(? AS jsonb), ?)",
        row.id(),
        incidentId,
        Timestamp.from(row.ts()),
        row.kind(),
        row.body(),
        row.detailJson(),
        row.authorId());
  }

  private void touch(UUID incidentId, @Nullable UUID actor, Instant now) {
    jdbc.update(
        "UPDATE argos.incidents SET updated_at = GREATEST(updated_at, ?), updated_by = ?"
            + " WHERE id = ?",
        Timestamp.from(now),
        actor,
        incidentId);
  }

  // --- linked alerts
  // ------------------------------------------------------------------------------

  /** The result of {@link #attach}. */
  public enum AttachResult {
    /** The alert was linked. */
    ATTACHED,
    /** It was linked already (nothing written). */
    ALREADY,
    /** The incident is gone. */
    NOT_FOUND,
    /** The incident has {@code maxAlerts} linked alerts. */
    LIMIT
  }

  /**
   * Links an alert with its automatic timeline row when the incident has fewer than {@code
   * maxAlerts} alerts.
   */
  public AttachResult attach(
      UUID incidentId, AlertLink link, TimelineInsert row, int maxAlerts, int maxAuto) {
    AttachResult r =
        transactions.execute(
            status -> {
              Integer exists =
                  jdbc.query(
                      "SELECT 1 FROM argos.incidents WHERE id = ? FOR UPDATE",
                      rs -> rs.next() ? 1 : null,
                      incidentId);
              if (exists == null) {
                return AttachResult.NOT_FOUND;
              }
              Integer linked =
                  jdbc.query(
                      "SELECT 1 FROM argos.incident_alerts WHERE incident_id = ? AND event_id = ?",
                      rs -> rs.next() ? 1 : null,
                      incidentId,
                      link.eventId());
              if (linked != null) {
                return AttachResult.ALREADY;
              }
              Integer count =
                  jdbc.queryForObject(
                      "SELECT count(*) FROM argos.incident_alerts WHERE incident_id = ?",
                      Integer.class,
                      incidentId);
              if (count != null && count >= maxAlerts) {
                return AttachResult.LIMIT;
              }
              insertAlert(incidentId, link, row.ts());
              insertAutoRows(incidentId, List.of(row), maxAuto);
              return AttachResult.ATTACHED;
            });
    return r == null ? AttachResult.NOT_FOUND : r;
  }

  /** Unlinks an alert with its automatic timeline row; false when it was not linked. */
  public boolean detach(UUID incidentId, UUID eventId, TimelineInsert row, int maxAuto) {
    Boolean r =
        transactions.execute(
            status -> {
              int n =
                  jdbc.update(
                      "DELETE FROM argos.incident_alerts WHERE incident_id = ? AND event_id = ?",
                      incidentId,
                      eventId);
              if (n == 0) {
                return false;
              }
              insertAutoRows(incidentId, List.of(row), maxAuto);
              return true;
            });
    return Boolean.TRUE.equals(r);
  }

  private void insertAlert(UUID incidentId, AlertLink link, Instant now) {
    jdbc.update(
        "INSERT INTO argos.incident_alerts (incident_id, event_id, event_ts, rule_id, app_id,"
            + " auto, attached_at, attached_by) VALUES (?, ?, ?, ?, ?, ?, ?, ?)"
            + " ON CONFLICT DO NOTHING",
        incidentId,
        link.eventId(),
        Timestamp.from(link.eventTs()),
        link.ruleId(),
        link.appId(),
        link.auto(),
        Timestamp.from(now),
        link.attachedBy());
  }

  /** The linked alerts of an incident, oldest first, at most {@code limit}. */
  public List<LinkedAlertRow> linkedAlerts(UUID incidentId, int limit) {
    return jdbc.query(
        "SELECT la.event_id, la.event_ts, la.rule_id, r.name, la.app_id, e.env, e.target_kind,"
            + " e.target_id, e.target_name, e.severity, la.auto, la.attached_at,"
            + " COALESCE(u.display_name, u.username), cur.to_state, cur.ts"
            + " FROM argos.incident_alerts la"
            + " LEFT JOIN argos.alert_rules r ON r.id = la.rule_id"
            + " LEFT JOIN argos.users u ON u.id = la.attached_by"
            + " LEFT JOIN LATERAL (SELECT x.env, x.target_kind, x.target_id, x.target_name,"
            + " x.severity FROM argos.alert_events x WHERE x.id = la.event_id"
            + " AND x.ts = la.event_ts LIMIT 1) e ON TRUE"
            + " LEFT JOIN LATERAL (SELECT y.to_state, y.ts FROM argos.alert_events y"
            + " WHERE y.rule_id = la.rule_id AND y.ts >= la.event_ts"
            + " AND y.target_kind IS NOT DISTINCT FROM e.target_kind"
            + " AND y.target_id IS NOT DISTINCT FROM e.target_id"
            + " ORDER BY y.ts DESC LIMIT 1) cur ON TRUE"
            + " WHERE la.incident_id = ? ORDER BY la.event_ts, la.event_id LIMIT ?",
        (rs, n) ->
            new LinkedAlertRow(
                rs.getObject(1, UUID.class),
                instant(rs.getTimestamp(2)),
                rs.getObject(3, UUID.class),
                rs.getString(4),
                (Integer) rs.getObject(5),
                rs.getString(6),
                rs.getString(7),
                (Long) rs.getObject(8),
                rs.getString(9),
                rs.getString(10),
                rs.getBoolean(11),
                instant(rs.getTimestamp(12)),
                rs.getString(13),
                rs.getString(14),
                nullableInstant(rs.getTimestamp(15))),
        incidentId,
        limit);
  }

  /** An alert event by id (the newest row of that id). */
  public Optional<AlertEventRef> alertEvent(UUID eventId) {
    return jdbc
        .query(
            "SELECT e.id, e.ts, e.rule_id, r.name, e.app_id, e.severity, e.to_state"
                + " FROM argos.alert_events e JOIN argos.alert_rules r ON r.id = e.rule_id"
                + " WHERE e.id = ? ORDER BY e.ts DESC LIMIT 1",
            (rs, n) ->
                new AlertEventRef(
                    rs.getObject(1, UUID.class),
                    instant(rs.getTimestamp(2)),
                    rs.getObject(3, UUID.class),
                    rs.getString(4),
                    (Integer) rs.getObject(5),
                    rs.getString(6),
                    rs.getString(7)),
            eventId)
        .stream()
        .findFirst();
  }

  /**
   * The incidents that are not resolved, have no application and link an alert of {@code ruleId},
   * newest start first (ADR-0011 C-337: the incident a new firing of the same rule attaches to).
   */
  public List<UUID> openWithRule(UUID ruleId) {
    return jdbc.query(
        "SELECT i.id FROM argos.incidents i WHERE i.status <> 'resolved'"
            + " AND EXISTS (SELECT 1 FROM argos.incident_alerts la WHERE la.incident_id = i.id"
            + " AND la.rule_id = ?)"
            + " AND NOT EXISTS (SELECT 1 FROM argos.incident_apps a WHERE a.incident_id = i.id)"
            + " ORDER BY i.started_at DESC, i.id DESC LIMIT 20",
        (rs, n) -> rs.getObject(1, UUID.class),
        ruleId);
  }

  /**
   * The incidents that are not resolved and link the alert event {@code eventId}, newest start
   * first (ADR-0011 C-337: an inhibited firing joins the incident of the firing that inhibits it).
   */
  public List<UUID> openWithEvent(UUID eventId) {
    return jdbc.query(
        "SELECT i.id FROM argos.incidents i JOIN argos.incident_alerts la"
            + " ON la.incident_id = i.id WHERE la.event_id = ? AND i.status <> 'resolved'"
            + " ORDER BY i.started_at DESC, i.id DESC LIMIT 20",
        (rs, n) -> rs.getObject(1, UUID.class),
        eventId);
  }

  /**
   * Adds teams and affected entities to an incident (ADR-0011 C-337), up to {@link #MAX_TEAMS} and
   * {@link #MAX_ENTITIES}; ones it has are kept as they are.
   */
  public void addAffected(UUID incidentId, Collection<UUID> teamIds, List<EntityRef> entities) {
    if (teamIds.isEmpty() && entities.isEmpty()) {
      return;
    }
    transactions.executeWithoutResult(
        status -> {
          Integer exists =
              jdbc.query(
                  "SELECT 1 FROM argos.incidents WHERE id = ? FOR UPDATE",
                  rs -> rs.next() ? 1 : null,
                  incidentId);
          if (exists == null) {
            return;
          }
          addTeams(incidentId, teamIds, MAX_TEAMS);
          addEntities(incidentId, entities, MAX_ENTITIES);
        });
  }

  /** The affected entities of an incident, in the order they were added. */
  public List<EntityRef> entities(UUID incidentId) {
    return jdbc.query(
        "SELECT entity_id, kind, name FROM argos.incident_entities WHERE incident_id = ?"
            + " ORDER BY position, entity_id",
        (rs, n) -> new EntityRef(rs.getLong(1), rs.getString(2), rs.getString(3)),
        incidentId);
  }

  /** The names of teams that exist, by id. */
  public Map<UUID, String> teamNames(Collection<UUID> ids) {
    Map<UUID, String> out = new LinkedHashMap<>();
    if (ids.isEmpty()) {
      return out;
    }
    jdbc.query(
        "SELECT id, name FROM argos.teams WHERE id = ANY (CAST(? AS uuid[])) ORDER BY name",
        rs -> {
          out.put(rs.getObject(1, UUID.class), rs.getString(2));
        },
        uuidArray(ids));
    return out;
  }

  /** Adds teams (caller holds the incident's row lock or inserts it). */
  private void addTeams(UUID id, Collection<UUID> teamIds, int max) {
    if (teamIds.isEmpty()) {
      return;
    }
    Integer have =
        jdbc.queryForObject(
            "SELECT count(*) FROM argos.incident_teams WHERE incident_id = ?", Integer.class, id);
    int room = max - (have == null ? 0 : have);
    if (room <= 0) {
      return;
    }
    // Only teams that exist: a team deleted since the alert fired is skipped.
    jdbc.update(
        "INSERT INTO argos.incident_teams (incident_id, team_id)"
            + " SELECT ?, t.id FROM argos.teams t WHERE t.id = ANY (CAST(? AS uuid[]))"
            + " AND NOT EXISTS (SELECT 1 FROM argos.incident_teams x"
            + " WHERE x.incident_id = ? AND x.team_id = t.id)"
            + " ORDER BY t.id LIMIT ? ON CONFLICT DO NOTHING",
        id,
        uuidArray(teamIds),
        id,
        room);
  }

  /** Adds affected entities after the ones an incident has (caller holds its row lock). */
  private void addEntities(UUID id, List<EntityRef> entities, int max) {
    if (entities.isEmpty()) {
      return;
    }
    List<Long> have =
        jdbc.query(
            "SELECT entity_id FROM argos.incident_entities WHERE incident_id = ?",
            (rs, n) -> rs.getLong(1),
            id);
    Set<Long> known = new java.util.HashSet<>(have);
    int position = have.size();
    List<Object[]> args = new ArrayList<>();
    for (EntityRef e : entities) {
      if (position >= max) {
        break;
      }
      if (known.add(e.entityId())) {
        args.add(new Object[] {id, e.entityId(), e.kind(), e.name(), position++});
      }
    }
    if (!args.isEmpty()) {
      jdbc.batchUpdate(
          "INSERT INTO argos.incident_entities (incident_id, entity_id, kind, name, position)"
              + " VALUES (?, ?, ?, ?, ?) ON CONFLICT DO NOTHING",
          args);
    }
  }

  /**
   * The incidents that are not resolved and link {@code appId}, newest start first (the incident an
   * alert of that application attaches to).
   */
  public List<UUID> openWithApp(int appId) {
    return jdbc.query(
        "SELECT i.id FROM argos.incidents i JOIN argos.incident_apps a ON a.incident_id = i.id"
            + " WHERE a.app_id = ? AND i.status <> 'resolved'"
            + " ORDER BY i.started_at DESC, i.id DESC",
        (rs, n) -> rs.getObject(1, UUID.class),
        appId);
  }

  /** The incidents an alert event is linked to, newest start first. */
  public List<UUID> incidentsOfEvent(UUID eventId) {
    return jdbc.query(
        "SELECT i.id FROM argos.incidents i JOIN argos.incident_alerts la"
            + " ON la.incident_id = i.id WHERE la.event_id = ?"
            + " ORDER BY i.started_at DESC, i.id DESC LIMIT 20",
        (rs, n) -> rs.getObject(1, UUID.class),
        eventId);
  }

  /**
   * The alert events among {@code eventIds} that are linked to an incident of no application one of
   * {@code teamIds} is assigned to (ADR-0011 C-339 (8)): the alerts of an infrastructure incident a
   * team member sees through team visibility (C-337), which they may open and, as an operator,
   * acknowledge. Empty when either collection is empty.
   */
  public Set<UUID> teamVisibleAlertEvents(Collection<UUID> eventIds, Collection<UUID> teamIds) {
    if (eventIds.isEmpty() || teamIds.isEmpty()) {
      return Set.of();
    }
    return new LinkedHashSet<>(
        jdbc.query(
            "SELECT DISTINCT la.event_id FROM argos.incident_alerts la"
                + " WHERE la.event_id = ANY (CAST(? AS uuid[]))"
                + " AND NOT EXISTS (SELECT 1 FROM argos.incident_apps w"
                + " WHERE w.incident_id = la.incident_id)"
                + " AND EXISTS (SELECT 1 FROM argos.incident_teams t"
                + " WHERE t.incident_id = la.incident_id AND t.team_id = ANY (CAST(? AS uuid[])))",
            (rs, n) -> rs.getObject(1, UUID.class),
            uuidArray(eventIds),
            uuidArray(teamIds)));
  }

  // --- names
  // --------------------------------------------------------------------------------------

  /** The applications {@code ids} that exist, deleted ones included. */
  public Map<Integer, AppRef> apps(Collection<Integer> ids) {
    Map<Integer, AppRef> out = new LinkedHashMap<>();
    if (ids.isEmpty()) {
      return out;
    }
    jdbc.query(
        "SELECT id, name, env, app_group, deleted_at IS NOT NULL FROM argos.apps"
            + " WHERE id = ANY (CAST(? AS integer[])) ORDER BY id",
        rs -> {
          AppRef a =
              new AppRef(
                  rs.getInt(1),
                  rs.getString(2),
                  rs.getString(3),
                  rs.getString(4),
                  rs.getBoolean(5));
          out.put(a.id(), a);
        },
        intArray(ids));
    return out;
  }

  /** A user by id. */
  public Optional<UserRef> user(UUID id) {
    return jdbc
        .query(
            "SELECT " + USER_COLUMNS + " FROM argos.users WHERE id = ?", (rs, n) -> userRef(rs), id)
        .stream()
        .findFirst();
  }

  /**
   * The users who may lead an incident (enabled, not deleted, operators and administrators), by
   * name, at most {@code limit}.
   */
  public List<UserRef> commanders(int limit) {
    return jdbc.query(
        "SELECT "
            + USER_COLUMNS
            + " FROM argos.users WHERE enabled AND deleted_at IS NULL"
            + " AND role IN ('ADMIN', 'OPERATOR')"
            + " ORDER BY lower(COALESCE(display_name, username)), id LIMIT ?",
        (rs, n) -> userRef(rs),
        limit);
  }

  /** The names (display name, else user name) of the users {@code ids} that exist. */
  public Map<UUID, String> userNames(Collection<UUID> ids) {
    Map<UUID, String> out = new LinkedHashMap<>();
    if (ids.isEmpty()) {
      return out;
    }
    jdbc.query(
        "SELECT id, COALESCE(display_name, username) FROM argos.users"
            + " WHERE id = ANY (CAST(? AS uuid[]))",
        rs -> {
          out.put(rs.getObject(1, UUID.class), rs.getString(2));
        },
        uuidArray(ids));
    return out;
  }

  private static final String USER_COLUMNS =
      "id, COALESCE(display_name, username), role, enabled AND deleted_at IS NULL,"
          + " role = 'ADMIN' OR app_scope = 'all'";

  private static UserRef userRef(ResultSet rs) throws SQLException {
    return new UserRef(
        rs.getObject(1, UUID.class),
        rs.getString(2),
        rs.getString(3),
        rs.getBoolean(4),
        rs.getBoolean(5));
  }

  /** Incidents of {@code f} that are active and stable now (statuses of the filter ignored). */
  public int[] openCounts(Filter f) {
    Filter visible = visibilityOnly(f);
    StringBuilder where = new StringBuilder(" WHERE i.status <> 'resolved'");
    List<Object> args = new ArrayList<>();
    if (!where(visible, where, args)) {
      return new int[2];
    }
    int[] out = new int[2];
    jdbc.query(
        "SELECT count(*) FILTER (WHERE i.status = 'active'), count(*) FILTER (WHERE i.status ="
            + " 'stable') FROM argos.incidents i"
            + where,
        rs -> {
          out[0] = rs.getInt(1);
          out[1] = rs.getInt(2);
        },
        args.toArray());
    return out;
  }

  /** The names of channels that exist and are not deleted. */
  public Map<UUID, String> liveChannels(Collection<UUID> ids) {
    Map<UUID, String> out = new LinkedHashMap<>();
    if (ids.isEmpty()) {
      return out;
    }
    jdbc.query(
        "SELECT id, name FROM argos.notification_channels WHERE id = ANY (CAST(? AS uuid[]))"
            + " AND deleted_at IS NULL",
        rs -> {
          out.put(rs.getObject(1, UUID.class), rs.getString(2));
        },
        uuidArray(ids));
    return out;
  }

  // --- helpers
  // ------------------------------------------------------------------------------------

  private static void set(List<String> sets, List<Object> args, String column, Object value) {
    if (value != null) {
      sets.add(column + " = ?");
      args.add(value);
    }
  }

  /** An empty string clears a text column, null keeps it. */
  private static void setText(
      List<String> sets, List<Object> args, String column, @Nullable String value) {
    if (value == null) {
      return;
    }
    if (value.isEmpty()) {
      sets.add(column + " = NULL");
    } else {
      sets.add(column + " = ?");
      args.add(value);
    }
  }

  private static IncidentRow row(ResultSet rs, boolean texts) throws SQLException {
    return new IncidentRow(
        rs.getObject(1, UUID.class),
        rs.getLong(2),
        rs.getString(3),
        rs.getString(4),
        rs.getString(5),
        rs.getObject(6, UUID.class),
        rs.getString(7),
        rs.getObject(8, UUID.class),
        rs.getString(9),
        rs.getString(10),
        rs.getObject(11, UUID.class),
        instant(rs.getTimestamp(12)),
        nullableInstant(rs.getTimestamp(13)),
        nullableInstant(rs.getTimestamp(14)),
        rs.getString(15),
        nullableInstant(rs.getTimestamp(16)),
        nullableInstant(rs.getTimestamp(17)),
        instant(rs.getTimestamp(18)),
        instant(rs.getTimestamp(19)),
        rs.getString(20),
        ints(rs.getArray(21)),
        uuids(rs.getArray(22)),
        rs.getInt(23),
        rs.getInt(24),
        texts ? rs.getString(26) : null,
        texts ? rs.getString(27) : null,
        texts ? rs.getString(28) : null,
        uuids(rs.getArray(25)));
  }

  static List<Integer> ints(@Nullable Array array) throws SQLException {
    List<Integer> out = new ArrayList<>();
    if (array != null && array.getArray() instanceof Object[] items) {
      for (Object item : items) {
        if (item instanceof Number n) {
          out.add(n.intValue());
        }
      }
    }
    return out;
  }

  static List<UUID> uuids(@Nullable Array array) throws SQLException {
    List<UUID> out = new ArrayList<>();
    if (array != null && array.getArray() instanceof Object[] items) {
      for (Object item : items) {
        if (item instanceof UUID u) {
          out.add(u);
        } else if (item != null) {
          out.add(UUID.fromString(item.toString()));
        }
      }
    }
    return out;
  }

  static String intArray(Collection<Integer> ids) {
    StringBuilder out = new StringBuilder("{");
    for (Integer id : ids) {
      if (out.length() > 1) {
        out.append(',');
      }
      out.append(id.intValue());
    }
    return out.append('}').toString();
  }

  static String uuidArray(Collection<UUID> ids) {
    StringBuilder out = new StringBuilder("{");
    for (UUID id : ids) {
      if (out.length() > 1) {
        out.append(',');
      }
      out.append(id);
    }
    return out.append('}').toString();
  }

  /** A text array literal of closed-list values (no quoting needed: letters only). */
  static String textArray(Collection<String> values) {
    StringBuilder out = new StringBuilder("{");
    for (String v : values) {
      if (!v.matches("[a-z0-9_]+")) {
        throw new IllegalArgumentException("not a closed-list value: " + v);
      }
      if (out.length() > 1) {
        out.append(',');
      }
      out.append(v);
    }
    return out.append('}').toString();
  }

  private static @Nullable Timestamp ts(@Nullable Instant instant) {
    return instant == null ? null : Timestamp.from(instant);
  }

  static Instant instant(Timestamp t) {
    return t.toInstant();
  }

  static @Nullable Instant nullableInstant(@Nullable Timestamp t) {
    return t == null ? null : t.toInstant();
  }
}
