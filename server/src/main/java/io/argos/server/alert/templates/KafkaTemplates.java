/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.templates;

import io.argos.server.alert.rule.RuleSpec.Condition;
import io.argos.server.alert.rule.RuleSpec.Operator;
import io.argos.server.alert.templates.DefaultTemplates.Template;
import io.argos.server.metricstore.api.Aggregation;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * The Kafka templates over the kafka_ (Kafka AdminClient, docs/27 section 3.2) metrics (ADR-0011
 * C-333, C-335, docs/27 section 2.3: kafka_*), built with {@link InfraTemplateParts#one}. Owned by
 * the INFRA-KAFKA lane.
 *
 * <p>Aggregations: the presence signals (cluster reachable, broker up, controller present) take the
 * largest value of the window for each series, so one late poll does not fire them, except
 * kafka_cluster_unreachable which keeps docs/27's average; the partition counts take the smallest
 * value of the window (a problem in every poll of the window); stall and inflow stopped take the
 * largest value. Consumer lag takes the last value of a 1-minute window held for 5 minutes
 * (ADR-0011 C-341 (2)): the largest value of a 5-minute window kept a lag that had cleared and
 * fired after it. kafka_topic_inflow_stopped is 1 when a watched topic has been idle for at least
 * its own allowed idle seconds (each topic has its own limit, so the rule needs no threshold).
 * Across the series of a group the worst one counts. The groups are entity tags ({@code
 * kafka_cluster}, {@code kafka_broker}, {@code consumer_group}) and the series label {@code topic}.
 */
public final class KafkaTemplates {

  public static final String CLUSTER_UNREACHABLE = "kafka_cluster_unreachable";
  public static final String BROKER_DOWN = "kafka_broker_down";
  public static final String NO_CONTROLLER = "kafka_no_controller";
  public static final String OFFLINE_PARTITIONS = "kafka_offline_partitions";
  public static final String UNDER_REPLICATED = "kafka_under_replicated";
  public static final String UNDER_MIN_ISR = "kafka_under_min_isr";
  public static final String CONSUMER_LAG = "kafka_consumer_lag";
  public static final String CONSUMER_STALLED = "kafka_consumer_stalled";
  public static final String CONSUMER_NO_MEMBERS = "kafka_consumer_no_members";
  public static final String TOPIC_INFLOW_STOPPED = "kafka_topic_inflow_stopped";

  private static final List<String> CLUSTER = List.of("kafka_cluster");
  private static final List<String> BROKER = List.of("kafka_cluster", "kafka_broker");
  private static final List<String> GROUP_TOPIC =
      List.of("kafka_cluster", "consumer_group", "topic");
  private static final List<String> GROUP = List.of("kafka_cluster", "consumer_group");
  private static final List<String> TOPIC = List.of("kafka_cluster", "topic");
  private static final Duration ZERO = Duration.ZERO;
  private static final Duration ONE = Duration.ofMinutes(1);
  private static final Duration TWO = Duration.ofMinutes(2);
  private static final Duration THREE = Duration.ofMinutes(3);
  private static final Duration FIVE = Duration.ofMinutes(5);
  private static final Duration TEN = Duration.ofMinutes(10);

  private KafkaTemplates() {}

  /** Every template, in docs/27 section 2.3 order. */
  public static List<Template> all() {
    return List.of(
        InfraTemplateParts.one(
            CLUSTER_UNREACHABLE,
            "Kafka cluster unreachable",
            "kafka_cluster_up",
            Map.of(),
            Aggregation.AVG,
            Aggregation.MIN,
            CLUSTER,
            TWO,
            TWO,
            new Condition(Operator.LT, null, 1.0),
            null,
            true),
        InfraTemplateParts.one(
            BROKER_DOWN,
            "Kafka broker down",
            "kafka_broker_up",
            Map.of(),
            Aggregation.MAX,
            Aggregation.MIN,
            BROKER,
            TWO,
            ONE,
            new Condition(Operator.LT, null, 1.0),
            null,
            true),
        InfraTemplateParts.one(
            NO_CONTROLLER,
            "Kafka has no controller",
            "kafka_controller_present",
            Map.of(),
            Aggregation.MAX,
            Aggregation.MIN,
            CLUSTER,
            ONE,
            ONE,
            new Condition(Operator.LT, null, 1.0),
            null,
            true),
        InfraTemplateParts.one(
            OFFLINE_PARTITIONS,
            "Kafka offline partitions",
            "kafka_partitions_offline",
            Map.of(),
            Aggregation.MIN,
            Aggregation.MAX,
            CLUSTER,
            ONE,
            ONE,
            new Condition(Operator.GTE, null, 1.0),
            null,
            true),
        InfraTemplateParts.one(
            UNDER_REPLICATED,
            "Kafka under-replicated partitions",
            "kafka_partitions_under_replicated",
            Map.of(),
            Aggregation.MIN,
            Aggregation.MAX,
            CLUSTER,
            FIVE,
            TEN,
            new Condition(Operator.GTE, 1.0, null),
            null,
            false),
        InfraTemplateParts.one(
            UNDER_MIN_ISR,
            "Kafka partitions under min ISR",
            "kafka_partitions_under_min_isr",
            Map.of(),
            Aggregation.MIN,
            Aggregation.MAX,
            CLUSTER,
            TWO,
            TWO,
            new Condition(Operator.GTE, null, 1.0),
            null,
            true),
        InfraTemplateParts.one(
            CONSUMER_LAG,
            "Consumer lag high",
            "kafka_consumer_lag_seconds",
            Map.of(),
            Aggregation.LAST,
            Aggregation.MAX,
            GROUP_TOPIC,
            ONE,
            FIVE,
            new Condition(Operator.GTE, 300.0, 900.0),
            null,
            false),
        InfraTemplateParts.one(
            CONSUMER_STALLED,
            "Consumer stalled",
            "kafka_consumer_stalled",
            Map.of(),
            Aggregation.MAX,
            Aggregation.MAX,
            GROUP_TOPIC,
            ONE,
            TWO,
            new Condition(Operator.GTE, null, 1.0),
            null,
            true),
        InfraTemplateParts.one(
            CONSUMER_NO_MEMBERS,
            "Consumer group stopped with lag",
            "kafka_consumer_inactive_with_lag",
            Map.of(),
            Aggregation.MIN,
            Aggregation.MAX,
            GROUP,
            TWO,
            THREE,
            new Condition(Operator.GTE, null, 1.0),
            null,
            true),
        InfraTemplateParts.one(
            TOPIC_INFLOW_STOPPED,
            "Topic inflow stopped",
            "kafka_topic_inflow_stopped",
            Map.of(),
            Aggregation.MAX,
            Aggregation.MAX,
            TOPIC,
            ONE,
            ZERO,
            new Condition(Operator.GTE, null, 1.0),
            null,
            true));
  }
}
