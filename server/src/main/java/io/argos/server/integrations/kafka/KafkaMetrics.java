/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.kafka;

/**
 * The metric names of the Kafka integration (docs/27 section 2.2, the contract with the templates
 * and views). Topics are the series label {@value #TOPIC}.
 */
public final class KafkaMetrics {

  private KafkaMetrics() {}

  /** The series label of a topic. */
  public static final String TOPIC = "topic";

  /** Cluster: 1 when the metadata call succeeded, 0 when it failed. */
  public static final String CLUSTER_UP = "kafka_cluster_up";

  /** Cluster: brokers in the metadata. */
  public static final String BROKERS = "kafka_brokers";

  /** Cluster: brokers seen in the last 24 hours, or the operator's fixed count. */
  public static final String BROKERS_EXPECTED = "kafka_brokers_expected";

  /** Cluster: 1 when the metadata names a controller. */
  public static final String CONTROLLER_PRESENT = "kafka_controller_present";

  /** Cluster: partitions without a leader. */
  public static final String PARTITIONS_OFFLINE = "kafka_partitions_offline";

  /** Cluster: partitions with fewer in-sync replicas than replicas. */
  public static final String PARTITIONS_UNDER_REPLICATED = "kafka_partitions_under_replicated";

  /** Cluster: partitions with fewer in-sync replicas than the topic's min.insync.replicas. */
  public static final String PARTITIONS_UNDER_MIN_ISR = "kafka_partitions_under_min_isr";

  /** Cluster, label topic: counter of end offset increases. */
  public static final String TOPIC_MESSAGES_IN = "kafka_topic_messages_in";

  /** Cluster, label topic (watched topics only): seconds since the end offsets last grew. */
  public static final String TOPIC_IDLE_SECONDS = "kafka_topic_idle_seconds";

  /**
   * Cluster, label topic (watched topics only): 1 when the idle seconds reached the topic's allowed
   * stop (its own threshold of the inflow watch; an addition to docs/27 section 2.2).
   */
  public static final String TOPIC_INFLOW_STOPPED = "kafka_topic_inflow_stopped";

  /** Broker: 1 when a known broker is in the metadata. */
  public static final String BROKER_UP = "kafka_broker_up";

  /** Group, label topic: summed lag (end minus committed). */
  public static final String CONSUMER_LAG = "kafka_consumer_lag";

  /** Group, label topic: the largest partition lag. */
  public static final String CONSUMER_LAG_MAX = "kafka_consumer_lag_max";

  /** Group, label topic: estimated time lag in seconds. */
  public static final String CONSUMER_LAG_SECONDS = "kafka_consumer_lag_seconds";

  /** Group, label topic: counter of committed offset increases. */
  public static final String CONSUMER_MESSAGES_CONSUMED = "kafka_consumer_messages_consumed";

  /** Group, label topic: 1 when a partition with lag kept its committed offset for the window. */
  public static final String CONSUMER_STALLED = "kafka_consumer_stalled";

  /** Group: member count. */
  public static final String CONSUMER_GROUP_MEMBERS = "kafka_consumer_group_members";

  /** Group: 1 when it has no members (Empty, Dead) but lag. */
  public static final String CONSUMER_INACTIVE_WITH_LAG = "kafka_consumer_inactive_with_lag";
}
