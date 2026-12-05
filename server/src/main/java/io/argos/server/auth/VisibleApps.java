/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.auth;

import java.util.Collection;
import java.util.Collections;
import java.util.Set;
import java.util.TreeSet;

/**
 * The applications a user may see right now (ADR-0010 C-276), resolved from its {@link AppAccess}
 * by {@link AppAccessPolicy#visibility}: every application, or exactly the listed ids (application
 * grants plus the current members of the granted groups). Lists and global screens filter with it
 * on the server, in the query where a limit applies.
 *
 * @param all whether every application is visible (then {@code ids} is empty and unused)
 * @param ids the visible application ids of a {@code listed} user (empty: none)
 */
public record VisibleApps(boolean all, Set<Integer> ids) {

  /** Every application. */
  public static final VisibleApps ALL = new VisibleApps(true, Set.of());

  public VisibleApps {
    ids = all || ids == null ? Set.of() : Collections.unmodifiableSortedSet(new TreeSet<>(ids));
  }

  /** Exactly these applications. */
  public static VisibleApps only(Collection<Integer> ids) {
    return new VisibleApps(false, ids == null ? Set.of() : Set.copyOf(ids));
  }

  /** Whether the application is visible. */
  public boolean contains(long appId) {
    return all || (appId > 0 && appId <= Integer.MAX_VALUE && ids.contains((int) appId));
  }

  /**
   * Whether an object that belongs to {@code appId} is visible; an object of no application ({@code
   * null}: a server self rule or alert, a report of all applications) needs every application.
   */
  public boolean containsOrAll(Integer appId) {
    return appId == null ? all : contains(appId);
  }

  /** Whether no application is visible at all. */
  public boolean none() {
    return !all && ids.isEmpty();
  }

  /**
   * The applications visible in both: what a team filter leaves of a user's visibility (ADR-0010
   * C-284 (3)).
   */
  public VisibleApps intersect(VisibleApps other) {
    if (other == null || other.all) {
      return this;
    }
    if (all) {
      return other;
    }
    Set<Integer> out = new TreeSet<>(ids);
    out.retainAll(other.ids);
    return only(out);
  }

  /** The visible ids as an array (for a query parameter); empty for {@link #all}. */
  public long[] idArray() {
    return ids.stream().mapToLong(Integer::longValue).toArray();
  }
}
