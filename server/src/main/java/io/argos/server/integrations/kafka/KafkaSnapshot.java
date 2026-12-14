/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.kafka;

import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * What the last successful poll of a cluster saw (in memory, for the Kafka views of docs/27 section
 * 4): brokers, topics with their partition health and inflow, consumer groups with their lag. The
 * metrics keep the history; this is the current state only.
 *
 * @param at when the poll started
 * @param kafkaClusterId the Kafka cluster id, or null
 * @param controllerId the controller broker id, or -1 for none
 * @param brokers the brokers seen now or in the last 24 hours
 * @param expectedBrokers the expected broker count
 * @param topics the topics read, by name (internal topics included)
 * @param groups the consumer groups read, by id
 * @param limitExceeded whether some topics, partitions or groups were not read (caps)
 */
public record KafkaSnapshot(
    Instant at,
    @Nullable String kafkaClusterId,
    int controllerId,
    List<Broker> brokers,
    int expectedBrokers,
    List<Topic> topics,
    List<Group> groups,
    boolean limitExceeded) {

  /** Copies the lists. */
  public KafkaSnapshot {
    brokers = List.copyOf(brokers);
    topics = List.copyOf(topics);
    groups = List.copyOf(groups);
  }

  /**
   * One broker.
   *
   * @param id the broker id
   * @param entityId its entity
   * @param host the advertised host, or null when it is not in the metadata now
   * @param port the advertised port, or 0
   * @param rack the rack, or null
   * @param up whether it is in the metadata now
   * @param lastSeen when it was last in the metadata
   */
  public record Broker(
      int id,
      long entityId,
      @Nullable String host,
      int port,
      @Nullable String rack,
      boolean up,
      Instant lastSeen) {}

  /**
   * One topic.
   *
   * @param name the name
   * @param internal whether Kafka marks it internal
   * @param partitions the partition count
   * @param offline partitions without a leader
   * @param underReplicated partitions with fewer in-sync replicas than replicas
   * @param underMinIsr partitions with fewer in-sync replicas than {@code min.insync.replicas}, or
   *     -1 when that is unknown
   * @param messagesInPerSecond the end offset increase per second since the previous poll, or null
   *     on the first poll
   * @param watched whether the inflow watch covers it
   * @param idleSeconds seconds since its end offsets last grew (watched topics only), or null
   * @param maxIdleSeconds the allowed stop of a watched topic, or 0
   */
  public record Topic(
      String name,
      boolean internal,
      int partitions,
      int offline,
      int underReplicated,
      int underMinIsr,
      @Nullable Double messagesInPerSecond,
      boolean watched,
      @Nullable Double idleSeconds,
      int maxIdleSeconds) {}

  /**
   * One consumer group.
   *
   * @param groupId the group id
   * @param entityId its entity, or null when its identity is too long for the catalog
   * @param state the state ({@code Stable}, {@code Empty}, {@code Dead} ...), or null when unknown
   * @param members the member count, or -1 when unknown
   * @param lag the summed lag over its topics
   * @param lagSeconds the largest estimated time lag of its topics
   * @param inactiveWithLag whether it has no members but lag
   * @param offsetsUnavailable whether its committed offsets could not be read
   * @param topics its topics
   */
  public record Group(
      String groupId,
      @Nullable Long entityId,
      @Nullable String state,
      int members,
      long lag,
      double lagSeconds,
      boolean inactiveWithLag,
      boolean offsetsUnavailable,
      List<GroupTopic> topics) {

    /** Copies the list. */
    public Group {
      topics = List.copyOf(topics);
    }

    /** Whether any of its topics is stalled. */
    public boolean stalled() {
      return topics.stream().anyMatch(GroupTopic::stalled);
    }
  }

  /**
   * One topic of a consumer group.
   *
   * @param topic the topic
   * @param partitions the partitions with a committed offset
   * @param lag the summed lag (end minus committed)
   * @param lagMax the largest partition lag
   * @param lagSeconds the estimated time lag (the largest of its partitions)
   * @param lagSecondsLowerBound whether a position is older than the end offset history (the true
   *     lag is longer)
   * @param stalled whether a partition with lag kept its committed offset for the stall window
   */
  public record GroupTopic(
      String topic,
      int partitions,
      long lag,
      long lagMax,
      double lagSeconds,
      boolean lagSecondsLowerBound,
      boolean stalled) {}
}
