/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.errorissue;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * {@code error_issue_status} and {@code error_issue_history} (PostgreSQL V016; 15 §9.7, ADR-0010
 * C-266): the status an operator gave an error group and its changes, plus the two facts the
 * regression rule reads from PostgreSQL: the group's {@code error_groups.last_seen} and the first
 * time each application version was seen ({@code dictionary} kind {@code app_version}). Who may
 * change a status and what a status means on read is decided by the service ({@code
 * ErrorIssueService}), not here.
 *
 * <p>A PostgreSQL failure is 503 {@code storage_unavailable}; the log line names the statement kind
 * and the exception class, never a value.
 */
@Repository
public class ErrorIssueRepository {

  /** Seconds a statement may take. */
  static final int QUERY_TIMEOUT_SECONDS = 5;

  /** Changes kept per group; older ones are deleted with each change. */
  public static final int HISTORY_KEPT = 100;

  private static final Logger LOG = LoggerFactory.getLogger(ErrorIssueRepository.class);

  private static final String STATUS_COLUMNS =
      "s.group_id, s.status, s.resolved_in_version, s.note, s.changed_by,"
          + " COALESCE(u.display_name, u.username), s.changed_at, g.last_seen";

  private static final String STATUS_FROM =
      " FROM argos.error_issue_status s"
          + " LEFT JOIN argos.error_groups g ON g.app_id = s.app_id AND g.group_id = s.group_id"
          + " LEFT JOIN argos.users u ON u.id = s.changed_by";

  private static final String STATUSES =
      "SELECT "
          + STATUS_COLUMNS
          + STATUS_FROM
          + " WHERE s.app_id = ? ORDER BY s.changed_at DESC, s.group_id LIMIT ?";

  private static final String STATUS_OF =
      "SELECT " + STATUS_COLUMNS + STATUS_FROM + " WHERE s.app_id = ? AND s.group_id = ?";

  private static final String GROUP_EXISTS =
      "SELECT 1 FROM argos.error_groups WHERE app_id = ? AND group_id = ?";

  private static final String UPSERT =
      "INSERT INTO argos.error_issue_status (app_id, group_id, status, resolved_in_version, note,"
          + " changed_by, changed_at) VALUES (?, ?, ?, ?, ?, ?, ?)"
          + " ON CONFLICT (app_id, group_id) DO UPDATE SET status = EXCLUDED.status,"
          + " resolved_in_version = EXCLUDED.resolved_in_version, note = EXCLUDED.note,"
          + " changed_by = EXCLUDED.changed_by, changed_at = EXCLUDED.changed_at";

  private static final String INSERT_HISTORY =
      "INSERT INTO argos.error_issue_history (app_id, group_id, status, resolved_in_version, note,"
          + " changed_by, changed_at) VALUES (?, ?, ?, ?, ?, ?, ?)";

  private static final String PRUNE_HISTORY =
      "DELETE FROM argos.error_issue_history WHERE app_id = ? AND group_id = ? AND id NOT IN"
          + " (SELECT id FROM argos.error_issue_history WHERE app_id = ? AND group_id = ?"
          + " ORDER BY changed_at DESC, id DESC LIMIT "
          + HISTORY_KEPT
          + ")";

  private static final String HISTORY =
      "SELECT h.status, h.resolved_in_version, h.note, h.changed_by,"
          + " COALESCE(u.display_name, u.username), h.changed_at"
          + " FROM argos.error_issue_history h LEFT JOIN argos.users u ON u.id = h.changed_by"
          + " WHERE h.app_id = ? AND h.group_id = ? ORDER BY h.changed_at DESC, h.id DESC LIMIT ?";

  private static final String VERSION_FIRST_SEEN =
      "SELECT text, first_seen FROM argos.dictionary"
          + " WHERE app_id = ? AND kind = 'app_version'::argos.dict_kind AND text = ANY(?)";

  /**
   * The stored status of one group.
   *
   * @param groupId the group (XXH3 bits, signed)
   * @param status {@code open}, {@code resolved} or {@code ignored}
   * @param resolvedInVersion the version that carries the fix, or null
   * @param note the user's note, or null
   * @param changedBy the user of the last change, or null
   * @param changedByName that user's display name (else user name), null for an unknown user
   * @param changedAt the time of the last change
   * @param lastSeen the group's last occurrence ({@code error_groups.last_seen}), null when the
   *     clean-up deleted the group
   */
  public record StatusRow(
      long groupId,
      String status,
      @Nullable String resolvedInVersion,
      @Nullable String note,
      @Nullable UUID changedBy,
      @Nullable String changedByName,
      Instant changedAt,
      @Nullable Instant lastSeen) {}

  /**
   * One status change.
   *
   * @param status the status set
   * @param resolvedInVersion the version given with {@code resolved}, or null
   * @param note the note, or null
   * @param changedBy the user, or null
   * @param changedByName that user's display name (else user name), or null
   * @param changedAt the time of the change
   */
  public record HistoryRow(
      String status,
      @Nullable String resolvedInVersion,
      @Nullable String note,
      @Nullable UUID changedBy,
      @Nullable String changedByName,
      Instant changedAt) {}

  /**
   * A change to store.
   *
   * @param status {@code open}, {@code resolved} or {@code ignored}
   * @param resolvedInVersion only with {@code resolved}, else null
   * @param note the note, or null
   * @param changedBy the user, or null
   * @param changedAt the time of the change
   */
  public record Change(
      String status,
      @Nullable String resolvedInVersion,
      @Nullable String note,
      @Nullable UUID changedBy,
      Instant changedAt) {}

  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;

  public ErrorIssueRepository(DataSource dataSource) {
    JdbcTemplate t = new JdbcTemplate(dataSource);
    t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
    this.jdbc = t;
    TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    tx.setTimeout(QUERY_TIMEOUT_SECONDS);
    this.transactions = tx;
  }

  /** The stored statuses of an application, latest change first, at most {@code limit}. */
  public List<StatusRow> statuses(int appId, int limit) {
    try {
      return jdbc.query(STATUSES, (rs, n) -> status(rs), appId, limit);
    } catch (DataAccessException e) {
      throw unavailable("error-issue-statuses", e);
    }
  }

  /** The stored status of one group, or null when it never had one. */
  public @Nullable StatusRow status(int appId, long groupId) {
    try {
      List<StatusRow> rows = jdbc.query(STATUS_OF, (rs, n) -> status(rs), appId, groupId);
      return rows.isEmpty() ? null : rows.get(0);
    } catch (DataAccessException e) {
      throw unavailable("error-issue-status", e);
    }
  }

  /** Whether {@code error_groups} has the group (the ingest knows it). */
  public boolean groupExists(int appId, long groupId) {
    try {
      return !jdbc.queryForList(GROUP_EXISTS, Integer.class, appId, groupId).isEmpty();
    } catch (DataAccessException e) {
      throw unavailable("error-group-exists", e);
    }
  }

  /**
   * Stores a change: the status row and a history row in one transaction, then keeps the latest
   * {@value #HISTORY_KEPT} history rows of the group.
   */
  public void save(int appId, long groupId, Change change) {
    Objects.requireNonNull(change, "change");
    Timestamp at = Timestamp.from(change.changedAt());
    try {
      transactions.executeWithoutResult(
          s -> {
            jdbc.update(
                UPSERT,
                appId,
                groupId,
                change.status(),
                change.resolvedInVersion(),
                change.note(),
                change.changedBy(),
                at);
            jdbc.update(
                INSERT_HISTORY,
                appId,
                groupId,
                change.status(),
                change.resolvedInVersion(),
                change.note(),
                change.changedBy(),
                at);
            jdbc.update(PRUNE_HISTORY, appId, groupId, appId, groupId);
          });
    } catch (DataAccessException e) {
      throw unavailable("error-issue-save", e);
    }
  }

  /** The changes of a group, newest first, at most {@code limit}. */
  public List<HistoryRow> history(int appId, long groupId, int limit) {
    try {
      return jdbc.query(
          HISTORY,
          (rs, n) ->
              new HistoryRow(
                  rs.getString(1),
                  rs.getString(2),
                  rs.getString(3),
                  rs.getObject(4, UUID.class),
                  rs.getString(5),
                  instant(rs, 6)),
          appId,
          groupId,
          limit);
    } catch (DataAccessException e) {
      throw unavailable("error-issue-history", e);
    }
  }

  /**
   * The first time each of {@code versions} was seen by the application ({@code dictionary} kind
   * {@code app_version}); versions without an entry are absent from the map.
   */
  public Map<String, Instant> versionFirstSeen(int appId, Collection<String> versions) {
    Map<String, Instant> out = new LinkedHashMap<>();
    if (versions.isEmpty()) {
      return out;
    }
    List<String> texts = new ArrayList<>(versions);
    try {
      jdbc.query(
          VERSION_FIRST_SEEN,
          ps -> {
            ps.setInt(1, appId);
            Array array = ps.getConnection().createArrayOf("text", texts.toArray());
            ps.setArray(2, array);
          },
          (ResultSet rs) -> {
            out.put(rs.getString(1), instant(rs, 2));
          });
      return out;
    } catch (DataAccessException e) {
      throw unavailable("app-version-first-seen", e);
    }
  }

  private static StatusRow status(ResultSet rs) throws SQLException {
    return new StatusRow(
        rs.getLong(1),
        rs.getString(2),
        rs.getString(3),
        rs.getString(4),
        rs.getObject(5, UUID.class),
        rs.getString(6),
        instant(rs, 7),
        instantOrNull(rs, 8));
  }

  private static Instant instant(ResultSet rs, int column) throws SQLException {
    Timestamp ts = rs.getTimestamp(column);
    return ts == null ? Instant.EPOCH : ts.toInstant();
  }

  private static @Nullable Instant instantOrNull(ResultSet rs, int column) throws SQLException {
    Timestamp ts = rs.getTimestamp(column);
    return ts == null ? null : ts.toInstant();
  }

  private static ApiException unavailable(String what, DataAccessException e) {
    LOG.warn("Cannot access {} in PostgreSQL: {}", what, e.getClass().getSimpleName());
    return new ApiException(ErrorCode.STORAGE_UNAVAILABLE);
  }
}
