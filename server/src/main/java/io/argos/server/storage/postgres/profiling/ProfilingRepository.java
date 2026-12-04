/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.profiling;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/**
 * The profiling sessions of F-A18 on PostgreSQL ({@code argos.profiling_sessions}, V020; ADR-0010
 * C-279 (6)). Every state change is conditional on the state it leaves, so a late transition never
 * overwrites a final one; the partial unique index keeps one live session per instance.
 */
@Repository
public class ProfilingRepository {

  /** Seconds a statement may take. */
  static final int QUERY_TIMEOUT_SECONDS = 10;

  /** {@code status}: pushed, waiting for the agent's answer. */
  public static final String STARTING = "starting";

  /** {@code status}: the agent applied it. */
  public static final String ACTIVE = "active";

  /** {@code status}: an early stop was pushed. */
  public static final String STOPPING = "stopping";

  /** {@code status}: stopped early. */
  public static final String STOPPED = "stopped";

  /** {@code status}: the TTL ended. */
  public static final String EXPIRED = "expired";

  /** {@code status}: refused by the agent or not answered. */
  public static final String FAILED = "failed";

  private static final String COLUMNS =
      "s.id, s.app_id, s.instance_id, s.methods, s.ttl_s, s.status, s.requested_by,"
          + " s.requested_at, s.started_at, s.ends_at, s.ended_at, s.end_reason, s.stopped_by,"
          + " s.stop_change_id, s.agent_reverted_at, s.retransformed_classes, s.reject_code,"
          + " u.username";

  private static final String FROM =
      " FROM argos.profiling_sessions s LEFT JOIN argos.users u ON u.id = s.requested_by";

  private static final String LIVE =
      "status IN ('" + STARTING + "', '" + ACTIVE + "', '" + STOPPING + "')";

  /** A new session ({@code starting}). */
  public record NewSession(
      UUID id,
      int appId,
      int instanceId,
      List<String> methods,
      int ttlS,
      UUID requestedBy,
      Instant requestedAt) {}

  /**
   * A session row.
   *
   * @param requestedByName the requester's user name ({@code deleted-<id>} for a deleted user),
   *     null when unknown
   */
  public record SessionRow(
      UUID id,
      int appId,
      int instanceId,
      List<String> methods,
      int ttlS,
      String status,
      @Nullable UUID requestedBy,
      Instant requestedAt,
      @Nullable Instant startedAt,
      @Nullable Instant endsAt,
      @Nullable Instant endedAt,
      @Nullable String endReason,
      @Nullable UUID stoppedBy,
      @Nullable UUID stopChangeId,
      @Nullable Instant agentRevertedAt,
      @Nullable Integer retransformedClasses,
      @Nullable String rejectCode,
      @Nullable String requestedByName) {

    /** Whether the session is not final. */
    public boolean live() {
      return STARTING.equals(status) || ACTIVE.equals(status) || STOPPING.equals(status);
    }
  }

  private final JdbcTemplate jdbc;

  public ProfilingRepository(DataSource dataSource) {
    JdbcTemplate t = new JdbcTemplate(dataSource);
    t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
    this.jdbc = t;
  }

  /**
   * Inserts a {@code starting} session.
   *
   * @throws org.springframework.dao.DuplicateKeyException when the instance has a live session
   */
  public void insert(NewSession s) {
    jdbc.update(
        con -> {
          var ps =
              con.prepareStatement(
                  "INSERT INTO argos.profiling_sessions (id, app_id, instance_id, methods, ttl_s,"
                      + " status, requested_by, requested_at) VALUES (?, ?, ?, ?, ?, '"
                      + STARTING
                      + "', ?, ?)");
          ps.setObject(1, s.id());
          ps.setInt(2, s.appId());
          ps.setInt(3, s.instanceId());
          ps.setArray(4, con.createArrayOf("text", s.methods().toArray()));
          ps.setInt(5, s.ttlS());
          ps.setObject(6, s.requestedBy());
          ps.setTimestamp(7, Timestamp.from(s.requestedAt()));
          return ps;
        });
  }

  /** The session. */
  public Optional<SessionRow> find(UUID id) {
    return jdbc.query("SELECT " + COLUMNS + FROM + " WHERE s.id = ?", ROW, id).stream().findFirst();
  }

  /** The session whose early stop was pushed with {@code stopChangeId}. */
  public Optional<SessionRow> findByStopChange(UUID stopChangeId) {
    return jdbc
        .query("SELECT " + COLUMNS + FROM + " WHERE s.stop_change_id = ?", ROW, stopChangeId)
        .stream()
        .findFirst();
  }

  /** The newest {@code limit} sessions of an instance. */
  public List<SessionRow> listByInstance(int instanceId, int limit) {
    return jdbc.query(
        "SELECT "
            + COLUMNS
            + FROM
            + " WHERE s.instance_id = ? ORDER BY s.requested_at DESC, s.id LIMIT ?",
        ROW,
        instanceId,
        limit);
  }

  /** Every live session (few: at most one per instance). */
  public List<SessionRow> live() {
    return jdbc.query("SELECT " + COLUMNS + FROM + " WHERE s." + LIVE, ROW);
  }

  /** {@code starting} → {@code active}; false when the row is not starting anymore. */
  public boolean markActive(UUID id, Instant startedAt, Instant endsAt, int classes) {
    return jdbc.update(
            "UPDATE argos.profiling_sessions SET status = '"
                + ACTIVE
                + "', started_at = ?, ends_at = ?, retransformed_classes = ? WHERE id = ? AND"
                + " status = '"
                + STARTING
                + "'",
            Timestamp.from(startedAt),
            Timestamp.from(endsAt),
            classes,
            id)
        == 1;
  }

  /** {@code starting} → {@code failed} with its reason; false when not starting anymore. */
  public boolean markFailed(UUID id, Instant endedAt, String endReason, String rejectCode) {
    return jdbc.update(
            "UPDATE argos.profiling_sessions SET status = '"
                + FAILED
                + "', ended_at = ?, end_reason = ?, reject_code = ? WHERE id = ? AND status = '"
                + STARTING
                + "'",
            Timestamp.from(endedAt),
            endReason,
            rejectCode,
            id)
        == 1;
  }

  /** {@code active} → {@code stopping}; false when not active. */
  public boolean markStopping(UUID id, UUID stoppedBy, UUID stopChangeId) {
    return jdbc.update(
            "UPDATE argos.profiling_sessions SET status = '"
                + STOPPING
                + "', stopped_by = ?, stop_change_id = ? WHERE id = ? AND status = '"
                + ACTIVE
                + "'",
            stoppedBy,
            stopChangeId,
            id)
        == 1;
  }

  /** {@code stopping} → {@code stopped}; false when not stopping. */
  public boolean markStopped(UUID id, Instant endedAt) {
    return jdbc.update(
            "UPDATE argos.profiling_sessions SET status = '"
                + STOPPED
                + "', ended_at = ?, end_reason = 'stopped' WHERE id = ? AND status = '"
                + STOPPING
                + "'",
            Timestamp.from(endedAt),
            id)
        == 1;
  }

  /** {@code stopping} → {@code active} (the stop was not answered: the TTL still ends it). */
  public boolean revertStopping(UUID id) {
    return jdbc.update(
            "UPDATE argos.profiling_sessions SET status = '"
                + ACTIVE
                + "' WHERE id = ? AND status = '"
                + STOPPING
                + "'",
            id)
        == 1;
  }

  /** {@code active} or {@code stopping} → {@code expired} at {@code endedAt}. */
  public boolean markExpired(UUID id, Instant endedAt) {
    return jdbc.update(
            "UPDATE argos.profiling_sessions SET status = '"
                + EXPIRED
                + "', ended_at = ?, end_reason = 'ttl' WHERE id = ? AND status IN ('"
                + ACTIVE
                + "', '"
                + STOPPING
                + "')",
            Timestamp.from(endedAt),
            id)
        == 1;
  }

  /** Records the agent's report of the revert (once). */
  public boolean markAgentReverted(UUID id, Instant at) {
    return jdbc.update(
            "UPDATE argos.profiling_sessions SET agent_reverted_at = ? WHERE id = ? AND"
                + " agent_reverted_at IS NULL",
            Timestamp.from(at),
            id)
        == 1;
  }

  /** Deletes the final sessions that ended before {@code cutoff}. */
  public int deleteEndedBefore(Instant cutoff) {
    return jdbc.update(
        "DELETE FROM argos.profiling_sessions WHERE ended_at < ? AND NOT " + LIVE,
        Timestamp.from(cutoff));
  }

  /** The application of an instance, empty when the instance does not exist. */
  public Optional<Integer> appOf(int instanceId) {
    return jdbc
        .query(
            "SELECT app_id FROM argos.instances WHERE id = ?", (rs, n) -> rs.getInt(1), instanceId)
        .stream()
        .findFirst();
  }

  private static final RowMapper<SessionRow> ROW =
      (rs, n) ->
          new SessionRow(
              rs.getObject(1, UUID.class),
              rs.getInt(2),
              rs.getInt(3),
              strings(rs.getArray(4)),
              rs.getInt(5),
              rs.getString(6),
              rs.getObject(7, UUID.class),
              instant(rs, 8),
              instant(rs, 9),
              instant(rs, 10),
              instant(rs, 11),
              rs.getString(12),
              rs.getObject(13, UUID.class),
              rs.getObject(14, UUID.class),
              instant(rs, 15),
              (Integer) rs.getObject(16),
              rs.getString(17),
              rs.getString(18));

  private static List<String> strings(@Nullable Array array) throws SQLException {
    if (array == null) {
      return List.of();
    }
    Object[] values = (Object[]) array.getArray();
    List<String> out = new ArrayList<>(values.length);
    Arrays.stream(values).forEach(v -> out.add(String.valueOf(v)));
    return List.copyOf(out);
  }

  private static @Nullable Instant instant(ResultSet rs, int column) throws SQLException {
    Timestamp t = rs.getTimestamp(column);
    return t == null ? null : t.toInstant();
  }
}
