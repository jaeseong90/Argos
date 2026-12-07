/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.alert.rule;

import static io.argos.server.storage.postgres.alert.rule.AlertRuleRepository.instant;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * {@code alert_states} (PostgreSQL V007, 12 §5.4): the state of each rule and evaluation unit,
 * written on transitions only and read when the engine starts (WO-25).
 */
@Repository
public class AlertStateRepository {

  private static final String COLUMNS =
      "rule_id, unit_key, app_id, env, target_kind, target_id, target_name, state, severity,"
          + " state_since, pending_since, firing_since, recover_since, last_notified_at,"
          + " deescalate_to, before_no_data, event_id, event_ts, value, threshold, acked_by,"
          + " acked_at, ack_note, inhibited_by, firing_notified, maintenance_id, ack_expires_at,"
          + " escalation_base_at, escalation_sent, renotify_count, captured, group_values";

  private final JdbcTemplate jdbc;

  public AlertStateRepository(DataSource dataSource) {
    JdbcTemplate t = new JdbcTemplate(dataSource);
    t.setQueryTimeout(AlertRuleRepository.QUERY_TIMEOUT_SECONDS);
    this.jdbc = t;
  }

  /** Inserts or replaces the row of {@code (rule_id, unit_key)}. */
  public void upsert(StateRow r) {
    Preparedness p = r.preparedness();
    jdbc.update(
        "INSERT INTO argos.alert_states ("
            + COLUMNS
            + ", updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,"
            + " ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), now())"
            + " ON CONFLICT (rule_id, unit_key) DO UPDATE SET"
            + " app_id ="
            + " EXCLUDED.app_id, env = EXCLUDED.env, target_kind = EXCLUDED.target_kind, target_id"
            + " = EXCLUDED.target_id, target_name = EXCLUDED.target_name, state = EXCLUDED.state,"
            + " severity = EXCLUDED.severity, state_since = EXCLUDED.state_since, pending_since ="
            + " EXCLUDED.pending_since, firing_since = EXCLUDED.firing_since, recover_since ="
            + " EXCLUDED.recover_since, last_notified_at = EXCLUDED.last_notified_at,"
            + " deescalate_to = EXCLUDED.deescalate_to, before_no_data = EXCLUDED.before_no_data,"
            + " event_id = EXCLUDED.event_id, event_ts = EXCLUDED.event_ts, value ="
            + " EXCLUDED.value, threshold = EXCLUDED.threshold, acked_by = EXCLUDED.acked_by,"
            + " acked_at = EXCLUDED.acked_at, ack_note = EXCLUDED.ack_note, inhibited_by ="
            + " EXCLUDED.inhibited_by, firing_notified = EXCLUDED.firing_notified, maintenance_id ="
            + " EXCLUDED.maintenance_id, ack_expires_at = EXCLUDED.ack_expires_at,"
            + " escalation_base_at = EXCLUDED.escalation_base_at, escalation_sent ="
            + " EXCLUDED.escalation_sent, renotify_count = EXCLUDED.renotify_count, captured ="
            + " EXCLUDED.captured, group_values = EXCLUDED.group_values, updated_at = now()",
        r.ruleId(),
        r.unitKey(),
        r.appId(),
        r.env(),
        r.targetKind(),
        r.targetId(),
        r.targetName(),
        r.state(),
        r.severity(),
        ts(r.stateSince()),
        ts(r.pendingSince()),
        ts(r.firingSince()),
        ts(r.recoverSince()),
        ts(r.lastNotifiedAt()),
        r.deescalateTo(),
        r.beforeNoData(),
        r.eventId(),
        ts(r.eventTs()),
        r.value(),
        r.threshold(),
        r.ackedBy(),
        ts(r.ackedAt()),
        r.ackNote(),
        r.inhibitedBy(),
        r.firingNotified(),
        p.maintenanceId(),
        ts(p.ackExpiresAt()),
        ts(p.escalationBaseAt()),
        p.escalationSent().toArray(new String[0]),
        p.renotifyCount(),
        p.captured(),
        GroupValues.toJson(r.groupValues()));
  }

  /** Every stored state (the engine's restore). */
  public List<StateRow> loadAll() {
    return jdbc.query(
        "SELECT " + COLUMNS + " FROM argos.alert_states ORDER BY rule_id, unit_key",
        AlertStateRepository::row);
  }

  /** Removes the states of a rule (after the rule was deleted and its alerts resolved). */
  public void deleteRule(UUID ruleId) {
    jdbc.update("DELETE FROM argos.alert_states WHERE rule_id = ?", ruleId);
  }

  /** Removes one state. */
  public void delete(UUID ruleId, String unitKey) {
    jdbc.update(
        "DELETE FROM argos.alert_states WHERE rule_id = ? AND unit_key = ?", ruleId, unitKey);
  }

  private static Timestamp ts(Instant i) {
    return i == null ? null : Timestamp.from(i);
  }

  private static StateRow row(ResultSet rs, int i) throws SQLException {
    int app = rs.getInt(3);
    Integer appId = rs.wasNull() ? null : app;
    long target = rs.getLong(6);
    Long targetId = rs.wasNull() ? null : target;
    double v = rs.getDouble(19);
    Double value = rs.wasNull() ? null : v;
    double t = rs.getDouble(20);
    Double threshold = rs.wasNull() ? null : t;
    return new StateRow(
        rs.getObject(1, UUID.class),
        rs.getString(2),
        appId,
        rs.getString(4),
        rs.getString(5),
        targetId,
        rs.getString(7),
        rs.getString(8),
        rs.getString(9),
        instant(rs.getTimestamp(10)),
        instant(rs.getTimestamp(11)),
        instant(rs.getTimestamp(12)),
        instant(rs.getTimestamp(13)),
        instant(rs.getTimestamp(14)),
        rs.getString(15),
        rs.getString(16),
        rs.getObject(17, UUID.class),
        instant(rs.getTimestamp(18)),
        value,
        threshold,
        rs.getObject(21, UUID.class),
        instant(rs.getTimestamp(22)),
        rs.getString(23),
        rs.getObject(24, UUID.class),
        rs.getBoolean(25),
        new Preparedness(
            rs.getObject(26, UUID.class),
            instant(rs.getTimestamp(27)),
            instant(rs.getTimestamp(28)),
            texts(rs.getArray(29)),
            rs.getInt(30),
            rs.getBoolean(31)),
        GroupValues.fromJson(rs.getString(32)));
  }

  private static List<String> texts(java.sql.Array a) throws SQLException {
    if (a == null) {
      return List.of();
    }
    List<String> out = new java.util.ArrayList<>();
    for (Object o : (Object[]) a.getArray()) {
      out.add(String.valueOf(o));
    }
    return out;
  }

  /**
   * One {@code alert_states} row (see V007 for the columns).
   *
   * @param ruleId the rule
   * @param unitKey the evaluation unit
   * @param appId the application, null for server rules
   * @param env the environment, or null
   * @param targetKind app, instance, service, ext_host or server
   * @param targetId the unit's id, or null
   * @param targetName the unit's name, or null
   * @param state the state
   * @param severity warn or critical, or null
   * @param stateSince when the state was entered
   * @param pendingSince when the condition was first true
   * @param firingSince the FIRING transition
   * @param recoverSince when the recovery condition was first true
   * @param lastNotifiedAt the last notification
   * @param deescalateTo the severity of the next renotify, or null
   * @param beforeNoData the state NO_DATA interrupted, or null
   * @param eventId the event of the current firing
   * @param eventTs its time
   * @param value the last value
   * @param threshold the threshold of its severity
   * @param ackedBy the acknowledging user
   * @param ackedAt the acknowledgement time
   * @param ackNote the acknowledgement note
   * @param inhibitedBy the source firing that holds the unit's notifications (V017, C-274), or null
   * @param firingNotified false while the current firing's notification is held (V017)
   * @param preparedness the outage preparedness state (V025, ADR-0010 C-285)
   * @param groupValues the group-by values of a {@code metric_query} unit (V031, ADR-0011 C-295
   *     (3)), empty for every other unit
   */
  public record StateRow(
      UUID ruleId,
      String unitKey,
      Integer appId,
      String env,
      String targetKind,
      Long targetId,
      String targetName,
      String state,
      String severity,
      Instant stateSince,
      Instant pendingSince,
      Instant firingSince,
      Instant recoverSince,
      Instant lastNotifiedAt,
      String deescalateTo,
      String beforeNoData,
      UUID eventId,
      Instant eventTs,
      Double value,
      Double threshold,
      UUID ackedBy,
      Instant ackedAt,
      String ackNote,
      UUID inhibitedBy,
      boolean firingNotified,
      Preparedness preparedness,
      Map<String, String> groupValues) {

    /** Defaults the preparedness state and copies the group (its order kept). */
    public StateRow {
      preparedness = preparedness == null ? Preparedness.NONE : preparedness;
      groupValues =
          groupValues == null || groupValues.isEmpty()
              ? Map.of()
              : Collections.unmodifiableMap(new LinkedHashMap<>(groupValues));
    }

    /** A row of a unit without group values (every unit but a metric query's, before V031). */
    public StateRow(
        UUID ruleId,
        String unitKey,
        Integer appId,
        String env,
        String targetKind,
        Long targetId,
        String targetName,
        String state,
        String severity,
        Instant stateSince,
        Instant pendingSince,
        Instant firingSince,
        Instant recoverSince,
        Instant lastNotifiedAt,
        String deescalateTo,
        String beforeNoData,
        UUID eventId,
        Instant eventTs,
        Double value,
        Double threshold,
        UUID ackedBy,
        Instant ackedAt,
        String ackNote,
        UUID inhibitedBy,
        boolean firingNotified,
        Preparedness preparedness) {
      this(
          ruleId,
          unitKey,
          appId,
          env,
          targetKind,
          targetId,
          targetName,
          state,
          severity,
          stateSince,
          pendingSince,
          firingSince,
          recoverSince,
          lastNotifiedAt,
          deescalateTo,
          beforeNoData,
          eventId,
          eventTs,
          value,
          threshold,
          ackedBy,
          ackedAt,
          ackNote,
          inhibitedBy,
          firingNotified,
          preparedness,
          Map.of());
    }

    /** A row without preparedness state (before V025). */
    public StateRow(
        UUID ruleId,
        String unitKey,
        Integer appId,
        String env,
        String targetKind,
        Long targetId,
        String targetName,
        String state,
        String severity,
        Instant stateSince,
        Instant pendingSince,
        Instant firingSince,
        Instant recoverSince,
        Instant lastNotifiedAt,
        String deescalateTo,
        String beforeNoData,
        UUID eventId,
        Instant eventTs,
        Double value,
        Double threshold,
        UUID ackedBy,
        Instant ackedAt,
        String ackNote,
        UUID inhibitedBy,
        boolean firingNotified) {
      this(
          ruleId,
          unitKey,
          appId,
          env,
          targetKind,
          targetId,
          targetName,
          state,
          severity,
          stateSince,
          pendingSince,
          firingSince,
          recoverSince,
          lastNotifiedAt,
          deescalateTo,
          beforeNoData,
          eventId,
          eventTs,
          value,
          threshold,
          ackedBy,
          ackedAt,
          ackNote,
          inhibitedBy,
          firingNotified,
          Preparedness.NONE);
    }
  }

  /**
   * The outage preparedness state of a unit (V025, ADR-0010 C-285).
   *
   * @param maintenanceId the window covering the current firing, or null
   * @param ackExpiresAt the acknowledgement's expiry, or null
   * @param escalationBaseAt where the escalation clock started, or null
   * @param escalationSent the escalation steps sent
   * @param renotifyCount renotifications sent for the current firing
   * @param captured whether the current firing started its evidence capture
   */
  public record Preparedness(
      UUID maintenanceId,
      Instant ackExpiresAt,
      Instant escalationBaseAt,
      List<String> escalationSent,
      int renotifyCount,
      boolean captured) {

    /** Nothing. */
    public static final Preparedness NONE = new Preparedness(null, null, null, List.of(), 0, false);

    /** Copies. */
    public Preparedness {
      escalationSent = escalationSent == null ? List.of() : List.copyOf(escalationSent);
    }
  }
}
