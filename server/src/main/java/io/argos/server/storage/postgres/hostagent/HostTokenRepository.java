/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.hostagent;

import io.argos.server.collector.api.TokenHash;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * {@code host_tokens} (PostgreSQL V049, docs/27 section 3.3, SEC-142): the host agent tokens. Holds
 * the SHA-256 hex and the display prefix only; the token never reaches this class. A lookup by hash
 * compares the stored hash once more in constant time ({@link TokenHash#matches}). The teams a
 * token gives its hosts are in {@code host_token_teams} (V050, ADR-0011 C-341 (1)).
 */
@Repository
public class HostTokenRepository {

  /** Seconds a statement may take (the OTLP call waits on a cache miss). */
  static final int QUERY_TIMEOUT_SECONDS = 5;

  /** Most tokens listed. */
  public static final int MAX_LISTED = 500;

  private static final String COLUMNS =
      "t.id, t.name, t.token_hash, t.token_prefix, t.created_by, u.username AS created_by_name,"
          + " t.created_at, t.expires_at, t.revoked_at, t.revoke_reason, t.last_used_at";

  private static final String FROM =
      " FROM argos.host_tokens t LEFT JOIN argos.users u ON u.id = t.created_by";

  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;

  public HostTokenRepository(DataSource dataSource) {
    JdbcTemplate t = new JdbcTemplate(dataSource);
    t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
    this.jdbc = t;
    TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    tx.setTimeout(QUERY_TIMEOUT_SECONDS * 2);
    this.transactions = tx;
  }

  /**
   * One stored host token (never the token).
   *
   * @param id the id
   * @param name the administrator's label
   * @param hash the SHA-256 hex
   * @param prefix {@code argos_h_} and 8 characters
   * @param createdBy the issuing user, or null
   * @param createdByName that user's name, or null
   * @param createdAt issuance
   * @param expiresAt expiry, or null
   * @param revokedAt revocation, or null
   * @param revokeReason the reason given, or null
   * @param lastUsedAt the last accepted call (minute precision), or null
   */
  public record StoredHostToken(
      UUID id,
      String name,
      TokenHash hash,
      String prefix,
      @Nullable UUID createdBy,
      @Nullable String createdByName,
      Instant createdAt,
      @Nullable Instant expiresAt,
      @Nullable Instant revokedAt,
      @Nullable String revokeReason,
      @Nullable Instant lastUsedAt) {

    /** Whether the token authenticates at {@code now}: not revoked and not expired. */
    public boolean authenticates(Instant now) {
      return revokedAt == null && (expiresAt == null || now.isBefore(expiresAt));
    }

    @Override
    public String toString() {
      return "StoredHostToken[id=" + id + ", prefix=" + prefix + "]";
    }
  }

  /** Stores a new token row without teams. */
  public void insert(
      UUID id,
      String name,
      TokenHash hash,
      String prefix,
      @Nullable UUID createdBy,
      Instant createdAt,
      @Nullable Instant expiresAt) {
    insert(id, name, hash, prefix, createdBy, createdAt, expiresAt, Set.of());
  }

  /**
   * Stores a new token row and its teams in one transaction.
   *
   * @return the teams that do not exist (nothing is stored then), empty when stored
   */
  public Set<UUID> insert(
      UUID id,
      String name,
      TokenHash hash,
      String prefix,
      @Nullable UUID createdBy,
      Instant createdAt,
      @Nullable Instant expiresAt,
      Set<UUID> teams) {
    Set<UUID> missing =
        transactions.execute(
            status -> {
              Set<UUID> found = new LinkedHashSet<>();
              if (!teams.isEmpty()) {
                // FOR SHARE: a team deleted meanwhile waits for this transaction.
                jdbc.query(
                    "SELECT id FROM argos.teams WHERE id = ANY(?) FOR SHARE",
                    ps -> ps.setArray(1, ps.getConnection().createArrayOf("uuid", teams.toArray())),
                    rs -> {
                      found.add(rs.getObject(1, UUID.class));
                    });
              }
              Set<UUID> absent = new LinkedHashSet<>(teams);
              absent.removeAll(found);
              if (!absent.isEmpty()) {
                status.setRollbackOnly();
                return absent;
              }
              jdbc.update(
                  "INSERT INTO argos.host_tokens (id, name, token_hash, token_prefix, created_by,"
                      + " created_at, expires_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                  id,
                  name,
                  hash.hex(),
                  prefix,
                  createdBy,
                  Timestamp.from(createdAt),
                  expiresAt == null ? null : Timestamp.from(expiresAt));
              for (UUID team : teams) {
                jdbc.update(
                    "INSERT INTO argos.host_token_teams (token_id, team_id) VALUES (?, ?)",
                    id,
                    team);
              }
              return Set.<UUID>of();
            });
    return missing == null ? Set.of() : missing;
  }

  /** The teams a token gives its hosts (V050), empty for none. */
  public Set<UUID> teams(UUID tokenId) {
    return new LinkedHashSet<>(
        jdbc.query(
            "SELECT team_id FROM argos.host_token_teams WHERE token_id = ? ORDER BY team_id",
            (rs, row) -> rs.getObject(1, UUID.class),
            tokenId));
  }

  /**
   * One team of a token, with its name.
   *
   * @param id the team
   * @param name its name
   */
  public record TokenTeam(UUID id, String name) {}

  /** The teams of every token (the token list), by token. */
  public Map<UUID, List<TokenTeam>> allTeams() {
    Map<UUID, List<TokenTeam>> out = new LinkedHashMap<>();
    jdbc.query(
        "SELECT h.token_id, t.id, t.name FROM argos.host_token_teams h JOIN argos.teams t ON t.id"
            + " = h.team_id ORDER BY h.token_id, t.name, t.id",
        rs -> {
          out.computeIfAbsent(rs.getObject(1, UUID.class), k -> new ArrayList<>())
              .add(new TokenTeam(rs.getObject(2, UUID.class), rs.getString(3)));
        });
    return out;
  }

  /**
   * The tokens that authenticate now and expire (the token expiry gauges, ADR-0011 C-339 (5)).
   *
   * @return prefix and expiry of each, at most {@value #MAX_LISTED}
   */
  public List<StoredHostToken> expiring(Instant now) {
    return jdbc.query(
        "SELECT "
            + COLUMNS
            + FROM
            + " WHERE t.revoked_at IS NULL AND t.expires_at IS NOT NULL AND t.expires_at > ?"
            + " ORDER BY t.expires_at LIMIT "
            + MAX_LISTED,
        (rs, row) -> map(rs),
        Timestamp.from(now));
  }

  /** Tokens, newest first, at most {@value #MAX_LISTED}. */
  public List<StoredHostToken> list() {
    return jdbc.query(
        "SELECT " + COLUMNS + FROM + " ORDER BY t.created_at DESC, t.id LIMIT " + MAX_LISTED,
        (rs, row) -> map(rs));
  }

  /** The token {@code id}. */
  public Optional<StoredHostToken> find(UUID id) {
    return jdbc
        .query("SELECT " + COLUMNS + FROM + " WHERE t.id = ?", (rs, row) -> map(rs), id)
        .stream()
        .findFirst();
  }

  /** The token with {@code hash}, found by the unique index and compared in constant time. */
  public Optional<StoredHostToken> findByHash(TokenHash hash) {
    return jdbc
        .query(
            "SELECT " + COLUMNS + FROM + " WHERE t.token_hash = CAST(? AS char(64))",
            (rs, row) -> map(rs),
            hash.hex())
        .stream()
        .filter(t -> t.hash().matches(hash))
        .findFirst();
  }

  /**
   * Revokes {@code id} once.
   *
   * @return the revoked row, or empty when it does not exist or is revoked already
   */
  public Optional<StoredHostToken> revoke(UUID id, @Nullable UUID by, String reason, Instant now) {
    int n =
        jdbc.update(
            "UPDATE argos.host_tokens SET revoked_at = ?, revoked_by = ?, revoke_reason = ?"
                + " WHERE id = ? AND revoked_at IS NULL",
            Timestamp.from(now),
            by,
            reason,
            id);
    return n == 1 ? find(id) : Optional.empty();
  }

  /**
   * The hashes of tokens that stopped authenticating within {@code recent} before {@code now}:
   * revoked or expired in that period (the revocation watcher drops them from the cache).
   */
  public List<TokenHash> endedSince(Instant now, Duration recent) {
    Timestamp from = Timestamp.from(now.minus(recent));
    Timestamp to = Timestamp.from(now);
    return jdbc.query(
        "SELECT token_hash FROM argos.host_tokens WHERE (revoked_at IS NOT NULL AND revoked_at >= ?)"
            + " OR (expires_at IS NOT NULL AND expires_at >= ? AND expires_at <= ?)",
        (rs, row) -> new TokenHash(rs.getString(1).strip()),
        from,
        from,
        to);
  }

  /** Records a use at {@code now} unless the row was used within the last minute. */
  public void touch(UUID id, Instant now) {
    jdbc.update(
        "UPDATE argos.host_tokens SET last_used_at = ?"
            + " WHERE id = ? AND (last_used_at IS NULL OR last_used_at < ?)",
        Timestamp.from(now),
        id,
        Timestamp.from(now.minusSeconds(60)));
  }

  private static StoredHostToken map(ResultSet rs) throws SQLException {
    return new StoredHostToken(
        rs.getObject("id", UUID.class),
        rs.getString("name"),
        new TokenHash(rs.getString("token_hash").strip()),
        rs.getString("token_prefix").strip(),
        rs.getObject("created_by", UUID.class),
        rs.getString("created_by_name"),
        instant(rs, "created_at"),
        instant(rs, "expires_at"),
        instant(rs, "revoked_at"),
        rs.getString("revoke_reason"),
        instant(rs, "last_used_at"));
  }

  private static @Nullable Instant instant(ResultSet rs, String column) throws SQLException {
    Timestamp t = rs.getTimestamp(column);
    return t == null ? null : t.toInstant();
  }
}
