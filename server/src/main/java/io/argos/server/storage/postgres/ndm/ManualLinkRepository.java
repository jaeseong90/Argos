/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.ndm;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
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
 * {@code argos.topology_manual_links} (V044, docs/26 section 3.4): the links operators draw between
 * two network devices, and the light read of the LLDP and CDP neighbour pairs the impact
 * computation of docs/26 section 3.3 walks. Writes run in {@link #inTransaction} after {@link
 * #lock()} (the limit and duplicate checks read what they guard) and name the version they read.
 */
@Repository
public class ManualLinkRepository {

  private static final int QUERY_TIMEOUT_SECONDS = 10;
  private static final int TRANSACTION_TIMEOUT_SECONDS = 30;

  private static final String COLUMNS =
      "l.id, l.a_device_id, l.a_if_basis, l.a_if_name, l.b_device_id, l.b_if_basis, l.b_if_name,"
          + " l.description, l.version, l.created_at, c.username AS created_by, l.updated_at,"
          + " u.username AS updated_by";

  private static final String FROM =
      " FROM argos.topology_manual_links l LEFT JOIN argos.users c ON c.id = l.created_by"
          + " LEFT JOIN argos.users u ON u.id = l.updated_by";

  /**
   * One stored link.
   *
   * @param id the id
   * @param aDevice the first device
   * @param aBasis the interface identity basis on the first device, or null
   * @param aName the interface display name chosen on the first device, or null
   * @param bDevice the second device
   * @param bBasis the interface identity basis on the second device, or null
   * @param bName the interface display name chosen on the second device, or null
   * @param description the description, or null
   * @param version the version
   * @param createdAt created
   * @param createdBy the user name of the first write, or null
   * @param updatedAt last changed
   * @param updatedBy the user name of the last write, or null
   */
  public record StoredLink(
      UUID id,
      UUID aDevice,
      @Nullable String aBasis,
      @Nullable String aName,
      UUID bDevice,
      @Nullable String bBasis,
      @Nullable String bName,
      @Nullable String description,
      int version,
      Instant createdAt,
      @Nullable String createdBy,
      Instant updatedAt,
      @Nullable String updatedBy) {}

  /**
   * One neighbour row as the impact computation needs it.
   *
   * @param deviceId the observing device
   * @param matched the Argos device the neighbour is, or null
   * @param chassisId the remote chassis id
   * @param sysName the remote system name, or null
   */
  public record NeighbourPair(
      UUID deviceId,
      @Nullable UUID matched,
      @Nullable String chassisId,
      @Nullable String sysName) {}

  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;

  public ManualLinkRepository(DataSource dataSource) {
    JdbcTemplate t = new JdbcTemplate(dataSource);
    t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
    this.jdbc = t;
    TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    tx.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
    this.transactions = tx;
  }

  /** Runs {@code work} in one transaction. */
  public <T> T inTransaction(Supplier<T> work) {
    return transactions.execute(status -> work.get());
  }

  /** Takes the manual link write lock until the transaction ends. */
  public void lock() {
    jdbc.execute("SELECT pg_advisory_xact_lock(hashtext('argos.topology_manual_links'))");
  }

  /** Every link, oldest first. */
  public List<StoredLink> list() {
    return jdbc.query(
        "SELECT " + COLUMNS + FROM + " ORDER BY l.created_at, l.id", (rs, n) -> row(rs));
  }

  /** One link. */
  public Optional<StoredLink> find(UUID id) {
    return jdbc
        .query("SELECT " + COLUMNS + FROM + " WHERE l.id = ?", (rs, n) -> row(rs), id)
        .stream()
        .findFirst();
  }

  /** The number of links. */
  public int count() {
    Integer n =
        jdbc.queryForObject("SELECT count(*) FROM argos.topology_manual_links", Integer.class);
    return n == null ? 0 : n;
  }

  /** Inserts a link (version 1). */
  public void insert(StoredLink l, @Nullable UUID userId, Instant now) {
    Timestamp at = Timestamp.from(now);
    jdbc.update(
        "INSERT INTO argos.topology_manual_links (id, a_device_id, a_if_basis, a_if_name,"
            + " b_device_id, b_if_basis, b_if_name, description, version, created_at, created_by,"
            + " updated_at, updated_by) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?, ?, ?)",
        l.id(),
        l.aDevice(),
        l.aBasis(),
        l.aName(),
        l.bDevice(),
        l.bBasis(),
        l.bName(),
        l.description(),
        at,
        userId,
        at,
        userId);
  }

  /**
   * Replaces a link when its version is still {@code version}.
   *
   * @return whether a row changed
   */
  public boolean update(StoredLink l, int version, @Nullable UUID userId, Instant now) {
    return jdbc.update(
            "UPDATE argos.topology_manual_links SET a_device_id = ?, a_if_basis = ?, a_if_name ="
                + " ?, b_device_id = ?, b_if_basis = ?, b_if_name = ?, description = ?, version ="
                + " version + 1, updated_at = ?, updated_by = ? WHERE id = ? AND version = ?",
            l.aDevice(),
            l.aBasis(),
            l.aName(),
            l.bDevice(),
            l.bBasis(),
            l.bName(),
            l.description(),
            Timestamp.from(now),
            userId,
            l.id(),
            version)
        == 1;
  }

  /**
   * Deletes a link when its version is still {@code version}.
   *
   * @return whether a row went
   */
  public boolean delete(UUID id, int version) {
    return jdbc.update(
            "DELETE FROM argos.topology_manual_links WHERE id = ? AND version = ?", id, version)
        == 1;
  }

  /**
   * Every LLDP and CDP neighbour row, reduced to what joins two nodes (the impact computation reads
   * the whole network; one row per observation).
   */
  public List<NeighbourPair> neighbourPairs() {
    List<NeighbourPair> out = new ArrayList<>();
    jdbc.query(
        "SELECT device_id, matched_device_id, remote_chassis_id, remote_sys_name FROM"
            + " argos.ndm_neighbors",
        (ResultSet rs) -> {
          out.add(
              new NeighbourPair(
                  rs.getObject("device_id", UUID.class),
                  rs.getObject("matched_device_id", UUID.class),
                  rs.getString("remote_chassis_id"),
                  rs.getString("remote_sys_name")));
        });
    return out;
  }

  private static StoredLink row(ResultSet rs) throws SQLException {
    return new StoredLink(
        rs.getObject("id", UUID.class),
        rs.getObject("a_device_id", UUID.class),
        rs.getString("a_if_basis"),
        rs.getString("a_if_name"),
        rs.getObject("b_device_id", UUID.class),
        rs.getString("b_if_basis"),
        rs.getString("b_if_name"),
        rs.getString("description"),
        rs.getInt("version"),
        rs.getTimestamp("created_at").toInstant(),
        rs.getString("created_by"),
        rs.getTimestamp("updated_at").toInstant(),
        rs.getString("updated_by"));
  }
}
