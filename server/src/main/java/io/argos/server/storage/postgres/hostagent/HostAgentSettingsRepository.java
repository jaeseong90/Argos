/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.hostagent;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The remote collection settings of the host agent (PostgreSQL V052, docs/27 section 3.3.11,
 * ADR-0011 C-342): {@code host_agent_profiles} and their versions, the profile assigned to a host
 * ({@code host_agent_profile_hosts}), the default profile of a host token ({@code
 * host_tokens.default_profile_id}) and the settings sync state of every host ({@code
 * host_agent_sync}).
 */
@Repository
public class HostAgentSettingsRepository {

  /** Seconds a statement may take. */
  static final int QUERY_TIMEOUT_SECONDS = 5;

  /** Most profiles. */
  public static final int MAX_PROFILES = 500;

  /** Most rows read at once by id lists. */
  public static final int MAX_IDS = 20_000;

  private static final String PROFILE_COLUMNS =
      "p.id, p.name, p.description, p.options, p.version, p.built_in, p.created_at, p.updated_by,"
          + " u.username AS updated_by_name, p.updated_at";

  private static final String PROFILE_FROM =
      " FROM argos.host_agent_profiles p LEFT JOIN argos.users u ON u.id = p.updated_by";

  private static final String SYNC_COLUMNS =
      "entity_id, host_name, token_id, offered_profile_id, offered_version, applied_profile_id,"
          + " applied_version, state, reason, rejected_profile_id, rejected_version, last_check,"
          + " last_status, agent_version, sync_version, policy, os, mode, reported_version,"
          + " reported_mode, reported_at";

  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;

  public HostAgentSettingsRepository(DataSource dataSource) {
    JdbcTemplate t = new JdbcTemplate(dataSource);
    t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
    this.jdbc = t;
    TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    tx.setTimeout(QUERY_TIMEOUT_SECONDS * 2);
    this.transactions = tx;
  }

  /**
   * One collection profile.
   *
   * @param id the id
   * @param name the unique name
   * @param description the administrator's note ('' for none)
   * @param options the normalised option lines
   * @param version the version (1 at creation)
   * @param builtIn whether it is the built-in "Default"
   * @param createdAt creation
   * @param updatedBy the user of the last change, or null
   * @param updatedByName that user's name, or null
   * @param updatedAt the last change
   */
  public record Profile(
      UUID id,
      String name,
      String description,
      String options,
      int version,
      boolean builtIn,
      Instant createdAt,
      @Nullable UUID updatedBy,
      @Nullable String updatedByName,
      Instant updatedAt) {}

  /** The profiles, the built-in one first, then by name. */
  public List<Profile> profiles() {
    return jdbc.query(
        "SELECT "
            + PROFILE_COLUMNS
            + PROFILE_FROM
            + " ORDER BY p.built_in DESC, lower(p.name), p.id LIMIT "
            + MAX_PROFILES,
        (rs, row) -> profile(rs));
  }

  /** The profile {@code id}. */
  public Optional<Profile> profile(UUID id) {
    return jdbc
        .query(
            "SELECT " + PROFILE_COLUMNS + PROFILE_FROM + " WHERE p.id = ?",
            (rs, row) -> profile(rs),
            id)
        .stream()
        .findFirst();
  }

  /** The built-in profile. */
  public Optional<Profile> builtIn() {
    return jdbc
        .query(
            "SELECT "
                + PROFILE_COLUMNS
                + PROFILE_FROM
                + " WHERE p.built_in ORDER BY p.created_at"
                + " LIMIT 1",
            (rs, row) -> profile(rs))
        .stream()
        .findFirst();
  }

  /** The number of profiles. */
  public int profileCount() {
    Integer n =
        jdbc.queryForObject("SELECT count(*) FROM argos.host_agent_profiles", Integer.class);
    return n == null ? 0 : n;
  }

  /**
   * Stores a new profile at version 1 with its first version row.
   *
   * @throws org.springframework.dao.DuplicateKeyException when the name exists
   */
  public Profile insert(
      UUID id, String name, String description, String options, @Nullable UUID by, Instant now) {
    transactions.executeWithoutResult(
        status -> {
          jdbc.update(
              "INSERT INTO argos.host_agent_profiles (id, name, description, options, version,"
                  + " built_in, created_at, updated_by, updated_at) VALUES (?, ?, ?, ?, 1, FALSE,"
                  + " ?, ?, ?)",
              id,
              name,
              description,
              options,
              Timestamp.from(now),
              by,
              Timestamp.from(now));
          jdbc.update(
              "INSERT INTO argos.host_agent_profile_versions (profile_id, version, options,"
                  + " changed_by, changed_at) VALUES (?, 1, ?, ?, ?)",
              id,
              options,
              by,
              Timestamp.from(now));
        });
    return profile(id).orElseThrow();
  }

  /**
   * Changes a profile if it is still at {@code expectedVersion}. When the options change the
   * version moves by one and the new options are stored as that version; a change of the name or
   * the description alone keeps the version (the hosts have nothing new to apply).
   *
   * @return the changed profile, or empty when the profile is gone or at another version
   * @throws org.springframework.dao.DuplicateKeyException when the new name exists
   */
  public Optional<Profile> update(
      UUID id,
      int expectedVersion,
      String name,
      String description,
      String options,
      boolean optionsChanged,
      @Nullable UUID by,
      Instant now) {
    Boolean changed =
        transactions.execute(
            status -> {
              int n =
                  jdbc.update(
                      "UPDATE argos.host_agent_profiles SET name = ?, description = ?, options = ?,"
                          + " version = version + ?, updated_by = ?, updated_at = ? WHERE id = ?"
                          + " AND version = ?",
                      name,
                      description,
                      options,
                      optionsChanged ? 1 : 0,
                      by,
                      Timestamp.from(now),
                      id,
                      expectedVersion);
              if (n != 1) {
                return Boolean.FALSE;
              }
              if (optionsChanged) {
                jdbc.update(
                    "INSERT INTO argos.host_agent_profile_versions (profile_id, version, options,"
                        + " changed_by, changed_at) VALUES (?, ?, ?, ?, ?)",
                    id,
                    expectedVersion + 1,
                    options,
                    by,
                    Timestamp.from(now));
              }
              return Boolean.TRUE;
            });
    return Boolean.TRUE.equals(changed) ? profile(id) : Optional.empty();
  }

  /**
   * How a profile is used.
   *
   * @param hosts hosts it is assigned to
   * @param tokens host tokens whose default it is
   */
  public record Usage(int hosts, int tokens) {

    /** Whether the profile is in use. */
    public boolean inUse() {
      return hosts > 0 || tokens > 0;
    }
  }

  /** How {@code id} is used. */
  public Usage usage(UUID id) {
    Integer hosts =
        jdbc.queryForObject(
            "SELECT count(*) FROM argos.host_agent_profile_hosts WHERE profile_id = ?",
            Integer.class,
            id);
    Integer tokens =
        jdbc.queryForObject(
            "SELECT count(*) FROM argos.host_tokens WHERE default_profile_id = ?",
            Integer.class,
            id);
    return new Usage(hosts == null ? 0 : hosts, tokens == null ? 0 : tokens);
  }

  /** How every profile is used, by profile. */
  public Map<UUID, Usage> usages() {
    Map<UUID, int[]> counts = new LinkedHashMap<>();
    jdbc.query(
        "SELECT profile_id, count(*) FROM argos.host_agent_profile_hosts GROUP BY profile_id",
        rs -> {
          counts.computeIfAbsent(rs.getObject(1, UUID.class), k -> new int[2])[0] = rs.getInt(2);
        });
    jdbc.query(
        "SELECT default_profile_id, count(*) FROM argos.host_tokens WHERE default_profile_id IS"
            + " NOT NULL GROUP BY default_profile_id",
        rs -> {
          counts.computeIfAbsent(rs.getObject(1, UUID.class), k -> new int[2])[1] = rs.getInt(2);
        });
    Map<UUID, Usage> out = new LinkedHashMap<>();
    counts.forEach((k, v) -> out.put(k, new Usage(v[0], v[1])));
    return out;
  }

  /**
   * Deletes a profile that is not built in and not in use.
   *
   * @return whether it was deleted
   */
  public boolean delete(UUID id) {
    return jdbc.update(
            "DELETE FROM argos.host_agent_profiles WHERE id = ? AND NOT built_in AND NOT EXISTS"
                + " (SELECT 1 FROM argos.host_agent_profile_hosts h WHERE h.profile_id = ?) AND NOT"
                + " EXISTS (SELECT 1 FROM argos.host_tokens t WHERE t.default_profile_id = ?)",
            id,
            id,
            id)
        == 1;
  }

  /** The options of version {@code version} of a profile. */
  public Optional<String> versionOptions(UUID profileId, int version) {
    return jdbc
        .query(
            "SELECT options FROM argos.host_agent_profile_versions WHERE profile_id = ? AND"
                + " version = ?",
            (rs, row) -> rs.getString(1),
            profileId,
            version)
        .stream()
        .findFirst();
  }

  // --- assignments
  // --------------------------------------------------------------------------------

  /** The profile assigned to {@code entityId}, or empty. */
  public Optional<UUID> assignment(long entityId) {
    return jdbc
        .query(
            "SELECT profile_id FROM argos.host_agent_profile_hosts WHERE entity_id = ?",
            (rs, row) -> rs.getObject(1, UUID.class),
            entityId)
        .stream()
        .findFirst();
  }

  /** The profiles assigned to some hosts, by host entity. */
  public Map<Long, UUID> assignments(Collection<Long> entityIds) {
    Map<Long, UUID> out = new LinkedHashMap<>();
    if (entityIds.isEmpty()) {
      return out;
    }
    jdbc.query(
        "SELECT entity_id, profile_id FROM argos.host_agent_profile_hosts WHERE entity_id ="
            + " ANY(?)",
        ps -> ps.setArray(1, ps.getConnection().createArrayOf("bigint", ids(entityIds))),
        rs -> {
          out.put(rs.getLong(1), rs.getObject(2, UUID.class));
        });
    return out;
  }

  /**
   * Assigns {@code profileId} to the hosts (null: removes their assignment, so that they use the
   * token's default profile).
   *
   * @return the previous assignment of each host (null for none)
   */
  public Map<Long, @Nullable UUID> assign(
      List<Long> entityIds, @Nullable UUID profileId, @Nullable UUID by, Instant now) {
    Map<Long, @Nullable UUID> before = new LinkedHashMap<>();
    transactions.executeWithoutResult(
        status -> {
          Map<Long, UUID> old = assignments(entityIds);
          for (Long id : entityIds) {
            before.put(id, old.get(id));
          }
          if (profileId == null) {
            jdbc.update(
                "DELETE FROM argos.host_agent_profile_hosts WHERE entity_id = ANY(?)",
                ps -> ps.setArray(1, ps.getConnection().createArrayOf("bigint", ids(entityIds))));
            return;
          }
          for (Long id : entityIds) {
            jdbc.update(
                "INSERT INTO argos.host_agent_profile_hosts (entity_id, profile_id, assigned_by,"
                    + " assigned_at) VALUES (?, ?, ?, ?) ON CONFLICT (entity_id) DO UPDATE SET"
                    + " profile_id = EXCLUDED.profile_id, assigned_by = EXCLUDED.assigned_by,"
                    + " assigned_at = EXCLUDED.assigned_at",
                id,
                profileId,
                by,
                Timestamp.from(now));
          }
        });
    return before;
  }

  // --- token defaults
  // -----------------------------------------------------------------------------

  /** The default profile of a host token, or empty (the built-in profile). */
  public Optional<UUID> tokenDefault(UUID tokenId) {
    return jdbc
        .query(
            "SELECT default_profile_id FROM argos.host_tokens WHERE id = ? AND default_profile_id"
                + " IS NOT NULL",
            (rs, row) -> rs.getObject(1, UUID.class),
            tokenId)
        .stream()
        .findFirst();
  }

  /** The default profiles of the host tokens that have one, by token. */
  public Map<UUID, UUID> tokenDefaults() {
    Map<UUID, UUID> out = new LinkedHashMap<>();
    jdbc.query(
        "SELECT id, default_profile_id FROM argos.host_tokens WHERE default_profile_id IS NOT"
            + " NULL",
        rs -> {
          out.put(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class));
        });
    return out;
  }

  /**
   * Sets the default profile of a host token (null: the built-in profile).
   *
   * @return whether the token exists
   */
  public boolean setTokenDefault(UUID tokenId, @Nullable UUID profileId) {
    return jdbc.update(
            "UPDATE argos.host_tokens SET default_profile_id = ? WHERE id = ?", profileId, tokenId)
        == 1;
  }

  // --- sync state
  // ---------------------------------------------------------------------------------

  /**
   * The settings sync state of one host.
   *
   * @param entityId the host entity
   * @param hostName the host name of the last call
   * @param tokenId the token of the last call, or null
   * @param offeredProfileId the profile of the last 200, or null
   * @param offeredVersion its version, or null
   * @param appliedProfileId the profile the host applied, or null (unknown or none)
   * @param appliedVersion the version the host applied (0: none)
   * @param state {@code applied}, {@code rejected}, {@code pending} or {@code never}
   * @param reason the reason of the last rejection, or null
   * @param rejectedProfileId the refused profile, or null
   * @param rejectedVersion the refused version, or null
   * @param lastCheck the last call, or null
   * @param lastStatus the last status report, or null
   * @param agentVersion the collector version the host reports, or null
   * @param syncVersion the sync script version, or null
   * @param policy the local policy summary, or null
   * @param os the distribution and version, or null
   * @param mode {@code remote} or {@code local}, or null
   * @param reportedVersion {@code argos.settings.version} of the exports, or null
   * @param reportedMode {@code argos.settings.mode} of the exports, or null
   * @param reportedAt when the exports said so, or null
   */
  public record SyncRow(
      long entityId,
      String hostName,
      @Nullable UUID tokenId,
      @Nullable UUID offeredProfileId,
      @Nullable Integer offeredVersion,
      @Nullable UUID appliedProfileId,
      int appliedVersion,
      String state,
      @Nullable String reason,
      @Nullable UUID rejectedProfileId,
      @Nullable Integer rejectedVersion,
      @Nullable Instant lastCheck,
      @Nullable Instant lastStatus,
      @Nullable String agentVersion,
      @Nullable String syncVersion,
      @Nullable String policy,
      @Nullable String os,
      @Nullable String mode,
      @Nullable Integer reportedVersion,
      @Nullable String reportedMode,
      @Nullable Instant reportedAt) {}

  /** The sync state of {@code entityId}. */
  public Optional<SyncRow> sync(long entityId) {
    return jdbc
        .query(
            "SELECT " + SYNC_COLUMNS + " FROM argos.host_agent_sync WHERE entity_id = ?",
            (rs, row) -> sync(rs),
            entityId)
        .stream()
        .findFirst();
  }

  /** The sync states of some hosts, by host entity. */
  public Map<Long, SyncRow> syncs(Collection<Long> entityIds) {
    Map<Long, SyncRow> out = new LinkedHashMap<>();
    if (entityIds.isEmpty()) {
      return out;
    }
    jdbc.query(
        "SELECT " + SYNC_COLUMNS + " FROM argos.host_agent_sync WHERE entity_id = ANY(?)",
        ps -> ps.setArray(1, ps.getConnection().createArrayOf("bigint", ids(entityIds))),
        rs -> {
          SyncRow r = sync(rs);
          out.put(r.entityId(), r);
        });
    return out;
  }

  /** Sync rows of a token. */
  public int syncCount(UUID tokenId) {
    Integer n =
        jdbc.queryForObject(
            "SELECT count(*) FROM argos.host_agent_sync WHERE token_id = ?",
            Integer.class,
            tokenId);
    return n == null ? 0 : n;
  }

  /**
   * Deletes the sync rows of a token that were not called for since {@code before} and whose host
   * never reported through the host agent (names that never became a host).
   *
   * @return the rows deleted
   */
  public int deleteStale(UUID tokenId, Instant before) {
    return jdbc.update(
        "DELETE FROM argos.host_agent_sync s WHERE s.token_id = ? AND (s.last_check IS NULL OR"
            + " s.last_check < ?) AND NOT EXISTS (SELECT 1 FROM argos.host_agents a WHERE"
            + " a.entity_id = s.entity_id)",
        tokenId,
        Timestamp.from(before));
  }

  /**
   * Records a settings request of a host: the last check and, when a body was sent, what was
   * offered (the state becomes {@code pending} when the offer differs from what is applied and the
   * host has reported before).
   */
  public void offered(
      long entityId,
      String hostName,
      UUID tokenId,
      @Nullable UUID profileId,
      @Nullable Integer version,
      Instant now) {
    jdbc.update(
        "INSERT INTO argos.host_agent_sync (entity_id, host_name, token_id, offered_profile_id,"
            + " offered_version, last_check) VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (entity_id) DO"
            + " UPDATE SET host_name = EXCLUDED.host_name, token_id = EXCLUDED.token_id,"
            + " offered_profile_id = COALESCE(EXCLUDED.offered_profile_id,"
            + " argos.host_agent_sync.offered_profile_id), offered_version ="
            + " COALESCE(EXCLUDED.offered_version, argos.host_agent_sync.offered_version),"
            + " last_check = EXCLUDED.last_check, state = CASE WHEN EXCLUDED.offered_version IS"
            + " NOT NULL AND argos.host_agent_sync.state <> 'never' AND"
            + " (argos.host_agent_sync.applied_profile_id IS DISTINCT FROM"
            + " EXCLUDED.offered_profile_id OR argos.host_agent_sync.applied_version <>"
            + " EXCLUDED.offered_version) AND NOT (argos.host_agent_sync.state = 'rejected' AND"
            + " argos.host_agent_sync.rejected_profile_id IS NOT DISTINCT FROM"
            + " EXCLUDED.offered_profile_id AND argos.host_agent_sync.rejected_version IS NOT"
            + " DISTINCT FROM EXCLUDED.offered_version) THEN 'pending' ELSE"
            + " argos.host_agent_sync.state END",
        entityId,
        hostName,
        tokenId,
        profileId,
        version,
        Timestamp.from(now));
  }

  /**
   * A status report of a host.
   *
   * @param entityId the host entity
   * @param hostName the host name
   * @param tokenId the token
   * @param state {@code applied}, {@code rejected} or {@code unchanged}
   * @param version the version the report names
   * @param profileId the profile of that version (null: unknown)
   * @param reason the rejection reason, or null
   * @param agentVersion the collector version, or null
   * @param syncVersion the sync script version, or null
   * @param policy the policy summary, or null
   * @param os the distribution and version, or null
   * @param mode the settings mode, or null
   * @param at the report time
   */
  public record Status(
      long entityId,
      String hostName,
      UUID tokenId,
      String state,
      int version,
      @Nullable UUID profileId,
      @Nullable String reason,
      @Nullable String agentVersion,
      @Nullable String syncVersion,
      @Nullable String policy,
      @Nullable String os,
      @Nullable String mode,
      Instant at) {}

  /** Stores a status report. */
  public void status(Status s) {
    boolean rejected = "rejected".equals(s.state());
    jdbc.update(
        "INSERT INTO argos.host_agent_sync (entity_id, host_name, token_id, applied_profile_id,"
            + " applied_version, state, reason, rejected_profile_id, rejected_version, last_check,"
            + " last_status, agent_version, sync_version, policy, os, mode) VALUES (?, ?, ?, ?, ?,"
            + " ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (entity_id) DO UPDATE SET host_name ="
            + " EXCLUDED.host_name, token_id = EXCLUDED.token_id, applied_profile_id = CASE WHEN ?"
            + " THEN argos.host_agent_sync.applied_profile_id ELSE EXCLUDED.applied_profile_id END,"
            + " applied_version = CASE WHEN ? THEN argos.host_agent_sync.applied_version ELSE"
            + " EXCLUDED.applied_version END, state = EXCLUDED.state, reason = CASE WHEN ? THEN"
            + " EXCLUDED.reason ELSE argos.host_agent_sync.reason END, rejected_profile_id = CASE"
            + " WHEN ? THEN EXCLUDED.rejected_profile_id ELSE"
            + " argos.host_agent_sync.rejected_profile_id END, rejected_version = CASE WHEN ? THEN"
            + " EXCLUDED.rejected_version ELSE argos.host_agent_sync.rejected_version END,"
            + " last_check = EXCLUDED.last_check, last_status = EXCLUDED.last_status,"
            + " agent_version = COALESCE(EXCLUDED.agent_version,"
            + " argos.host_agent_sync.agent_version), sync_version ="
            + " COALESCE(EXCLUDED.sync_version, argos.host_agent_sync.sync_version), policy ="
            + " COALESCE(EXCLUDED.policy, argos.host_agent_sync.policy), os = COALESCE(EXCLUDED.os,"
            + " argos.host_agent_sync.os), mode = COALESCE(EXCLUDED.mode, argos.host_agent_sync.mode)",
        ps -> {
          int i = 1;
          ps.setLong(i++, s.entityId());
          ps.setString(i++, s.hostName());
          ps.setObject(i++, s.tokenId());
          ps.setObject(i++, rejected ? null : s.profileId(), Types.OTHER);
          ps.setInt(i++, rejected ? 0 : s.version());
          ps.setString(i++, rejected ? "rejected" : "applied");
          ps.setString(i++, s.reason());
          ps.setObject(i++, rejected ? s.profileId() : null, Types.OTHER);
          if (rejected) {
            ps.setInt(i++, s.version());
          } else {
            ps.setNull(i++, Types.INTEGER);
          }
          ps.setTimestamp(i++, Timestamp.from(s.at()));
          ps.setTimestamp(i++, Timestamp.from(s.at()));
          ps.setString(i++, s.agentVersion());
          ps.setString(i++, s.syncVersion());
          ps.setString(i++, s.policy());
          ps.setString(i++, s.os());
          ps.setString(i++, s.mode());
          ps.setBoolean(i++, rejected);
          ps.setBoolean(i++, rejected);
          ps.setBoolean(i++, rejected);
          ps.setBoolean(i++, rejected);
          ps.setBoolean(i, rejected);
        });
  }

  /**
   * The settings markers of a host's exports ({@code argos.settings.version}, {@code
   * argos.settings.mode}).
   *
   * @param entityId the host entity
   * @param hostName its host name
   * @param version the version
   * @param mode {@code remote} or {@code local}
   * @param at when the export said so
   */
  public record Reported(long entityId, String hostName, int version, String mode, Instant at) {}

  /** Stores the settings markers of exports (one statement per row, in one transaction). */
  public void reported(List<Reported> rows) {
    if (rows.isEmpty()) {
      return;
    }
    transactions.executeWithoutResult(
        status ->
            jdbc.batchUpdate(
                "INSERT INTO argos.host_agent_sync (entity_id, host_name, reported_version,"
                    + " reported_mode, reported_at) VALUES (?, ?, ?, ?, ?) ON CONFLICT (entity_id)"
                    + " DO UPDATE SET reported_version = EXCLUDED.reported_version, reported_mode ="
                    + " EXCLUDED.reported_mode, reported_at = EXCLUDED.reported_at",
                rows,
                rows.size(),
                (ps, r) -> {
                  ps.setLong(1, r.entityId());
                  ps.setString(2, r.hostName());
                  ps.setInt(3, r.version());
                  ps.setString(4, r.mode());
                  ps.setTimestamp(5, Timestamp.from(r.at()));
                }));
  }

  private static Object[] ids(Collection<Long> entityIds) {
    List<Long> list = new ArrayList<>(entityIds);
    if (list.size() > MAX_IDS) {
      list = list.subList(0, MAX_IDS);
    }
    return list.toArray();
  }

  private static Profile profile(ResultSet rs) throws SQLException {
    return new Profile(
        rs.getObject("id", UUID.class),
        rs.getString("name"),
        rs.getString("description"),
        rs.getString("options"),
        rs.getInt("version"),
        rs.getBoolean("built_in"),
        instant(rs, "created_at"),
        rs.getObject("updated_by", UUID.class),
        rs.getString("updated_by_name"),
        instant(rs, "updated_at"));
  }

  private static SyncRow sync(ResultSet rs) throws SQLException {
    return new SyncRow(
        rs.getLong("entity_id"),
        rs.getString("host_name"),
        rs.getObject("token_id", UUID.class),
        rs.getObject("offered_profile_id", UUID.class),
        integer(rs, "offered_version"),
        rs.getObject("applied_profile_id", UUID.class),
        rs.getInt("applied_version"),
        rs.getString("state"),
        rs.getString("reason"),
        rs.getObject("rejected_profile_id", UUID.class),
        integer(rs, "rejected_version"),
        instant(rs, "last_check"),
        instant(rs, "last_status"),
        rs.getString("agent_version"),
        rs.getString("sync_version"),
        rs.getString("policy"),
        rs.getString("os"),
        rs.getString("mode"),
        integer(rs, "reported_version"),
        rs.getString("reported_mode"),
        instant(rs, "reported_at"));
  }

  private static @Nullable Integer integer(ResultSet rs, String column) throws SQLException {
    int v = rs.getInt(column);
    return rs.wasNull() ? null : v;
  }

  private static @Nullable Instant instant(ResultSet rs, String column) throws SQLException {
    Timestamp t = rs.getTimestamp(column);
    return t == null ? null : t.toInstant();
  }
}
