/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.storage.postgres.auth.AppGrantRepository;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;

/**
 * T-SV-062a: the per-application permission (ADR-0010 C-276, 16 §7.11): the {@code all} scope sees
 * every application, the {@code listed} scope its granted applications and the members of its
 * granted groups (also applications put into a group later), an administrator is always {@code
 * all}, a hidden application is 404 {@code not_found} and objects of no application need {@code
 * all} (403).
 */
@Tag("req:SEC-50")
class AppAccessPolicyTest {

  /** A group directory in memory that counts its reads. */
  private static final class Groups extends AppGrantRepository {
    final Map<Integer, String> groups = new HashMap<>();
    final AtomicInteger reads = new AtomicInteger();

    Groups() {
      super(new SimpleDriverDataSource());
    }

    @Override
    public Map<Integer, String> appGroups() {
      reads.incrementAndGet();
      return new HashMap<>(groups);
    }
  }

  private static ArgosPrincipal user(Role role, AppAccess access) {
    return new ArgosPrincipal(
        UUID.randomUUID(), "u", UUID.randomUUID(), role, Set.of(), false, access);
  }

  @Test
  @DisplayName("T-SV-062a the all scope sees every application; no principal is 401")
  void allScope() {
    AppAccessPolicy policy = new AppAccessPolicy(new Groups());
    ArgosPrincipal viewer = user(Role.VIEWER, AppAccess.ALL);
    assertThat(policy.canSee(viewer, 1)).isTrue();
    assertThat(policy.canSee(viewer, 99_999)).isTrue();
    assertThat(policy.seesAll(viewer)).isTrue();
    assertThat(policy.visibility(viewer)).isEqualTo(VisibleApps.ALL);
    assertThatCode(() -> policy.requireAll(viewer)).doesNotThrowAnyException();
    assertThatThrownBy(() -> policy.check(null, 1))
        .isInstanceOfSatisfying(
            ApiException.class,
            e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.UNAUTHENTICATED));
    assertThat(policy.canSee(null, 1)).isFalse();
    assertThat(policy.visibility((ArgosPrincipal) null).none()).isTrue();
  }

  @Test
  @DisplayName(
      "T-SV-062a a listed user sees its granted applications only; another one is 404 not_found,"
          + " exactly as an application that does not exist")
  void listedApplications() {
    AppAccessPolicy policy = new AppAccessPolicy(new Groups());
    ArgosPrincipal viewer = user(Role.VIEWER, AppAccess.listed(List.of(3, 5), List.of()));
    assertThat(policy.canSee(viewer, 3)).isTrue();
    assertThat(policy.canSee(viewer, 5)).isTrue();
    assertThat(policy.canSee(viewer, 4)).isFalse();
    assertThat(policy.canSee(viewer, 0)).isFalse();
    assertThat(policy.canSee(viewer, -3)).isFalse();
    assertThat(policy.canSee(viewer, 1L << 40)).isFalse();
    assertThatCode(() -> policy.check(viewer, 3)).doesNotThrowAnyException();
    assertThatThrownBy(() -> policy.check(viewer, 4))
        .isInstanceOfSatisfying(
            ApiException.class, e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.NOT_FOUND));
    assertThat(policy.seesAll(viewer)).isFalse();
    assertThat(policy.visibility(viewer)).isEqualTo(VisibleApps.only(Set.of(3, 5)));
  }

  @Test
  @DisplayName(
      "T-SV-062a a group grant covers the group's applications, also one put into the group"
          + " later (after groupsChanged at once, else within the cache time)")
  void groupGrants() {
    Groups groups = new Groups();
    groups.groups.put(10, "payments");
    groups.groups.put(11, "payments");
    groups.groups.put(12, "orders");
    AppAccessPolicy policy = new AppAccessPolicy(groups);
    ArgosPrincipal operator =
        user(Role.OPERATOR, AppAccess.listed(List.of(1), List.of("payments")));
    assertThat(policy.canSee(operator, 10)).isTrue();
    assertThat(policy.canSee(operator, 11)).isTrue();
    assertThat(policy.canSee(operator, 12)).isFalse();
    assertThat(policy.canSee(operator, 1)).isTrue();
    assertThat(policy.visibility(operator).ids()).containsExactly(1, 10, 11);
    // Group names are exact.
    groups.groups.put(13, "Payments");
    // An application joins the group: visible after the administrator's change.
    groups.groups.put(14, "payments");
    assertThat(groups.reads.get()).isEqualTo(1);
    policy.groupsChanged();
    assertThat(policy.canSee(operator, 14)).isTrue();
    assertThat(policy.canSee(operator, 13)).isFalse();
    // An application leaves the group.
    groups.groups.put(10, "orders");
    policy.groupsChanged();
    assertThat(policy.canSee(operator, 10)).isFalse();
    assertThat(policy.visibility(operator).ids()).containsExactly(1, 11, 14);
  }

  @Test
  @DisplayName(
      "T-SV-062a a listed user without grants sees nothing and objects of no application need the"
          + " all scope (403 forbidden, app_access all_required)")
  void emptyAndAllRequired() {
    AppAccessPolicy policy = new AppAccessPolicy(new Groups());
    ArgosPrincipal viewer = user(Role.VIEWER, AppAccess.listed(List.of(), List.of()));
    assertThat(viewer.appAccess().empty()).isTrue();
    assertThat(policy.visibility(viewer).none()).isTrue();
    assertThat(policy.visibility(viewer).containsOrAll(null)).isFalse();
    assertThat(VisibleApps.ALL.containsOrAll(null)).isTrue();
    assertThatThrownBy(() -> policy.requireAll(viewer))
        .isInstanceOfSatisfying(
            ApiException.class,
            e -> {
              assertThat(e.errorCode()).isEqualTo(ErrorCode.FORBIDDEN);
              assertThat(e.details().get(0).field()).isEqualTo("app_access");
              assertThat(e.details().get(0).reason()).isEqualTo("all_required");
            });
  }

  @Test
  @DisplayName(
      "T-SV-062a an administrator is always of the all scope, whatever its stored scope says")
  void administratorIsAll() {
    AppAccessPolicy policy = new AppAccessPolicy(new Groups());
    ArgosPrincipal admin = user(Role.ADMIN, AppAccess.listed(List.of(1), List.of()));
    assertThat(admin.appAccess()).isEqualTo(AppAccess.ALL);
    assertThat(policy.canSee(admin, 77)).isTrue();
    assertThat(policy.seesAll(admin)).isTrue();
  }

  @Test
  @DisplayName("T-SV-062a the scope's grants are sorted, unmodifiable and empty for all")
  void scopeValues() {
    AppAccess listed = AppAccess.listed(List.of(5, 3, 5), List.of("b", "a"));
    assertThat(listed.appIds()).containsExactly(3, 5);
    assertThat(listed.groups()).containsExactly("a", "b");
    assertThatThrownBy(() -> listed.appIds().add(9))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThat(new AppAccess(AppAccess.Scope.ALL, Set.of(1), Set.of("x")).appIds()).isEmpty();
    assertThat(AppAccess.Scope.of("listed")).isEqualTo(AppAccess.Scope.LISTED);
    assertThatThrownBy(() -> AppAccess.Scope.of("LISTED"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(AppAccess.Scope.ALL.wire()).isEqualTo("all");
  }
}
