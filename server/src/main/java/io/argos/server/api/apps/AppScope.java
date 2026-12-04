/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.apps;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.auth.AppAccessPolicy;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.VisibleApps;
import io.argos.server.storage.postgres.catalog.CatalogRepository;
import io.argos.server.storage.postgres.catalog.CatalogRepository.AppRecord;
import io.argos.server.storage.postgres.catalog.CatalogRepository.InstanceRecord;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * The application of an application-scoped request (14 §2.3, DSN-14-07, SEC-50): the
 * per-application permission of {@link AppAccessPolicy} (ADR-0010 C-276), then the {@code apps}
 * row; 404 {@code not_found} when either refuses, so an application out of the user's scope and an
 * application that does not exist answer alike. The permission comes first: a refused user learns
 * nothing from the catalogue (not even its timing). An instance-scoped request resolves the
 * instance first, then its application.
 */
@Component
public class AppScope {

  private final CatalogRepository catalog;
  private final AppAccessPolicy access;

  public AppScope(CatalogRepository catalog, AppAccessPolicy access) {
    this.catalog = catalog;
    this.access = access;
  }

  /**
   * The application {@code appId} for the current user.
   *
   * @throws ApiException 404 {@code not_found}, or the refusal of {@link AppAccessPolicy}
   */
  public AppRecord app(int appId) {
    access.check(ArgosPrincipal.current().orElse(null), appId);
    return (appId > 0 ? catalog.app(appId) : Optional.<AppRecord>empty())
        .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
  }

  /** The applications the current user sees (lists and global screens, ADR-0010 C-276). */
  public VisibleApps visibility() {
    return access.visibility();
  }

  /**
   * For a user of the {@code listed} scope, 404 unless the instance exists and its application is
   * visible (ADR-0010 C-276: resources addressed by an instance id); nothing for the {@code all}
   * scope, whose answers stay as they were (a deleted instance's command, for example).
   */
  public void checkInstance(int instanceId) {
    ArgosPrincipal principal = ArgosPrincipal.current().orElse(null);
    if (principal == null) {
      throw new ApiException(ErrorCode.UNAUTHENTICATED);
    }
    if (!access.seesAll(principal)) {
      instance(instanceId);
    }
  }

  /** Whether the current user sees the application {@code appId}. */
  public boolean visible(long appId) {
    return access.canSee(ArgosPrincipal.current().orElse(null), appId);
  }

  /**
   * The instance {@code instanceId} and its application for the current user.
   *
   * @throws ApiException 404 {@code not_found}, or the refusal of {@link AppAccessPolicy}
   */
  public Scoped instance(int instanceId) {
    InstanceRecord instance =
        (instanceId > 0 ? catalog.instance(instanceId) : Optional.<InstanceRecord>empty())
            .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
    return new Scoped(app(instance.appId()), instance);
  }

  /**
   * An instance with its application.
   *
   * @param app the application
   * @param instance the instance
   */
  public record Scoped(AppRecord app, InstanceRecord instance) {}
}
