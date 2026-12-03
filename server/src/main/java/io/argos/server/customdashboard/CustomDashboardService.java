/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.customdashboard;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.ObjectAccessPolicy;
import io.argos.server.auth.Role;
import io.argos.server.customdashboard.DashboardDefinitions.Visibility;
import io.argos.server.storage.postgres.customdashboard.DashboardRepository;
import io.argos.server.storage.postgres.customdashboard.DashboardRepository.DashboardRow;
import io.argos.server.storage.postgres.customdashboard.DashboardRepository.DashboardValues;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/**
 * User-defined dashboards (F-U15, ADR-0010 C-266; 15 §9.14, 14 §4.18, 16 §7.10): who may read and
 * change which dashboard, the per-user limit and the optimistic concurrency of updates.
 *
 * <ul>
 *   <li>Every signed-in role reads its own dashboards and the shared ones, creates dashboards and
 *       duplicates any dashboard it can read (the copy is its own and private).
 *   <li>A private dashboard of another user does not exist for the caller (404 {@code not_found},
 *       administrators included): its existence stays hidden (14 §2.6).
 *   <li>The owner and administrators change and delete a dashboard they can read; anybody else gets
 *       403 {@code not_owner} (16 §7.11).
 *   <li>An update names the revision it read; when another update came first it fails with 409
 *       {@code invalid_state} (detail {@code revision: conflict}) and changes nothing.
 * </ul>
 */
@Service
public class CustomDashboardService {

  /** Dashboards one user owns at most. */
  public static final int MAX_PER_OWNER = 100;

  /** Dashboards a list returns at most. */
  public static final int MAX_LIST = 500;

  private final DashboardRepository dashboards;

  public CustomDashboardService(DashboardRepository dashboards) {
    this.dashboards = dashboards;
  }

  /**
   * A validated dashboard as a create or update stores it.
   *
   * @param title the title
   * @param description the description, or null
   * @param visibility the visibility
   * @param definitionJson the validated definition (compact JSON)
   */
  public record Draft(
      String title, @Nullable String description, Visibility visibility, String definitionJson) {

    public Draft {
      Objects.requireNonNull(title, "title");
      Objects.requireNonNull(visibility, "visibility");
      Objects.requireNonNull(definitionJson, "definitionJson");
    }

    DashboardValues values() {
      return new DashboardValues(
          title,
          description,
          visibility.wire(),
          definitionJson,
          DashboardDefinitions.DEFINITION_VERSION);
    }
  }

  /**
   * A list of the dashboards the user can read, newest change first.
   *
   * @param rows at most {@link #MAX_LIST} rows, without definitions
   * @param truncated whether there were more
   */
  public record Listing(List<DashboardRow> rows, boolean truncated) {}

  /** The dashboards {@code p} can read: its own and the shared ones. */
  public Listing list(ArgosPrincipal p) {
    List<DashboardRow> rows = dashboards.listVisible(p.userId(), MAX_LIST + 1);
    boolean truncated = rows.size() > MAX_LIST;
    return new Listing(truncated ? rows.subList(0, MAX_LIST) : rows, truncated);
  }

  /**
   * One dashboard {@code p} can read.
   *
   * @throws ApiException 404 {@code not_found} when it does not exist or is another user's private
   *     dashboard
   */
  public DashboardRow get(ArgosPrincipal p, UUID id) {
    DashboardRow row = dashboards.find(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
    if (!readable(p, row)) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    return row;
  }

  /**
   * Creates a dashboard owned by {@code p}.
   *
   * @throws ApiException 409 {@code invalid_state} when {@code p} owns {@value #MAX_PER_OWNER}
   *     dashboards
   */
  public DashboardRow create(ArgosPrincipal p, Draft draft) {
    requireRoom(p);
    UUID id = UUID.randomUUID();
    dashboards.insert(id, p.userId(), draft.values());
    return dashboards.find(id).orElseThrow(() -> new ApiException(ErrorCode.INTERNAL));
  }

  /**
   * Replaces a dashboard when it is still at {@code revision}.
   *
   * @throws ApiException 404 {@code not_found} (as {@link #get}), 403 {@code not_owner} for a user
   *     who neither owns it nor is an administrator, 409 {@code invalid_state} when its revision
   *     moved on
   */
  public DashboardRow update(ArgosPrincipal p, UUID id, int revision, Draft draft) {
    DashboardRow current = get(p, id);
    ObjectAccessPolicy.requireOwnerOrAdmin(p, current.ownerId());
    if (dashboards.update(id, revision, draft.values(), p.userId()).isEmpty()) {
      if (dashboards.find(id).isEmpty()) {
        throw new ApiException(ErrorCode.NOT_FOUND);
      }
      throw new ApiException(
              ErrorCode.INVALID_STATE,
              "The dashboard was changed by someone else; reload it and apply your changes again")
          .detail("revision", "conflict");
    }
    return dashboards.find(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
  }

  /**
   * Deletes a dashboard.
   *
   * @throws ApiException 404 {@code not_found} (as {@link #get}), 403 {@code not_owner}
   */
  public DashboardRow delete(ArgosPrincipal p, UUID id) {
    DashboardRow current = get(p, id);
    ObjectAccessPolicy.requireOwnerOrAdmin(p, current.ownerId());
    if (!dashboards.delete(id)) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    return current;
  }

  /**
   * Copies a dashboard {@code p} can read into a new private dashboard of {@code p}.
   *
   * @param title the copy's title, or null for the source's title
   * @throws ApiException 404 {@code not_found} (as {@link #get}), 409 {@code invalid_state} when
   *     {@code p} owns {@value #MAX_PER_OWNER} dashboards
   */
  public DashboardRow duplicate(ArgosPrincipal p, UUID id, @Nullable String title) {
    DashboardRow source = get(p, id);
    String definition = Objects.requireNonNull(source.definitionJson(), "definition");
    Draft copy =
        new Draft(
            title == null ? source.title() : title,
            source.description(),
            Visibility.PRIVATE,
            definition);
    return create(p, copy);
  }

  /** Whether {@code p} may change and delete {@code row} (owner or administrator). */
  public static boolean editable(ArgosPrincipal p, DashboardRow row) {
    return p.hasRole(Role.ADMIN) || p.userId().equals(row.ownerId());
  }

  private static boolean readable(ArgosPrincipal p, DashboardRow row) {
    return p.userId().equals(row.ownerId()) || Visibility.SHARED.wire().equals(row.visibility());
  }

  private void requireRoom(ArgosPrincipal p) {
    if (dashboards.countOwned(p.userId()) >= MAX_PER_OWNER) {
      throw new ApiException(ErrorCode.INVALID_STATE, "A user owns at most 100 dashboards")
          .detail("dashboards", "too_many");
    }
  }
}
