/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws.account;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * What the account runner last saw of the EC2 instances and MSK clusters (docs/27 section 4: the
 * inventory facts of the EC2 and MSK views). Kept in memory: a restart fills it again within one
 * status interval.
 */
public final class AwsInventory {
  private AwsInventory() {}

  /**
   * An EC2 instance.
   *
   * @param entityId its host entity
   * @param accountId the account connection
   * @param region its region
   * @param instanceId {@code i-...}
   * @param name its display name (the mapped name tag, else the private DNS name, else the id)
   * @param state the instance state, or {@code archived} 24 hours after it terminated
   * @param instanceType its type
   * @param availabilityZone its zone
   * @param privateDnsName its private DNS name
   * @param launchTime when it was launched
   * @param systemCheck the system status check, or null before the first status call
   * @param instanceCheck the instance status check, or null
   * @param ebsCheck the attached EBS status check, or null
   * @param scheduledEvents the pending scheduled events (code and earliest start)
   * @param tags the mapped tags (env, team, name keys of the account) and, when the account imports
   *     tags, the imported ones (ADR-0011 C-347: at most 50, keys 128 and values 256 characters)
   * @param seenAt when it was last listed
   * @param period the CloudWatch period of its metrics (60 with detailed monitoring and period
   *     {@code auto}, else the account's)
   */
  public record Ec2Fact(
      long entityId,
      UUID accountId,
      String region,
      String instanceId,
      String name,
      String state,
      @Nullable String instanceType,
      @Nullable String availabilityZone,
      @Nullable String privateDnsName,
      @Nullable Instant launchTime,
      @Nullable String systemCheck,
      @Nullable String instanceCheck,
      @Nullable String ebsCheck,
      List<AwsAccountGateway.Ec2Event> scheduledEvents,
      Map<String, String> tags,
      Instant seenAt,
      int period) {
    public Ec2Fact {
      scheduledEvents = List.copyOf(scheduledEvents);
      tags = Map.copyOf(tags);
    }
  }

  /**
   * An MSK cluster.
   *
   * @param entityId its kafka_cluster entity
   * @param accountId the account connection
   * @param region its region
   * @param cluster the facts AWS gave
   * @param brokers its broker ids
   * @param consumerGroups consumer groups with lag metrics
   * @param flowWatched whether its total inflow is watched
   * @param seenAt when it was last listed
   */
  public record MskFact(
      long entityId,
      UUID accountId,
      String region,
      AwsAccountGateway.MskCluster cluster,
      List<Integer> brokers,
      int consumerGroups,
      boolean flowWatched,
      Instant seenAt) {
    public MskFact {
      brokers = List.copyOf(brokers);
    }
  }
}
