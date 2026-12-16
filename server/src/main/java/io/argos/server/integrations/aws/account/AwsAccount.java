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

  /** {@code period}: 60 s for instances with detailed monitoring, else 300 s (the default). */
  public static final String PERIOD_AUTO = "auto";

  /** Every {@code period} value. */
  public static final List<String> PERIODS = List.of(PERIOD_AUTO, "60", "300");

  /** The CloudWatch agent namespace default ({@code ""} turns the agent metrics off). */
  public static final String DEFAULT_CWAGENT_NAMESPACE = "CWAgent";

  /** The settle time default (minutes, 1 to 15). */
  public static final int DEFAULT_SETTLE_MINUTES = 3;

  /** The services an endpoint override can name. */
  public static final List<String> ENDPOINT_SERVICES = List.of("monitoring", "ec2", "sts", "kafka");

  /**
   * One entry of the extra CloudWatch metrics (docs/27 section 3.1 item 8.5).
   *
   * @param namespace the CloudWatch namespace ({@code AWS/ApplicationELB}, a custom one)
   * @param metric the CloudWatch metric name
   * @param stat Average, Sum, Minimum, Maximum, SampleCount or a percentile p50 to p99.9
   * @param dimensions dimension name to value, {@code *} for any value (at most 10)
   * @param resourceDimension the dimension whose value names the {@code aws_resource} entity, or
   *     null
   * @param perSecond a Sum divided by the period
   * @param period 60 or 300 seconds
   * @param name the stored metric name instead of {@code aws_cw_<namespace>_<metric>}, or null
   */
  public record ExtraMetric(
      String namespace,
      String metric,
      String stat,
      Map<String, String> dimensions,
      @Nullable String resourceDimension,
      boolean perSecond,
      int period,
      @Nullable String name) {
    public ExtraMetric {
      Objects.requireNonNull(namespace, "namespace");
      Objects.requireNonNull(metric, "metric");
      Objects.requireNonNull(stat, "stat");
      dimensions = Map.copyOf(dimensions);
    }
  }

  /**
   * An endpoint override of one service (a VPC interface endpoint).
   *
   * @param service {@code monitoring}, {@code ec2}, {@code sts} or {@code kafka}
   * @param region the region it applies to, or null for every region of the connection
   * @param url an https URL without path whose host ends with an AWS domain
   */
  public record Endpoint(String service, @Nullable String region, String url) {
    public Endpoint {
      Objects.requireNonNull(service, "service");
      Objects.requireNonNull(url, "url");
    }
  }

  /**
   * The CloudWatch depth of a connection (ADR-0011 C-347, docs/27 section 3.1 item 8).
   *
   * @param period {@link #PERIOD_AUTO}, {@code 60} or {@code 300}
   * @param settleMinutes how long after the end of its period a point is complete (1 to 15)
   * @param cwagentNamespace the CloudWatch agent namespace, {@code ""} when off
   * @param extraMetrics the extra CloudWatch metrics (at most 50)
   * @param importTags whether the EC2 tags become host tags
   * @param excludeTagKeys tag key globs never imported (at most 50)
   * @param endpoints the endpoint overrides
   * @param teams the teams that see the connection's {@code aws_resource} entities
   */
  public record Depth(
      String period,
      int settleMinutes,
      String cwagentNamespace,
      List<ExtraMetric> extraMetrics,
      boolean importTags,
      List<String> excludeTagKeys,
      List<Endpoint> endpoints,
      List<UUID> teams) {

    /** The defaults of a connection saved before C-347. */
    public static final Depth DEFAULTS =
        new Depth(
            PERIOD_AUTO,
            DEFAULT_SETTLE_MINUTES,
            DEFAULT_CWAGENT_NAMESPACE,
            List.of(),
            true,
            List.of(),
            List.of(),
            List.of());

    public Depth {
      Objects.requireNonNull(period, "period");
      Objects.requireNonNull(cwagentNamespace, "cwagentNamespace");
      extraMetrics = List.copyOf(extraMetrics);
      excludeTagKeys = List.copyOf(excludeTagKeys);
      endpoints = List.copyOf(endpoints);
      teams = List.copyOf(teams);
    }

    /** Whether the CloudWatch agent metrics are collected. */
    public boolean cwagent() {
      return !cwagentNamespace.isEmpty();
    }

    /** The override of a service in a region (a region entry wins over an all-regions one). */
    public @Nullable String endpoint(String service, String region) {
      String all = null;
      for (Endpoint e : endpoints) {
        if (!e.service().equals(service)) {
          continue;
        }
        if (region.equals(e.region())) {
          return e.url();
        }
        if (e.region() == null) {
          all = e.url();
        }
      }
      return all;
    }
  }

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
   * @param depth the CloudWatch depth settings (ADR-0011 C-347)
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
      double monthlyCostLimitUsd,
      Depth depth) {

    public Settings {
      regions = List.copyOf(regions);
      services = Set.copyOf(services);
      ec2TagFilters = Map.copyOf(ec2TagFilters);
      flowWatchClusters = List.copyOf(flowWatchClusters);
      Objects.requireNonNull(depth, "depth");
    }

    /** Settings with the default CloudWatch depth. */
    public Settings(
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
      this(
          regions,
          services,
          ec2TagFilters,
          envTag,
          teamTag,
          nameTag,
          flowWatchClusters,
          statusIntervalSeconds,
          cloudWatchIntervalSeconds,
          monthlyCostLimitUsd,
          Depth.DEFAULTS);
    }

    /** The same settings with another depth. */
    public Settings withDepth(Depth newDepth) {
      return new Settings(
          regions,
          services,
          ec2TagFilters,
          envTag,
          teamTag,
          nameTag,
          flowWatchClusters,
          statusIntervalSeconds,
          cloudWatchIntervalSeconds,
          monthlyCostLimitUsd,
          newDepth);
    }

    /** Whether a service is on. */
    public boolean has(String service) {
      return services.contains(service);
    }
  }
}
