/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * The CloudWatch settings of one monitored database (PostgreSQL {@code integration_cloudwatch},
 * V042). The secret access key is not here: only whether one is stored ({@link #secretSet}); the
 * server's {@code CloudWatchVault} opens it for the AWS client.
 *
 * @param targetId the integration target
 * @param enabled whether the runner polls CloudWatch for it
 * @param auth how credentials are obtained
 * @param accessKeyId the IAM access key id ({@link AwsAuth#ACCESS_KEY} only), else null
 * @param secretSet whether a secret access key is stored
 * @param roleArn a role assumed through STS before the calls, or null
 * @param externalId the external id of the assume-role call, or null
 * @param instanceIdentifier the DB instance identifier, or null to derive it from the host
 * @param intervalSeconds the poll interval (60 to 3600)
 * @param updatedAt the last change
 */
public record CloudWatchSettings(
    UUID targetId,
    boolean enabled,
    AwsAuth auth,
    @Nullable String accessKeyId,
    boolean secretSet,
    @Nullable String roleArn,
    @Nullable String externalId,
    @Nullable String instanceIdentifier,
    int intervalSeconds,
    Instant updatedAt) {

  /** The default (and smallest) poll interval: CloudWatch's resolution of the RDS metrics. */
  public static final int DEFAULT_INTERVAL_SECONDS = 60;

  /** The largest poll interval. */
  public static final int MAX_INTERVAL_SECONDS = 3600;

  public CloudWatchSettings {
    Objects.requireNonNull(targetId, "targetId");
    Objects.requireNonNull(auth, "auth");
    Objects.requireNonNull(updatedAt, "updatedAt");
  }

  /** The access key id with all but its last four characters hidden, or null. */
  public @Nullable String maskedKeyId() {
    return AwsRules.maskKeyId(accessKeyId);
  }
}
