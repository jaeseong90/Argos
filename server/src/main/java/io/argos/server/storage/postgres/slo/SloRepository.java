/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.slo;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * {@code slos} (PostgreSQL V027; ADR-0010 C-285 (9)): the service level objectives of {@code
 * /api/v1/slos}. Reads leave out the SLOs of soft-deleted applications and join the application's
 * name and environment and the owning team's name. Who may read or change a row, the limits and the
 * validation are the service's ({@code io.argos.server.slo.SloService}).
 */
@Repository
public class SloRepository {

  /** Seconds a statement may take. */
  static final int QUERY_TIMEOUT_SECONDS = 10;

  /** Seconds a transaction may take. */
  static final int TRANSACTION_TIMEOUT_SECONDS = 15;

  private static final String COLUMNS =
      "s.id, s.name, s.description, s.app_id, a.name, a.env, s.service_id, s.env, s.sli_type,"
          + " s.latency_threshold, s.target_percent, s.window_days, s.team_id, t.name,"
          + " s.created_by, s.updated_by, s.created_at, s.updated_at";

  private static final String FROM =
      " FROM argos.slos s JOIN argos.apps a ON a.id = s.app_id AND a.deleted_at IS NULL"
          + " LEFT JOIN argos.teams t ON t.id = s.team_id";

  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;

  public SloRepository(DataSource dataSource) {
    JdbcTemplate t = new JdbcTemplate(dataSource);
    t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
    this.jdbc = t;
    TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    tx.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
    this.transactions = tx;
  }

  /**
   * One stored SLO.
   *
   * @param id the id
   * @param name the name
   * @param description the description, or null
   * @param appId the application
   * @param appName the application's name
   * @param appEnv the application's environment
   * @param serviceId the service key (64 bits), or null
   * @param env the stored environment, or null
   * @param sliType {@code availability} or {@code latency}
   * @param latencyThreshold {@code apdex_t}, {@code apdex_4t} or null
   * @param targetPercent the target, 90.00 to 99.99
   * @param windowDays 7, 28 or 30
   * @param teamId the owning team, or null
   * @param teamName its name, or null
   * @param createdBy the creating user, or null
   * @param updatedBy the user of the last change, or null
   * @param createdAt creation time
   * @param updatedAt time of the last change
   */
  public record SloRow(
      long id,
      String name,
      @Nullable String description,
      int appId,
      String appName,
      String appEnv,
      @Nullable Long serviceId,
      @Nullable String env,
      String sliType,
      @Nullable String latencyThreshold,
      BigDecimal targetPercent,
      int windowDays,
      @Nullable UUID teamId,
      @Nullable String teamName,
      @Nullable UUID createdBy,
      @Nullable UUID updatedBy,
      Instant createdAt,
      Instant updatedAt) {}

  /**
   * The values of a new SLO or of an update.
   *
   * @param name the name
   * @param description the description, or null
   * @param appId the application
   * @param serviceId the service key, or null
   * @param env the environment, or null
   * @param sliType {@code availability} or {@code latency}
   * @param latencyThreshold {@code apdex_t}, {@code apdex_4t} or null
   * @param targetPercent the target
   * @param windowDays 7, 28 or 30
   * @param teamId the owning team, or null
   */
  public record SloValues(
      String name,
      @Nullable String description,
      int appId,
      @Nullable Long serviceId,
      @Nullable String env,
      String sliType,
      @Nullable String latencyThreshold,
      BigDecimal targetPercent,
      int windowDays,
      @Nullable UUID teamId) {}

  /** Runs {@code work} in one transaction (the statements of this repository join it). */
  public <T> T inTransaction(Supplier<T> work) {
    return transactions.execute(status -> work.get());
  }

  /** Takes a transaction-scoped advisory lock that serialises SLO creation (the limits). */
  public void lockCreation() {
    jdbc.execute("SELECT pg_advisory_xact_lock(hashtext('argos.slos.create'))");
  }

  /** SLOs of live applications. */
  public int count() {
    Integer n =
        jdbc.queryForObject(
            "SELECT count(*) FROM argos.slos s JOIN argos.apps a ON a.id = s.app_id"
                + " AND a.deleted_at IS NULL",
            Integer.class);
    return n == null ? 0 : n;
  }

  /** SLOs of one application. */
  public int countForApp(int appId) {
    Integer n =
        jdbc.queryForObject(
            "SELECT count(*) FROM argos.slos WHERE app_id = ?", Integer.class, appId);
    return n == null ? 0 : n;
  }

  /** Whether another SLO of the application has {@code name} (ignoring case). */
  public boolean nameTaken(int appId, String name, @Nullable Long exceptId) {
    Integer n =
        jdbc.queryForObject(
            "SELECT count(*) FROM argos.slos WHERE app_id = ? AND lower(name) = lower(?)"
                + " AND (CAST(? AS BIGINT) IS NULL OR id <> ?)",
            Integer.class,
            appId,
            name,
            exceptId,
            exceptId);
    return n != null && n > 0;
  }

  /** Inserts an SLO and returns its id. */
  public long insert(SloValues v, @Nullable UUID actor) {
    Long id =
        jdbc.queryForObject(
            "INSERT INTO argos.slos (name, description, app_id, service_id, env, sli_type,"
                + " latency_threshold, target_percent, window_days, team_id, created_by,"
                + " updated_by) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id",
            Long.class,
            v.name(),
            v.description(),
            v.appId(),
            v.serviceId(),
            v.env(),
            v.sliType(),
            v.latencyThreshold(),
            v.targetPercent(),
            v.windowDays(),
            v.teamId(),
            actor,
            actor);
    if (id == null) {
      throw new IllegalStateException("no id returned");
    }
    return id;
  }

  /** Replaces the values of an SLO; false when it does not exist. */
  public boolean update(long id, SloValues v, @Nullable UUID actor) {
    return jdbc.update(
            "UPDATE argos.slos SET name = ?, description = ?, app_id = ?, service_id = ?, env = ?,"
                + " sli_type = ?, latency_threshold = ?, target_percent = ?, window_days = ?,"
                + " team_id = ?, updated_by = ?, updated_at = now() WHERE id = ?",
            v.name(),
            v.description(),
            v.appId(),
            v.serviceId(),
            v.env(),
            v.sliType(),
            v.latencyThreshold(),
            v.targetPercent(),
            v.windowDays(),
            v.teamId(),
            actor,
            id)
        > 0;
  }

  /** Deletes an SLO; false when it does not exist. */
  public boolean delete(long id) {
    return jdbc.update("DELETE FROM argos.slos WHERE id = ?", id) > 0;
  }

  /** One SLO of a live application. */
  public Optional<SloRow> find(long id) {
    return jdbc
        .query("SELECT " + COLUMNS + FROM + " WHERE s.id = ?", SloRepository::row, id)
        .stream()
        .findFirst();
  }

  /** One SLO of a live application, locked for an update in the current transaction. */
  public Optional<SloRow> findForUpdate(long id) {
    return jdbc
        .query(
            "SELECT " + COLUMNS + FROM + " WHERE s.id = ? FOR UPDATE OF s", SloRepository::row, id)
        .stream()
        .findFirst();
  }

  /**
   * The SLOs of live applications by application and name, at most {@code limit}; of one
   * application when {@code appId} is not null.
   */
  public List<SloRow> list(@Nullable Integer appId, int limit) {
    return jdbc.query(
        "SELECT "
            + COLUMNS
            + FROM
            + " WHERE (CAST(? AS INT) IS NULL OR s.app_id = ?) ORDER BY a.name, s.name, s.id LIMIT ?",
        SloRepository::row,
        appId,
        appId,
        limit);
  }

  /** Whether the team exists. */
  public boolean teamExists(UUID teamId) {
    Integer n =
        jdbc.queryForObject("SELECT count(*) FROM argos.teams WHERE id = ?", Integer.class, teamId);
    return n != null && n > 0;
  }

  /** The application's environment, empty for an unknown or deleted application. */
  public Optional<String> appEnv(int appId) {
    return jdbc
        .query(
            "SELECT env FROM argos.apps WHERE id = ? AND deleted_at IS NULL",
            (rs, i) -> rs.getString(1),
            appId)
        .stream()
        .findFirst();
  }

  /**
   * The Apdex T of a service in ms: its override, else the application's T; empty for an unknown
   * application. Of the application when {@code serviceId} is null.
   */
  public Optional<Integer> apdexT(int appId, @Nullable Long serviceId) {
    return jdbc
        .query(
            "SELECT COALESCE((SELECT o.apdex_t_ms FROM argos.service_apdex_overrides o"
                + " WHERE o.app_id = a.id AND o.service_id = ?), a.apdex_t_ms)"
                + " FROM argos.apps a WHERE a.id = ?",
            (rs, i) -> rs.getInt(1),
            serviceId,
            appId)
        .stream()
        .findFirst();
  }

  private static SloRow row(ResultSet rs, int i) throws SQLException {
    long service = rs.getLong(7);
    Long serviceId = rs.wasNull() ? null : service;
    return new SloRow(
        rs.getLong(1),
        rs.getString(2),
        rs.getString(3),
        rs.getInt(4),
        rs.getString(5),
        rs.getString(6),
        serviceId,
        rs.getString(8),
        rs.getString(9),
        rs.getString(10),
        rs.getBigDecimal(11),
        rs.getInt(12),
        rs.getObject(13, UUID.class),
        rs.getString(14),
        rs.getObject(15, UUID.class),
        rs.getObject(16, UUID.class),
        instant(rs.getTimestamp(17)),
        instant(rs.getTimestamp(18)));
  }

  private static Instant instant(Timestamp t) {
    return t.toInstant();
  }
}
