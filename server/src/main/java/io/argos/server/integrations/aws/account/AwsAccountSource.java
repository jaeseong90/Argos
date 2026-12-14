/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws.account;

import io.argos.server.integrations.aws.AwsFailure;
import io.argos.server.integrations.aws.AwsGatewayFactory;
import java.util.List;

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
}
