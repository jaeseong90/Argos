/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.alert.audience;

import io.argos.server.auth.Sensitive;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The people side of alert notifications (PostgreSQL V023, V024; ADR-0010 C-284 (5) to (7)): the
 * teams with their members, services and notification settings ({@code team_notification_settings},
 * {@code team_notification_channels}), the personal subscriptions ({@code
 * user_alert_subscriptions}) and the contact of a user at the send ({@code users.email}, read only
 * here and only handed to the SMTP client).
 */
@Repository
public class AudienceRepository {

  /** Seconds a statement may take. */
  static final int QUERY_TIMEOUT_SECONDS = 10;

  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;

  public AudienceRepository(DataSource dataSource) {
    JdbcTemplate t = new JdbcTemplate(dataSource);
    t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
    this.jdbc = t;
    TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    tx.setTimeout(QUERY_TIMEOUT_SECONDS);
    this.transactions = tx;
  }

  // --- routing snapshot -----------------------------------------------------------------------

  /**
   * One team as alert routing reads it: its notification settings (the defaults without a row),
   * channels, members (enabled users that are not deleted) and services.
   *
   * @param id the team
   * @param name its name
   * @param memberEmail whether members get an e-mail
   * @param minSeverity {@code warn} or {@code critical}
   * @param includeResolved whether RESOLVED notices are sent
   * @param channels its channels in position order
   * @param members its members
   * @param appIds its applications
   * @param appGroups its application groups
   */
  public record TeamRow(
      UUID id,
      String name,
      boolean memberEmail,
      String minSeverity,
      boolean includeResolved,
      List<UUID> channels,
      List<UUID> members,
      Set<Integer> appIds,
      Set<String> appGroups) {}

  /** Every team with its settings, channels, active members and services. */
  public List<TeamRow> teams() {
    Map<UUID, String[]> base = new LinkedHashMap<>();
    Map<UUID, Boolean> memberEmail = new HashMap<>();
    Map<UUID, Boolean> resolved = new HashMap<>();
    jdbc.query(
        "SELECT t.id, t.name, COALESCE(s.member_email, FALSE), COALESCE(s.min_severity, 'warn'),"
            + " COALESCE(s.include_resolved, TRUE) FROM argos.teams t LEFT JOIN"
            + " argos.team_notification_settings s ON s.team_id = t.id ORDER BY lower(t.name), t.id",
        rs -> {
          UUID id = rs.getObject(1, UUID.class);
          base.put(id, new String[] {rs.getString(2), rs.getString(4)});
          memberEmail.put(id, rs.getBoolean(3));
          resolved.put(id, rs.getBoolean(5));
        });
    Map<UUID, List<UUID>> channels = new HashMap<>();
    jdbc.query(
        "SELECT team_id, channel_id FROM argos.team_notification_channels"
            + " ORDER BY team_id, position, channel_id",
        rs -> {
          channels
              .computeIfAbsent(rs.getObject(1, UUID.class), k -> new ArrayList<>())
              .add(rs.getObject(2, UUID.class));
        });
    Map<UUID, List<UUID>> members = new HashMap<>();
    jdbc.query(
        "SELECT m.team_id, m.user_id FROM argos.team_members m JOIN argos.users u ON u.id ="
            + " m.user_id WHERE u.enabled AND u.deleted_at IS NULL ORDER BY m.team_id, m.added_at,"
            + " m.user_id",
        rs -> {
          members
              .computeIfAbsent(rs.getObject(1, UUID.class), k -> new ArrayList<>())
              .add(rs.getObject(2, UUID.class));
        });
    Map<UUID, Set<Integer>> appIds = new HashMap<>();
    Map<UUID, Set<String>> groups = new HashMap<>();
    jdbc.query(
        "SELECT team_id, kind, app_id, app_group FROM argos.team_apps",
        rs -> {
          UUID team = rs.getObject(1, UUID.class);
          if ("app".equals(rs.getString(2))) {
            appIds.computeIfAbsent(team, k -> new HashSet<>()).add(rs.getInt(3));
          } else {
            groups.computeIfAbsent(team, k -> new HashSet<>()).add(rs.getString(4));
          }
        });
    List<TeamRow> out = new ArrayList<>(base.size());
    base.forEach(
        (id, v) ->
            out.add(
                new TeamRow(
                    id,
                    v[0],
                    memberEmail.get(id),
                    v[1],
                    resolved.get(id),
                    channels.getOrDefault(id, List.of()),
                    members.getOrDefault(id, List.of()),
                    appIds.getOrDefault(id, Set.of()),
                    groups.getOrDefault(id, Set.of()))));
    return out;
  }

  // --- team notification settings -------------------------------------------------------------

  /**
   * A team's notification settings as stored (the defaults when the team has no row).
   *
   * @param teamId the team
   * @param teamName its name
   * @param memberEmail whether members get an e-mail
   * @param minSeverity {@code warn} or {@code critical}
   * @param includeResolved whether RESOLVED notices are sent
   * @param channels the channel ids in position order
   * @param updatedAt the last change, or null (never changed)
   * @param updatedByName the user of the last change, or null
   */
  public record TeamSettingsRow(
      UUID teamId,
      String teamName,
      boolean memberEmail,
      String minSeverity,
      boolean includeResolved,
      List<UUID> channels,
      Instant updatedAt,
      String updatedByName) {}

  /** The settings of a team, or empty when the team does not exist. */
  public Optional<TeamSettingsRow> teamSettings(UUID teamId) {
    List<TeamSettingsRow> rows =
        jdbc.query(
            "SELECT t.id, t.name, COALESCE(s.member_email, FALSE), COALESCE(s.min_severity,"
                + " 'warn'), COALESCE(s.include_resolved, TRUE), s.updated_at, u.username"
                + " FROM argos.teams t LEFT JOIN argos.team_notification_settings s ON"
                + " s.team_id = t.id LEFT JOIN argos.users u ON u.id = s.updated_by WHERE t.id = ?",
            (rs, i) ->
                new TeamSettingsRow(
                    rs.getObject(1, UUID.class),
                    rs.getString(2),
                    rs.getBoolean(3),
                    rs.getString(4),
                    rs.getBoolean(5),
                    List.of(),
                    instant(rs.getTimestamp(6)),
                    rs.getString(7)),
            teamId);
    if (rows.isEmpty()) {
      return Optional.empty();
    }
    TeamSettingsRow r = rows.get(0);
    List<UUID> channels =
        jdbc.query(
            "SELECT channel_id FROM argos.team_notification_channels WHERE team_id = ?"
                + " ORDER BY position, channel_id",
            (rs, i) -> rs.getObject(1, UUID.class),
            teamId);
    return Optional.of(
        new TeamSettingsRow(
            r.teamId(),
            r.teamName(),
            r.memberEmail(),
            r.minSeverity(),
            r.includeResolved(),
            channels,
            r.updatedAt(),
            r.updatedByName()));
  }

  /**
   * Replaces a team's settings and channels in one transaction.
   *
   * @return false when the team does not exist (nothing written)
   */
  public boolean saveTeamSettings(
      UUID teamId,
      boolean memberEmail,
      String minSeverity,
      boolean includeResolved,
      List<UUID> channels,
      UUID actor,
      Instant now) {
    Boolean done =
        transactions.execute(
            status -> {
              Integer exists =
                  jdbc.query(
                      "SELECT 1 FROM argos.teams WHERE id = ? FOR UPDATE",
                      rs -> rs.next() ? 1 : null,
                      teamId);
              if (exists == null) {
                return false;
              }
              jdbc.update(
                  "INSERT INTO argos.team_notification_settings (team_id, member_email,"
                      + " min_severity, include_resolved, updated_by, updated_at) VALUES (?, ?, ?,"
                      + " ?, ?, ?) ON CONFLICT (team_id) DO UPDATE SET member_email ="
                      + " EXCLUDED.member_email, min_severity = EXCLUDED.min_severity,"
                      + " include_resolved = EXCLUDED.include_resolved, updated_by ="
                      + " EXCLUDED.updated_by, updated_at = EXCLUDED.updated_at",
                  teamId,
                  memberEmail,
                  minSeverity,
                  includeResolved,
                  actor,
                  Timestamp.from(now));
              jdbc.update("DELETE FROM argos.team_notification_channels WHERE team_id = ?", teamId);
              List<Object[]> args = new ArrayList<>();
              for (int i = 0; i < channels.size(); i++) {
                args.add(new Object[] {teamId, channels.get(i), i});
              }
              if (!args.isEmpty()) {
                jdbc.batchUpdate(
                    "INSERT INTO argos.team_notification_channels (team_id, channel_id, position)"
                        + " VALUES (?, ?, ?)",
                    args);
              }
              return true;
            });
    return Boolean.TRUE.equals(done);
  }

  // --- team escalation steps (ADR-0010 C-285 (3)) ---------------------------------------------

  /** The stored escalation steps (JSON array text) of every team that has a settings row. */
  public Map<UUID, String> teamEscalations() {
    Map<UUID, String> out = new HashMap<>();
    jdbc.query(
        "SELECT team_id, escalation::text FROM argos.team_notification_settings",
        rs -> {
          out.put(rs.getObject(1, UUID.class), rs.getString(2));
        });
    return out;
  }

  /** The stored escalation steps of a team ({@code []} without a settings row). */
  public String teamEscalation(UUID teamId) {
    List<String> rows =
        jdbc.query(
            "SELECT escalation::text FROM argos.team_notification_settings WHERE team_id = ?",
            (rs, i) -> rs.getString(1),
            teamId);
    return rows.isEmpty() ? "[]" : rows.get(0);
  }

  /**
   * Replaces a team's escalation steps (creating the settings row with the defaults when there is
   * none).
   *
   * @return false when the team does not exist
   */
  public boolean saveTeamEscalation(UUID teamId, String json, UUID actor, Instant now) {
    Boolean done =
        transactions.execute(
            status -> {
              Integer exists =
                  jdbc.query(
                      "SELECT 1 FROM argos.teams WHERE id = ? FOR UPDATE",
                      rs -> rs.next() ? 1 : null,
                      teamId);
              if (exists == null) {
                return false;
              }
              jdbc.update(
                  "INSERT INTO argos.team_notification_settings (team_id, escalation, updated_by,"
                      + " updated_at) VALUES (?, CAST(? AS jsonb), ?, ?) ON CONFLICT (team_id) DO"
                      + " UPDATE SET escalation = EXCLUDED.escalation, updated_by ="
                      + " EXCLUDED.updated_by, updated_at = EXCLUDED.updated_at",
                  teamId,
                  json,
                  actor,
                  Timestamp.from(now));
              return true;
            });
    return Boolean.TRUE.equals(done);
  }

  // --- personal subscriptions -----------------------------------------------------------------

  /**
   * One personal subscription.
   *
   * @param id the subscription
   * @param userId its user
   * @param kind {@code app}, {@code group} or {@code my_teams}
   * @param appId the application of {@code app}, else null
   * @param appGroup the group of {@code group}, else null
   * @param minSeverity {@code warn} or {@code critical}
   * @param includeResolved whether RESOLVED notices are sent
   */
  public record SubscriptionRow(
      UUID id,
      UUID userId,
      String kind,
      Integer appId,
      String appGroup,
      String minSeverity,
      boolean includeResolved) {}

  /** The subscriptions of a user, in order. */
  public List<SubscriptionRow> subscriptions(UUID userId) {
    return jdbc.query(
        "SELECT id, user_id, kind, app_id, app_group, min_severity, include_resolved FROM"
            + " argos.user_alert_subscriptions WHERE user_id = ? ORDER BY position, created_at, id",
        (rs, i) -> subscription(rs),
        userId);
  }

  /**
   * Every subscription of an enabled user that is not deleted, in user and position order (the
   * routing snapshot).
   */
  public List<SubscriptionRow> activeSubscriptions() {
    return jdbc.query(
        "SELECT s.id, s.user_id, s.kind, s.app_id, s.app_group, s.min_severity,"
            + " s.include_resolved FROM argos.user_alert_subscriptions s JOIN argos.users u ON"
            + " u.id = s.user_id WHERE u.enabled AND u.deleted_at IS NULL ORDER BY s.user_id,"
            + " s.position, s.created_at, s.id",
        (rs, i) -> subscription(rs));
  }

  /** Replaces the subscriptions of a user in one transaction (ids are given by the caller). */
  public void replaceSubscriptions(UUID userId, List<SubscriptionRow> rows, Instant now) {
    transactions.executeWithoutResult(
        status -> {
          jdbc.update("DELETE FROM argos.user_alert_subscriptions WHERE user_id = ?", userId);
          List<Object[]> args = new ArrayList<>();
          for (int i = 0; i < rows.size(); i++) {
            SubscriptionRow r = rows.get(i);
            args.add(
                new Object[] {
                  r.id(),
                  userId,
                  r.kind(),
                  r.appId(),
                  r.appGroup(),
                  r.minSeverity(),
                  r.includeResolved(),
                  i,
                  Timestamp.from(now)
                });
          }
          if (!args.isEmpty()) {
            jdbc.batchUpdate(
                "INSERT INTO argos.user_alert_subscriptions (id, user_id, kind, app_id, app_group,"
                    + " min_severity, include_resolved, position, created_at) VALUES (?, ?, ?, ?,"
                    + " ?, ?, ?, ?, ?)",
                args);
          }
        });
  }

  /** Deletes the subscriptions of a user (the user is deleted); the number deleted. */
  public int deleteSubscriptions(UUID userId) {
    return jdbc.update("DELETE FROM argos.user_alert_subscriptions WHERE user_id = ?", userId);
  }

  // --- recipients at the send -----------------------------------------------------------------

  /**
   * A user as the delivery side reads it at the send. {@link #toString()} leaves the address out.
   *
   * @param id the user
   * @param email its address, or null (personal data: only handed to the SMTP client)
   * @param active enabled and not deleted
   * @param seesAll an administrator or an {@code all} scope (a server self alert reaches only
   *     those, ADR-0010 C-276 (2))
   */
  public record Contact(UUID id, @Sensitive String email, boolean active, boolean seesAll) {

    /** Whether the user has an address. */
    public boolean hasEmail() {
      return email != null && !email.isBlank();
    }

    @Override
    public String toString() {
      return "Contact[id=" + id + ", email=" + (hasEmail() ? "****" : "none") + "]";
    }
  }

  /** The contacts of the given users that exist, by id. */
  public Map<UUID, Contact> contacts(Collection<UUID> userIds) {
    Map<UUID, Contact> out = new LinkedHashMap<>();
    if (userIds.isEmpty()) {
      return out;
    }
    jdbc.query(
        "SELECT id, email, enabled AND deleted_at IS NULL, role = 'ADMIN' OR app_scope = 'all'"
            + " FROM argos.users WHERE id = ANY(CAST(? AS uuid[]))",
        rs -> {
          UUID id = rs.getObject(1, UUID.class);
          out.put(id, new Contact(id, rs.getString(2), rs.getBoolean(3), rs.getBoolean(4)));
        },
        (Object) userIds.stream().map(UUID::toString).toArray(String[]::new));
    return out;
  }

  /** The (team, user) pairs among the given teams and users that are memberships now. */
  public Set<Membership> memberships(Collection<UUID> teamIds, Collection<UUID> userIds) {
    Set<Membership> out = new LinkedHashSet<>();
    if (teamIds.isEmpty() || userIds.isEmpty()) {
      return out;
    }
    jdbc.query(
        "SELECT team_id, user_id FROM argos.team_members WHERE team_id = ANY(CAST(? AS uuid[]))"
            + " AND user_id = ANY(CAST(? AS uuid[]))",
        rs -> {
          out.add(new Membership(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)));
        },
        (Object) teamIds.stream().map(UUID::toString).toArray(String[]::new),
        (Object) userIds.stream().map(UUID::toString).toArray(String[]::new));
    return out;
  }

  /** A user in a team. */
  public record Membership(UUID teamId, UUID userId) {}

  /**
   * A user a notification policy can name.
   *
   * @param id the user
   * @param name its user name
   * @param hasEmail whether it has an address (the address itself is never read here)
   */
  public record UserRef(UUID id, String name, boolean hasEmail) {}

  /** The enabled users that are not deleted, by name, at most {@code limit}. */
  public List<UserRef> activeUsers(int limit) {
    return jdbc.query(
        "SELECT id, username, email IS NOT NULL AND email <> '' FROM argos.users WHERE enabled"
            + " AND deleted_at IS NULL ORDER BY lower(username), id LIMIT ?",
        (rs, i) -> new UserRef(rs.getObject(1, UUID.class), rs.getString(2), rs.getBoolean(3)),
        Math.max(1, limit));
  }

  /** The names of the given users that exist (deleted users keep their anonymised name). */
  public Map<UUID, String> userNames(Collection<UUID> userIds) {
    Map<UUID, String> out = new HashMap<>();
    if (userIds.isEmpty()) {
      return out;
    }
    jdbc.query(
        "SELECT id, username FROM argos.users WHERE id = ANY(CAST(? AS uuid[]))",
        rs -> {
          out.put(rs.getObject(1, UUID.class), rs.getString(2));
        },
        (Object) userIds.stream().map(UUID::toString).toArray(String[]::new));
    return out;
  }

  /** The names of the given teams that exist. */
  public Map<UUID, String> teamNames(Collection<UUID> teamIds) {
    Map<UUID, String> out = new HashMap<>();
    if (teamIds.isEmpty()) {
      return out;
    }
    jdbc.query(
        "SELECT id, name FROM argos.teams WHERE id = ANY(CAST(? AS uuid[]))",
        rs -> {
          out.put(rs.getObject(1, UUID.class), rs.getString(2));
        },
        (Object) teamIds.stream().map(UUID::toString).toArray(String[]::new));
    return out;
  }

  /**
   * The member counts of a team.
   *
   * @param members enabled members that are not deleted
   * @param withEmail those of them with an e-mail address
   */
  public record MemberCounts(int members, int withEmail) {}

  /** The member counts of a team (the team screen's hint for member e-mail). */
  public MemberCounts memberCounts(UUID teamId) {
    return jdbc.query(
        "SELECT count(*), count(*) FILTER (WHERE u.email IS NOT NULL AND u.email <> '') FROM"
            + " argos.team_members m JOIN argos.users u ON u.id = m.user_id WHERE m.team_id = ?"
            + " AND u.enabled AND u.deleted_at IS NULL",
        rs -> rs.next() ? new MemberCounts(rs.getInt(1), rs.getInt(2)) : new MemberCounts(0, 0),
        teamId);
  }

  /** The applications of a group that are not deleted, by id. */
  public List<Integer> appsOfGroup(String group) {
    return jdbc.query(
        "SELECT id FROM argos.apps WHERE app_group = ? AND deleted_at IS NULL ORDER BY id",
        (rs, i) -> rs.getInt(1),
        group);
  }

  /** Whether the application exists and is not deleted. */
  public boolean appExists(int appId) {
    Boolean found =
        jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM argos.apps WHERE id = ? AND deleted_at IS NULL)",
            Boolean.class,
            appId);
    return Boolean.TRUE.equals(found);
  }

  /** The ids of the teams of a user, by team name. */
  public List<UUID> teamsOf(UUID userId) {
    return jdbc.query(
        "SELECT t.id FROM argos.team_members m JOIN argos.teams t ON t.id = m.team_id WHERE"
            + " m.user_id = ? ORDER BY lower(t.name), t.id",
        (rs, i) -> rs.getObject(1, UUID.class),
        userId);
  }

  private static SubscriptionRow subscription(java.sql.ResultSet rs) throws java.sql.SQLException {
    int appId = rs.getInt(4);
    boolean noApp = rs.wasNull();
    return new SubscriptionRow(
        rs.getObject(1, UUID.class),
        rs.getObject(2, UUID.class),
        rs.getString(3),
        noApp ? null : appId,
        rs.getString(5),
        rs.getString(6),
        rs.getBoolean(7));
  }

  private static Instant instant(Timestamp t) {
    return t == null ? null : t.toInstant();
  }
}
