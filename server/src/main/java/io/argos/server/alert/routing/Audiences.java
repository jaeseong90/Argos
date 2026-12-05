/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.routing;

import io.argos.server.alert.api.AlertNotification.Severity;
import io.argos.server.storage.postgres.alert.audience.AudienceRepository;
import io.argos.server.storage.postgres.alert.audience.AudienceRepository.SubscriptionRow;
import io.argos.server.storage.postgres.alert.audience.AudienceRepository.TeamRow;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Reads the teams and personal subscriptions into an {@link Audience} (ADR-0010 C-284). */
public final class Audiences {

  private Audiences() {}

  /** The current snapshot. */
  public static Audience load(AudienceRepository repository) {
    Map<UUID, Audience.Team> teams = new LinkedHashMap<>();
    for (TeamRow t : repository.teams()) {
      teams.put(
          t.id(),
          new Audience.Team(
              t.id(),
              t.name(),
              t.appIds(),
              t.appGroups(),
              t.members(),
              t.channels(),
              t.memberEmail(),
              severity(t.minSeverity()),
              t.includeResolved()));
    }
    List<Audience.Subscription> subscriptions = new ArrayList<>();
    for (SubscriptionRow s : repository.activeSubscriptions()) {
      Audience.SubscriptionKind kind = Audience.SubscriptionKind.of(s.kind());
      if (kind == null) {
        continue;
      }
      subscriptions.add(
          new Audience.Subscription(
              s.userId(),
              kind,
              s.appId(),
              s.appGroup(),
              severity(s.minSeverity()),
              s.includeResolved()));
    }
    return new Audience(teams, subscriptions);
  }

  /** The severity of a stored value ({@code critical}, else warn). */
  public static Severity severity(String wire) {
    return "critical".equals(wire) ? Severity.CRITICAL : Severity.WARN;
  }
}
