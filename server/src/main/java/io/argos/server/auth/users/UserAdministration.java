/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.auth.users;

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
import io.argos.server.auth.Role;
import io.argos.server.auth.Sensitive;
import io.argos.server.auth.password.PasswordHasher;
import io.argos.server.auth.password.PasswordPolicy;
import io.argos.server.auth.session.RevocationReason;
import io.argos.server.auth.session.SessionInvalidation;
import io.argos.server.auth.teams.TeamAdministration;
import io.argos.server.auth.token.SecureTokens;
import io.argos.server.config.CidrRange;
import io.argos.server.storage.postgres.auth.AppGrantRepository;
import io.argos.server.storage.postgres.auth.AuthTransactions;
import io.argos.server.storage.postgres.auth.NewUser;
import io.argos.server.storage.postgres.auth.RevokedRows;
import io.argos.server.storage.postgres.auth.SessionRepository;
import io.argos.server.storage.postgres.auth.TeamRepository;
import io.argos.server.storage.postgres.auth.UserRecord;
import io.argos.server.storage.postgres.auth.UserRepository;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/**
 * User administration (14 §4.14, ADR-0010 C-109, 16 §7.4, §7.9, §7.10; the screens are WO-39).
 *
 * <ul>
 *   <li>A role or permission change revokes all of the user's sessions (reason {@code
 *       role_changed}), disabling revokes them (reason {@code account_disabled}), withdrawing the
 *       kiosk approval revokes the kiosk sessions (reason {@code admin_terminated}). The next
 *       request with a revoked session's cookies is 401 {@code session_revoked} on every endpoint;
 *       the new role applies from the next login on.
 *   <li>{@code pii.view} can be granted to administrators only, and leaving the administrator role
 *       withdraws it; kiosk sessions are for viewer accounts only (16 §7.5, SEC-42).
 *   <li>The last enabled administrator can be neither demoted nor disabled: 409 {@code
 *       invalid_state}. Nobody could undo it, and the setup wizard would open at the next start.
 *   <li>The application scope (ADR-0010 C-276): {@code all} or {@code listed} with grants of
 *       applications and application groups. An administrator is always {@code all} (400 {@code
 *       invalid_request}, {@code app_access.scope: admin_all}); promoting a {@code listed} user to
 *       administrator makes it {@code all}. A change of the scope or the grants revokes every
 *       session of the user like a role change (reason {@code role_changed}, the WebSockets get
 *       {@code reauth}) and writes {@code APP_ACCESS_CHANGED} with before and after.
 *   <li>The e-mail address (ADR-0010 C-284 (4)) is optional and checked for its form only; a change
 *       writes {@code USER_EMAIL_CHANGED} with whether an address is set, never the address. It
 *       does not end any session.
 *   <li>The teams of a user (ADR-0010 C-284 (1), (2)) replace its memberships; when the user's
 *       resulting application scope (personal grants plus team services) differs, its sessions are
 *       revoked like a scope change (reason {@code role_changed}). Each team whose members changed
 *       gets {@code TEAM_MEMBERS_CHANGED}.
 * </ul>
 */
@Service
public class UserAdministration {

  private volatile NotificationReferences notificationReferences;

  /** Upper bound of the user list. */
  public static final int MAX_LISTED = 1000;

  /** Upper bound of {@code kiosk_session.ip_cidrs} (14 §7.2, array parameters). */
  static final int MAX_CIDRS = 100;

  /** Upper bound of the application and group grants of a user (ADR-0010 C-276, V019). */
  public static final int MAX_APP_GRANTS = 500;

  /**
   * A new user.
   *
   * @param user the stored user
   * @param initialPassword the generated password, shown this once; null when the administrator
   *     gave the password
   */
  public record Created(UserRecord user, @Sensitive String initialPassword) {

    @Override
    public String toString() {
      return "Created[" + user + "]";
    }
  }

  /**
   * The change of a {@code PATCH /admin/users/{id}}; null fields stay as they are.
   *
   * @param role new role
   * @param enabled new state
   * @param permissions the new grants, replacing the old ones
   * @param kiosk new kiosk approval
   * @param appAccess the new application scope with its grants, replacing the old ones (ADR-0010
   *     C-276)
   * @param email the new e-mail address, already normalised ({@link Emails#normalize}); an empty
   *     string clears it, null leaves it (ADR-0010 C-284 (4))
   * @param teamIds the complete new set of teams, or null to leave them (ADR-0010 C-284 (1))
   */
  public record Change(
      Role role,
      Boolean enabled,
      Set<String> permissions,
      Kiosk kiosk,
      AppAccess appAccess,
      @Sensitive String email,
      Set<UUID> teamIds) {

    /** A change that leaves the application scope, the e-mail address and the teams as they are. */
    public Change(Role role, Boolean enabled, Set<String> permissions, Kiosk kiosk) {
      this(role, enabled, permissions, kiosk, null, null, null);
    }

    /** A change that leaves the e-mail address and the teams as they are. */
    public Change(
        Role role, Boolean enabled, Set<String> permissions, Kiosk kiosk, AppAccess appAccess) {
      this(role, enabled, permissions, kiosk, appAccess, null, null);
    }

    @Override
    public String toString() {
      return "Change[role=" + role + ", enabled=" + enabled + "]";
    }
  }

  /**
   * The kiosk approval of an account.
   *
   * @param allowed whether kiosk sessions may be issued
   * @param cidrs the address ranges they may come from
   */
  public record Kiosk(boolean allowed, List<String> cidrs) {}

  private final UserRepository users;
  private final SessionRepository sessions;
  private final AuthTransactions transactions;
  private final PasswordHasher hasher;
  private final PasswordPolicy policy;
  private final SessionInvalidation invalidation;
  private final AuditService audit;
  private final Clock clock;
  private final AppGrantRepository appGrants;
  private final TeamRepository teamRepository;
  private final TeamAdministration teams;

  public UserAdministration(
      UserRepository users,
      SessionRepository sessions,
      AuthTransactions transactions,
      PasswordHasher hasher,
      PasswordPolicy policy,
      SessionInvalidation invalidation,
      AuditService audit,
      Clock clock,
      AppGrantRepository appGrants,
      TeamRepository teamRepository,
      TeamAdministration teams) {
    this.appGrants = appGrants;
    this.teamRepository = teamRepository;
    this.teams = teams;
    this.users = users;
    this.sessions = sessions;
    this.transactions = transactions;
    this.hasher = hasher;
    this.policy = policy;
    this.invalidation = invalidation;
    this.audit = audit;
    this.clock = clock;
  }

  /** The users by name, at most {@code limit}. */
  public List<UserRecord> list(int limit) {
    return users.findFirst(limit);
  }

  /** The teams of every user that belongs to one (ADR-0010 C-284). */
  public Map<UUID, List<UUID>> teamIdsByUser() {
    return teamRepository.teamIdsByUser();
  }

  /** The teams of one user, by name. */
  public List<UUID> teamIdsOf(UUID userId) {
    return teamRepository.teamIdsOf(userId);
  }

  /**
   * Creates a user. Without a password the server generates one, which the caller shows once; that
   * user must change it at the first login.
   *
   * @param mustChange whether the password must be changed (default true; always true when
   *     generated)
   * @param appAccess the application scope (null: {@code all})
   * @throws ApiException 400, 409 {@code already_exists}, 422 {@code password_policy}
   */
  public Created create(
      String username,
      Role role,
      Boolean mustChange,
      @Sensitive String password,
      AppAccess appAccess,
      ArgosPrincipal admin,
      HttpServletRequest request) {
    return create(username, role, mustChange, password, appAccess, null, null, admin, request);
  }

  /**
   * Creates a user with an e-mail address and teams (ADR-0010 C-284).
   *
   * @param email the normalised address ({@link Emails#normalize}), or null
   * @param teamIds the teams, or null for none
   * @throws ApiException 400, 409 {@code already_exists}, 422 {@code password_policy}
   */
  public Created create(
      String username,
      Role role,
      Boolean mustChange,
      @Sensitive String password,
      AppAccess appAccess,
      @Sensitive String email,
      Set<UUID> teamIds,
      ArgosPrincipal admin,
      HttpServletRequest request) {
    Usernames.require(username, "username");
    AppAccess access = appAccess == null ? AppAccess.ALL : appAccess;
    validateAccess(access, role);
    Set<UUID> wantedTeams = teamIds == null ? Set.of() : teamIds;
    if (!wantedTeams.isEmpty()) {
      teams.validateUserTeams(wantedTeams);
    }
    String address = email == null || email.isEmpty() ? null : email;
    List<TeamAdministration.MembershipChange> memberships = new ArrayList<>();
    String initial = password == null ? generatePassword(username) : null;
    String effective = password == null ? initial : password;
    policy.require(effective, username, "password");
    boolean change = initial != null || mustChange == null || mustChange;
    String hash = hasher.hash(effective);
    UUID id = UUID.randomUUID();
    try {
      transactions.run(
          () -> {
            if (users.usernameExistsIgnoreCase(username)) {
              throw alreadyExists();
            }
            users.insert(new NewUser(id, username, hash, role, change));
            if (!access.all()) {
              users.replaceAppAccess(id, access, admin.userId());
            }
            if (address != null) {
              users.updateEmail(id, address);
            }
            if (!wantedTeams.isEmpty()) {
              memberships.addAll(teams.applyUserTeams(id, wantedTeams, admin.userId()));
            }
          });
    } catch (DuplicateKeyException e) {
      throw alreadyExists();
    }
    Actor actor = Actor.user(admin, request);
    Map<String, Object> created = createdDetail(role, change, access);
    created.put("email_set", address != null);
    audit.record(
        AuditEvent.USER_CREATED,
        actor,
        Target.user(id, username),
        AuditResult.success(),
        null,
        created);
    teams.auditMembershipChanges(memberships, actor);
    return new Created(required(id), initial);
  }

  /**
   * Applies a {@code PATCH}.
   *
   * @throws ApiException 400, 404 {@code not_found}, 409 {@code invalid_state}
   */
  public UserRecord patch(
      UUID id, Change change, ArgosPrincipal admin, HttpServletRequest request) {
    Instant now = clock.instant();
    List<String> cidrs = change.kiosk() == null ? null : normalizedCidrs(change.kiosk());
    Set<String> permissions = change.permissions();
    if (change.teamIds() != null) {
      teams.validateUserTeams(change.teamIds());
    }
    Revocation revocation = new Revocation();
    List<TeamAdministration.MembershipChange> memberships = new ArrayList<>();
    UserRecord before =
        transactions.inTransaction(
            () -> {
              List<UUID> admins =
                  change.role() != null || change.enabled() != null
                      ? users.enabledAdminIdsForUpdate()
                      : List.of();
              UserRecord old = lockedUser(id);
              validate(old, change, admins);
              boolean roleChanged = change.role() != null && change.role() != old.role();
              Role role = roleChanged ? change.role() : old.role();
              boolean grantsChanged = permissions != null && !permissions.equals(old.grants());
              boolean adminLeft = roleChanged && role != Role.ADMIN && !old.grants().isEmpty();
              AppAccess access = newAccess(old, role, change.appAccess());
              boolean accessChanged = !access.equals(old.appAccess());
              if (accessChanged && access.all()) {
                // Before a promotion: an administrator row must be 'all' (V019 check).
                users.replaceAppAccess(id, access, admin.userId());
              }
              if (roleChanged) {
                users.updateRole(id, role);
              }
              if (accessChanged && !access.all()) {
                users.replaceAppAccess(id, access, admin.userId());
              }
              if (adminLeft) {
                users.replaceGrants(id, Set.of(), admin.userId());
              } else if (grantsChanged) {
                users.replaceGrants(id, permissions, admin.userId());
              }
              if (change.enabled() != null && change.enabled() != old.enabled()) {
                users.updateEnabled(id, change.enabled());
              }
              if (change.kiosk() != null) {
                users.updateKiosk(id, change.kiosk().allowed(), cidrs);
              }
              if (change.email() != null) {
                users.updateEmail(id, change.email().isEmpty() ? null : change.email());
              }
              boolean scopeChanged = false;
              if (change.teamIds() != null) {
                AppAccess was = teamRepository.effectiveAccess(List.of(id)).get(id);
                memberships.addAll(teams.applyUserTeams(id, change.teamIds(), admin.userId()));
                AppAccess is = teamRepository.effectiveAccess(List.of(id)).get(id);
                scopeChanged = !Objects.equals(was, is);
              }
              if (change.enabled() != null && !change.enabled() && old.enabled()) {
                revocation.reason = RevocationReason.ACCOUNT_DISABLED;
                revocation.rows =
                    sessions.revokeUserSessions(id, revocation.reason.code(), now, null, false);
              } else if (roleChanged
                  || grantsChanged
                  || adminLeft
                  || accessChanged
                  || scopeChanged) {
                revocation.reason = RevocationReason.ROLE_CHANGED;
                revocation.rows =
                    sessions.revokeUserSessions(id, revocation.reason.code(), now, null, false);
              } else if (change.kiosk() != null && !change.kiosk().allowed()) {
                revocation.reason = RevocationReason.ADMIN_TERMINATED;
                revocation.rows =
                    sessions.revokeUserSessions(id, revocation.reason.code(), now, null, true);
              }
              return old;
            });
    UserRecord after = required(id);
    Actor actor = Actor.user(admin, request);
    if (revocation.reason != null) {
      invalidation.announce(revocation.rows, revocation.reason, actor);
    }
    auditPatch(before, after, actor);
    teams.auditMembershipChanges(memberships, actor);
    return after;
  }

  /**
   * Deletes a user (16 §11.1 {@code USER_DELETED}, ADR-0010 C-136 (3)): the row is anonymised and
   * disabled ({@link UserRepository#markDeleted}; it stays for the tokens it issued and the
   * commands it requested), every session is revoked (reason {@code account_disabled}), and the
   * audit record keeps the name it had. The user name can be given to a new user afterwards.
   *
   * @throws ApiException 404 {@code not_found}; 409 {@code invalid_state} for the caller's own
   *     account or the last enabled administrator
   */
  public void delete(UUID id, ArgosPrincipal admin, HttpServletRequest request) {
    if (id.equals(admin.userId())) {
      throw new ApiException(ErrorCode.INVALID_STATE, "Administrators cannot delete themselves")
          .detail("id", "self");
    }
    // A user named by a notification policy answers 409 in_use (ADR-0010 C-284 (7)).
    NotificationReferences refs = notificationReferences;
    if (refs != null) {
      refs.checkUserDeletable(id);
    }
    String unusable = hasher.hash(SecureTokens.newToken());
    Instant now = clock.instant();
    UserRecord[] deleted = new UserRecord[1];
    List<RevokedRows> revoked =
        transactions.inTransaction(
            () -> {
              List<UUID> admins = users.enabledAdminIdsForUpdate();
              UserRecord old = lockedUser(id);
              if (old.role() == Role.ADMIN && old.enabled() && admins.size() <= 1) {
                throw new ApiException(ErrorCode.INVALID_STATE, "The last administrator must stay")
                    .detail("id", "last_admin");
              }
              users.markDeleted(id, "deleted-" + id, unusable, now);
              deleted[0] = old;
              return sessions.revokeUserSessions(
                  id, RevocationReason.ACCOUNT_DISABLED.code(), now, null, false);
            });
    Actor actor = Actor.user(admin, request);
    invalidation.announce(revoked, RevocationReason.ACCOUNT_DISABLED, actor);
    audit.record(
        AuditEvent.USER_DELETED,
        actor,
        Target.user(id, deleted[0].username()),
        AuditResult.success(),
        Map.of("role", deleted[0].role().name(), "enabled", deleted[0].enabled()),
        null);
    if (refs != null) {
      // Its personal alert subscriptions go with it (C-284 (7)).
      refs.userDeleted(id);
    }
  }

  /**
   * The notification side of a user deletion (ADR-0010 C-284 (7)): the policy lookup of the 409 and
   * the deletion of the user's alert subscriptions. Set by Spring; absent in unit tests.
   */
  @Autowired(required = false)
  void notificationReferences(NotificationReferences references) {
    this.notificationReferences = references;
  }

  /** Ends every session of a user (reason {@code admin_terminated}). */
  public void revokeSessions(UUID id, ArgosPrincipal admin, HttpServletRequest request) {
    required(id);
    invalidation.revokeUser(id, RevocationReason.ADMIN_TERMINATED, Actor.user(admin, request));
  }

  /**
   * Sets a new password that the user must change at the next login, and ends the user's sessions
   * (16 §7.4, §7.9).
   *
   * @throws ApiException 400 without a password, 404 {@code not_found}, 422 {@code password_policy}
   */
  public void resetPassword(
      UUID id, @Sensitive String password, ArgosPrincipal admin, HttpServletRequest request) {
    if (password == null || password.isEmpty()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("password", "required");
    }
    UserRecord user = required(id);
    policy.require(password, user.username(), "password");
    String hash = hasher.hash(password);
    Instant now = clock.instant();
    List<RevokedRows> revoked =
        transactions.inTransaction(
            () -> {
              lockedUser(id);
              users.updatePassword(id, hash, true);
              return sessions.revokeUserSessions(
                  id, RevocationReason.PASSWORD_CHANGED.code(), now, null, false);
            });
    Actor actor = Actor.user(admin, request);
    invalidation.announce(revoked, RevocationReason.PASSWORD_CHANGED, actor);
    audit.record(
        AuditEvent.PASSWORD_RESET, actor, Target.user(id, user.username()), AuditResult.success());
  }

  /** Lifts a lockout and resets its progression (16 §7.9). */
  public void unlock(UUID id, ArgosPrincipal admin, HttpServletRequest request) {
    UserRecord user =
        transactions.inTransaction(
            () -> {
              UserRecord locked = lockedUser(id);
              users.unlock(id);
              return locked;
            });
    audit.record(
        AuditEvent.ACCOUNT_UNLOCKED,
        Actor.user(admin, request),
        Target.user(id, user.username()),
        AuditResult.success());
  }

  /**
   * The application scope after a patch: the requested one (checked against the resulting role),
   * {@code all} for an administrator, else unchanged.
   */
  private AppAccess newAccess(UserRecord old, Role role, AppAccess requested) {
    if (requested != null) {
      validateAccess(requested, role);
      return requested;
    }
    return role == Role.ADMIN ? AppAccess.ALL : old.appAccess();
  }

  /**
   * Checks a requested application scope: never {@code listed} for an administrator, at most
   * {@value #MAX_APP_GRANTS} grants, every granted application exists (a group may have no
   * application yet: it covers the applications put into it later).
   */
  private void validateAccess(AppAccess access, Role role) {
    if (access.all()) {
      return;
    }
    if (role == Role.ADMIN) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "An administrator sees every application")
          .detail("app_access.scope", "admin_all");
    }
    if (access.appIds().size() + access.groups().size() > MAX_APP_GRANTS) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "At most 500 application grants")
          .detail("app_access", "too_many");
    }
    if (!access.appIds().isEmpty()
        && !appGrants.existingApps(access.appIds()).containsAll(access.appIds())) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "An application does not exist")
          .detail("app_access.apps", "not_found");
    }
  }

  /** The {@code after} of {@code USER_CREATED}. */
  private static Map<String, Object> createdDetail(Role role, boolean change, AppAccess access) {
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("role", role.name());
    after.put("must_change_password", change);
    after.putAll(accessDetail(access));
    return after;
  }

  /** The audit form of an application scope: {@code app_scope}, {@code app_ids}, {@code groups}. */
  static Map<String, Object> accessDetail(AppAccess access) {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("app_scope", access.scope().wire());
    if (!access.all()) {
      out.put("app_ids", List.copyOf(access.appIds()));
      out.put("app_groups", List.copyOf(access.groups()));
    }
    return out;
  }

  private void validate(UserRecord old, Change change, List<UUID> enabledAdmins) {
    Role role = change.role() != null ? change.role() : old.role();
    boolean enabled = change.enabled() != null ? change.enabled() : old.enabled();
    if (old.role() == Role.ADMIN
        && old.enabled()
        && (role != Role.ADMIN || !enabled)
        && enabledAdmins.size() <= 1) {
      throw new ApiException(ErrorCode.INVALID_STATE, "The last administrator must stay")
          .detail(change.role() != null ? "roles" : "enabled", "last_admin");
    }
    if (change.permissions() != null && !change.permissions().isEmpty() && role != Role.ADMIN) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("permissions", "admin_only");
    }
    if (change.kiosk() != null && change.kiosk().allowed() && role != Role.VIEWER) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("kiosk_session", "viewer_only");
    }
  }

  private void auditPatch(UserRecord before, UserRecord after, Actor actor) {
    Target target = Target.user(after.id(), after.username());
    if (before.role() != after.role()) {
      audit.record(
          AuditEvent.ROLE_CHANGED,
          actor,
          target,
          AuditResult.success(),
          Map.of("role", before.role().name()),
          Map.of("role", after.role().name()));
    }
    if (!before.appAccess().equals(after.appAccess())) {
      audit.record(
          AuditEvent.APP_ACCESS_CHANGED,
          actor,
          target,
          AuditResult.success(),
          accessDetail(before.appAccess()),
          accessDetail(after.appAccess()));
    }
    if (!Objects.equals(before.email(), after.email())) {
      audit.record(
          AuditEvent.USER_EMAIL_CHANGED,
          actor,
          target,
          AuditResult.success(),
          Map.of("email_set", before.email() != null),
          Map.of("email_set", after.email() != null));
    }
    if (before.enabled() && !after.enabled()) {
      audit.record(AuditEvent.USER_DISABLED, actor, target, AuditResult.success());
    }
    Map<String, Object> was = new LinkedHashMap<>();
    Map<String, Object> is = new LinkedHashMap<>();
    if (!before.enabled() && after.enabled()) {
      was.put("enabled", false);
      is.put("enabled", true);
    }
    if (!before.grants().equals(after.grants())) {
      was.put("permissions", sorted(before.grants()));
      is.put("permissions", sorted(after.grants()));
    }
    if (before.kioskAllowed() != after.kioskAllowed()
        || !before.kioskCidrs().equals(after.kioskCidrs())) {
      was.put("kiosk_allowed", before.kioskAllowed());
      was.put("kiosk_ip_cidrs", before.kioskCidrs());
      is.put("kiosk_allowed", after.kioskAllowed());
      is.put("kiosk_ip_cidrs", after.kioskCidrs());
    }
    if (!is.isEmpty()) {
      audit.record(AuditEvent.USER_UPDATED, actor, target, AuditResult.success(), was, is);
    }
  }

  private static List<String> sorted(Set<String> values) {
    return values.stream().sorted().toList();
  }

  /** The ranges in {@code network/prefix} form; empty for a withdrawn approval. */
  private static List<String> normalizedCidrs(Kiosk kiosk) {
    if (!kiosk.allowed()) {
      return List.of();
    }
    if (kiosk.cidrs() == null || kiosk.cidrs().isEmpty()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST)
          .detail("kiosk_session.ip_cidrs", "required");
    }
    if (kiosk.cidrs().size() > MAX_CIDRS) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED).detail("kiosk_session.ip_cidrs", "too_many");
    }
    Set<String> out = new LinkedHashSet<>();
    for (String cidr : kiosk.cidrs()) {
      try {
        out.add(CidrRange.parse(cidr).toString());
      } catch (IllegalArgumentException e) {
        throw new ApiException(ErrorCode.INVALID_REQUEST)
            .detail("kiosk_session.ip_cidrs", "invalid");
      }
    }
    return new ArrayList<>(out);
  }

  private UserRecord lockedUser(UUID id) {
    return users.findByIdForUpdate(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
  }

  private UserRecord required(UUID id) {
    return users.findById(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
  }

  private static ApiException alreadyExists() {
    return new ApiException(ErrorCode.ALREADY_EXISTS, "The user name is taken")
        .detail("username", "already_exists");
  }

  /** A password that the policy accepts (a random token rarely contains a forbidden word). */
  private String generatePassword(String username) {
    while (true) {
      String candidate = SecureTokens.newToken();
      if (policy.violations(candidate, username).isEmpty()) {
        return candidate;
      }
    }
  }

  /** What a patch revoked, set inside its transaction and announced after the commit. */
  private static final class Revocation {
    private RevocationReason reason;
    private List<RevokedRows> rows = List.of();
  }
}
