/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.enrollment;

import io.argos.server.collector.api.TokenHash;
import java.sql.Array;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * {@code enrollment_codes} and {@code enrollment_uses} (PostgreSQL V054, docs/27 section 3.3.14,
 * ADR-0011 C-346, SEC-147). Holds the SHA-256 hex and the 12-character prefix of a code, never the
 * code; the agent token of a Java code only as a master key envelope, which every write that ends
 * the code clears. A lookup by hash compares the stored hash once more in constant time.
 */
@Repository
public class EnrollmentRepository {

  /** Seconds a statement may take. */
  static final int QUERY_TIMEOUT_SECONDS = 5;

  private static final String COLUMNS =
      "c.id, c.kind, c.name, c.code_hash, c.code_prefix, c.team_ids, c.profile_id, c.app_id,"
          + " a.name AS app_name, c.env, c.app_token_id, c.app_token_enc, c.max_uses, c.uses,"
          + " c.created_by, u.username AS created_by_name, c.created_at, c.expires_at,"
          + " c.revoked_at";

  private static final String FROM =
      " FROM argos.enrollment_codes c LEFT JOIN argos.users u ON u.id = c.created_by"
          + " LEFT JOIN argos.apps a ON a.id = c.app_id";

  /** The condition of a code that is no longer active at {@code ?} (the time). */
  private static final String ENDED =
      "(revoked_at IS NOT NULL OR expires_at <= ? OR uses >= max_uses)";

  private final JdbcTemplate jdbc;

  public EnrollmentRepository(DataSource dataSource) {
    JdbcTemplate t = new JdbcTemplate(dataSource);
    t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
    this.jdbc = t;
  }

  /**
   * One stored code (never the code).
   *
   * @param id the id
   * @param kind {@code host} or {@code java}
   * @param name the administrator's label
   * @param hash the SHA-256 of the code
   * @param prefix the first 12 characters of the code
   * @param teams host codes: the teams of the issued host tokens
   * @param profileId host codes: the default profile of the issued host tokens, or null
   * @param appId java codes: the application, else null
   * @param appName java codes: the application's name, else null
   * @param env java codes: the environment, else null
   * @param appTokenId java codes: the agent token issued with the code, else null
   * @param appTokenEnvelope java codes: that token's master key envelope while the code is active
   *     (null once cleared)
   * @param maxUses the maximum number of exchanges
   * @param uses the exchanges so far
   * @param createdBy the creating user, or null
   * @param createdByName that user's name, or null
   * @param createdAt creation
   * @param expiresAt expiry
   * @param revokedAt revocation, or null
   */
  public record StoredCode(
      UUID id,
      String kind,
      String name,
      TokenHash hash,
      String prefix,
      List<UUID> teams,
      @Nullable UUID profileId,
      @Nullable Integer appId,
      @Nullable String appName,
      @Nullable String env,
      @Nullable UUID appTokenId,
      @Nullable String appTokenEnvelope,
      int maxUses,
      int uses,
      @Nullable UUID createdBy,
      @Nullable String createdByName,
      Instant createdAt,
      Instant expiresAt,
      @Nullable Instant revokedAt) {

    public StoredCode {
      teams = List.copyOf(teams);
    }

    /** {@code active}, {@code expired}, {@code exhausted} or {@code revoked} at {@code now}. */
    public String state(Instant now) {
      if (revokedAt != null) {
        return "revoked";
      }
      if (!expiresAt.isAfter(now)) {
        return "expired";
      }
      if (uses >= maxUses) {
        return "exhausted";
      }
      return "active";
    }

    /** Leaves the envelope out (not secret without the key, but not needed in logs either). */
    @Override
    public String toString() {
      return "StoredCode[id=" + id + ", kind=" + kind + ", prefix=" + prefix + "]";
    }
  }

  /**
   * A new code.
   *
   * @param appTokenEnvelope java codes: the envelope of the agent token, else null
   */
  public record NewCode(
      UUID id,
      String kind,
      String name,
      TokenHash hash,
      String prefix,
      List<UUID> teams,
      @Nullable UUID profileId,
      @Nullable Integer appId,
      @Nullable String env,
      @Nullable UUID appTokenId,
      @Nullable String appTokenEnvelope,
      int maxUses,
      @Nullable UUID createdBy,
      Instant createdAt,
      Instant expiresAt) {

    @Override
    public String toString() {
      return "NewCode[id=" + id + ", kind=" + kind + ", prefix=" + prefix + "]";
    }
  }

  /**
   * One successful exchange.
   *
   * @param result {@code issued} or {@code bound_to_other_token}
   */
  public record Use(
      UUID id,
      UUID codeId,
      Instant usedAt,
      @Nullable String hostName,
      @Nullable String address,
      @Nullable String os,
      @Nullable String arch,
      String result,
      @Nullable UUID hostTokenId,
      @Nullable Long entityId) {}

  /** Stores {@code code}. */
  public void insert(NewCode code) {
    jdbc.update(
        con -> {
          PreparedStatement ps =
              con.prepareStatement(
                  "INSERT INTO argos.enrollment_codes (id, kind, name, code_hash, code_prefix,"
                      + " team_ids, profile_id, app_id, env, app_token_id, app_token_enc,"
                      + " max_uses, created_by, created_at, expires_at)"
                      + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)");
          ps.setObject(1, code.id());
          ps.setString(2, code.kind());
          ps.setString(3, code.name());
          ps.setString(4, code.hash().hex());
          ps.setString(5, code.prefix());
          ps.setArray(6, con.createArrayOf("uuid", code.teams().toArray()));
          ps.setObject(7, code.profileId());
          if (code.appId() == null) {
            ps.setNull(8, Types.INTEGER);
          } else {
            ps.setInt(8, code.appId());
          }
          ps.setString(9, code.env());
          ps.setObject(10, code.appTokenId());
          if (code.appTokenEnvelope() == null) {
            ps.setNull(11, Types.BINARY);
          } else {
            ps.setBytes(
                11, code.appTokenEnvelope().getBytes(java.nio.charset.StandardCharsets.US_ASCII));
          }
          ps.setInt(12, code.maxUses());
          ps.setObject(13, code.createdBy());
          ps.setTimestamp(14, Timestamp.from(code.createdAt()));
          ps.setTimestamp(15, Timestamp.from(code.expiresAt()));
          return ps;
        });
  }

  /** Codes that are active at {@code now}. */
  public int activeCount(Instant now) {
    Integer n =
        jdbc.queryForObject(
            "SELECT count(*) FROM argos.enrollment_codes WHERE revoked_at IS NULL"
                + " AND expires_at > ? AND uses < max_uses",
            Integer.class,
            Timestamp.from(now));
    return n == null ? 0 : n;
  }

  /** The code with {@code hash} (compared once more in constant time). */
  public Optional<StoredCode> findByHash(TokenHash hash) {
    List<StoredCode> rows =
        jdbc.query("SELECT " + COLUMNS + FROM + " WHERE c.code_hash = ?", this::row, hash.hex());
    return rows.stream().filter(r -> r.hash().matches(hash)).findFirst();
  }

  /** The code {@code id}. */
  public Optional<StoredCode> find(UUID id) {
    return jdbc.query("SELECT " + COLUMNS + FROM + " WHERE c.id = ?", this::row, id).stream()
        .findFirst();
  }

  /** Codes of {@code kind} (null: both), newest first, at most {@code limit}. */
  public List<StoredCode> list(@Nullable String kind, int limit) {
    if (kind == null) {
      return jdbc.query(
          "SELECT " + COLUMNS + FROM + " ORDER BY c.created_at DESC, c.id LIMIT ?",
          this::row,
          limit);
    }
    return jdbc.query(
        "SELECT " + COLUMNS + FROM + " WHERE c.kind = ? ORDER BY c.created_at DESC, c.id LIMIT ?",
        this::row,
        kind,
        limit);
  }

  /**
   * Takes one use of code {@code id} if it is active at {@code now}, atomically.
   *
   * @return whether a use was taken
   */
  public boolean consume(UUID id, Instant now) {
    return jdbc.update(
            "UPDATE argos.enrollment_codes SET uses = uses + 1 WHERE id = ?"
                + " AND revoked_at IS NULL AND expires_at > ? AND uses < max_uses",
            id,
            Timestamp.from(now))
        == 1;
  }

  /** Gives back a use taken by {@link #consume} whose exchange failed afterwards. */
  public void release(UUID id) {
    jdbc.update("UPDATE argos.enrollment_codes SET uses = uses - 1 WHERE id = ? AND uses > 0", id);
  }

  /**
   * Revokes code {@code id} and clears its envelope.
   *
   * @return whether it was revoked now (false: unknown or revoked already)
   */
  public boolean revoke(UUID id, @Nullable UUID by, Instant now) {
    return jdbc.update(
            "UPDATE argos.enrollment_codes SET revoked_at = ?, revoked_by = ?,"
                + " app_token_enc = NULL WHERE id = ? AND revoked_at IS NULL",
            Timestamp.from(now),
            by,
            id)
        == 1;
  }

  /** Clears the envelope of code {@code id} if it is no longer active at {@code now}. */
  public boolean clearIfEnded(UUID id, Instant now) {
    return jdbc.update(
            "UPDATE argos.enrollment_codes SET app_token_enc = NULL WHERE id = ?"
                + " AND app_token_enc IS NOT NULL AND "
                + ENDED,
            id,
            Timestamp.from(now))
        == 1;
  }

  /** Clears the envelopes of every code that is no longer active at {@code now}. */
  public int clearEnded(Instant now) {
    return jdbc.update(
        "UPDATE argos.enrollment_codes SET app_token_enc = NULL WHERE app_token_enc IS NOT NULL"
            + " AND "
            + ENDED,
        Timestamp.from(now));
  }

  /**
   * Deletes the codes (and their uses) that stopped being active before {@code before}: revoked or
   * expired then. A used-up code ends at its expiry at the latest.
   */
  public int deleteEnded(Instant before) {
    return jdbc.update(
        "DELETE FROM argos.enrollment_codes WHERE LEAST(COALESCE(revoked_at, expires_at),"
            + " expires_at) < ?",
        Timestamp.from(before));
  }

  /** The teams of {@code ids} that exist. */
  public List<UUID> existingTeams(Collection<UUID> ids) {
    if (ids.isEmpty()) {
      return List.of();
    }
    return jdbc.query(
        con -> {
          PreparedStatement ps =
              con.prepareStatement("SELECT id FROM argos.teams WHERE id = ANY (?)");
          ps.setArray(1, con.createArrayOf("uuid", ids.toArray()));
          return ps;
        },
        (rs, n) -> rs.getObject(1, UUID.class));
  }

  /** An application's name and environment. */
  public record AppRow(int id, String name, String env) {}

  /** Application {@code appId}. */
  public Optional<AppRow> app(int appId) {
    return jdbc
        .query(
            "SELECT id, name, env FROM argos.apps WHERE id = ?",
            (rs, n) -> new AppRow(rs.getInt("id"), rs.getString("name"), rs.getString("env")),
            appId)
        .stream()
        .findFirst();
  }

  /** Stores a use. */
  public void insertUse(Use use) {
    jdbc.update(
        "INSERT INTO argos.enrollment_uses (id, code_id, used_at, host_name, address, os, arch,"
            + " result, host_token_id, entity_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        use.id(),
        use.codeId(),
        Timestamp.from(use.usedAt()),
        use.hostName(),
        use.address(),
        use.os(),
        use.arch(),
        use.result(),
        use.hostTokenId(),
        use.entityId());
  }

  /** The latest uses of code {@code codeId}, newest first, at most {@code limit}. */
  public List<Use> uses(UUID codeId, int limit) {
    return jdbc.query(
        "SELECT id, code_id, used_at, host_name, address, os, arch, result, host_token_id,"
            + " entity_id FROM argos.enrollment_uses WHERE code_id = ?"
            + " ORDER BY used_at DESC, id LIMIT ?",
        (rs, n) ->
            new Use(
                rs.getObject("id", UUID.class),
                rs.getObject("code_id", UUID.class),
                rs.getTimestamp("used_at").toInstant(),
                rs.getString("host_name"),
                rs.getString("address"),
                rs.getString("os"),
                rs.getString("arch"),
                rs.getString("result"),
                rs.getObject("host_token_id", UUID.class),
                (Long) rs.getObject("entity_id")),
        codeId,
        limit);
  }

  private StoredCode row(ResultSet rs, int n) throws SQLException {
    List<UUID> teams = new ArrayList<>();
    Array array = rs.getArray("team_ids");
    if (array != null) {
      for (Object o : (Object[]) array.getArray()) {
        teams.add(o instanceof UUID u ? u : UUID.fromString(o.toString()));
      }
    }
    byte[] envelope = rs.getBytes("app_token_enc");
    Timestamp revoked = rs.getTimestamp("revoked_at");
    return new StoredCode(
        rs.getObject("id", UUID.class),
        rs.getString("kind"),
        rs.getString("name"),
        new TokenHash(rs.getString("code_hash")),
        rs.getString("code_prefix"),
        teams,
        rs.getObject("profile_id", UUID.class),
        (Integer) rs.getObject("app_id"),
        rs.getString("app_name"),
        rs.getString("env"),
        rs.getObject("app_token_id", UUID.class),
        envelope == null ? null : new String(envelope, java.nio.charset.StandardCharsets.US_ASCII),
        rs.getInt("max_uses"),
        rs.getInt("uses"),
        rs.getObject("created_by", UUID.class),
        rs.getString("created_by_name"),
        rs.getTimestamp("created_at").toInstant(),
        rs.getTimestamp("expires_at").toInstant(),
        revoked == null ? null : revoked.toInstant());
  }
}
