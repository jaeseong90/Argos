/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.crash;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.LongFunction;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The JVM crash reports on PostgreSQL ({@code argos.crash_reports}, V021, ADR-0010 C-282 (2)) and
 * their instance events ({@code argos.events} type {@code crash}). The body column holds the
 * envelope string as ASCII bytes; nothing here sees a plaintext body.
 */
@Repository
public class CrashReportRepository {

  /** Seconds a statement may take. */
  static final int QUERY_TIMEOUT_SECONDS = 10;

  /** The stored type of the instance event of a crash ({@code events.type}). */
  public static final String EVENT_TYPE = "crash";

  private static final String COLUMNS =
      "id, app_id, instance_id, file_name, file_size, file_mtime, crash_ts, pid, summary,"
          + " body_size, truncated, received_at";

  private static final RowMapper<CrashRow> ROW = CrashReportRepository::row;

  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;

  public CrashReportRepository(DataSource dataSource) {
    JdbcTemplate t = new JdbcTemplate(dataSource);
    t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
    this.jdbc = t;
    TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    tx.setTimeout(QUERY_TIMEOUT_SECONDS);
    this.transactions = tx;
  }

  /**
   * A report to store.
   *
   * @param appId application
   * @param env environment (the event row)
   * @param instanceId instance
   * @param fileName the file name
   * @param fileSize the file size
   * @param fileMtime the file modification time
   * @param crashTs the crash time
   * @param pid the crashed pid (0 unknown)
   * @param summary the masked first error line
   * @param bodySize plain body bytes
   * @param truncated the agent cut the body
   * @param receivedAt now
   */
  public record NewReport(
      int appId,
      String env,
      int instanceId,
      String fileName,
      long fileSize,
      Instant fileMtime,
      Instant crashTs,
      long pid,
      String summary,
      int bodySize,
      boolean truncated,
      Instant receivedAt) {}

  /**
   * One stored report without its body.
   *
   * @param id report id
   * @param appId application
   * @param instanceId instance
   * @param fileName file name
   * @param fileSize file size
   * @param fileMtime file modification time
   * @param crashTs crash time
   * @param pid crashed pid (0 unknown)
   * @param summary masked first error line
   * @param bodySize plain body bytes
   * @param truncated the agent cut the body
   * @param receivedAt when the server stored it
   */
  public record CrashRow(
      long id,
      int appId,
      int instanceId,
      String fileName,
      long fileSize,
      Instant fileMtime,
      Instant crashTs,
      long pid,
      String summary,
      int bodySize,
      boolean truncated,
      Instant receivedAt) {}

  /**
   * Stores {@code report} with the envelope {@code envelopeOf(id)} of its new id and an {@code
   * events} row {@code crash} at its crash time with the JSON detail {@code detailOf(id)}, in one
   * transaction; empty when the file is already stored (the deduplication key of C-282 (2)), then
   * nothing is written.
   */
  public Optional<Long> insert(
      NewReport report, LongFunction<String> envelopeOf, LongFunction<String> detailOf) {
    return transactions.execute(
        status -> {
          Long exists =
              jdbc.query(
                  "SELECT id FROM argos.crash_reports WHERE instance_id = ? AND file_name = ? AND"
                      + " file_size = ? AND file_mtime = ?",
                  rs -> rs.next() ? rs.getLong(1) : null,
                  report.instanceId(),
                  report.fileName(),
                  report.fileSize(),
                  Timestamp.from(report.fileMtime()));
          if (exists != null) {
            return Optional.<Long>empty();
          }
          Long id = jdbc.queryForObject("SELECT nextval('argos.crash_reports_id_seq')", Long.class);
          if (id == null) {
            return Optional.<Long>empty();
          }
          int inserted =
              jdbc.update(
                  "INSERT INTO argos.crash_reports (id, app_id, instance_id, file_name, file_size,"
                      + " file_mtime, crash_ts, pid, summary, body_enc, body_size, truncated,"
                      + " received_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                      + " ON CONFLICT (instance_id, file_name, file_size, file_mtime) DO NOTHING",
                  id,
                  report.appId(),
                  report.instanceId(),
                  report.fileName(),
                  report.fileSize(),
                  Timestamp.from(report.fileMtime()),
                  Timestamp.from(report.crashTs()),
                  report.pid(),
                  report.summary(),
                  envelopeOf.apply(id).getBytes(StandardCharsets.US_ASCII),
                  report.bodySize(),
                  report.truncated(),
                  Timestamp.from(report.receivedAt()));
          if (inserted == 0) {
            return Optional.<Long>empty();
          }
          jdbc.update(
              "INSERT INTO argos.events (id, app_id, env, instance_id, type, title, detail, ts,"
                  + " created_by) VALUES (?, ?, ?, ?, '"
                  + EVENT_TYPE
                  + "', 'JVM crash', CAST(? AS jsonb), ?, NULL)",
              UUID.randomUUID(),
              report.appId(),
              report.env(),
              report.instanceId(),
              detailOf.apply(id),
              Timestamp.from(report.crashTs()));
          return Optional.of(id);
        });
  }

  /** The reports of an instance, newest crash first, at most {@code limit}. */
  public List<CrashRow> list(int instanceId, int limit) {
    return jdbc.query(
        "SELECT "
            + COLUMNS
            + " FROM argos.crash_reports WHERE instance_id = ? ORDER BY crash_ts DESC, id DESC"
            + " LIMIT ?",
        ROW,
        instanceId,
        limit);
  }

  /** The report {@code id} of {@code instanceId}, without its body. */
  public Optional<CrashRow> find(int instanceId, long id) {
    List<CrashRow> rows =
        jdbc.query(
            "SELECT " + COLUMNS + " FROM argos.crash_reports WHERE instance_id = ? AND id = ?",
            ROW,
            instanceId,
            id);
    return rows.stream().findFirst();
  }

  /** The stored envelope of report {@code id}. */
  public Optional<String> envelope(long id) {
    List<String> rows =
        jdbc.query(
            "SELECT body_enc FROM argos.crash_reports WHERE id = ?",
            (rs, n) -> new String(rs.getBytes(1), StandardCharsets.US_ASCII),
            id);
    return rows.stream().findFirst();
  }

  /** Reports of an application (one instance when {@code instanceId} is not null) in a window. */
  public long count(int appId, Integer instanceId, Instant from, Instant to) {
    Long n =
        instanceId == null
            ? jdbc.queryForObject(
                "SELECT count(*) FROM argos.crash_reports WHERE app_id = ? AND crash_ts >= ? AND"
                    + " crash_ts < ?",
                Long.class,
                appId,
                Timestamp.from(from),
                Timestamp.from(to))
            : jdbc.queryForObject(
                "SELECT count(*) FROM argos.crash_reports WHERE app_id = ? AND instance_id = ? AND"
                    + " crash_ts >= ? AND crash_ts < ?",
                Long.class,
                appId,
                instanceId,
                Timestamp.from(from),
                Timestamp.from(to));
    return n == null ? 0 : n;
  }

  /** Deletes the reports received before {@code before}; the number deleted. */
  public int deleteReceivedBefore(Instant before) {
    return jdbc.update(
        "DELETE FROM argos.crash_reports WHERE received_at < ?", Timestamp.from(before));
  }

  private static CrashRow row(ResultSet rs, int n) throws SQLException {
    return new CrashRow(
        rs.getLong("id"),
        rs.getInt("app_id"),
        rs.getInt("instance_id"),
        rs.getString("file_name"),
        rs.getLong("file_size"),
        rs.getTimestamp("file_mtime").toInstant(),
        rs.getTimestamp("crash_ts").toInstant(),
        rs.getLong("pid"),
        rs.getString("summary"),
        rs.getInt("body_size"),
        rs.getBoolean("truncated"),
        rs.getTimestamp("received_at").toInstant());
  }
}
