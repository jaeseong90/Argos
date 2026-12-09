/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.entity.api;

import io.argos.server.auth.ArgosPrincipal;
import java.util.Collection;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Who may see an entity (ADR-0011 C-289): a service or instance follows the application access
 * policy (ADR-0010 C-276); a host is visible when one of its instances is; a database is visible to
 * administrators, to users who can see a service that uses it, and to members of a team the
 * database is assigned to. Implemented by the ENTITY lane.
 */
public interface EntityAccess {

  /** Whether the principal may see the entity (false for an unknown id). */
  boolean canSee(ArgosPrincipal principal, long entityId);

  /** The visible subset of the ids. */
  Set<Long> visible(ArgosPrincipal principal, Collection<Long> entityIds);

  /**
   * Whether the principal sees every entity (administrators and users of every application), so a
   * list for it needs no entity filter. Default: false (filter by {@link #visible}).
   */
  default boolean seesAll(ArgosPrincipal principal) {
    return false;
  }

  /**
   * The entities the principal may see, at most {@code max}, listed from the catalog itself: a list
   * filtered by them finds the principal's entities however many other entities exist.
   *
   * @return the ids, or null when this implementation cannot list them (the caller then filters the
   *     ids it has with {@link #visible})
   */
  default @Nullable Set<Long> visibleIds(ArgosPrincipal principal, int max) {
    return null;
  }
}
