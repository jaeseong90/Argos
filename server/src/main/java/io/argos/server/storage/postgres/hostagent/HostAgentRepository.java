/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.hostagent;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@code host_agents} (PostgreSQL V049, V050, docs/27 section 3.3.4): the hosts that reported
 * through a host agent, the host token they are bound to (ADR-0011 C-339 (2)), their last report,
 * version, os, state and nginx endpoints.
 */
@Repository
public class HostAgentRepository {

  /** Most rows read (the server keeps them in memory). */
  public static final int MAX_ROWS = 20_000;

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final TypeReference<Map<String, String>> NGINX = new TypeReference<>() {};

  private static final String COLUMNS =
      "entity_id, host_name, token_id, bound_at, first_report, last_report, agent_version, os,"
          + " state, retired_at, nginx::text AS nginx";

  private static final String UPSERT =
      "INSERT INTO argos.host_agents (entity_id, host_name, token_id, bound_at, first_report,"
          + " last_report, agent_version, os, state, retired_at, nginx) VALUES (?, ?, ?, ?, ?, ?,"
          + " ?, ?, ?, ?, CAST(? AS jsonb)) ON CONFLICT (entity_id) DO UPDATE SET host_name ="
          + " EXCLUDED.host_name, token_id = EXCLUDED.token_id, bound_at = EXCLUDED.bound_at,"
          + " last_report = GREATEST(argos.host_agents.last_report, EXCLUDED.last_report),"
          + " agent_version = COALESCE(EXCLUDED.agent_version, argos.host_agents.agent_version),"
          + " os = COALESCE(EXCLUDED.os, argos.host_agents.os), state = EXCLUDED.state,"
          + " retired_at = EXCLUDED.retired_at, retired_by = CASE WHEN EXCLUDED.state = 'active'"
          + " THEN NULL ELSE argos.host_agents.retired_by END, nginx = EXCLUDED.nginx";

  private final JdbcTemplate jdbc;

  public HostAgentRepository(DataSource dataSource) {
    JdbcTemplate t = new JdbcTemplate(dataSource);
    t.setQueryTimeout(10);
    this.jdbc = t;
  }

  /**
   * One host agent row.
   *
   * @param entityId the host entity
   * @param hostName the host name of the last report
   * @param tokenId the host token the host is bound to, or null when unbound
   * @param boundAt when the binding was made, or null
   * @param firstReport the first report
   * @param lastReport the last stored report
   * @param agentVersion the collector version, or null
   * @param os the operating system, or null
   * @param state {@code active} or {@code retired}
   * @param retiredAt the retirement, or null
   * @param nginx the nginx endpoints with the time of their last points
   */
  public record HostAgentRow(
      long entityId,
      String hostName,
      @Nullable UUID tokenId,
      @Nullable Instant boundAt,
      Instant firstReport,
      Instant lastReport,
      @Nullable String agentVersion,
      @Nullable String os,
      String state,
      @Nullable Instant retiredAt,
      Map<String, Instant> nginx) {}

  /** Every row (at most {@value #MAX_ROWS}). */
  public List<HostAgentRow> all() {
    return jdbc.query(
        "SELECT " + COLUMNS + " FROM argos.host_agents ORDER BY entity_id LIMIT " + MAX_ROWS,
        (rs, row) -> map(rs));
  }

  /** The row of {@code entityId}. */
  public Optional<HostAgentRow> find(long entityId) {
    return jdbc
        .query(
            "SELECT " + COLUMNS + " FROM argos.host_agents WHERE entity_id = ?",
            (rs, row) -> map(rs),
            entityId)
        .stream()
        .findFirst();
  }

  /**
   * Stores rows as the server holds them (one batch): creates them or updates binding, last report,
   * version, os, state and nginx endpoints, and removes rows of other entities with the same host
   * name (an entity merged by an alias). The tracker calls it from its writer thread, never from a
   * collector thread (ADR-0011 C-339 (3)).
   */
  public void save(List<HostAgentRow> rows) {
    if (rows.isEmpty()) {
      return;
    }
    jdbc.batchUpdate(
        UPSERT,
        rows,
        rows.size(),
        (ps, r) -> {
          ps.setLong(1, r.entityId());
          ps.setString(2, r.hostName());
          ps.setObject(3, r.tokenId());
          ps.setTimestamp(4, r.boundAt() == null ? null : Timestamp.from(r.boundAt()));
          ps.setTimestamp(5, Timestamp.from(r.firstReport()));
          ps.setTimestamp(6, Timestamp.from(r.lastReport()));
          ps.setString(7, r.agentVersion());
          ps.setString(8, r.os());
          ps.setString(9, r.state());
          ps.setTimestamp(10, r.retiredAt() == null ? null : Timestamp.from(r.retiredAt()));
          ps.setString(11, json(r.nginx()));
        });
    jdbc.batchUpdate(
        "DELETE FROM argos.host_agents WHERE host_name = ? AND entity_id <> ?",
        rows,
        rows.size(),
        (ps, r) -> {
          ps.setString(1, r.hostName());
          ps.setLong(2, r.entityId());
        });
  }

  /**
   * Sets the state of {@code entityId}.
   *
   * @return whether the row exists
   */
  public boolean state(long entityId, String state, @Nullable UUID by, Instant at) {
    boolean retired = "retired".equals(state);
    return jdbc.update(
            "UPDATE argos.host_agents SET state = ?, retired_at = ?, retired_by = ? WHERE"
                + " entity_id = ?",
            state,
            retired ? Timestamp.from(at) : null,
            retired ? by : null,
            entityId)
        == 1;
  }

  /**
   * Sets the binding of {@code entityId} (an administrator's rebind, ADR-0011 C-339 (2)).
   *
   * @param tokenId the token to bind to, or null to unbind (the next report binds)
   * @return whether the row exists
   */
  public boolean bind(long entityId, @Nullable UUID tokenId, @Nullable Instant boundAt) {
    return jdbc.update(
            "UPDATE argos.host_agents SET token_id = ?, bound_at = ? WHERE entity_id = ?",
            tokenId,
            boundAt == null ? null : Timestamp.from(boundAt),
            entityId)
        == 1;
  }

  private static HostAgentRow map(ResultSet rs) throws SQLException {
    Timestamp retired = rs.getTimestamp("retired_at");
    Timestamp bound = rs.getTimestamp("bound_at");
    return new HostAgentRow(
        rs.getLong("entity_id"),
        rs.getString("host_name"),
        rs.getObject("token_id", UUID.class),
        bound == null ? null : bound.toInstant(),
        rs.getTimestamp("first_report").toInstant(),
        rs.getTimestamp("last_report").toInstant(),
        rs.getString("agent_version"),
        rs.getString("os"),
        rs.getString("state"),
        retired == null ? null : retired.toInstant(),
        nginx(rs.getString("nginx")));
  }

  private static Map<String, Instant> nginx(@Nullable String json) {
    if (json == null || json.isBlank()) {
      return Map.of();
    }
    try {
      Map<String, String> raw = JSON.readValue(json, NGINX);
      Map<String, Instant> out = new TreeMap<>();
      raw.forEach(
          (k, v) -> {
            try {
              out.put(k, Instant.parse(v));
            } catch (RuntimeException e) {
              // an unreadable entry is skipped
            }
          });
      return out;
    } catch (JacksonException e) {
      return Map.of();
    }
  }

  private static String json(Map<String, Instant> nginx) {
    Map<String, String> raw = new LinkedHashMap<>();
    nginx.forEach((k, v) -> raw.put(k, v.toString()));
    try {
      return JSON.writeValueAsString(raw);
    } catch (JacksonException e) {
      return "{}";
    }
  }
}
