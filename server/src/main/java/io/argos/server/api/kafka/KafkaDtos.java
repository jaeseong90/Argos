/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.kafka;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Response bodies of {@code /api/v1/kafka/*} (docs/27 section 4). Cluster, broker, topic and group
 * names and host names come from the brokers or AWS: untrusted text, rendered as text only. A
 * figure the cluster's sources do not provide is null.
 */
final class KafkaDtos {

  private KafkaDtos() {}

  /** One cluster of the list. */
  record ClusterRow(
      @JsonProperty("entity_id") String entityId,
      @ArgosUntrusted String name,
      @ArgosUntrusted @Nullable String env,
      @Schema(
              description =
                  "admin_client: a cluster registered for the Kafka integration (Admin API);"
                      + " cloudwatch: AWS MSK metrics of the AWS integration")
          List<String> sources,
      @Schema(allowableValues = {"up", "down", "unknown", "pending", "disabled"}) String state,
      @Schema(description = "The reason code of the last failed poll") @Nullable String reason,
      @Nullable String hint,
      @JsonProperty("msk_cluster_arn") @ArgosUntrusted @Nullable String mskClusterArn,
      @JsonProperty("kafka_cluster_id") @ArgosUntrusted @Nullable String kafkaClusterId,
      @JsonProperty("brokers_up") @Nullable Integer brokersUp,
      @JsonProperty("brokers_expected") @Nullable Integer brokersExpected,
      @JsonProperty("controller_present") @Nullable Boolean controllerPresent,
      @JsonProperty("partitions_offline") @Nullable Integer partitionsOffline,
      @JsonProperty("partitions_under_replicated") @Nullable Integer partitionsUnderReplicated,
      @JsonProperty("partitions_under_min_isr") @Nullable Integer partitionsUnderMinIsr,
      @Nullable Integer topics,
      @Schema(description = "Watched topics whose inflow stopped (idle beyond their allowance)")
          @JsonProperty("topics_inflow_stopped")
          @Nullable Integer topicsInflowStopped,
      @JsonProperty("consumer_groups") @Nullable Integer consumerGroups,
      @JsonProperty("groups_stalled") @Nullable Integer groupsStalled,
      @JsonProperty("groups_inactive_with_lag") @Nullable Integer groupsInactiveWithLag,
      @Schema(description = "The largest estimated time lag of a consumer group, seconds")
          @JsonProperty("max_lag_seconds")
          @Nullable Double maxLagSeconds,
      @JsonProperty("last_poll_at") @Nullable Instant lastPollAt) {}

  /** The visible clusters. */
  record ClusterList(List<ClusterRow> clusters, boolean truncated) {}

  /** One broker. */
  record BrokerRow(
      @JsonProperty("entity_id") @Nullable String entityId,
      @JsonProperty("broker_id") @ArgosUntrusted String brokerId,
      @ArgosUntrusted @Nullable String host,
      @Nullable Integer port,
      @ArgosUntrusted @Nullable String rack,
      @Nullable Boolean up,
      @JsonProperty("last_seen") @Nullable Instant lastSeen,
      @Schema(description = "The host entity the broker runs on, when known")
          @JsonProperty("host_entity_id")
          @Nullable String hostEntityId,
      @Schema(description = "MSK (CloudWatch) only") @JsonProperty("cpu_user_percent")
          @Nullable Double cpuUserPercent,
      @Schema(description = "MSK (CloudWatch) only") @JsonProperty("disk_used_percent")
          @Nullable Double diskUsedPercent) {}

  /** One topic (Admin API only). */
  record TopicRow(
      @ArgosUntrusted String name,
      boolean internal,
      int partitions,
      @JsonProperty("partitions_offline") int partitionsOffline,
      @JsonProperty("partitions_under_replicated") int partitionsUnderReplicated,
      @Schema(description = "Null when min.insync.replicas could not be read")
          @JsonProperty("partitions_under_min_isr")
          @Nullable Integer partitionsUnderMinIsr,
      @JsonProperty("messages_in_per_sec") @Nullable Double messagesInPerSec,
      boolean watched,
      @JsonProperty("idle_seconds") @Nullable Double idleSeconds,
      @JsonProperty("max_idle_seconds") @Nullable Integer maxIdleSeconds,
      @JsonProperty("inflow_stopped") boolean inflowStopped) {}

  /** One consumer group of a cluster. */
  record GroupRow(
      @JsonProperty("entity_id") @Nullable String entityId,
      @JsonProperty("group_id") @ArgosUntrusted String groupId,
      @Schema(description = "Stable, Empty, Dead, PreparingRebalance, ... (Admin API only)")
          @ArgosUntrusted
          @Nullable String state,
      @Nullable Integer members,
      @Nullable Long lag,
      @JsonProperty("lag_seconds") @Nullable Double lagSeconds,
      @Nullable Boolean stalled,
      @JsonProperty("inactive_with_lag") @Nullable Boolean inactiveWithLag,
      @Schema(description = "The group's committed offsets could not be read")
          @JsonProperty("offsets_unavailable")
          boolean offsetsUnavailable,
      @Nullable Integer topics) {}

  /** One cluster with its brokers, topics and consumer groups. */
  record ClusterDetail(
      ClusterRow cluster,
      @JsonProperty("controller_id") @Nullable Integer controllerId,
      List<BrokerRow> brokers,
      List<TopicRow> topics,
      List<GroupRow> groups,
      @Schema(
              description =
                  "The cluster passed a collection limit (2,000 topics, 500 groups, 50,000"
                      + " partitions): only the first part is shown")
          @JsonProperty("limit_exceeded")
          boolean limitExceeded,
      @JsonProperty("snapshot_at") @Nullable Instant snapshotAt) {}

  /** The lag of a group on one topic. */
  record GroupTopicRow(
      @ArgosUntrusted String topic,
      @Nullable Integer partitions,
      @Nullable Long lag,
      @JsonProperty("lag_max") @Nullable Long lagMax,
      @JsonProperty("lag_seconds") @Nullable Double lagSeconds,
      @Schema(
              description =
                  "The lag is older than the end offsets kept (60 polls): lag_seconds is a lower"
                      + " bound")
          @JsonProperty("lag_seconds_lower_bound")
          boolean lagSecondsLowerBound,
      @Nullable Boolean stalled) {}

  /** One consumer group with its lag per topic. */
  record GroupDetail(
      GroupRow group,
      @JsonProperty("cluster_entity_id") String clusterEntityId,
      @JsonProperty("cluster_name") @ArgosUntrusted String clusterName,
      List<String> sources,
      List<GroupTopicRow> topics,
      @JsonProperty("snapshot_at") @Nullable Instant snapshotAt) {}
}
