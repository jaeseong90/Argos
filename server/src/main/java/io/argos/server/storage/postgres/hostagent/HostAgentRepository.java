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
 * {@code host_agents} (PostgreSQL V049, docs/27 section 3.3.4): the hosts that reported through a
 * host agent, their last report, version, os, state and nginx endpoints.
 */
@Repository
public class HostAgentRepository {

  /** Most rows read (the server keeps them in memory). */
  public static final int MAX_ROWS = 20_000;

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final TypeReference<Map<String, String>> NGINX = new TypeReference<>() {};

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
   * @param tokenId the host token of the last report, or null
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
        "SELECT entity_id, host_name, token_id, first_report, last_report, agent_version, os,"
            + " state, retired_at, nginx::text AS nginx FROM argos.host_agents ORDER BY entity_id"
            + " LIMIT "
            + MAX_ROWS,
        (rs, row) -> map(rs));
  }

  /** The row of {@code entityId}. */
  public Optional<HostAgentRow> find(long entityId) {
    return jdbc
        .query(
            "SELECT entity_id, host_name, token_id, first_report, last_report, agent_version, os,"
                + " state, retired_at, nginx::text AS nginx FROM argos.host_agents WHERE entity_id"
                + " = ?",
            (rs, row) -> map(rs),
            entityId)
        .stream()
        .findFirst();
  }

  /**
   * Stores a report: creates the row or moves the last report forward, makes a retired host active,
   * and removes rows of other entities with the same host name (an entity merged by an alias).
   */
  public void report(
      long entityId,
      String hostName,
      @Nullable UUID tokenId,
      Instant at,
      @Nullable String agentVersion,
      @Nullable String os,
      Map<String, Instant> nginx) {
    Timestamp ts = Timestamp.from(at);
    jdbc.update(
        "INSERT INTO argos.host_agents (entity_id, host_name, token_id, first_report, last_report,"
            + " agent_version, os, state, nginx) VALUES (?, ?, ?, ?, ?, ?, ?, 'active',"
            + " CAST(? AS jsonb)) ON CONFLICT (entity_id) DO UPDATE SET host_name ="
            + " EXCLUDED.host_name, token_id = EXCLUDED.token_id, last_report ="
            + " GREATEST(argos.host_agents.last_report, EXCLUDED.last_report), agent_version ="
            + " COALESCE(EXCLUDED.agent_version, argos.host_agents.agent_version), os ="
            + " COALESCE(EXCLUDED.os, argos.host_agents.os), state = 'active', retired_at = NULL,"
            + " retired_by = NULL, nginx = EXCLUDED.nginx",
        entityId,
        hostName,
        tokenId,
        ts,
        ts,
        agentVersion,
        os,
        json(nginx));
    jdbc.update(
        "DELETE FROM argos.host_agents WHERE host_name = ? AND entity_id <> ?", hostName, entityId);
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

  private static HostAgentRow map(ResultSet rs) throws SQLException {
    Timestamp retired = rs.getTimestamp("retired_at");
    return new HostAgentRow(
        rs.getLong("entity_id"),
        rs.getString("host_name"),
        rs.getObject("token_id", UUID.class),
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
