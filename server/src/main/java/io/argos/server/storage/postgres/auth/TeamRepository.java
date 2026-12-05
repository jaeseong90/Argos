/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.auth;

import io.argos.server.auth.AppAccess;
import io.argos.server.auth.Role;
import java.sql.Array;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/**
 * {@code teams}, {@code team_members} and {@code team_apps} (V023, ADR-0010 C-284 (1) to (3)).
 * Methods that change rows run inside {@link AuthTransactions#inTransaction} with the callers'
 * locks ({@link #findForUpdate}); readers run on their own.
 */
@Repository
public class TeamRepository {

  /**
   * A team with its counts.
   *
   * @param id {@code teams.id}
   * @param name 1 to 64 characters, unique ignoring case
   * @param description at most 256 characters, or null
   * @param createdBy the administrator who created it, or null
   * @param createdAt creation time
   * @param updatedAt last change of the team, its members or its services
   * @param memberCount members that are not deleted users
   * @param serviceCount rows of {@code team_apps}
   */
  public record TeamRow(
      UUID id,
      String name,
      @Nullable String description,
      @Nullable UUID createdBy,
      Instant createdAt,
      Instant updatedAt,
      int memberCount,
      int serviceCount) {

    public TeamRow {
      Objects.requireNonNull(id, "id");
      Objects.requireNonNull(name, "name");
    }
  }

  /**
   * A member of a team as the administration screen lists it.
   *
   * @param userId {@code users.id}
   * @param username the user name
   * @param role the user's role
   * @param enabled whether the account is enabled
   * @param appScope {@code all} or {@code listed}
   */
  public record MemberRow(
      UUID userId, String username, Role role, boolean enabled, String appScope) {}

  /**
   * The services of one or several teams: application ids and application group names.
   *
   * @param appIds application ids, sorted
   * @param groups application group names, sorted
   */
  public record Services(Set<Integer> appIds, Set<String> groups) {

    /** No service. */
    public static final Services NONE = new Services(Set.of(), Set.of());

    public Services {
      appIds =
          Collections.unmodifiableSortedSet(
              appIds == null ? new TreeSet<>() : new TreeSet<>(appIds));
      groups =
          Collections.unmodifiableSortedSet(
              groups == null ? new TreeSet<>() : new TreeSet<>(groups));
    }

    /** The number of rows. */
    public int size() {
      return appIds.size() + groups.size();
    }

    /** The application ids, sorted. */
    public List<Integer> sortedAppIds() {
      return List.copyOf(new TreeSet<>(appIds));
    }

    /** The group names, sorted. */
    public List<String> sortedGroups() {
      return List.copyOf(new TreeSet<>(groups));
    }

    /** As a {@code listed} scope (resolved by {@code AppAccessPolicy.visibility}). */
    public AppAccess asAccess() {
      return AppAccess.listed(appIds, groups);
    }
  }

  private static final String TEAM_COLUMNS =
      "t.id, t.name, t.description, t.created_by, t.created_at, t.updated_at,"
          + " (SELECT count(*) FROM argos.team_members m JOIN argos.users u ON u.id = m.user_id"
          + " WHERE m.team_id = t.id AND u.deleted_at IS NULL) AS member_count,"
          + " (SELECT count(*) FROM argos.team_apps a WHERE a.team_id = t.id) AS service_count";

  private static final RowMapper<TeamRow> TEAM_MAPPER = TeamRepository::mapTeam;

  private final JdbcTemplate jdbc;

  public TeamRepository(DataSource dataSource) {
    JdbcTemplate t = new JdbcTemplate(dataSource);
    t.setQueryTimeout(UserRepository.QUERY_TIMEOUT_SECONDS);
    this.jdbc = t;
  }

  /** The teams by name (ignoring case), at most {@code limit}. */
  public List<TeamRow> list(int limit) {
    return jdbc.query(
        "SELECT " + TEAM_COLUMNS + " FROM argos.teams t ORDER BY lower(t.name), t.id LIMIT ?",
        TEAM_MAPPER,
        limit);
  }

  /** The number of teams. */
  public int count() {
    Integer n = jdbc.queryForObject("SELECT count(*) FROM argos.teams", Integer.class);
    return n == null ? 0 : n;
  }

  /** The team with this id. */
  public Optional<TeamRow> find(UUID id) {
    return jdbc
        .query("SELECT " + TEAM_COLUMNS + " FROM argos.teams t WHERE t.id = ?", TEAM_MAPPER, id)
        .stream()
        .findFirst();
  }

  /** The team with this id, row-locked until the end of the transaction. */
  public Optional<TeamRow> findForUpdate(UUID id) {
    return jdbc
        .query(
            "SELECT " + TEAM_COLUMNS + " FROM argos.teams t WHERE t.id = ? FOR UPDATE OF t",
            TEAM_MAPPER,
            id)
        .stream()
        .findFirst();
  }

  /** The teams among {@code ids} that exist. */
  public Set<UUID> existing(Collection<UUID> ids) {
    Set<UUID> out = new LinkedHashSet<>();
    if (ids.isEmpty()) {
      return out;
    }
    jdbc.query(
        "SELECT id FROM argos.teams WHERE id = ANY (?)",
        (PreparedStatement ps) -> ps.setArray(1, uuids(ps, ids)),
        rs -> {
          out.add(rs.getObject(1, UUID.class));
        });
    return out;
  }

  /** Whether another team has this name, ignoring case. */
  public boolean nameTaken(String name, @Nullable UUID except) {
    Integer n =
        jdbc.queryForObject(
            "SELECT count(*) FROM argos.teams WHERE lower(name) = lower(?)"
                + " AND (CAST(? AS uuid) IS NULL OR id <> CAST(? AS uuid))",
            Integer.class,
            name,
            except,
            except);
    return n != null && n > 0;
  }

  /** Takes a transaction-scoped advisory lock that serialises team creation (the 200 limit). */
  public void lockCreation() {
    jdbc.execute("SELECT pg_advisory_xact_lock(hashtext('argos.teams.create'))");
  }

  /** Inserts a team. */
  public void insert(UUID id, String name, @Nullable String description, UUID createdBy) {
    jdbc.update(
        "INSERT INTO argos.teams (id, name, description, created_by) VALUES (?, ?, ?, ?)",
        id,
        name,
        description,
        createdBy);
  }

  /** The new name and description. */
  public void update(UUID id, String name, @Nullable String description) {
    jdbc.update(
        "UPDATE argos.teams SET name = ?, description = ?, updated_at = now() WHERE id = ?",
        name,
        description,
        id);
  }

  /** Marks a change of the team's members or services. */
  public void touch(UUID id) {
    jdbc.update("UPDATE argos.teams SET updated_at = now() WHERE id = ?", id);
  }

  /** Deletes a team; its memberships, services and dashboard shares go with it. */
  public boolean delete(UUID id) {
    return jdbc.update("DELETE FROM argos.teams WHERE id = ?", id) > 0;
  }

  /** The member ids of a team (users that are not deleted), sorted. */
  public List<UUID> memberIds(UUID teamId) {
    return jdbc.query(
        "SELECT m.user_id FROM argos.team_members m JOIN argos.users u ON u.id = m.user_id"
            + " WHERE m.team_id = ? AND u.deleted_at IS NULL ORDER BY m.user_id",
        (rs, row) -> rs.getObject(1, UUID.class),
        teamId);
  }

  /** The members of a team by name. */
  public List<MemberRow> members(UUID teamId) {
    return jdbc.query(
        "SELECT u.id, u.username, u.role, u.enabled, u.app_scope FROM argos.team_members m"
            + " JOIN argos.users u ON u.id = m.user_id"
            + " WHERE m.team_id = ? AND u.deleted_at IS NULL ORDER BY u.username",
        (rs, row) ->
            new MemberRow(
                rs.getObject(1, UUID.class),
                rs.getString(2),
                Role.ofUserRole(rs.getString(3)),
                rs.getBoolean(4),
                rs.getString(5)),
        teamId);
  }

  /** Replaces the members of a team. */
  public void replaceMembers(UUID teamId, Set<UUID> userIds, UUID addedBy) {
    jdbc.update(
        "DELETE FROM argos.team_members WHERE team_id = ? AND NOT (user_id = ANY (?))",
        (PreparedStatement ps) -> {
          ps.setObject(1, teamId);
          ps.setArray(2, uuids(ps, userIds));
        });
    for (UUID userId : userIds) {
      jdbc.update(
          "INSERT INTO argos.team_members (team_id, user_id, added_by) VALUES (?, ?, ?)"
              + " ON CONFLICT (team_id, user_id) DO NOTHING",
          teamId,
          userId,
          addedBy);
    }
  }

  /** The teams of a user, by name. */
  public List<UUID> teamIdsOf(UUID userId) {
    return jdbc.query(
        "SELECT t.id FROM argos.team_members m JOIN argos.teams t ON t.id = m.team_id"
            + " WHERE m.user_id = ? ORDER BY lower(t.name), t.id",
        (rs, row) -> rs.getObject(1, UUID.class),
        userId);
  }

  /** The teams of every user that belongs to one (team ids by name). */
  public Map<UUID, List<UUID>> teamIdsByUser() {
    Map<UUID, List<UUID>> out = new HashMap<>();
    jdbc.query(
        "SELECT m.user_id, t.id FROM argos.team_members m JOIN argos.teams t ON t.id = m.team_id"
            + " ORDER BY m.user_id, lower(t.name), t.id",
        rs -> {
          out.computeIfAbsent(rs.getObject(1, UUID.class), k -> new ArrayList<>())
              .add(rs.getObject(2, UUID.class));
        });
    return out;
  }

  /**
   * How many teams each of {@code userIds} belongs to, not counting {@code exceptTeam} (null counts
   * all).
   */
  public Map<UUID, Integer> teamCounts(Collection<UUID> userIds, @Nullable UUID exceptTeam) {
    Map<UUID, Integer> out = new HashMap<>();
    if (userIds.isEmpty()) {
      return out;
    }
    jdbc.query(
        "SELECT user_id, count(*) FROM argos.team_members WHERE user_id = ANY (?)"
            + " AND (CAST(? AS uuid) IS NULL OR team_id <> CAST(? AS uuid)) GROUP BY user_id",
        (PreparedStatement ps) -> {
          ps.setArray(1, uuids(ps, userIds));
          ps.setObject(2, exceptTeam);
          ps.setObject(3, exceptTeam);
        },
        rs -> {
          out.put(rs.getObject(1, UUID.class), rs.getInt(2));
        });
    return out;
  }

  /**
   * How many members each of {@code teamIds} has, not counting {@code exceptUser} (deleted users
   * are never members).
   */
  public Map<UUID, Integer> memberCounts(Collection<UUID> teamIds, @Nullable UUID exceptUser) {
    Map<UUID, Integer> out = new HashMap<>();
    if (teamIds.isEmpty()) {
      return out;
    }
    jdbc.query(
        "SELECT team_id, count(*) FROM argos.team_members WHERE team_id = ANY (?)"
            + " AND (CAST(? AS uuid) IS NULL OR user_id <> CAST(? AS uuid)) GROUP BY team_id",
        (PreparedStatement ps) -> {
          ps.setArray(1, uuids(ps, teamIds));
          ps.setObject(2, exceptUser);
          ps.setObject(3, exceptUser);
        },
        rs -> {
          out.put(rs.getObject(1, UUID.class), rs.getInt(2));
        });
    return out;
  }

  /** Replaces the teams of a user. */
  public void replaceUserTeams(UUID userId, Set<UUID> teamIds, UUID addedBy) {
    jdbc.update(
        "DELETE FROM argos.team_members WHERE user_id = ? AND NOT (team_id = ANY (?))",
        (PreparedStatement ps) -> {
          ps.setObject(1, userId);
          ps.setArray(2, uuids(ps, teamIds));
        });
    for (UUID teamId : teamIds) {
      jdbc.update(
          "INSERT INTO argos.team_members (team_id, user_id, added_by) VALUES (?, ?, ?)"
              + " ON CONFLICT (team_id, user_id) DO NOTHING",
          teamId,
          userId,
          addedBy);
    }
  }

  /** Locks the team rows of {@code teamIds} until the end of the transaction. */
  public void lockTeams(Collection<UUID> teamIds) {
    if (teamIds.isEmpty()) {
      return;
    }
    jdbc.query(
        "SELECT id FROM argos.teams WHERE id = ANY (?) ORDER BY id FOR UPDATE",
        (PreparedStatement ps) -> ps.setArray(1, uuids(ps, teamIds)),
        rs -> {});
  }

  /** Locks the user rows of {@code userIds} until the end of the transaction (team limits). */
  public void lockUsers(Collection<UUID> userIds) {
    if (userIds.isEmpty()) {
      return;
    }
    jdbc.query(
        "SELECT id FROM argos.users WHERE id = ANY (?) ORDER BY id FOR UPDATE",
        (PreparedStatement ps) -> ps.setArray(1, uuids(ps, userIds)),
        rs -> {});
  }

  /** The services of one team. */
  public Services services(UUID teamId) {
    return servicesOf(List.of(teamId));
  }

  /** The union of the services of {@code teamIds}. */
  public Services servicesOf(Collection<UUID> teamIds) {
    if (teamIds.isEmpty()) {
      return Services.NONE;
    }
    Set<Integer> ids = new TreeSet<>();
    Set<String> groups = new TreeSet<>();
    jdbc.query(
        "SELECT kind, app_id, app_group FROM argos.team_apps WHERE team_id = ANY (?)",
        (PreparedStatement ps) -> ps.setArray(1, uuids(ps, teamIds)),
        rs -> {
          if ("app".equals(rs.getString(1))) {
            ids.add(rs.getInt(2));
          } else {
            String g = rs.getString(3);
            if (g != null) {
              groups.add(g);
            }
          }
        });
    return new Services(ids, groups);
  }

  /** The services of every team, by team. */
  public Map<UUID, Services> servicesByTeam() {
    Map<UUID, Set<Integer>> ids = new LinkedHashMap<>();
    Map<UUID, Set<String>> groups = new LinkedHashMap<>();
    jdbc.query(
        "SELECT team_id, kind, app_id, app_group FROM argos.team_apps",
        rs -> {
          UUID team = rs.getObject(1, UUID.class);
          if ("app".equals(rs.getString(2))) {
            ids.computeIfAbsent(team, k -> new TreeSet<>()).add(rs.getInt(3));
          } else if (rs.getString(4) != null) {
            groups.computeIfAbsent(team, k -> new TreeSet<>()).add(rs.getString(4));
          }
        });
    Map<UUID, Services> out = new HashMap<>();
    Set<UUID> teams = new LinkedHashSet<>(ids.keySet());
    teams.addAll(groups.keySet());
    for (UUID team : teams) {
      out.put(team, new Services(ids.get(team), groups.get(team)));
    }
    return out;
  }

  /** Replaces the services of a team. */
  public void replaceServices(UUID teamId, Services services, UUID addedBy) {
    jdbc.update("DELETE FROM argos.team_apps WHERE team_id = ?", teamId);
    for (Integer appId : services.appIds()) {
      jdbc.update(
          "INSERT INTO argos.team_apps (team_id, kind, app_id, added_by) VALUES (?, 'app', ?, ?)",
          teamId,
          appId,
          addedBy);
    }
    for (String group : services.groups()) {
      jdbc.update(
          "INSERT INTO argos.team_apps (team_id, kind, app_group, added_by)"
              + " VALUES (?, 'group', ?, ?)",
          teamId,
          group,
          addedBy);
    }
  }

  /**
   * The application scope each of {@code userIds} applies now (personal grants and team services,
   * as a session reads it, {@link UserRepository#EFFECTIVE_APP_ACCESS_COLUMNS}); {@link
   * AppAccess#ALL} for administrators and {@code all} users; deleted users are left out.
   */
  public Map<UUID, AppAccess> effectiveAccess(Collection<UUID> userIds) {
    Map<UUID, AppAccess> out = new HashMap<>();
    if (userIds.isEmpty()) {
      return out;
    }
    jdbc.query(
        "SELECT u.id, u.role,"
            + UserRepository.EFFECTIVE_APP_ACCESS_COLUMNS
            + " FROM argos.users u WHERE u.id = ANY (?) AND u.deleted_at IS NULL",
        (PreparedStatement ps) -> ps.setArray(1, uuids(ps, userIds)),
        rs -> {
          UUID id = rs.getObject(1, UUID.class);
          boolean admin = "ADMIN".equalsIgnoreCase(rs.getString(2));
          out.put(id, admin ? AppAccess.ALL : UserRepository.appAccess(rs));
        });
    return out;
  }

  private static Array uuids(PreparedStatement ps, Collection<UUID> ids) throws SQLException {
    return ps.getConnection().createArrayOf("uuid", ids.toArray());
  }

  private static TeamRow mapTeam(ResultSet rs, int row) throws SQLException {
    return new TeamRow(
        rs.getObject("id", UUID.class),
        rs.getString("name"),
        rs.getString("description"),
        rs.getObject("created_by", UUID.class),
        UserRepository.instant(rs, "created_at"),
        UserRepository.instant(rs, "updated_at"),
        rs.getInt("member_count"),
        rs.getInt("service_count"));
  }
}
