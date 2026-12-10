/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.dbm;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * The PostgreSQL reads of the Database Monitoring change, analysis and incident views that span
 * several databases (docs/26 sections 2.1.4 and 2.4, ADR-0011 C-326): the setting changes of a set
 * of databases, alert rule names, and the databases named by the alerts linked to an incident. Read
 * only; every read is bounded by a key list and an explicit {@code LIMIT}.
 */
@Repository
public class DbmAnalysisRepository {

  /** Seconds a statement may take. */
  static final int QUERY_TIMEOUT_SECONDS = 10;

  private final JdbcTemplate jdbc;

  public DbmAnalysisRepository(DataSource dataSource) {
    JdbcTemplate t = new JdbcTemplate(dataSource);
    t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
    this.jdbc = t;
  }

  /**
   * One setting change.
   *
   * @param id the history row
   * @param entityId the database
   * @param name the setting
   * @param oldValue the value before (masked like the settings)
   * @param newValue the value after
   * @param changedAt when the change was seen
   */
  public record SettingChange(
      long id, long entityId, String name, String oldValue, String newValue, Instant changedAt) {}

  /** The setting changes of the databases in {@code [from, to)}, latest first. */
  public List<SettingChange> settingChanges(
      Collection<Long> entityIds, Instant from, Instant to, int limit) {
    if (entityIds.isEmpty()) {
      return List.of();
    }
    return jdbc.query(
        con -> {
          var ps =
              con.prepareStatement(
                  "SELECT id, entity_id, name, old_value, new_value, changed_at"
                      + " FROM argos.dbm_settings_history"
                      + " WHERE entity_id = ANY (?) AND changed_at >= ? AND changed_at < ?"
                      + " ORDER BY changed_at DESC, id DESC LIMIT ?");
          ps.setArray(1, con.createArrayOf("bigint", entityIds.toArray()));
          ps.setTimestamp(2, Timestamp.from(from));
          ps.setTimestamp(3, Timestamp.from(to));
          ps.setInt(4, limit);
          return ps;
        },
        (rs, i) ->
            new SettingChange(
                rs.getLong("id"),
                rs.getLong("entity_id"),
                rs.getString("name"),
                rs.getString("old_value"),
                rs.getString("new_value"),
                rs.getTimestamp("changed_at").toInstant()));
  }

  /** The names of alert rules (deleted ones included). */
  public Map<UUID, String> ruleNames(Collection<UUID> ids) {
    Map<UUID, String> out = new HashMap<>();
    if (ids.isEmpty()) {
      return out;
    }
    jdbc.query(
        con -> {
          var ps =
              con.prepareStatement("SELECT id, name FROM argos.alert_rules WHERE id = ANY (?)");
          ps.setArray(1, con.createArrayOf("uuid", ids.toArray()));
          return ps;
        },
        rs -> {
          out.put(rs.getObject(1, UUID.class), rs.getString(2));
        });
    return out;
  }

  /**
   * The databases named by the metric groups ({@code group_values.db_entity}) of the alerts linked
   * to an incident.
   */
  public Set<Long> incidentDatabases(UUID incidentId, int limit) {
    List<String> rows =
        jdbc.query(
            "SELECT DISTINCT e.group_values->>'db_entity' FROM argos.incident_alerts a"
                + " JOIN argos.alert_events e ON e.id = a.event_id AND e.ts = a.event_ts"
                + " WHERE a.incident_id = ? AND e.group_values IS NOT NULL"
                + " AND e.group_values->>'db_entity' IS NOT NULL LIMIT ?",
            (rs, i) -> rs.getString(1),
            incidentId,
            limit);
    Set<Long> out = new LinkedHashSet<>();
    for (String r : rows) {
      try {
        out.add(Long.parseUnsignedLong(r));
      } catch (NumberFormatException e) {
        // not a database entity id: ignored
      }
    }
    return out;
  }
}
