/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.embedded.aws;

import io.argos.server.integrations.IntegrationTarget;
import io.argos.server.integrations.TargetRules;
import io.argos.server.integrations.aws.AwsAuth;
import io.argos.server.integrations.aws.AwsFailure;
import io.argos.server.integrations.aws.AwsGateway.RdsEvent;
import io.argos.server.integrations.aws.AwsGatewayFactory.Access;
import io.argos.server.integrations.aws.AwsReasons;
import io.argos.server.integrations.aws.CloudWatchSource;
import io.argos.server.integrations.aws.CloudWatchTarget;
import io.argos.server.secrets.SecretUnavailableException;
import io.argos.server.storage.postgres.integrations.CloudWatchRepository;
import io.argos.server.storage.postgres.integrations.IntegrationTargetRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

/**
 * The CloudWatch runner's view of PostgreSQL: {@code integration_cloudwatch} joined with its
 * targets, the secret opened through {@link CloudWatchVault}, the RDS events in {@code dbm_events}.
 */
@Component
public class PostgresCloudWatchSource implements CloudWatchSource {

  private final CloudWatchRepository settings;
  private final IntegrationTargetRepository targets;
  private final CloudWatchVault vault;

  public PostgresCloudWatchSource(
      CloudWatchRepository settings, IntegrationTargetRepository targets, CloudWatchVault vault) {
    this.settings = settings;
    this.targets = targets;
    this.vault = vault;
  }

  @Override
  public List<CloudWatchTarget> targets() {
    Map<UUID, IntegrationTarget> byId = new HashMap<>();
    for (IntegrationTarget t : targets.list(TargetRules.MAX_TARGETS + 1)) {
      byId.put(t.id(), t);
    }
    List<CloudWatchTarget> out = new ArrayList<>();
    for (CloudWatchRepository.Stored s : settings.list()) {
      IntegrationTarget t = byId.get(s.settings().targetId());
      if (t != null) {
        out.add(new CloudWatchTarget(t, s.settings(), s.lastPointAt()));
      }
    }
    return out;
  }

  @Override
  public Access access(CloudWatchTarget target) {
    String region =
        target
            .region()
            .orElseThrow(() -> new AwsFailure(AwsReasons.CONFIGURATION, "no AWS region"));
    String secret = null;
    if (target.settings().auth() == AwsAuth.ACCESS_KEY) {
      CloudWatchRepository.Stored stored =
          settings
              .find(target.id())
              .orElseThrow(() -> new AwsFailure(AwsReasons.CONFIGURATION, "no settings"));
      String envelope = stored.secretEnvelope();
      if (envelope == null) {
        throw new AwsFailure(AwsReasons.AUTH_FAILED, "no secret access key stored");
      }
      try {
        secret = vault.open(target.id(), envelope);
      } catch (SecretUnavailableException e) {
        throw new AwsFailure(AwsReasons.SECRET_UNAVAILABLE, null);
      }
    }
    return new Access(
        region,
        target.settings().auth(),
        target.settings().accessKeyId(),
        secret,
        target.settings().roleArn(),
        target.settings().externalId());
  }

  @Override
  public void pointsWritten(UUID targetId, Instant newest) {
    settings.pointsWritten(targetId, newest);
  }

  @Override
  public @Nullable Instant lastEventAt(long entityId) {
    return settings.lastEventAt(entityId);
  }

  @Override
  public List<RdsEvent> storeEvents(
      long entityId, @Nullable Long clusterEntityId, List<RdsEvent> events) {
    return events.isEmpty() ? List.of() : settings.insertEvents(entityId, clusterEntityId, events);
  }
}
