/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.auth;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.storage.postgres.auth.AppGrantRepository;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The single place of per-application permissions (16 §7.11, SEC-50, ADR-0010 C-276): every handler
 * of an application-scoped resource calls {@link #check} with the {@code app_id} of the request,
 * lists and global screens filter with {@link #visibility}, and objects that belong to no
 * application (server self rules and alerts, notification policies and inhibition rules, reports of
 * all applications) need {@link #requireAll}.
 *
 * <p>A user's {@link AppAccess} is {@code all} (every application, always an administrator's) or
 * {@code listed}: the granted application ids plus every application whose {@code app_group} is a
 * granted group, now or later. The scope rides on the principal (the session's current user record,
 * like the role); the application groups are read here and kept for {@value #GROUPS_TTL_SECONDS} s
 * ({@link #groupsChanged} drops them at once after an administrator moved an application).
 *
 * <p>An application the user may not see answers 404 {@code not_found}, exactly as an application
 * that does not exist (its existence is not disclosed, like a private dashboard). This class fails
 * closed: no principal is 401, an unknown scope sees nothing, a group lookup that fails sees no
 * group member.
 */
@Component
public class AppAccessPolicy {

  /** Lifetime of the application group map (as {@code SessionStateCache}, DSN-12-10). */
  static final long GROUPS_TTL_SECONDS = 5;

  private static final String GROUPS_KEY = "groups";

  private final AppGrantRepository repository;
  private final Cache<String, Map<Integer, String>> groups =
      Caffeine.newBuilder()
          .expireAfterWrite(Duration.ofSeconds(GROUPS_TTL_SECONDS))
          .maximumSize(1)
          .build();
  private final AtomicLong generation = new AtomicLong();

  @Autowired
  public AppAccessPolicy(AppGrantRepository repository) {
    this.repository = repository;
  }

  /** A policy without group lookups (unit tests): a group grant matches no application. */
  public AppAccessPolicy() {
    this(null);
  }

  /**
   * Checks that {@code principal} may use the application {@code appId}.
   *
   * @param principal the requesting user; null is refused (a handler that lost its principal fails
   *     closed)
   * @param appId the application
   * @throws ApiException 401 {@code unauthenticated} without a principal, 404 {@code not_found}
   *     when the application is not in the user's scope
   */
  public void check(ArgosPrincipal principal, long appId) {
    if (principal == null) {
      throw new ApiException(ErrorCode.UNAUTHENTICATED);
    }
    if (!canSee(principal, appId)) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
  }

  /** Whether {@code principal} may see the application {@code appId}; false without a principal. */
  public boolean canSee(ArgosPrincipal principal, long appId) {
    if (principal == null) {
      return false;
    }
    AppAccess access = principal.appAccess();
    if (access.all()) {
      return true;
    }
    if (appId <= 0 || appId > Integer.MAX_VALUE) {
      return false;
    }
    int id = (int) appId;
    if (access.appIds().contains(id)) {
      return true;
    }
    if (access.groups().isEmpty()) {
      return false;
    }
    String group = groupMap().get(id);
    return group != null && access.groups().contains(group);
  }

  /**
   * Whether the user {@code userId} may see the application {@code appId} now, by the current
   * database state and not by any session (ADR-0010 C-284 (2), (6)): what notifications check at
   * send time for each recipient. True for an enabled, not deleted administrator or {@code all}
   * user; for a {@code listed} user when its personal grants or the services of one of its teams
   * name the application or the application's group (groups resolved at call time). False for a
   * disabled, deleted or unknown user. Not cached: every change of role, scope, grants, membership
   * or team services applies to the next call.
   *
   * @param userId the user ({@code users.id})
   * @param appId the application ({@code apps.id})
   */
  public boolean canUserSeeApp(UUID userId, int appId) {
    if (userId == null || appId <= 0 || repository == null) {
      return false;
    }
    return repository.userCanSeeApp(userId, appId);
  }

  /** Whether {@code principal} sees every application. */
  public boolean seesAll(ArgosPrincipal principal) {
    return principal != null && principal.appAccess().all();
  }

  /**
   * Checks that {@code principal} sees every application: what objects of no application need
   * (server self rules, notification policies, inhibition rules, reports of all applications).
   *
   * @throws ApiException 401 without a principal, 403 {@code forbidden} (detail {@code app_access:
   *     all_required}) for a {@code listed} user
   */
  public void requireAll(ArgosPrincipal principal) {
    if (principal == null) {
      throw new ApiException(ErrorCode.UNAUTHENTICATED);
    }
    if (!principal.appAccess().all()) {
      throw new ApiException(ErrorCode.FORBIDDEN, "Every application must be visible")
          .detail("app_access", "all_required");
    }
  }

  /** The applications {@code principal} sees now; none without a principal. */
  public VisibleApps visibility(ArgosPrincipal principal) {
    if (principal == null) {
      return VisibleApps.only(Set.of());
    }
    return visibility(principal.appAccess());
  }

  /** The applications a scope sees now (an administrator's scope is always {@code all}). */
  public VisibleApps visibility(AppAccess access) {
    if (access == null) {
      return VisibleApps.only(Set.of());
    }
    if (access.all()) {
      return VisibleApps.ALL;
    }
    Set<Integer> ids = new TreeSet<>(access.appIds());
    if (!access.groups().isEmpty()) {
      groupMap()
          .forEach(
              (id, group) -> {
                if (access.groups().contains(group)) {
                  ids.add(id);
                }
              });
    }
    return VisibleApps.only(ids);
  }

  /** Visibility of the current request's principal. */
  public VisibleApps visibility() {
    return visibility(ArgosPrincipal.current().orElse(null));
  }

  /** Drops the cached application groups (an application's group changed or one was created). */
  public void groupsChanged() {
    generation.incrementAndGet();
    groups.invalidateAll();
  }

  private Map<Integer, String> groupMap() {
    if (repository == null) {
      return Map.of();
    }
    Map<Integer, String> map = groups.getIfPresent(GROUPS_KEY);
    if (map != null) {
      return map;
    }
    // Read outside the cache's locks (a blocking read inside a compute pins a carrier thread of
    // the virtual-thread executor, as in SessionStateCache).
    long before = generation.get();
    Map<Integer, String> loaded = repository.appGroups();
    Map<Integer, String> copy = loaded == null ? Map.of() : Map.copyOf(loaded);
    if (generation.get() == before) {
      groups.put(GROUPS_KEY, copy);
    }
    return copy;
  }
}
