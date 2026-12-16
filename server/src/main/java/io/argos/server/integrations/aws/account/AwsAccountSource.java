/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws.account;

import io.argos.server.integrations.aws.AwsFailure;
import io.argos.server.integrations.aws.AwsGatewayFactory;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Where the account runner reads its connections and puts what is not an entity or a metric. */
public interface AwsAccountSource {

  /** Every account connection (enabled or not). */
  List<AwsAccount> accounts();

  /**
   * The credentials of an account in a region (the secret opened from its envelope).
   *
   * @throws AwsFailure {@code secret_unavailable} when the stored secret cannot be opened
   */
  AwsGatewayFactory.Access access(AwsAccount account, String region);

  /**
   * Assigns a host entity to the Argos team of this name when the host has no team yet (the
   * account's team tag mapping); an unknown team name is ignored.
   *
   * @return whether the host was assigned
   */
  boolean assignTeam(long entityId, String teamName);

  /**
   * Makes the teams of an {@code aws_resource} entity those of its account connection (ADR-0011
   * C-347; none: only administrators and users who see every entity see it).
   *
   * @return whether the teams changed
   */
  default boolean assignTeams(long entityId, Set<UUID> teams) {
    return false;
  }
}
