/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.auth;

import java.util.Collection;
import java.util.Collections;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * The application scope of a user (ADR-0010 C-276, 16 §7.11): {@link Scope#ALL} sees every
 * application (the default, and always an administrator's), {@link Scope#LISTED} only the
 * applications it was granted, by id or by application group (a group grant includes the
 * applications put into that group later). The role is unchanged by it: the role says what a user
 * may do, the scope on which applications.
 *
 * <p>The grants of an {@code all} scope are always empty. Group names are compared exactly (they
 * are {@code apps.app_group} values). Both sets are sorted and unmodifiable.
 *
 * @param scope {@code all} or {@code listed}
 * @param appIds the granted application ids (the application rows of {@code user_app_grants})
 * @param groups the granted application group names (the group rows of {@code user_app_grants})
 */
public record AppAccess(Scope scope, Set<Integer> appIds, Set<String> groups) {

  /** The scope of a user. */
  public enum Scope {
    /** Every application. */
    ALL,
    /** Only the granted applications. */
    LISTED;

    /** The stored and API value: {@code all} or {@code listed}. */
    public String wire() {
      return name().toLowerCase(Locale.ROOT);
    }

    /**
     * The scope of a stored or API value.
     *
     * @throws IllegalArgumentException for any other value
     */
    public static Scope of(String value) {
      if ("all".equals(value)) {
        return ALL;
      }
      if ("listed".equals(value)) {
        return LISTED;
      }
      throw new IllegalArgumentException("unknown application scope");
    }
  }

  /** Every application: the default scope and every administrator's. */
  public static final AppAccess ALL = new AppAccess(Scope.ALL, Set.of(), Set.of());

  public AppAccess {
    Objects.requireNonNull(scope, "scope");
    appIds = sorted(scope == Scope.ALL ? null : appIds);
    groups = sorted(scope == Scope.ALL ? null : groups);
  }

  /** A {@code listed} scope with these grants (none: the user sees no application). */
  public static AppAccess listed(Collection<Integer> appIds, Collection<String> groups) {
    return new AppAccess(
        Scope.LISTED,
        appIds == null ? Set.of() : Set.copyOf(appIds),
        groups == null ? Set.of() : Set.copyOf(groups));
  }

  /** Whether every application is visible. */
  public boolean all() {
    return scope == Scope.ALL;
  }

  /** Whether a {@code listed} scope has no grant at all: the user sees no application. */
  public boolean empty() {
    return scope == Scope.LISTED && appIds.isEmpty() && groups.isEmpty();
  }

  private static <T extends Comparable<T>> Set<T> sorted(Collection<T> values) {
    TreeSet<T> out = new TreeSet<>();
    if (values != null) {
      for (T v : values) {
        if (v != null) {
          out.add(v);
        }
      }
    }
    return Collections.unmodifiableSortedSet(out);
  }
}
