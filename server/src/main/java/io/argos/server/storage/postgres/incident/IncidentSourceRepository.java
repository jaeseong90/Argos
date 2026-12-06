/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.incident;

import static io.argos.server.storage.postgres.incident.IncidentRepository.instant;
import static io.argos.server.storage.postgres.incident.IncidentRepository.intArray;
import static io.argos.server.storage.postgres.incident.IncidentRepository.textArray;
import static io.argos.server.storage.postgres.incident.IncidentRepository.uuidArray;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * The rows an incident's timeline and "what changed" merge read-only from the tables of other
 * features (ADR-0010 C-285 (8)): the transitions of the linked alerts ({@code alert_events}), the
 * events of the linked applications and of the server ({@code events}), the commands sent to their
 * instances ({@code commands}: type, actor and status, never a result body) and the evidence the
 * alert engine captured at a critical firing ({@code alert_event_captures}, V025). Visibility is
 * the caller's: every row carries its application.
 */
@Repository
public class IncidentSourceRepository {

  /** Seconds a statement may take. */
  static final int QUERY_TIMEOUT_SECONDS = 10;

  private static final Logger LOG = LoggerFactory.getLogger(IncidentSourceRepository.class);

  /** SQLSTATE of a relation that does not exist. */
  private static final String UNDEFINED_TABLE = "42P01";

  private final JdbcTemplate jdbc;

  public IncidentSourceRepository(DataSource dataSource) {
    JdbcTemplate t = new JdbcTemplate(dataSource);
    t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
    this.jdbc = t;
  }

  /**
   * One alert transition.
   *
   * @param eventId the event
   * @param ts its time
   * @param ruleId its rule
   * @param ruleName the rule's name, or null
   * @param metric the rule's metric, or null
   * @param appId the application, or null (a server alert)
   * @param env the environment, or null
   * @param targetKind the target kind, or null
   * @param targetId the target id, or null
   * @param targetName the target's name, or null
   * @param fromState the state before, or null
   * @param toState the state after
   * @param severity {@code warn} or {@code critical}, or null
   * @param reason why the transition happened, or null
   */
  public record AlertTransitionRow(
      UUID eventId,
      Instant ts,
      UUID ruleId,
      @Nullable String ruleName,
      @Nullable String metric,
      @Nullable Integer appId,
      @Nullable String env,
      @Nullable String targetKind,
      @Nullable Long targetId,
      @Nullable String targetName,
      @Nullable String fromState,
      String toState,
      @Nullable String severity,
      @Nullable String reason) {}

  /**
   * One {@code events} row.
   *
   * @param id the event
   * @param ts its time
   * @param appId the application, or null (a server event)
   * @param instanceId the instance, or null
   * @param instanceName the instance's name, or null
   * @param type the stored type
   * @param title the title, or null
   * @param version the version (deploys), or null
   * @param stateTo the state a {@code state} event led to, or null
   * @param actorName the user who created it, or null for automatic events
   */
  public record EventRow(
      UUID id,
      Instant ts,
      @Nullable Integer appId,
      @Nullable Integer instanceId,
      @Nullable String instanceName,
      String type,
      @Nullable String title,
      @Nullable String version,
      @Nullable String stateTo,
      @Nullable String actorName) {}

  /**
   * One command sent to an instance (never its result).
   *
   * @param id the command
   * @param ts the request time
   * @param appId the instance's application
   * @param instanceId the instance
   * @param instanceName its name, or null
   * @param type the command type
   * @param actorName the requesting user's name, or null (the server)
   * @param status {@code QUEUED}, {@code SENT}, {@code DONE}, {@code FAILED} or {@code EXPIRED}
   */
  public record CommandRow(
      UUID id,
      Instant ts,
      int appId,
      int instanceId,
      @Nullable String instanceName,
      String type,
      @Nullable String actorName,
      String status) {}

  /**
   * One piece of evidence captured at a critical firing (V025 {@code alert_event_captures}).
   *
   * @param eventId the alert event
   * @param ts when it was recorded
   * @param appId the application, or null
   * @param instanceId the instance, or null
   * @param instanceName the instance's name, or null
   * @param commandId the command sent, or null when it was skipped
   * @param kind what was captured ({@code thread_dump}, {@code heap_histogram}, ...)
   * @param skipReason why it was not sent, or null
   */
  public record CaptureRow(
      UUID eventId,
      Instant ts,
      @Nullable Integer appId,
      @Nullable Integer instanceId,
      @Nullable String instanceName,
      @Nullable UUID commandId,
      String kind,
      @Nullable String skipReason) {}

  /**
   * The transitions in {@code [from, to)} of the rules and targets of the incident's linked alerts,
   * oldest first, at most {@code limit}.
   */
  public List<AlertTransitionRow> linkedAlertTransitions(
      UUID incidentId, Instant from, Instant to, int limit) {
    return jdbc.query(
        "SELECT y.id, y.ts, y.rule_id, r.name, r.spec->>'metric', y.app_id, y.env,"
            + " y.target_kind, y.target_id, y.target_name, y.from_state, y.to_state, y.severity,"
            + " y.reason FROM argos.alert_events y LEFT JOIN argos.alert_rules r"
            + " ON r.id = y.rule_id WHERE y.ts >= ? AND y.ts < ? AND EXISTS (SELECT 1"
            + " FROM argos.incident_alerts la JOIN argos.alert_events e ON e.id = la.event_id"
            + " AND e.ts = la.event_ts WHERE la.incident_id = ? AND la.rule_id = y.rule_id"
            + " AND e.target_kind IS NOT DISTINCT FROM y.target_kind"
            + " AND e.target_id IS NOT DISTINCT FROM y.target_id)"
            + " ORDER BY y.ts, y.id LIMIT ?",
        (rs, n) -> transition(rs),
        Timestamp.from(from),
        Timestamp.from(to),
        incidentId,
        limit);
  }

  /**
   * FIRING transitions in {@code [from, to)} of rules on {@code metrics} for {@code appIds} (and
   * server alerts when {@code server}), newest first, at most {@code limit}: the disk alerts of
   * "what changed".
   */
  public List<AlertTransitionRow> firingOfMetrics(
      Collection<Integer> appIds,
      boolean server,
      Set<String> metrics,
      Instant from,
      Instant to,
      int limit) {
    if ((appIds.isEmpty() && !server) || metrics.isEmpty()) {
      return List.of();
    }
    return jdbc.query(
        "SELECT y.id, y.ts, y.rule_id, r.name, r.spec->>'metric', y.app_id, y.env,"
            + " y.target_kind, y.target_id, y.target_name, y.from_state, y.to_state, y.severity,"
            + " y.reason FROM argos.alert_events y JOIN argos.alert_rules r ON r.id = y.rule_id"
            + " WHERE y.ts >= ? AND y.ts < ? AND y.to_state = 'FIRING'"
            + " AND (y.from_state IS NULL OR y.from_state NOT IN ('FIRING', 'ACKED'))"
            + " AND r.spec->>'metric' = ANY (CAST(? AS text[]))"
            + " AND (y.app_id = ANY (CAST(? AS integer[])) OR (? AND y.app_id IS NULL))"
            + " ORDER BY y.ts DESC, y.id DESC LIMIT ?",
        (rs, n) -> transition(rs),
        Timestamp.from(from),
        Timestamp.from(to),
        textArray(metrics),
        intArray(appIds),
        server,
        limit);
  }

  /**
   * The {@code events} rows in {@code [from, to)} of {@code appIds}, plus the server's own rows (no
   * application: server start and stop, emergency retention) when {@code server}, of the stored
   * {@code types} (all when empty), oldest first ({@code newestFirst} false) or newest first, at
   * most {@code limit}.
   */
  public List<EventRow> events(
      Collection<Integer> appIds,
      boolean server,
      Set<String> types,
      Instant from,
      Instant to,
      boolean newestFirst,
      int limit) {
    if (appIds.isEmpty() && !server) {
      return List.of();
    }
    StringBuilder sql =
        new StringBuilder(
            "SELECT e.id, e.ts, e.app_id, e.instance_id, i.name, e.type, e.title, e.version,"
                + " e.detail->>'to', u.username FROM argos.events e"
                + " LEFT JOIN argos.instances i ON i.id = e.instance_id"
                + " LEFT JOIN argos.users u ON u.id = e.created_by"
                + " WHERE e.ts >= ? AND e.ts < ?"
                + " AND (e.app_id = ANY (CAST(? AS integer[])) OR (? AND e.app_id IS NULL))");
    List<Object> args = new ArrayList<>();
    args.add(Timestamp.from(from));
    args.add(Timestamp.from(to));
    args.add(intArray(appIds));
    args.add(server);
    if (!types.isEmpty()) {
      sql.append(" AND e.type = ANY (CAST(? AS text[]))");
      args.add(textArray(types));
    }
    sql.append(newestFirst ? " ORDER BY e.ts DESC, e.id DESC" : " ORDER BY e.ts, e.id");
    sql.append(" LIMIT ?");
    args.add(limit);
    return jdbc.query(
        sql.toString(),
        (rs, n) ->
            new EventRow(
                rs.getObject(1, UUID.class),
                instant(rs.getTimestamp(2)),
                (Integer) rs.getObject(3),
                (Integer) rs.getObject(4),
                rs.getString(5),
                rs.getString(6),
                rs.getString(7),
                rs.getString(8),
                rs.getString(9),
                rs.getString(10)),
        args.toArray());
  }

  /**
   * The commands requested in {@code [from, to)} for the instances of {@code appIds}, oldest first,
   * at most {@code limit}: type, actor and status only.
   */
  public List<CommandRow> commands(
      Collection<Integer> appIds, Instant from, Instant to, int limit) {
    if (appIds.isEmpty()) {
      return List.of();
    }
    return jdbc.query(
        "SELECT c.id, c.requested_at, i.app_id, c.instance_id, i.name, c.type, u.username,"
            + " c.status FROM argos.commands c JOIN argos.instances i ON i.id = c.instance_id"
            + " LEFT JOIN argos.users u ON u.id = c.requested_by"
            + " WHERE c.requested_at >= ? AND c.requested_at < ?"
            + " AND i.app_id = ANY (CAST(? AS integer[]))"
            + " ORDER BY c.requested_at, c.id LIMIT ?",
        (rs, n) ->
            new CommandRow(
                rs.getObject(1, UUID.class),
                instant(rs.getTimestamp(2)),
                rs.getInt(3),
                rs.getInt(4),
                rs.getString(5),
                rs.getString(6),
                rs.getString(7),
                rs.getString(8)),
        Timestamp.from(from),
        Timestamp.from(to),
        intArray(appIds),
        limit);
  }

  /**
   * The evidence captured for {@code eventIds}, oldest first, at most {@code limit}. Empty when the
   * capture table does not exist (a schema before V025).
   */
  public List<CaptureRow> captures(Collection<UUID> eventIds, int limit) {
    if (eventIds.isEmpty()) {
      return List.of();
    }
    try {
      return jdbc.query(
          "SELECT c.event_id, c.created_at, c.app_id, c.instance_id,"
              + " COALESCE(c.instance_name, i.name), c.command_id,"
              + " c.kind, c.skip_reason FROM argos.alert_event_captures c"
              + " LEFT JOIN argos.instances i ON i.id = c.instance_id"
              + " WHERE c.event_id = ANY (CAST(? AS uuid[]))"
              + " ORDER BY c.created_at, c.event_id LIMIT ?",
          (rs, n) ->
              new CaptureRow(
                  rs.getObject(1, UUID.class),
                  instant(rs.getTimestamp(2)),
                  (Integer) rs.getObject(3),
                  (Integer) rs.getObject(4),
                  rs.getString(5),
                  rs.getObject(6, UUID.class),
                  rs.getString(7),
                  rs.getString(8)),
          uuidArray(eventIds),
          limit);
    } catch (DataAccessException e) {
      if (undefinedTable(e)) {
        LOG.debug("alert_event_captures is not there yet: no captured evidence");
        return List.of();
      }
      throw e;
    }
  }

  private static boolean undefinedTable(DataAccessException e) {
    Throwable t = e;
    while (t != null) {
      if (t instanceof java.sql.SQLException s && UNDEFINED_TABLE.equals(s.getSQLState())) {
        return true;
      }
      t = t.getCause();
    }
    return false;
  }

  private static AlertTransitionRow transition(java.sql.ResultSet rs) throws java.sql.SQLException {
    return new AlertTransitionRow(
        rs.getObject(1, UUID.class),
        instant(rs.getTimestamp(2)),
        rs.getObject(3, UUID.class),
        rs.getString(4),
        rs.getString(5),
        (Integer) rs.getObject(6),
        rs.getString(7),
        rs.getString(8),
        (Long) rs.getObject(9),
        rs.getString(10),
        rs.getString(11),
        rs.getString(12),
        rs.getString(13),
        rs.getString(14));
  }
}
