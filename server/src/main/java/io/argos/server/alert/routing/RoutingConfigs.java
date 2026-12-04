/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.routing;

import io.argos.server.storage.postgres.alert.routing.RoutingRepository;
import io.argos.server.storage.postgres.alert.routing.RoutingRepository.InhibitionRow;
import io.argos.server.storage.postgres.alert.routing.RoutingRepository.PolicyRow;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Reads the stored policies and inhibition rules into a {@link RoutingConfig}. */
public final class RoutingConfigs {

  private static final Logger LOG = LoggerFactory.getLogger(RoutingConfigs.class);

  private RoutingConfigs() {}

  /**
   * The current configuration. A row whose stored spec no longer validates is skipped with a
   * warning (it cannot route anything it does not describe).
   */
  public static RoutingConfig load(RoutingRepository repository) {
    List<NotificationPolicy> policies = new ArrayList<>();
    for (PolicyRow row : repository.policies()) {
      NotificationPolicy p = policy(row);
      if (p != null) {
        policies.add(p);
      }
    }
    List<InhibitionRule> inhibitions = new ArrayList<>();
    for (InhibitionRow row : repository.inhibitions()) {
      InhibitionRule r = inhibition(row);
      if (r != null) {
        inhibitions.add(r);
      }
    }
    return new RoutingConfig(policies, inhibitions);
  }

  /** The policy of a row, or null when its spec is invalid. */
  public static NotificationPolicy policy(PolicyRow row) {
    try {
      return RoutingCodec.parseStoredPolicy(row.specJson()).toPolicy(row.id(), row.position());
    } catch (RuntimeException e) {
      LOG.warn("Notification policy {} has an invalid stored definition and is skipped", row.id());
      return null;
    }
  }

  /** The inhibition rule of a row, or null when its spec is invalid. */
  public static InhibitionRule inhibition(InhibitionRow row) {
    try {
      return RoutingCodec.parseStoredInhibition(row.specJson()).toRule(row.id());
    } catch (RuntimeException e) {
      LOG.warn("Inhibition rule {} has an invalid stored definition and is skipped", row.id());
      return null;
    }
  }
}
