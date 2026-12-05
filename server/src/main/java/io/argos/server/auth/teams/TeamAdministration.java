/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.auth.teams;

import io.argos.server.alert.routing.NotificationReferences;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.audit.AuditResult;
import io.argos.server.audit.AuditService;
import io.argos.server.audit.Target;
import io.argos.server.auth.AppAccess;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.session.RevocationReason;
import io.argos.server.auth.session.SessionInvalidation;
import io.argos.server.storage.postgres.auth.AppGrantRepository;
import io.argos.server.storage.postgres.auth.AuthTransactions;
import io.argos.server.storage.postgres.auth.RevokedRows;
import io.argos.server.storage.postgres.auth.SessionRepository;
import io.argos.server.storage.postgres.auth.TeamRepository;
import io.argos.server.storage.postgres.auth.TeamRepository.MemberRow;
import io.argos.server.storage.postgres.auth.TeamRepository.Services;
import io.argos.server.storage.postgres.auth.TeamRepository.TeamRow;
import io.argos.server.storage.postgres.auth.UserRepository;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/**
 * Team administration (ADR-0010 C-284 (1), (2), (7); 14 §4.14, 16 §7.3, §7.11, §11.1),
 * administrators only.
 *
 * <ul>
 *   <li>A team is a flat named group of users (at most {@value #MAX_TEAMS} teams, names 1 to
 *       {@value #MAX_NAME} characters unique ignoring case, a description of at most {@value
 *       #MAX_DESCRIPTION}). A user may belong to {@value #MAX_TEAMS_PER_USER} teams, a team holds
 *       {@value #MAX_MEMBERS} members and {@value #MAX_SERVICES} services (applications or
 *       application groups, as the grants of a {@code listed} user). A team has no role.
 *   <li>A {@code listed} user sees its personal grants plus the services of its teams. A change of
 *       members or services, or a deleted team, revokes every session of each member whose
 *       resulting application scope differs (reason {@code role_changed}, as a scope change of
 *       C-276 (3): the WebSockets get {@code reauth}); members whose scope stays the same ({@code
 *       all} users, administrators, a service they already had) keep their sessions.
 *   <li>Every change writes its audit event with before and after: {@code TEAM_CREATED}, {@code
 *       TEAM_UPDATED}, {@code TEAM_DELETED}, {@code TEAM_MEMBERS_CHANGED}, {@code
 *       TEAM_APPS_CHANGED} (target team).
 * </ul>
 */
@Service
public class TeamAdministration {

  private volatile NotificationReferences notificationReferences;

  /** Teams at most. */
  public static final int MAX_TEAMS = 200;

  /** Members of one team at most. */
  public static final int MAX_MEMBERS = 500;

  /** Teams one user belongs to at most. */
  public static final int MAX_TEAMS_PER_USER = 20;

  /** Services (applications and groups) of one team at most. */
  public static final int MAX_SERVICES = 200;

  /** Characters of a team name at most. */
  public static final int MAX_NAME = 64;

  /** Characters of a team description at most. */
  public static final int MAX_DESCRIPTION = 256;

  /** Characters of an application group name at most ({@code apps.app_group}). */
  public static final int MAX_GROUP_CHARS = 64;

  /**
   * A team with its members and services.
   *
   * @param team the team and its counts
   * @param members the members by name
   * @param services the services
   */
  public record Detail(TeamRow team, List<MemberRow> members, Services services) {}

  /**
   * One team whose members changed because a user's teams were replaced.
   *
   * @param teamId the team
   * @param name its name
   * @param before the member ids before
   * @param after the member ids after
   */
  public record MembershipChange(UUID teamId, String name, List<UUID> before, List<UUID> after) {}

  private final TeamRepository teams;
  private final UserRepository users;
  private final AppGrantRepository appGrants;
  private final SessionRepository sessions;
  private final AuthTransactions transactions;
  private final SessionInvalidation invalidation;
  private final AuditService audit;
  private final Clock clock;

  public TeamAdministration(
      TeamRepository teams,
      UserRepository users,
      AppGrantRepository appGrants,
      SessionRepository sessions,
      AuthTransactions transactions,
      SessionInvalidation invalidation,
      AuditService audit,
      Clock clock) {
    this.teams = teams;
    this.users = users;
    this.appGrants = appGrants;
    this.sessions = sessions;
    this.transactions = transactions;
    this.invalidation = invalidation;
    this.audit = audit;
    this.clock = clock;
  }

  /** Every team by name. */
  public List<TeamRow> list() {
    return teams.list(MAX_TEAMS);
  }

  /**
   * One team with its members and services.
   *
   * @throws ApiException 404 {@code not_found}
   */
  public Detail detail(UUID id) {
    TeamRow team = teams.find(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
    return new Detail(team, teams.members(id), teams.services(id));
  }

  /**
   * Creates a team without members or services.
   *
   * @throws ApiException 400 {@code invalid_request} for a bad name or description, 400 {@code
   *     limit_exceeded} beyond {@value #MAX_TEAMS} teams, 409 {@code already_exists} for a taken
   *     name
   */
  public Detail create(
      String name, @Nullable String description, ArgosPrincipal admin, HttpServletRequest request) {
    String n = name(name);
    String d = description(description);
    UUID id = UUID.randomUUID();
    try {
      transactions.run(
          () -> {
            teams.lockCreation();
            if (teams.count() >= MAX_TEAMS) {
              throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "At most 200 teams")
                  .detail("teams", "too_many");
            }
            if (teams.nameTaken(n, null)) {
              throw nameTaken();
            }
            teams.insert(id, n, d, admin.userId());
          });
    } catch (DuplicateKeyException e) {
      throw nameTaken();
    }
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("name", n);
    after.put("description", d);
    audit.record(
        AuditEvent.TEAM_CREATED,
        Actor.user(admin, request),
        Target.team(id, n),
        AuditResult.success(),
        null,
        after);
    return detail(id);
  }

  /**
   * Changes the name or the description ({@code ""} clears it); null fields stay.
   *
   * @throws ApiException 400, 404 {@code not_found}, 409 {@code already_exists}
   */
  public Detail patch(
      UUID id,
      @Nullable String name,
      @Nullable String description,
      ArgosPrincipal admin,
      HttpServletRequest request) {
    if (name == null && description == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "The request changes nothing");
    }
    String n = name == null ? null : name(name);
    String d = description == null ? null : description(description);
    TeamRow[] old = new TeamRow[1];
    try {
      transactions.run(
          () -> {
            TeamRow row = locked(id);
            old[0] = row;
            String newName = n == null ? row.name() : n;
            String newDescription = description == null ? row.description() : d;
            if (n != null && !n.equalsIgnoreCase(row.name()) && teams.nameTaken(n, id)) {
              throw nameTaken();
            }
            teams.update(id, newName, newDescription);
          });
    } catch (DuplicateKeyException e) {
      throw nameTaken();
    }
    Detail now = detail(id);
    Map<String, Object> was = new LinkedHashMap<>();
    Map<String, Object> is = new LinkedHashMap<>();
    if (!old[0].name().equals(now.team().name())) {
      was.put("name", old[0].name());
      is.put("name", now.team().name());
    }
    if (!Objects.equals(old[0].description(), now.team().description())) {
      was.put("description", old[0].description());
      is.put("description", now.team().description());
    }
    if (!is.isEmpty()) {
      audit.record(
          AuditEvent.TEAM_UPDATED,
          Actor.user(admin, request),
          Target.team(id, now.team().name()),
          AuditResult.success(),
          was,
          is);
    }
    return now;
  }

  /**
   * Deletes a team with its memberships, services and dashboard shares; members whose scope shrinks
   * lose their sessions.
   *
   * @throws ApiException 404 {@code not_found}
   */
  public void delete(UUID id, ArgosPrincipal admin, HttpServletRequest request) {
    // A team named by a notification policy answers 409 in_use (ADR-0010 C-284 (7)).
    NotificationReferences refs = notificationReferences;
    if (refs != null) {
      refs.checkTeamDeletable(id);
    }
    Instant now = clock.instant();
    Map<String, Object> before = new LinkedHashMap<>();
    TeamRow[] deleted = new TeamRow[1];
    List<RevokedRows> revoked =
        transactions.inTransaction(
            () -> {
              TeamRow row = locked(id);
              List<UUID> members = teams.memberIds(id);
              Services services = teams.services(id);
              teams.lockUsers(members);
              Map<UUID, AppAccess> was = teams.effectiveAccess(members);
              teams.delete(id);
              Map<UUID, AppAccess> is = teams.effectiveAccess(members);
              deleted[0] = row;
              before.put("name", row.name());
              before.put("member_ids", ids(members));
              before.putAll(servicesDetail(services));
              return revokeChanged(was, is, now);
            });
    Actor actor = Actor.user(admin, request);
    invalidation.announce(revoked, RevocationReason.ROLE_CHANGED, actor);
    audit.record(
        AuditEvent.TEAM_DELETED,
        actor,
        Target.team(id, deleted[0].name()),
        AuditResult.success(),
        before,
        null);
    if (refs != null) {
      refs.audienceChanged();
    }
  }

  /**
   * The notification side of a team deletion (ADR-0010 C-284 (7)): the policy lookup of the 409 and
   * the routing reload. Set by Spring; absent in unit tests.
   */
  @Autowired(required = false)
  void notificationReferences(NotificationReferences references) {
    this.notificationReferences = references;
  }

  /**
   * Replaces the members of a team.
   *
   * @param userIds the complete new set of members
   * @throws ApiException 400 {@code invalid_request} ({@code user_ids: not_found}), 400 {@code
   *     limit_exceeded} ({@code user_ids: too_many} beyond {@value #MAX_MEMBERS}, {@code user_ids:
   *     too_many_teams} for a user already in {@value #MAX_TEAMS_PER_USER} other teams), 404
   */
  public Detail replaceMembers(
      UUID id, Collection<UUID> userIds, ArgosPrincipal admin, HttpServletRequest request) {
    Set<UUID> wanted = new TreeSet<>(userIds);
    if (wanted.size() > MAX_MEMBERS) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "A team has at most 500 members")
          .detail("user_ids", "too_many");
    }
    if (!users.existingUsers(wanted).containsAll(wanted)) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "A user does not exist")
          .detail("user_ids", "not_found");
    }
    Instant now = clock.instant();
    List<List<UUID>> change = new ArrayList<>();
    TeamRow[] team = new TeamRow[1];
    List<RevokedRows> revoked =
        transactions.inTransaction(
            () -> {
              TeamRow row = locked(id);
              team[0] = row;
              List<UUID> old = teams.memberIds(id);
              Set<UUID> affected = new TreeSet<>(old);
              affected.addAll(wanted);
              teams.lockUsers(affected);
              Set<UUID> added = new TreeSet<>(wanted);
              old.forEach(added::remove);
              Map<UUID, Integer> counts = teams.teamCounts(added, id);
              for (UUID user : added) {
                if (counts.getOrDefault(user, 0) >= MAX_TEAMS_PER_USER) {
                  throw new ApiException(
                          ErrorCode.LIMIT_EXCEEDED, "A user belongs to at most 20 teams")
                      .detail("user_ids", "too_many_teams");
                }
              }
              if (new TreeSet<>(old).equals(wanted)) {
                return List.<RevokedRows>of();
              }
              Map<UUID, AppAccess> was = teams.effectiveAccess(affected);
              teams.replaceMembers(id, wanted, admin.userId());
              teams.touch(id);
              Map<UUID, AppAccess> is = teams.effectiveAccess(affected);
              change.add(old);
              return revokeChanged(was, is, now);
            });
    Actor actor = Actor.user(admin, request);
    invalidation.announce(revoked, RevocationReason.ROLE_CHANGED, actor);
    if (!change.isEmpty()) {
      audit.record(
          AuditEvent.TEAM_MEMBERS_CHANGED,
          actor,
          Target.team(id, team[0].name()),
          AuditResult.success(),
          Map.of("member_ids", ids(change.get(0))),
          Map.of("member_ids", ids(wanted)));
    }
    return detail(id);
  }

  /**
   * Replaces the services of a team.
   *
   * @throws ApiException 400 {@code invalid_request} ({@code apps: not_found}, {@code groups:
   *     invalid}), 400 {@code limit_exceeded} ({@code services: too_many} beyond {@value
   *     #MAX_SERVICES}), 404
   */
  public Detail replaceServices(
      UUID id, Services services, ArgosPrincipal admin, HttpServletRequest request) {
    if (services.size() > MAX_SERVICES) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "A team has at most 200 services")
          .detail("services", "too_many");
    }
    if (!services.appIds().isEmpty()
        && !appGrants.existingApps(services.appIds()).containsAll(services.appIds())) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "An application does not exist")
          .detail("apps", "not_found");
    }
    Instant now = clock.instant();
    Services[] old = new Services[1];
    TeamRow[] team = new TeamRow[1];
    List<RevokedRows> revoked =
        transactions.inTransaction(
            () -> {
              TeamRow row = locked(id);
              team[0] = row;
              old[0] = teams.services(id);
              if (old[0].equals(services)) {
                return List.<RevokedRows>of();
              }
              List<UUID> members = teams.memberIds(id);
              teams.lockUsers(members);
              Map<UUID, AppAccess> was = teams.effectiveAccess(members);
              teams.replaceServices(id, services, admin.userId());
              teams.touch(id);
              Map<UUID, AppAccess> is = teams.effectiveAccess(members);
              return revokeChanged(was, is, now);
            });
    Actor actor = Actor.user(admin, request);
    invalidation.announce(revoked, RevocationReason.ROLE_CHANGED, actor);
    if (!old[0].equals(services)) {
      audit.record(
          AuditEvent.TEAM_APPS_CHANGED,
          actor,
          Target.team(id, team[0].name()),
          AuditResult.success(),
          servicesDetail(old[0]),
          servicesDetail(services));
    }
    return detail(id);
  }

  /**
   * Replaces the teams of one user (the users screen, ADR-0010 C-284 (1)). Runs inside the caller's
   * {@link AuthTransactions#inTransaction} after it locked the user row; the caller compares the
   * user's scope before and after (its sessions) and audits the returned changes with {@link
   * #auditMembershipChanges}.
   *
   * @param teamIds the complete new set of teams
   * @return one entry per team whose members changed
   * @throws ApiException 400 {@code invalid_request} ({@code team_ids: not_found}), 400 {@code
   *     limit_exceeded} ({@code team_ids: too_many} beyond {@value #MAX_TEAMS_PER_USER}, {@code
   *     team_ids: team_full} for a team with {@value #MAX_MEMBERS} members)
   */
  public List<MembershipChange> applyUserTeams(UUID userId, Set<UUID> teamIds, UUID adminId) {
    validateUserTeams(teamIds);
    Set<UUID> wanted = new TreeSet<>(teamIds);
    Set<UUID> old = new TreeSet<>(teams.teamIdsOf(userId));
    if (old.equals(wanted)) {
      return List.of();
    }
    Set<UUID> touched = new TreeSet<>(old);
    touched.addAll(wanted);
    teams.lockTeams(touched);
    if (!teams.existing(wanted).containsAll(wanted)) {
      throw teamsNotFound();
    }
    Set<UUID> added = new TreeSet<>(wanted);
    added.removeAll(old);
    Map<UUID, Integer> counts = teams.memberCounts(added, userId);
    for (UUID team : added) {
      if (counts.getOrDefault(team, 0) >= MAX_MEMBERS) {
        throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "A team has at most 500 members")
            .detail("team_ids", "team_full");
      }
    }
    List<MembershipChange> changes = new ArrayList<>();
    for (UUID team : touched) {
      if (old.contains(team) == wanted.contains(team)) {
        continue;
      }
      TeamRow row = teams.find(team).orElseThrow(TeamAdministration::teamsNotFound);
      List<UUID> before = teams.memberIds(team);
      Set<UUID> after = new TreeSet<>(before);
      if (wanted.contains(team)) {
        after.add(userId);
      } else {
        after.remove(userId);
      }
      changes.add(new MembershipChange(team, row.name(), before, List.copyOf(after)));
    }
    teams.replaceUserTeams(userId, wanted, adminId);
    for (MembershipChange c : changes) {
      teams.touch(c.teamId());
    }
    return changes;
  }

  /**
   * Checks a requested set of teams of a user before any transaction: at most {@value
   * #MAX_TEAMS_PER_USER}, every team exists.
   */
  public void validateUserTeams(Set<UUID> teamIds) {
    if (teamIds.size() > MAX_TEAMS_PER_USER) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "A user belongs to at most 20 teams")
          .detail("team_ids", "too_many");
    }
    if (!teams.existing(teamIds).containsAll(teamIds)) {
      throw teamsNotFound();
    }
  }

  /** Writes {@code TEAM_MEMBERS_CHANGED} for each change of {@link #applyUserTeams}. */
  public void auditMembershipChanges(List<MembershipChange> changes, Actor actor) {
    for (MembershipChange c : changes) {
      audit.record(
          AuditEvent.TEAM_MEMBERS_CHANGED,
          actor,
          Target.team(c.teamId(), c.name()),
          AuditResult.success(),
          Map.of("member_ids", ids(c.before())),
          Map.of("member_ids", ids(c.after())));
    }
  }

  /**
   * The requested services of a team: application ids (positive, without duplicates) and group
   * names (stripped, 1 to {@value #MAX_GROUP_CHARS} characters without control characters).
   *
   * @throws ApiException 400 {@code invalid_request} ({@code apps: invalid}, {@code groups:
   *     invalid}), 400 {@code limit_exceeded} ({@code services: too_many})
   */
  public static Services services(@Nullable List<Integer> apps, @Nullable List<String> groups) {
    List<Integer> a = apps == null ? List.of() : apps;
    List<String> g = groups == null ? List.of() : groups;
    if (a.size() + g.size() > MAX_SERVICES) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "A team has at most 200 services")
          .detail("services", "too_many");
    }
    Set<Integer> ids = new LinkedHashSet<>();
    for (Integer app : a) {
      if (app == null || app <= 0) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail("apps", "invalid");
      }
      ids.add(app);
    }
    Set<String> names = new LinkedHashSet<>();
    for (String raw : g) {
      String group = raw == null ? "" : raw.strip();
      if (group.isEmpty()
          || group.length() > MAX_GROUP_CHARS
          || group.codePoints().anyMatch(Character::isISOControl)) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail("groups", "invalid");
      }
      names.add(group);
    }
    return new Services(ids, names);
  }

  /** The audit form of services: {@code app_ids}, {@code app_groups}. */
  static Map<String, Object> servicesDetail(Services services) {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("app_ids", services.sortedAppIds());
    out.put("app_groups", services.sortedGroups());
    return out;
  }

  /**
   * Revokes every session of each user whose application scope differs between {@code before} and
   * {@code after} (inside the caller's transaction).
   */
  private List<RevokedRows> revokeChanged(
      Map<UUID, AppAccess> before, Map<UUID, AppAccess> after, Instant now) {
    Set<UUID> all = new TreeSet<>(before.keySet());
    all.addAll(after.keySet());
    List<RevokedRows> out = new ArrayList<>();
    for (UUID user : all) {
      if (!Objects.equals(before.get(user), after.get(user))) {
        out.addAll(
            sessions.revokeUserSessions(
                user, RevocationReason.ROLE_CHANGED.code(), now, null, false));
      }
    }
    return out;
  }

  private TeamRow locked(UUID id) {
    return teams.findForUpdate(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
  }

  /** A team name: stripped, 1 to 64 characters, no control characters. */
  static String name(@Nullable String raw) {
    String n = raw == null ? "" : raw.strip();
    if (n.isEmpty()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("name", "required");
    }
    if (n.codePointCount(0, n.length()) > MAX_NAME
        || n.codePoints().anyMatch(Character::isISOControl)) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("name", "invalid");
    }
    return n;
  }

  /** A description: stripped, at most 256 characters, no control characters; empty is null. */
  static @Nullable String description(@Nullable String raw) {
    if (raw == null) {
      return null;
    }
    String d = raw.strip();
    if (d.isEmpty()) {
      return null;
    }
    if (d.codePointCount(0, d.length()) > MAX_DESCRIPTION
        || d.codePoints().anyMatch(Character::isISOControl)) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("description", "invalid");
    }
    return d;
  }

  private static List<String> ids(Collection<UUID> values) {
    return values.stream().sorted().map(UUID::toString).toList();
  }

  private static ApiException nameTaken() {
    return new ApiException(ErrorCode.ALREADY_EXISTS, "The team name is taken")
        .detail("name", "already_exists");
  }

  private static ApiException teamsNotFound() {
    return new ApiException(ErrorCode.INVALID_REQUEST, "A team does not exist")
        .detail("team_ids", "not_found");
  }
}
