/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.dbm;

import java.sql.Array;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * The PostgreSQL reads of the Database Monitoring area screens that span several databases (docs/26
 * section 2.1, ADR-0011 C-326): the databases an application's statements link to, the alert
 * transitions and current alert states whose metric group names a database ({@code
 * group_values.db_entity}, V031), and the change counts of the recent-change band (settings history
 * and DBM events). Read only; every read is bounded by a key list and an explicit {@code LIMIT}.
 */
@Repository
public class DbmFleetRepository {

  /** Seconds a statement may take. */
  static final int QUERY_TIMEOUT_SECONDS = 10;

  /** Alert transitions read per call at most. */
  public static final int MAX_ALERT_EVENTS = 5_000;

  private final JdbcTemplate jdbc;

  public DbmFleetRepository(DataSource dataSource) {
    JdbcTemplate t = new JdbcTemplate(dataSource);
    t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
    this.jdbc = t;
  }

  /** The database entities the statements of an application link to ({@code dbm_apm_links}). */
  public Set<Long> linkedEntities(int appId, int limit) {
    return new LinkedHashSet<>(
        jdbc.query(
            "SELECT DISTINCT entity_id FROM argos.dbm_apm_links WHERE app_id = ?"
                + " ORDER BY entity_id LIMIT ?",
            (rs, i) -> rs.getLong(1),
            appId,
            limit));
  }

  /**
   * One alert transition of a database metric group.
   *
   * @param entityId the database entity of the group ({@code db_entity})
   * @param ruleId the rule
   * @param unit the group values as stored (the unit of the rule)
   * @param ts the transition time
   * @param toState the state after it
   * @param severity warn, critical or null
   */
  public record AlertTransition(
      long entityId,
      UUID ruleId,
      String unit,
      Instant ts,
      String toState,
      @Nullable String severity) {}

  /**
   * The transitions in {@code [from, to)} of alert units whose group names one of the databases,
   * oldest first.
   */
  public List<AlertTransition> alertTransitions(
      Collection<Long> entityIds, Instant from, Instant to, int limit) {
    if (entityIds.isEmpty()) {
      return List.of();
    }
    return jdbc.query(
        con -> {
          var ps =
              con.prepareStatement(
                  "SELECT group_values->>'db_entity' AS en, rule_id, group_values::text AS unit,"
                      + " ts, to_state, severity FROM argos.alert_events"
                      + " WHERE group_values IS NOT NULL"
                      + " AND group_values->>'db_entity' = ANY (?)"
                      + " AND ts >= ? AND ts < ? ORDER BY ts, id LIMIT ?");
          ps.setArray(1, unsigned(con, entityIds));
          ps.setTimestamp(2, Timestamp.from(from));
          ps.setTimestamp(3, Timestamp.from(to));
          ps.setInt(4, limit);
          return ps;
        },
        (rs, i) ->
            new AlertTransition(
                Long.parseUnsignedLong(rs.getString("en")),
                rs.getObject("rule_id", UUID.class),
                rs.getString("unit"),
                rs.getTimestamp("ts").toInstant(),
                rs.getString("to_state"),
                rs.getString("severity")));
  }

  /**
   * The last transition before {@code before} (and not before {@code since}) of each alert unit
   * whose group names one of the databases: the state a band starts with at the range start.
   */
  public List<AlertTransition> alertStatesBefore(
      Collection<Long> entityIds, Instant since, Instant before, int limit) {
    if (entityIds.isEmpty()) {
      return List.of();
    }
    return jdbc.query(
        con -> {
          var ps =
              con.prepareStatement(
                  "SELECT DISTINCT ON (rule_id, group_values::text)"
                      + " group_values->>'db_entity' AS en, rule_id, group_values::text AS unit,"
                      + " ts, to_state, severity FROM argos.alert_events"
                      + " WHERE group_values IS NOT NULL"
                      + " AND group_values->>'db_entity' = ANY (?)"
                      + " AND ts >= ? AND ts < ?"
                      + " ORDER BY rule_id, group_values::text, ts DESC, id DESC LIMIT ?");
          ps.setArray(1, unsigned(con, entityIds));
          ps.setTimestamp(2, Timestamp.from(since));
          ps.setTimestamp(3, Timestamp.from(before));
          ps.setInt(4, limit);
          return ps;
        },
        (rs, i) ->
            new AlertTransition(
                Long.parseUnsignedLong(rs.getString("en")),
                rs.getObject("rule_id", UUID.class),
                rs.getString("unit"),
                rs.getTimestamp("ts").toInstant(),
                rs.getString("to_state"),
                rs.getString("severity")));
  }

  /**
   * One current alert unit of a database metric group that is firing or acknowledged now.
   *
   * @param entityId the database entity of the group
   * @param ruleId the rule
   * @param unit the group values as stored
   * @param severity warn or critical
   * @param firingSince when it fired
   * @param eventId the alert event of the current firing, or null
   */
  public record ActiveUnit(
      long entityId,
      UUID ruleId,
      String unit,
      String severity,
      @Nullable Instant firingSince,
      @Nullable UUID eventId) {}

  /** The units of the databases that are FIRING or ACKED now (rules not deleted). */
  public List<ActiveUnit> activeUnits(Collection<Long> entityIds, int limit) {
    if (entityIds.isEmpty()) {
      return List.of();
    }
    return jdbc.query(
        con -> {
          var ps =
              con.prepareStatement(
                  "SELECT s.group_values->>'db_entity' AS en, s.rule_id,"
                      + " s.group_values::text AS unit, s.severity, s.firing_since, s.event_id"
                      + " FROM argos.alert_states s JOIN argos.alert_rules r ON r.id = s.rule_id"
                      + " WHERE s.state IN ('FIRING', 'ACKED') AND r.deleted_at IS NULL"
                      + " AND s.group_values IS NOT NULL"
                      + " AND s.group_values->>'db_entity' = ANY (?)"
                      + " ORDER BY s.firing_since NULLS LAST, s.rule_id LIMIT ?");
          ps.setArray(1, unsigned(con, entityIds));
          ps.setInt(2, limit);
          return ps;
        },
        (rs, i) -> {
          Timestamp since = rs.getTimestamp("firing_since");
          return new ActiveUnit(
              Long.parseUnsignedLong(rs.getString("en")),
              rs.getObject("rule_id", UUID.class),
              rs.getString("unit"),
              rs.getString("severity") == null ? "warn" : rs.getString("severity"),
              since == null ? null : since.toInstant(),
              rs.getObject("event_id", UUID.class));
        });
  }

  /** The number of setting changes per database in {@code [from, to)}. */
  public Map<Long, Long> settingChanges(Collection<Long> entityIds, Instant from, Instant to) {
    Map<Long, Long> out = new HashMap<>();
    if (entityIds.isEmpty()) {
      return out;
    }
    jdbc.query(
        con -> {
          var ps =
              con.prepareStatement(
                  "SELECT entity_id, count(*) FROM argos.dbm_settings_history"
                      + " WHERE entity_id = ANY (?) AND changed_at >= ? AND changed_at < ?"
                      + " GROUP BY entity_id");
          ps.setArray(1, con.createArrayOf("bigint", entityIds.toArray()));
          ps.setTimestamp(2, Timestamp.from(from));
          ps.setTimestamp(3, Timestamp.from(to));
          return ps;
        },
        rs -> {
          out.put(rs.getLong(1), rs.getLong(2));
        });
    return out;
  }

  /**
   * The number of DBM events ({@code dbm_events}, V041) per type in {@code [from, to)} of the
   * databases (as the instance; a cluster's events count once for the cluster entity).
   */
  public Map<String, Long> eventCounts(Collection<Long> entityIds, Instant from, Instant to) {
    Map<String, Long> out = new HashMap<>();
    if (entityIds.isEmpty()) {
      return out;
    }
    jdbc.query(
        con -> {
          var ps =
              con.prepareStatement(
                  "SELECT type, count(*) FROM argos.dbm_events"
                      + " WHERE entity_id = ANY (?) AND ts >= ? AND ts < ? GROUP BY type");
          ps.setArray(1, con.createArrayOf("bigint", entityIds.toArray()));
          ps.setTimestamp(2, Timestamp.from(from));
          ps.setTimestamp(3, Timestamp.from(to));
          return ps;
        },
        rs -> {
          out.put(rs.getString(1), rs.getLong(2));
        });
    return out;
  }

  /**
   * One query text of a signature.
   *
   * @param signature the query signature
   * @param text the masked text
   * @param truncated whether it is incomplete
   */
  public record SignatureText(long signature, String text, boolean truncated) {}

  /** The texts of signatures as any of the databases last stored them. */
  public Map<Long, SignatureText> texts(Collection<Long> entityIds, Collection<Long> signatures) {
    Map<Long, SignatureText> out = new HashMap<>();
    if (entityIds.isEmpty() || signatures.isEmpty()) {
      return out;
    }
    jdbc.query(
        con -> {
          var ps =
              con.prepareStatement(
                  "SELECT DISTINCT ON (query_signature) query_signature, text, truncated"
                      + " FROM argos.dbm_query_text"
                      + " WHERE entity_id = ANY (?) AND query_signature = ANY (?)"
                      + " ORDER BY query_signature, last_seen DESC");
          ps.setArray(1, con.createArrayOf("bigint", entityIds.toArray()));
          ps.setArray(2, con.createArrayOf("bigint", signatures.toArray()));
          return ps;
        },
        rs -> {
          long sig = rs.getLong(1);
          out.put(sig, new SignatureText(sig, rs.getString(2), rs.getBoolean(3)));
        });
    return out;
  }

  /** The signatures of the databases whose text contains {@code search} (case-insensitive). */
  public List<Long> searchTexts(Collection<Long> entityIds, String search, int limit) {
    if (entityIds.isEmpty()) {
      return List.of();
    }
    String pattern = "%" + DbmRepository.likeEscape(search) + "%";
    return jdbc.query(
        con -> {
          var ps =
              con.prepareStatement(
                  "SELECT query_signature FROM argos.dbm_query_text"
                      + " WHERE entity_id = ANY (?) AND text ILIKE ? ESCAPE '!'"
                      + " GROUP BY query_signature ORDER BY max(last_seen) DESC LIMIT ?");
          ps.setArray(1, con.createArrayOf("bigint", entityIds.toArray()));
          ps.setString(2, pattern);
          ps.setInt(3, limit);
          return ps;
        },
        (rs, i) -> rs.getLong(1));
  }

  private static Array unsigned(java.sql.Connection con, Collection<Long> ids)
      throws java.sql.SQLException {
    List<String> values = new ArrayList<>(ids.size());
    for (long id : ids) {
      values.add(Long.toUnsignedString(id));
    }
    return con.createArrayOf("text", values.toArray());
  }
}
