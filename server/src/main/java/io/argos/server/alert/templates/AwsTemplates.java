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
 * The AWS templates over the {@code aws_ec2_*} and {@code aws_msk_*} metrics of an AWS account
 * connection (ADR-0011 C-333, C-334, docs/27 sections 2.2, 2.3 and 3.1), built with {@link
 * InfraTemplateParts#one}: manual, server scope, rule label {@code infra=<key>}. The outage
 * templates (status check failed, MSK cluster not active, no active controller, offline partitions,
 * partitions under the minimum in-sync replicas, inflow stopped) declare an incident on a critical
 * firing. The default inhibition rules (V047) let a cluster that is not active hold the other MSK
 * alerts of the same {@code kafka_cluster}. Owned by the INFRA-AWS lane.
 *
 * <p>ADR-0011 C-347 (docs/27 section 3.1 item 8): {@link #EC2_DISK_FULL} (CloudWatch agent disk use
 * per path, declares an incident) and {@link #EC2_MEMORY_HIGH} (agent memory use) are held by the
 * default host inhibition like the other EC2 templates (V055); {@link #AWS_COLLECTION_FAILING}
 * tells that a connection's collection item has failed for 15 minutes (expired credentials, a
 * revoked permission, the cost cap).
 */
public final class AwsTemplates {

  public static final String EC2_STATUS_CHECK_FAILED = "ec2_status_check_failed";
  public static final String EC2_NOT_RUNNING = "ec2_not_running";
  public static final String EC2_SCHEDULED_EVENT = "ec2_scheduled_event";
  public static final String EC2_CPU = "ec2_cpu";
  public static final String EC2_CPU_CREDIT = "ec2_cpu_credit";
  public static final String MSK_CLUSTER_NOT_ACTIVE = "msk_cluster_not_active";
  public static final String MSK_NO_ACTIVE_CONTROLLER = "msk_no_active_controller";
  public static final String MSK_OFFLINE_PARTITIONS = "msk_offline_partitions";
  public static final String MSK_UNDER_REPLICATED = "msk_under_replicated";
  public static final String MSK_UNDER_MIN_ISR = "msk_under_min_isr";
  public static final String MSK_DISK_USED = "msk_disk_used";
  public static final String MSK_CPU = "msk_cpu";
  public static final String MSK_CONSUMER_LAG = "msk_consumer_lag";
  public static final String MSK_INFLOW_STOPPED = "msk_inflow_stopped";
  public static final String EC2_DISK_FULL = "ec2_disk_full";
  public static final String EC2_MEMORY_HIGH = "ec2_memory_high";
  public static final String AWS_COLLECTION_FAILING = "aws_collection_failing";

  /**
   * The entity tag of an MSK cluster whose inflow is watched (the account's flow-watch cluster
   * names): its brokers inherit it, so {@link #MSK_INFLOW_STOPPED} sums the cluster and broker
   * series of watched clusters only.
   */
  public static final String FLOW_WATCH_TAG = "flow_watch";

  private static final List<String> HOST = List.of("host");
  private static final List<String> HOST_PATH = List.of("host", "path");
  private static final List<String> COLLECTION = List.of("aws_resource", "connection", "item");
  private static final List<String> CLUSTER = List.of("kafka_cluster");
  private static final List<String> BROKER = List.of("kafka_cluster", "kafka_broker");

  private AwsTemplates() {}

  /** Every template, in docs/27 section 2.3 order. */
  public static List<Template> all() {
    return List.of(
        InfraTemplateParts.one(
            EC2_STATUS_CHECK_FAILED,
            "EC2 status check failed",
            "aws_ec2_status_check_failed",
            Map.of(),
            Aggregation.MAX,
            Aggregation.MAX,
            HOST,
            Duration.ofMinutes(2),
            Duration.ofMinutes(2),
            new Condition(Operator.GTE, null, 1.0),
            null,
            true),
        InfraTemplateParts.one(
            EC2_NOT_RUNNING,
            "EC2 instance not running",
            "aws_ec2_running",
            Map.of(),
            Aggregation.MAX,
            Aggregation.MIN,
            HOST,
            Duration.ofMinutes(2),
            Duration.ofMinutes(2),
            new Condition(Operator.LT, 1.0, null),
            null,
            false),
        InfraTemplateParts.one(
            EC2_SCHEDULED_EVENT,
            "EC2 scheduled event",
            "aws_ec2_scheduled_events",
            Map.of(),
            Aggregation.MAX,
            Aggregation.MAX,
            HOST,
            Duration.ofMinutes(5),
            Duration.ZERO,
            new Condition(Operator.GTE, 1.0, null),
            null,
            false),
        InfraTemplateParts.one(
            EC2_CPU,
            "EC2 CPU high",
            "aws_ec2_cpu_utilization",
            Map.of(),
            Aggregation.AVG,
            Aggregation.MAX,
            HOST,
            Duration.ofMinutes(15),
            Duration.ofMinutes(15),
            new Condition(Operator.GTE, 90.0, 95.0),
            null,
            false),
        InfraTemplateParts.one(
            EC2_CPU_CREDIT,
            "EC2 CPU credits low",
            "aws_ec2_cpu_credit_balance",
            Map.of(),
            Aggregation.MIN,
            Aggregation.MIN,
            HOST,
            Duration.ofMinutes(15),
            Duration.ofMinutes(15),
            new Condition(Operator.LTE, 20.0, 5.0),
            null,
            false),
        InfraTemplateParts.one(
            MSK_CLUSTER_NOT_ACTIVE,
            "MSK cluster not active",
            "aws_msk_cluster_active",
            Map.of(),
            Aggregation.MAX,
            Aggregation.MIN,
            CLUSTER,
            Duration.ofMinutes(2),
            Duration.ofMinutes(2),
            new Condition(Operator.LT, null, 1.0),
            null,
            true),
        InfraTemplateParts.one(
            MSK_NO_ACTIVE_CONTROLLER,
            "MSK has no active controller",
            "aws_msk_active_controller_count",
            Map.of(),
            Aggregation.MAX,
            Aggregation.SUM,
            CLUSTER,
            Duration.ofMinutes(5),
            Duration.ofMinutes(5),
            new Condition(Operator.LT, null, 1.0),
            null,
            true),
        InfraTemplateParts.one(
            MSK_OFFLINE_PARTITIONS,
            "MSK offline partitions",
            "aws_msk_offline_partitions",
            Map.of(),
            Aggregation.MAX,
            Aggregation.MAX,
            CLUSTER,
            Duration.ofMinutes(5),
            Duration.ofMinutes(5),
            new Condition(Operator.GTE, null, 1.0),
            null,
            true),
        InfraTemplateParts.one(
            MSK_UNDER_REPLICATED,
            "MSK under-replicated partitions",
            "aws_msk_under_replicated_partitions",
            Map.of(),
            Aggregation.MAX,
            Aggregation.SUM,
            CLUSTER,
            Duration.ofMinutes(10),
            Duration.ofMinutes(10),
            new Condition(Operator.GTE, 1.0, null),
            null,
            false),
        InfraTemplateParts.one(
            MSK_UNDER_MIN_ISR,
            "MSK partitions under min ISR",
            "aws_msk_under_min_isr_partitions",
            Map.of(),
            Aggregation.MAX,
            Aggregation.SUM,
            CLUSTER,
            Duration.ofMinutes(5),
            Duration.ofMinutes(5),
            new Condition(Operator.GTE, null, 1.0),
            null,
            true),
        InfraTemplateParts.one(
            MSK_DISK_USED,
            "MSK broker disk high",
            "aws_msk_data_logs_disk_used_percent",
            Map.of(),
            Aggregation.MAX,
            Aggregation.MAX,
            BROKER,
            Duration.ofMinutes(10),
            Duration.ofMinutes(10),
            new Condition(Operator.GTE, 80.0, 90.0),
            null,
            false),
        InfraTemplateParts.one(
            MSK_CPU,
            "MSK broker CPU high",
            "aws_msk_cpu_user_percent",
            Map.of(),
            Aggregation.AVG,
            Aggregation.MAX,
            BROKER,
            Duration.ofMinutes(15),
            Duration.ofMinutes(15),
            new Condition(Operator.GTE, 60.0, 80.0),
            null,
            false),
        InfraTemplateParts.one(
            MSK_CONSUMER_LAG,
            "MSK consumer lag high",
            "aws_msk_consumer_estimated_max_time_lag_seconds",
            Map.of(),
            Aggregation.MAX,
            Aggregation.MAX,
            List.of("kafka_cluster", "consumer_group", "topic"),
            Duration.ofMinutes(10),
            Duration.ofMinutes(10),
            new Condition(Operator.GTE, 300.0, 900.0),
            null,
            false),
        InfraTemplateParts.one(
            MSK_INFLOW_STOPPED,
            "MSK inflow stopped",
            "aws_msk_messages_in_per_sec",
            Map.of(FLOW_WATCH_TAG, List.of("true")),
            Aggregation.MAX,
            Aggregation.SUM,
            CLUSTER,
            Duration.ofMinutes(10),
            Duration.ofMinutes(10),
            new Condition(Operator.LTE, null, 0.0),
            null,
            true),
        InfraTemplateParts.one(
            EC2_DISK_FULL,
            "EC2 disk full",
            "aws_ec2_disk_used_percent",
            Map.of(),
            Aggregation.MAX,
            Aggregation.MAX,
            HOST_PATH,
            Duration.ofMinutes(10),
            Duration.ofMinutes(10),
            new Condition(Operator.GTE, 90.0, 95.0),
            null,
            true),
        InfraTemplateParts.one(
            EC2_MEMORY_HIGH,
            "EC2 memory high",
            "aws_ec2_mem_used_percent",
            Map.of(),
            Aggregation.AVG,
            Aggregation.MAX,
            HOST,
            Duration.ofMinutes(15),
            Duration.ofMinutes(15),
            new Condition(Operator.GTE, 90.0, 95.0),
            null,
            false),
        InfraTemplateParts.one(
            AWS_COLLECTION_FAILING,
            "AWS collection failing",
            "aws_collection_ok",
            Map.of(),
            Aggregation.MAX,
            Aggregation.MAX,
            COLLECTION,
            Duration.ofMinutes(15),
            Duration.ZERO,
            new Condition(Operator.LT, 1.0, null),
            null,
            false));
  }
}
