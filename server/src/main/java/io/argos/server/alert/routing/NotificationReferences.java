/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.routing;

import io.argos.server.alert.engine.AlertEngine;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.storage.postgres.alert.audience.AudienceRepository;
import io.argos.server.storage.postgres.alert.routing.RoutingRepository;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * What the team and user administration asks of alert notifications (ADR-0010 C-284 (7)):
 *
 * <ul>
 *   <li>{@link #policiesReferencingTeam} and {@link #policiesReferencingUser}: the notification
 *       policies that name a team or a user as a target; deleting such a team or user answers 409
 *       {@code invalid_state} with the detail {@code team: in_use} or {@code user: in_use} and the
 *       policy names in the message ({@link #checkTeamDeletable}, {@link #checkUserDeletable});
 *   <li>{@link #userDeleted}: a deleted user's subscriptions go with it;
 *   <li>{@link #audienceChanged}: routing reads the teams again at once.
 * </ul>
 */
@Component
public class NotificationReferences {

  /** Policy names a 409 message lists at most. */
  static final int MAX_NAMES = 10;

  private static final Logger LOG = LoggerFactory.getLogger(NotificationReferences.class);

  private final RoutingRepository routing;
  private final AudienceRepository people;
  private final AlertEngine engine;

  public NotificationReferences(
      RoutingRepository routing, AudienceRepository people, AlertEngine engine) {
    this.routing = routing;
    this.people = people;
    this.engine = engine;
  }

  /** The names of the notification policies that name the team, in position order. */
  public List<String> policiesReferencingTeam(UUID teamId) {
    return teamId == null ? List.of() : routing.policiesReferencingTeam(teamId);
  }

  /** The names of the notification policies that name the user, in position order. */
  public List<String> policiesReferencingUser(UUID userId) {
    return userId == null ? List.of() : routing.policiesReferencingUser(userId);
  }

  /**
   * Refuses deleting a team that notification policies name.
   *
   * @throws ApiException 409 {@code invalid_state}, detail {@code team: in_use}
   */
  public void checkTeamDeletable(UUID teamId) {
    List<String> names = policiesReferencingTeam(teamId);
    if (!names.isEmpty()) {
      throw inUse("team", names);
    }
  }

  /**
   * Refuses deleting a user that notification policies name.
   *
   * @throws ApiException 409 {@code invalid_state}, detail {@code user: in_use}
   */
  public void checkUserDeletable(UUID userId) {
    List<String> names = policiesReferencingUser(userId);
    if (!names.isEmpty()) {
      throw inUse("user", names);
    }
  }

  /** Deletes the subscriptions of a deleted user and lets routing read the people again. */
  public void userDeleted(UUID userId) {
    if (userId != null) {
      people.deleteSubscriptions(userId);
    }
    audienceChanged();
  }

  /**
   * Lets routing read the teams, members, services and subscriptions again at once (a team was
   * deleted or changed); otherwise it does within {@code AlertEngine.AUDIENCE_RELOAD_MS}.
   */
  public void audienceChanged() {
    try {
      engine.reloadAudience();
    } catch (IllegalStateException e) {
      LOG.debug("The alert audience was not reloaded: {}", e.getMessage());
    }
  }

  /** The 409 of a deletion that policies refer to. */
  static ApiException inUse(String field, List<String> names) {
    StringBuilder message = new StringBuilder("Notification policies name this ").append(field);
    message.append(": ");
    List<String> shown = names.size() > MAX_NAMES ? names.subList(0, MAX_NAMES) : names;
    message.append(String.join(", ", shown));
    if (names.size() > shown.size()) {
      message.append(" and ").append(names.size() - shown.size()).append(" more");
    }
    return new ApiException(ErrorCode.INVALID_STATE, message.toString()).detail(field, "in_use");
  }
}
