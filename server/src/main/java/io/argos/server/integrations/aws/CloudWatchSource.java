/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws;

import io.argos.server.integrations.aws.AwsGateway.RdsEvent;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** Where the CloudWatch runner reads its targets and puts what is not a metric. */
public interface CloudWatchSource {

  /** Every target with CloudWatch settings (enabled or not). */
  List<CloudWatchTarget> targets();

  /**
   * The credentials of a target (the secret opened from its envelope).
   *
   * @throws AwsFailure {@code secret_unavailable} when the stored secret cannot be opened
   */
  AwsGatewayFactory.Access access(CloudWatchTarget target);

  /** Remembers the newest data point written for a target (best effort). */
  void pointsWritten(UUID targetId, Instant newest);

  /** The newest RDS event stored for an entity, or null. */
  @Nullable Instant lastEventAt(long entityId);

  /**
   * Stores RDS events of an entity (the instance, or the cluster for cluster events); the same
   * event twice is stored once.
   *
   * @param clusterEntityId the cluster of an instance's events, or null
   * @return the events that were new
   */
  List<RdsEvent> storeEvents(long entityId, @Nullable Long clusterEntityId, List<RdsEvent> events);
}
