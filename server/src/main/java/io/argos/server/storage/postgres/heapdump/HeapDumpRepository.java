/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.heapdump;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/**
 * The heap dumps of F-A39 on PostgreSQL ({@code argos.heap_dumps}, V022; ADR-0010 C-282 (3)). Every
 * state change is conditional on the state it leaves, so a late transition never overwrites a final
 * one and an upload claims its row once ({@link #startUpload}).
 */
@Repository
public class HeapDumpRepository {

  /** Seconds a statement may take. */
  static final int QUERY_TIMEOUT_SECONDS = 10;

  /** {@code status}: the command is queued or sent. */
  public static final String REQUESTED = "requested";

  /** {@code status}: the agent acknowledged the command and writes the dump. */
  public static final String DUMPING = "dumping";

  /** {@code status}: the agent's {@code UploadArtifact} call runs. */
  public static final String UPLOADING = "uploading";

  /** {@code status}: stored and downloadable. */
  public static final String AVAILABLE = "available";

  /** {@code status}: over the agent's size cap; the file stays on the application server. */
  public static final String TOO_LARGE = "too_large";

  /** {@code status}: failed ({@code error_code}). */
  public static final String FAILED = "failed";

  /** {@code status}: deleted by an administrator. */
  public static final String DELETED = "deleted";

  /** {@code status}: removed by the retention. */
  public static final String EXPIRED = "expired";

  private static final String COLUMNS =
      "h.command_id, h.app_id, h.instance_id, i.name, h.requested_by, u.username, h.status,"
          + " h.error_code, h.source_bytes, h.received_source_bytes, h.stored_bytes, h.sha256,"
          + " h.file_name, h.agent_path, h.requested_at, h.upload_started_at, h.completed_at,"
          + " h.expires_at, h.deleted_at";

  private static final String FROM =
      " FROM argos.heap_dumps h LEFT JOIN argos.instances i ON i.id = h.instance_id"
          + " LEFT JOIN argos.users u ON u.id = h.requested_by";

  private static final RowMapper<HeapDumpRow> ROW = HeapDumpRepository::row;

  private final JdbcTemplate jdbc;

  public HeapDumpRepository(DataSource dataSource) {
    JdbcTemplate t = new JdbcTemplate(dataSource);
    t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
    this.jdbc = t;
  }

  /**
   * One heap dump with the instance name and the requester's user name (null for a deleted user).
   *
   * @param storedBytes bytes of the stored {@code .hprof.gz} (plaintext), null until stored
   */
  public record HeapDumpRow(
      UUID commandId,
      int appId,
      int instanceId,
      @Nullable String instanceName,
      @Nullable UUID requestedBy,
      @Nullable String requestedByName,
      String status,
      @Nullable String errorCode,
      @Nullable Long sourceBytes,
      @Nullable Long receivedSourceBytes,
      @Nullable Long storedBytes,
      @Nullable String sha256,
      @Nullable String fileName,
      @Nullable String agentPath,
      Instant requestedAt,
      @Nullable Instant uploadStartedAt,
      @Nullable Instant completedAt,
      @Nullable Instant expiresAt,
      @Nullable Instant deletedAt) {}

  /** The application of an instance, if the instance exists. */
  public Optional<Integer> appOf(int instanceId) {
    return jdbc
        .query(
            "SELECT app_id FROM argos.instances WHERE id = ?", (rs, n) -> rs.getInt(1), instanceId)
        .stream()
        .findFirst();
  }

  /** A new row: the heap dump was requested and waits for the agent. */
  public void insert(
      UUID commandId, int appId, int instanceId, @Nullable UUID requestedBy, Instant at) {
    jdbc.update(
        "INSERT INTO argos.heap_dumps (command_id, app_id, instance_id, requested_by, status,"
            + " requested_at) VALUES (?, ?, ?, ?, '"
            + REQUESTED
            + "', ?) ON CONFLICT (command_id) DO NOTHING",
        commandId,
        appId,
        instanceId,
        requestedBy,
        Timestamp.from(at));
  }

  /** One heap dump. */
  public Optional<HeapDumpRow> find(UUID commandId) {
    return jdbc
        .query("SELECT " + COLUMNS + FROM + " WHERE h.command_id = ?", ROW, commandId)
        .stream()
        .findFirst();
  }

  /** The newest heap dumps of an instance, at most {@code limit}. */
  public List<HeapDumpRow> listByInstance(int instanceId, int limit) {
    return jdbc.query(
        "SELECT "
            + COLUMNS
            + FROM
            + " WHERE h.instance_id = ? ORDER BY h.requested_at DESC, h.command_id LIMIT ?",
        ROW,
        instanceId,
        limit);
  }

  /** The stored data key envelope (ASCII bytes) of an available heap dump. */
  public Optional<byte[]> keyOf(UUID commandId) {
    return jdbc
        .query(
            "SELECT key_enc FROM argos.heap_dumps WHERE command_id = ? AND key_enc IS NOT NULL",
            (rs, n) -> rs.getBytes(1),
            commandId)
        .stream()
        .findFirst();
  }

  /** {@code requested} → {@code dumping} (the agent's OK). */
  public boolean markDumping(UUID commandId) {
    return jdbc.update(
            "UPDATE argos.heap_dumps SET status = '"
                + DUMPING
                + "' WHERE command_id = ? AND status = '"
                + REQUESTED
                + "'",
            commandId)
        == 1;
  }

  /**
   * Claims the row for an upload of {@code instanceId}: {@code requested} or {@code dumping} →
   * {@code uploading} with the wrapped data key and the file name; false when the row is missing,
   * belongs to another instance or is in another state (one upload per command).
   */
  public boolean startUpload(
      UUID commandId,
      int instanceId,
      long sourceBytes,
      byte[] keyEnvelope,
      String fileName,
      Instant at) {
    return jdbc.update(
            "UPDATE argos.heap_dumps SET status = '"
                + UPLOADING
                + "', source_bytes = ?, received_source_bytes = 0, key_enc = ?, file_name = ?,"
                + " upload_started_at = ? WHERE command_id = ? AND instance_id = ? AND status IN"
                + " ('"
                + REQUESTED
                + "', '"
                + DUMPING
                + "')",
            sourceBytes,
            keyEnvelope,
            fileName,
            Timestamp.from(at),
            commandId,
            instanceId)
        == 1;
  }

  /** The progress of a running upload. */
  public void progress(UUID commandId, long receivedSourceBytes) {
    jdbc.update(
        "UPDATE argos.heap_dumps SET received_source_bytes = ? WHERE command_id = ? AND status = '"
            + UPLOADING
            + "'",
        receivedSourceBytes,
        commandId);
  }

  /** {@code uploading} → {@code available}. */
  public boolean markAvailable(
      UUID commandId,
      long storedBytes,
      String sha256,
      @Nullable String agentPath,
      Instant at,
      Instant expiresAt) {
    return jdbc.update(
            "UPDATE argos.heap_dumps SET status = '"
                + AVAILABLE
                + "', stored_bytes = ?, sha256 = ?, agent_path = ?, completed_at = ?,"
                + " expires_at = ?, received_source_bytes = source_bytes WHERE command_id = ? AND"
                + " status = '"
                + UPLOADING
                + "'",
            storedBytes,
            sha256,
            agentPath,
            Timestamp.from(at),
            Timestamp.from(expiresAt),
            commandId)
        == 1;
  }

  /** {@code uploading} → {@code too_large} with the agent's path; the key is dropped. */
  public boolean markTooLarge(UUID commandId, @Nullable String agentPath, Instant at) {
    return jdbc.update(
            "UPDATE argos.heap_dumps SET status = '"
                + TOO_LARGE
                + "', agent_path = ?, completed_at = ?, key_enc = NULL, file_name = NULL WHERE"
                + " command_id = ? AND status = '"
                + UPLOADING
                + "'",
            agentPath,
            Timestamp.from(at),
            commandId)
        == 1;
  }

  /**
   * A row not yet final ({@code requested}, {@code dumping}, {@code uploading}) → {@code failed}
   * with {@code code}; the key is dropped.
   */
  public boolean markFailed(UUID commandId, String code, Instant at) {
    return jdbc.update(
            "UPDATE argos.heap_dumps SET status = '"
                + FAILED
                + "', error_code = ?, completed_at = ?, key_enc = NULL, file_name = NULL WHERE"
                + " command_id = ? AND status IN ('"
                + REQUESTED
                + "', '"
                + DUMPING
                + "', '"
                + UPLOADING
                + "')",
            code,
            Timestamp.from(at),
            commandId)
        == 1;
  }

  /** {@code requested}/{@code dumping} → {@code failed} only (a command that ended badly). */
  public boolean failBeforeUpload(UUID commandId, String code, Instant at) {
    return jdbc.update(
            "UPDATE argos.heap_dumps SET status = '"
                + FAILED
                + "', error_code = ?, completed_at = ? WHERE command_id = ? AND status IN ('"
                + REQUESTED
                + "', '"
                + DUMPING
                + "')",
            code,
            Timestamp.from(at),
            commandId)
        == 1;
  }

  /** {@code available}/{@code too_large}/{@code failed} → {@code deleted}; the key is dropped. */
  public boolean markDeleted(UUID commandId, @Nullable UUID by, Instant at) {
    return jdbc.update(
            "UPDATE argos.heap_dumps SET status = '"
                + DELETED
                + "', deleted_at = ?, deleted_by = ?, key_enc = NULL, file_name = NULL WHERE"
                + " command_id = ? AND status IN ('"
                + AVAILABLE
                + "', '"
                + TOO_LARGE
                + "', '"
                + FAILED
                + "')",
            Timestamp.from(at),
            by,
            commandId)
        == 1;
  }

  /** Available heap dumps whose time is up: their ids and file names. */
  public List<UUID> dueForExpiry(Instant now) {
    return jdbc.query(
        "SELECT command_id FROM argos.heap_dumps WHERE status = '"
            + AVAILABLE
            + "' AND expires_at <= ? ORDER BY expires_at LIMIT 100",
        (rs, n) -> rs.getObject(1, UUID.class),
        Timestamp.from(now));
  }

  /** {@code available} → {@code expired}; the key is dropped. */
  public boolean markExpired(UUID commandId, Instant at) {
    return jdbc.update(
            "UPDATE argos.heap_dumps SET status = '"
                + EXPIRED
                + "', deleted_at = ?, key_enc = NULL, file_name = NULL WHERE command_id = ? AND"
                + " status = '"
                + AVAILABLE
                + "'",
            Timestamp.from(at),
            commandId)
        == 1;
  }

  /**
   * Rows waiting for an upload since before {@code before} ({@code requested} or {@code dumping}).
   */
  public List<UUID> waitingSince(Instant before) {
    return jdbc.query(
        "SELECT command_id FROM argos.heap_dumps WHERE status IN ('"
            + REQUESTED
            + "', '"
            + DUMPING
            + "') AND requested_at <= ? LIMIT 100",
        (rs, n) -> rs.getObject(1, UUID.class),
        Timestamp.from(before));
  }

  /** Every {@code uploading} row (after a restart none can still be running). */
  public List<UUID> uploading() {
    return jdbc.query(
        "SELECT command_id FROM argos.heap_dumps WHERE status = '" + UPLOADING + "'",
        (rs, n) -> rs.getObject(1, UUID.class));
  }

  /** The file names of the available heap dumps (the files that must exist). */
  public List<String> availableFiles() {
    return jdbc.query(
        "SELECT file_name FROM argos.heap_dumps WHERE status = '"
            + AVAILABLE
            + "' AND file_name IS NOT NULL",
        (rs, n) -> rs.getString(1));
  }

  /** Deletes final rows requested before {@code cutoff}. */
  public int deleteOlderThan(Instant cutoff) {
    return jdbc.update(
        "DELETE FROM argos.heap_dumps WHERE requested_at < ? AND status IN ('"
            + TOO_LARGE
            + "', '"
            + FAILED
            + "', '"
            + DELETED
            + "', '"
            + EXPIRED
            + "')",
        Timestamp.from(cutoff));
  }

  private static HeapDumpRow row(ResultSet rs, int n) throws SQLException {
    return new HeapDumpRow(
        rs.getObject(1, UUID.class),
        rs.getInt(2),
        rs.getInt(3),
        rs.getString(4),
        rs.getObject(5, UUID.class),
        rs.getString(6),
        rs.getString(7),
        rs.getString(8),
        longOrNull(rs, 9),
        longOrNull(rs, 10),
        longOrNull(rs, 11),
        rs.getString(12),
        rs.getString(13),
        rs.getString(14),
        instant(rs, 15),
        instant(rs, 16),
        instant(rs, 17),
        instant(rs, 18),
        instant(rs, 19));
  }

  private static @Nullable Long longOrNull(ResultSet rs, int column) throws SQLException {
    long v = rs.getLong(column);
    return rs.wasNull() ? null : v;
  }

  private static @Nullable Instant instant(ResultSet rs, int column) throws SQLException {
    Timestamp t = rs.getTimestamp(column);
    return t == null ? null : t.toInstant();
  }
}
