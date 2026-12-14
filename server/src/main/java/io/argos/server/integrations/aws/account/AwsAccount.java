/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws.account;

import io.argos.server.integrations.aws.AwsAuth;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * One AWS account connection of the EC2 and MSK collection (docs/27 section 3.1.1, {@code
 * aws_accounts}). The secret access key is not part of it: the runner asks {@link
 * AwsAccountSource#access} for it right before it opens the clients.
 *
 * @param id the connection
 * @param name its name (operator text)
 * @param enabled whether it is polled
 * @param auth how credentials are obtained
 * @param accessKeyId the access key id ({@link AwsAuth#ACCESS_KEY}), else null
 * @param secretStored whether a secret access key envelope is stored
 * @param roleArn a role to assume, or null
 * @param externalId the external id of the assume-role call, or null
 * @param settings what is collected and how often
 * @param updatedAt the last change (a change reopens the clients)
 */
public record AwsAccount(
    UUID id,
    String name,
    boolean enabled,
    AwsAuth auth,
    @Nullable String accessKeyId,
    boolean secretStored,
    @Nullable String roleArn,
    @Nullable String externalId,
    Settings settings,
    Instant updatedAt) {

  public AwsAccount {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(auth, "auth");
    Objects.requireNonNull(settings, "settings");
    Objects.requireNonNull(updatedAt, "updatedAt");
  }

  /** The EC2 service key. */
  public static final String EC2 = "ec2";

  /** The MSK service key. */
  public static final String MSK = "msk";

  /**
   * The entity tag of a flow-watched MSK cluster ({@code true}); the {@code msk_inflow_stopped}
   * template filters on it (docs/27 section 3.1.4).
   */
  public static final String FLOW_WATCH_TAG = "flow_watch";

  /** Every service key, in display order. */
  public static final List<String> SERVICES = List.of(EC2, MSK);

  /** The status interval default (seconds; EC2 status checks and MSK cluster state). */
  public static final int DEFAULT_STATUS_INTERVAL = 60;

  /** The CloudWatch interval default (seconds). */
  public static final int DEFAULT_CLOUDWATCH_INTERVAL = 300;

  /** The monthly CloudWatch cost cap default (USD). */
  public static final double DEFAULT_MONTHLY_COST_LIMIT = 50.0;

  /**
   * What an account collects.
   *
   * @param regions the AWS regions (1 to 10)
   * @param services {@link #EC2} and/or {@link #MSK}
   * @param ec2TagFilters EC2 discovery: only instances having every tag key with this value
   * @param envTag the EC2 tag key whose value is the entity's env, or null
   * @param teamTag the EC2 tag key whose value names the Argos team the host is assigned to, or
   *     null
   * @param nameTag the EC2 tag key whose value is the entity's display name, or null
   * @param flowWatchClusters the MSK cluster names whose total inflow is watched
   * @param statusIntervalSeconds EC2 status checks and MSK cluster state (60 to 3600)
   * @param cloudWatchIntervalSeconds CloudWatch polls (60 to 3600)
   * @param monthlyCostLimitUsd the monthly CloudWatch cost a save or a poll may not exceed
   */
  public record Settings(
      List<String> regions,
      Set<String> services,
      Map<String, String> ec2TagFilters,
      @Nullable String envTag,
      @Nullable String teamTag,
      @Nullable String nameTag,
      List<String> flowWatchClusters,
      int statusIntervalSeconds,
      int cloudWatchIntervalSeconds,
      double monthlyCostLimitUsd) {

    public Settings {
      regions = List.copyOf(regions);
      services = Set.copyOf(services);
      ec2TagFilters = Map.copyOf(ec2TagFilters);
      flowWatchClusters = List.copyOf(flowWatchClusters);
    }

    /** Whether a service is on. */
    public boolean has(String service) {
      return services.contains(service);
    }
  }
}
