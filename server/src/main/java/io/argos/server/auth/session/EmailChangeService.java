/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.auth.session;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.audit.AuditResult;
import io.argos.server.audit.AuditService;
import io.argos.server.audit.Target;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.Sensitive;
import io.argos.server.auth.password.PasswordHasher;
import io.argos.server.auth.users.Emails;
import io.argos.server.storage.postgres.auth.AuthTransactions;
import io.argos.server.storage.postgres.auth.UserRecord;
import io.argos.server.storage.postgres.auth.UserRepository;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/**
 * {@code GET|PUT /api/v1/account/email} (ADR-0010 C-284 (4)): the owner reads and changes its own
 * e-mail address. The change needs the current password, checked like a password change (a wrong
 * one counts towards the account's lockout, so a stolen session cannot be used to guess it or to
 * redirect the user's notifications). No session ends. {@code USER_EMAIL_CHANGED} records whether
 * an address is set, never the address.
 */
@Service
public class EmailChangeService {

  private final UserRepository users;
  private final AuthTransactions transactions;
  private final PasswordHasher hasher;
  private final LoginService logins;
  private final AuditService audit;
  private final Clock clock;

  public EmailChangeService(
      UserRepository users,
      AuthTransactions transactions,
      PasswordHasher hasher,
      LoginService logins,
      AuditService audit,
      Clock clock) {
    this.users = users;
    this.transactions = transactions;
    this.hasher = hasher;
    this.logins = logins;
    this.audit = audit;
    this.clock = clock;
  }

  /** The caller's e-mail address, or null. */
  public @Nullable String current(ArgosPrincipal principal) {
    return users
        .findById(principal.userId())
        .orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED))
        .email();
  }

  /**
   * Sets or clears the caller's e-mail address.
   *
   * @param current the current password
   * @param email the new address; null or blank clears it
   * @return the stored address, or null
   * @throws ApiException 400 {@code invalid_request} without the current password ({@code current:
   *     required}) or for an invalid address ({@code email: invalid}), 422 {@code password_policy}
   *     ({@code current: incorrect}) for a wrong current password, 423 {@code account_locked} when
   *     the failures lock the account
   */
  public @Nullable String change(
      ArgosPrincipal principal,
      @Sensitive String current,
      @Sensitive @Nullable String email,
      HttpServletRequest request) {
    if (current == null || current.isEmpty()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("current", "required");
    }
    String address = Emails.normalize(email, "email");
    Instant now = clock.instant();
    UserRecord user =
        users
            .findById(principal.userId())
            .orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
    Actor actor = Actor.user(principal, request);
    Target target = Target.user(user.id(), user.username());
    if (user.lockedAt(now)) {
      hasher.dummyCheck(current);
      throw new ApiException(ErrorCode.ACCOUNT_LOCKED);
    }
    if (!hasher.matches(current, user.passwordHash())) {
      throw wrongCurrent(user, actor, target, now);
    }
    boolean changed =
        transactions.inTransaction(
            () -> {
              UserRecord locked =
                  users
                      .findByIdForUpdate(user.id())
                      .orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
              return users.updateEmail(locked.id(), address);
            });
    if (changed && !Objects.equals(user.email(), address)) {
      audit.record(
          AuditEvent.USER_EMAIL_CHANGED,
          actor,
          target,
          AuditResult.success(),
          Map.of("email_set", user.email() != null),
          Map.of("email_set", address != null));
    }
    return address;
  }

  private ApiException wrongCurrent(UserRecord user, Actor actor, Target target, Instant now) {
    Optional<Instant> locked = logins.recordFailure(user.id(), now);
    audit.record(
        AuditEvent.USER_EMAIL_CHANGED, actor, target, AuditResult.failure("current_password"));
    if (locked.isPresent()) {
      audit.record(
          AuditEvent.ACCOUNT_LOCKED, actor, target, AuditResult.success("failed_email_change"));
      return new ApiException(ErrorCode.ACCOUNT_LOCKED);
    }
    return new ApiException(ErrorCode.PASSWORD_POLICY, "The current password is incorrect")
        .detail("current", "incorrect");
  }
}
