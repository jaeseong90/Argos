/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws.account;

import io.argos.server.integrations.aws.AwsFailure;
import io.argos.server.integrations.aws.AwsGateway.CallerIdentity;
import io.argos.server.integrations.aws.AwsGateway.MetricQuery;
import io.argos.server.integrations.aws.AwsGateway.MetricSeries;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * The read-only AWS calls of one account connection in one region (docs/27 section 3.1.2): EC2
 * {@code DescribeInstances} and {@code DescribeInstanceStatus}, MSK {@code ListClustersV2} and
 * {@code ListNodes}, CloudWatch {@code GetMetricData} and {@code ListMetrics}, STS {@code
 * GetCallerIdentity}. Every method throws {@link AwsFailure} for a failed call (after the client's
 * own retries); none writes anything in AWS. The server's implementation is the AWS SDK for Java v2
 * ({@code io.argos.server.integrations.embedded.aws}); tests use stubs or the fake AWS endpoint.
 */
public interface AwsAccountGateway extends AutoCloseable {

  /** At most this many EC2 instances are read per region (pages of 1,000). */
  int MAX_INSTANCES = 5_000;

  /** At most this many MSK clusters are read per region. */
  int MAX_CLUSTERS = 100;

  /** The dimension value of {@link #listMetrics} that matches any value. */
  String ANY_VALUE = "*";

  /** At most this many metrics one {@code ListMetrics} search returns (pages of 500). */
  int MAX_LISTED_METRICS = 10_000;

  /**
   * One EC2 instance of {@code DescribeInstances}.
   *
   * @param instanceId {@code i-...}
   * @param state pending, running, shutting-down, terminated, stopping, stopped
   * @param instanceType e.g. {@code t3.large}
   * @param availabilityZone its zone, or null
   * @param privateDnsName the private DNS name, or null
   * @param launchTime when it was launched, or null
   * @param tags its tags (key to value: the discovery filter, the mapped keys and the imported host
   *     tags, ADR-0011 C-347)
   * @param detailedMonitoring whether {@code Monitoring.State} is {@code enabled} (1-minute
   *     CloudWatch metrics, ADR-0011 C-347)
   */
  record Ec2Instance(
      String instanceId,
      String state,
      @Nullable String instanceType,
      @Nullable String availabilityZone,
      @Nullable String privateDnsName,
      @Nullable Instant launchTime,
      Map<String, String> tags,
      boolean detailedMonitoring) {
    public Ec2Instance {
      Objects.requireNonNull(instanceId, "instanceId");
      Objects.requireNonNull(state, "state");
      tags = Map.copyOf(tags);
    }

    /** An instance with basic monitoring. */
    public Ec2Instance(
        String instanceId,
        String state,
        @Nullable String instanceType,
        @Nullable String availabilityZone,
        @Nullable String privateDnsName,
        @Nullable Instant launchTime,
        Map<String, String> tags) {
      this(
          instanceId,
          state,
          instanceType,
          availabilityZone,
          privateDnsName,
          launchTime,
          tags,
          false);
    }
  }

  /**
   * One scheduled event of an instance.
   *
   * @param code e.g. {@code system-reboot}, {@code instance-retirement}
   * @param notBefore its earliest start, or null
   * @param description AWS's text (may start with {@code [Completed]} or {@code [Canceled]})
   */
  record Ec2Event(String code, @Nullable Instant notBefore, @Nullable String description) {
    /** Whether AWS marked it completed or canceled (no longer pending). */
    public boolean done() {
      return description != null
          && (description.startsWith("[Completed]") || description.startsWith("[Canceled]"));
    }
  }

  /**
   * One instance of {@code DescribeInstanceStatus} (with {@code IncludeAllInstances}). Check
   * values: {@code ok}, {@code impaired}, {@code insufficient-data}, {@code not-applicable}, {@code
   * initializing}, or null when AWS gave none.
   *
   * @param instanceId the instance
   * @param state its state name
   * @param system the system status check
   * @param instance the instance status check
   * @param ebs the attached EBS status check
   * @param events its scheduled events
   */
  record Ec2Status(
      String instanceId,
      String state,
      @Nullable String system,
      @Nullable String instance,
      @Nullable String ebs,
      List<Ec2Event> events) {
    public Ec2Status {
      events = List.copyOf(events);
    }
  }

  /**
   * One MSK cluster of {@code ListClustersV2}.
   *
   * @param arn the cluster ARN (the entity identity)
   * @param name the cluster name
   * @param type {@code PROVISIONED} or {@code SERVERLESS}
   * @param state ACTIVE, CREATING, DELETING, FAILED, HEALING, MAINTENANCE, REBOOTING_BROKER,
   *     UPDATING
   * @param kafkaVersion the Kafka version, or null
   * @param brokerInstanceType e.g. {@code kafka.m5.large}, or null
   * @param brokerCount the number of broker nodes, or null
   * @param storageGib the EBS volume size per broker (GiB), or null
   */
  record MskCluster(
      String arn,
      String name,
      String type,
      String state,
      @Nullable String kafkaVersion,
      @Nullable String brokerInstanceType,
      @Nullable Integer brokerCount,
      @Nullable Integer storageGib) {
    public MskCluster {
      Objects.requireNonNull(arn, "arn");
      Objects.requireNonNull(name, "name");
    }

    /** Whether it is a provisioned cluster (Serverless is not supported). */
    public boolean provisioned() {
      return "PROVISIONED".equals(type);
    }
  }

  /**
   * One broker node of {@code ListNodes}.
   *
   * @param brokerId the broker id
   * @param instanceType its instance type, or null
   * @param endpoints its DNS names
   */
  record MskBroker(int brokerId, @Nullable String instanceType, List<String> endpoints) {
    public MskBroker {
      endpoints = List.copyOf(endpoints);
    }
  }

  /**
   * One metric of {@code ListMetrics}.
   *
   * @param namespace e.g. {@code AWS/Kafka}
   * @param metricName the metric name
   * @param dimensions its dimensions (name to value)
   */
  record ListedMetric(String namespace, String metricName, Map<String, String> dimensions) {
    public ListedMetric {
      dimensions = Map.copyOf(dimensions);
    }
  }

  /**
   * The instances whose tags match every filter (key to value), every page, at most {@link
   * #MAX_INSTANCES}.
   */
  List<Ec2Instance> describeInstances(Map<String, String> tagFilters);

  /** The status of every instance ({@code IncludeAllInstances}), every page. */
  List<Ec2Status> describeInstanceStatus();

  /** The MSK clusters of the region (provisioned and serverless), at most {@link #MAX_CLUSTERS}. */
  List<MskCluster> listClusters();

  /** The broker nodes of a provisioned cluster. */
  List<MskBroker> listNodes(String clusterArn);

  /**
   * The metrics of a namespace and name whose dimensions include {@code dimensions} (every page, at
   * most {@link #MAX_LISTED_METRICS}). A value {@value #ANY_VALUE} asks for the dimension with any
   * value (ADR-0011 C-347).
   */
  List<ListedMetric> listMetrics(
      String namespace, String metricName, Map<String, String> dimensions);

  /**
   * {@link #listMetrics(String, String, Map)}, with {@code recentlyActive} only the metrics with
   * data in the last 3 hours ({@code RecentlyActive=PT3H}: no request for a deleted resource).
   */
  default List<ListedMetric> listMetrics(
      String namespace, String metricName, Map<String, String> dimensions, boolean recentlyActive) {
    return listMetrics(namespace, metricName, dimensions);
  }

  /** {@code GetMetricData}: the data points of the queries (one call per 500 queries). */
  List<MetricSeries> metricData(List<MetricQuery> queries, Instant start, Instant end);

  /** Who the credentials are. */
  CallerIdentity callerIdentity();

  /** Releases the clients (never throws). */
  @Override
  void close();
}
