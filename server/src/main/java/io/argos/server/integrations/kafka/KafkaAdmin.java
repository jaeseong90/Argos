/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.kafka;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * The read-only view of one Kafka cluster the collector needs (docs/27 section 3.2.2, SEC-140): the
 * metadata, partitions, end offsets, consumer group offsets and members, and the topics' {@code
 * min.insync.replicas}. There is deliberately no call that reads or writes records or changes
 * offsets, groups, topics or configurations.
 *
 * <p>Every call waits at most the request timeout of the implementation and throws {@link
 * KafkaFailure} with a reason of {@link KafkaReasons}. Not thread-safe for concurrent polls of the
 * same cluster (the runner polls a cluster on one thread at a time); {@link #close()} may come from
 * another thread.
 */
public interface KafkaAdmin extends AutoCloseable {

  /** The brokers, the controller and the cluster id ({@code DescribeCluster}). */
  ClusterInfo describeCluster();

  /** The topics, internal topics included ({@code Metadata}). */
  List<TopicListing> listTopics();

  /**
   * The partitions of the topics ({@code Metadata}); topics that vanished meanwhile are left out.
   */
  Map<String, TopicInfo> describeTopics(Collection<String> topics);

  /**
   * The latest (end) offsets ({@code ListOffsets}); partitions without a leader or that failed are
   * left out.
   */
  Map<Tp, Long> endOffsets(Collection<Tp> partitions);

  /** The consumer groups ({@code ListGroups} of type consumer). */
  List<GroupListing> listConsumerGroups();

  /**
   * The committed offsets of each group ({@code OffsetFetch}); a group that failed is left out and
   * named in {@link GroupOffsets#failed()}.
   */
  GroupOffsets groupOffsets(Collection<String> groupIds);

  /** The state and members of each group ({@code DescribeGroups}); failed groups are left out. */
  Map<String, GroupDescription> describeGroups(Collection<String> groupIds);

  /**
   * The effective {@code min.insync.replicas} of each topic ({@code DescribeConfigs}); topics that
   * failed are left out.
   */
  Map<String, Integer> minInSyncReplicas(Collection<String> topics);

  /** Closes the connections (never throws). */
  @Override
  void close();

  /**
   * The cluster metadata.
   *
   * @param clusterId the Kafka cluster id ({@code cluster.id}), or null when the brokers do not
   *     tell
   * @param controllerId the controller the brokers name, or -1 for none
   * @param brokers the brokers of the metadata
   */
  record ClusterInfo(@Nullable String clusterId, int controllerId, List<BrokerInfo> brokers) {
    /** Copies the list. */
    public ClusterInfo {
      brokers = List.copyOf(brokers);
    }
  }

  /**
   * One broker.
   *
   * @param id the broker id
   * @param host the advertised host
   * @param port the advertised port
   * @param rack the rack, or null
   */
  record BrokerInfo(int id, String host, int port, @Nullable String rack) {}

  /**
   * One topic of the listing.
   *
   * @param name the name
   * @param internal whether Kafka marks it internal ({@code __consumer_offsets} ...)
   */
  record TopicListing(String name, boolean internal) {}

  /**
   * One topic.
   *
   * @param name the name
   * @param internal whether Kafka marks it internal ({@code __consumer_offsets} ...)
   * @param partitions its partitions
   */
  record TopicInfo(String name, boolean internal, List<PartitionInfo> partitions) {
    /** Copies the list. */
    public TopicInfo {
      partitions = List.copyOf(partitions);
    }
  }

  /**
   * One partition.
   *
   * @param partition the partition number
   * @param leader the leader broker id, or -1 when it has none (offline)
   * @param replicas the replica count
   * @param inSync the in-sync replica count
   */
  record PartitionInfo(int partition, int leader, int replicas, int inSync) {}

  /**
   * A topic partition.
   *
   * @param topic the topic
   * @param partition the partition
   */
  record Tp(String topic, int partition) {
    /** Checks the topic. */
    public Tp {
      Objects.requireNonNull(topic, "topic");
    }
  }

  /**
   * One consumer group of the listing.
   *
   * @param groupId the group id
   * @param state the state ({@code Stable}, {@code Empty}, {@code Dead} ...), or null when unknown
   */
  record GroupListing(String groupId, @Nullable String state) {}

  /**
   * The committed offsets of groups.
   *
   * @param offsets group id to partition to committed offset (partitions without a commit left out)
   * @param failed group ids whose offsets could not be read, with the reason
   */
  record GroupOffsets(Map<String, Map<Tp, Long>> offsets, Map<String, String> failed) {
    /** Copies the maps. */
    public GroupOffsets {
      offsets = Map.copyOf(offsets);
      failed = Map.copyOf(failed);
    }
  }

  /**
   * The description of one group.
   *
   * @param groupId the group id
   * @param state the state ({@code Stable}, {@code Empty}, {@code Dead} ...)
   * @param members the member count
   */
  record GroupDescription(String groupId, String state, int members) {}
}
