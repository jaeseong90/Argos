/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.alert.capture;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * {@code alert_event_captures} (PostgreSQL V025, ADR-0010 C-285 (6)): the automatic evidence of an
 * alert episode, one row per instance and kind the server tried, with the command it issued as
 * actor {@code system} or the reason it did not.
 */
@Repository
public class AlertCaptureRepository {

  /** Seconds a statement may take. */
  static final int QUERY_TIMEOUT_SECONDS = 10;

  /** Rows of one episode at most (3 instances times 2 kinds, plus skips). */
  public static final int MAX_PER_EVENT = 50;

  private final JdbcTemplate jdbc;

  public AlertCaptureRepository(DataSource dataSource) {
    JdbcTemplate t = new JdbcTemplate(dataSource);
    t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
    this.jdbc = t;
  }

  /**
   * One capture row.
   *
   * @param id the row
   * @param eventId the episode's FIRING event
   * @param eventTs its time
   * @param ruleId the rule
   * @param appId the application
   * @param instanceId the instance, or null (none could be picked)
   * @param instanceName its name at the time, or null
   * @param kind {@code thread_dump} or {@code heap_histogram}
   * @param commandId the command issued, or null
   * @param skipReason why not, or null
   * @param createdAt when
   * @param commandStatus the command's status (lower case) when read with it, else null
   */
  public record CaptureRow(
      UUID id,
      UUID eventId,
      Instant eventTs,
      UUID ruleId,
      Integer appId,
      Integer instanceId,
      String instanceName,
      String kind,
      UUID commandId,
      String skipReason,
      Instant createdAt,
      String commandStatus) {}

  /** Inserts a row. */
  public void insert(CaptureRow r) {
    jdbc.update(
        "INSERT INTO argos.alert_event_captures (id, event_id, event_ts, rule_id, app_id,"
            + " instance_id, instance_name, kind, command_id, skip_reason, created_at) VALUES (?,"
            + " ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        r.id(),
        r.eventId(),
        Timestamp.from(r.eventTs()),
        r.ruleId(),
        r.appId(),
        r.instanceId(),
        r.instanceName() == null || r.instanceName().length() <= 256
            ? r.instanceName()
            : r.instanceName().substring(0, 256),
        r.kind(),
        r.commandId(),
        r.skipReason(),
        Timestamp.from(r.createdAt()));
  }

  /** The rows of one episode with their commands' status, oldest first. */
  public List<CaptureRow> byEvent(UUID eventId) {
    return jdbc.query(
        "SELECT c.id, c.event_id, c.event_ts, c.rule_id, c.app_id, c.instance_id, c.instance_name,"
            + " c.kind, c.command_id, c.skip_reason, c.created_at, lower(m.status)"
            + " FROM argos.alert_event_captures c LEFT JOIN argos.commands m ON m.id ="
            + " c.command_id WHERE c.event_id = ? ORDER BY c.created_at, c.id LIMIT "
            + MAX_PER_EVENT,
        AlertCaptureRepository::row,
        eventId);
  }

  /** Deletes the rows created before {@code cutoff}; the number deleted. */
  public int deleteOlderThan(Instant cutoff) {
    return jdbc.update(
        "DELETE FROM argos.alert_event_captures WHERE created_at < ?", Timestamp.from(cutoff));
  }

  private static CaptureRow row(ResultSet rs, int n) throws SQLException {
    int app = rs.getInt(5);
    Integer appId = rs.wasNull() ? null : app;
    int inst = rs.getInt(6);
    Integer instanceId = rs.wasNull() ? null : inst;
    return new CaptureRow(
        rs.getObject(1, UUID.class),
        rs.getObject(2, UUID.class),
        rs.getTimestamp(3).toInstant(),
        rs.getObject(4, UUID.class),
        appId,
        instanceId,
        rs.getString(7),
        rs.getString(8),
        rs.getObject(9, UUID.class),
        rs.getString(10),
        rs.getTimestamp(11).toInstant(),
        rs.getString(12));
  }
}
