/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.ndm;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * The alert transitions that name a network device (docs/26 section 3.1.5, ADR-0011 C-327): the
 * FIRING and RESOLVED rows of {@code argos.alert_events} whose group values carry a {@code device}
 * (and optionally a {@code device_namespace}) among the devices asked for. Read only; the network
 * events screen merges them with the state events and traps of ClickHouse.
 */
@Repository
public class NdmAlertTransitionRepository {

  private static final int QUERY_TIMEOUT_SECONDS = 10;

  private static final String INNER =
      "SELECT e.id, e.ts, e.to_state, e.group_values::text AS gv,"
          + " r.name AS rule_name, e.group_values->>'device_namespace' AS ns,"
          + " e.group_values->>'device' AS nm,"
          + " CASE WHEN e.to_state = 'RESOLVED' THEN 'info'"
          + " WHEN e.severity = 'critical' THEN 'critical' ELSE 'warning' END AS sev"
          + " FROM argos.alert_events e LEFT JOIN argos.alert_rules r ON r.id = e.rule_id"
          + " WHERE e.ts >= ? AND e.ts < ? AND e.to_state IN ('FIRING', 'RESOLVED')"
          + " AND e.group_values IS NOT NULL AND e.group_values->>'device' IS NOT NULL"
          + " AND EXISTS (SELECT 1 FROM unnest(?::text[], ?::text[]) AS v(ns, nm)"
          + " WHERE v.nm = e.group_values->>'device'"
          + " AND (e.group_values->>'device_namespace' IS NULL"
          + " OR v.ns = e.group_values->>'device_namespace'))";

  private static final String FILTER =
      " WHERE (cardinality(?::text[]) = 0 OR x.sev = ANY (?::text[]))"
          + " AND (NOT ? OR x.sev = 'critical')";

  private static final String SELECT =
      "SELECT x.id, x.ts, x.to_state, x.gv, x.rule_name, x.ns, x.nm, x.sev FROM ("
          + INNER
          + ") x"
          + FILTER
          + " ORDER BY x.ts DESC, x.id DESC LIMIT ?";

  /**
   * What to read.
   *
   * @param from the first instant, inclusive
   * @param to the last instant, exclusive
   * @param devices the devices whose alerts count: a namespace and a display name each
   * @param severities the line severities kept ({@code critical}, {@code warning}, {@code info}),
   *     empty for all
   * @param criticalOnly only {@code critical} lines
   */
  public record Query(
      Instant from,
      Instant to,
      List<DeviceKey> devices,
      List<String> severities,
      boolean criticalOnly) {

    public Query {
      devices = List.copyOf(devices);
      severities = List.copyOf(severities);
    }
  }

  /**
   * A device as alert group values name it.
   *
   * @param namespace the device namespace
   * @param name the device display name
   */
  public record DeviceKey(String namespace, String name) {}

  /**
   * One transition.
   *
   * @param id the alert event id
   * @param ts when
   * @param toState {@code FIRING} or {@code RESOLVED}
   * @param groupValues the group values as JSON text, or null
   * @param ruleName the rule's name, or null when the rule is gone
   * @param namespace the {@code device_namespace} group value, or null
   * @param device the {@code device} group value
   * @param severity the line severity: {@code info} for a resolution, else {@code critical} or
   *     {@code warning}
   */
  public record Transition(
      UUID id,
      Instant ts,
      String toState,
      @Nullable String groupValues,
      @Nullable String ruleName,
      @Nullable String namespace,
      @Nullable String device,
      String severity) {}

  private final JdbcTemplate jdbc;

  public NdmAlertTransitionRepository(DataSource dataSource) {
    JdbcTemplate t = new JdbcTemplate(dataSource);
    t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
    this.jdbc = t;
  }

  /** The newest {@code limit} transitions of the query, newest first. */
  public List<Transition> newest(Query q, int limit) {
    List<Transition> out = new ArrayList<>();
    each(q, limit, out::add);
    return out;
  }

  /** Hands the newest {@code limit} transitions of the query to {@code sink}, newest first. */
  public void each(Query q, int limit, Consumer<Transition> sink) {
    if (q.devices().isEmpty() || limit <= 0) {
      return;
    }
    jdbc.query(
        con -> {
          PreparedStatement ps = con.prepareStatement(SELECT);
          bind(ps, con, q);
          ps.setInt(8, limit);
          return ps;
        },
        rs -> {
          sink.accept(
              new Transition(
                  rs.getObject("id", UUID.class),
                  rs.getTimestamp("ts").toInstant(),
                  rs.getString("to_state"),
                  rs.getString("gv"),
                  rs.getString("rule_name"),
                  rs.getString("ns"),
                  rs.getString("nm"),
                  rs.getString("sev")));
        });
  }

  private static void bind(PreparedStatement ps, Connection con, Query q) throws SQLException {
    List<String> ns = new ArrayList<>();
    List<String> nm = new ArrayList<>();
    for (DeviceKey d : q.devices()) {
      ns.add(d.namespace());
      nm.add(d.name());
    }
    Array sev = con.createArrayOf("text", q.severities().toArray());
    ps.setTimestamp(1, Timestamp.from(q.from()));
    ps.setTimestamp(2, Timestamp.from(q.to()));
    ps.setArray(3, con.createArrayOf("text", ns.toArray()));
    ps.setArray(4, con.createArrayOf("text", nm.toArray()));
    ps.setArray(5, sev);
    ps.setArray(6, sev);
    ps.setBoolean(7, q.criticalOnly());
  }
}
