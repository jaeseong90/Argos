/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.embedded.aws;

import io.argos.server.integrations.aws.AwsGateway.CallerIdentity;
import io.argos.server.integrations.aws.AwsGateway.MetricQuery;
import io.argos.server.integrations.aws.AwsGateway.MetricSeries;
import io.argos.server.integrations.aws.account.AwsAccountGateway;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.Dimension;
import software.amazon.awssdk.services.cloudwatch.model.DimensionFilter;
import software.amazon.awssdk.services.cloudwatch.model.ListMetricsRequest;
import software.amazon.awssdk.services.cloudwatch.model.ListMetricsResponse;
import software.amazon.awssdk.services.cloudwatch.model.Metric;
import software.amazon.awssdk.services.cloudwatch.model.RecentlyActive;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.DescribeInstanceStatusRequest;
import software.amazon.awssdk.services.ec2.model.DescribeInstanceStatusResponse;
import software.amazon.awssdk.services.ec2.model.DescribeInstancesRequest;
import software.amazon.awssdk.services.ec2.model.DescribeInstancesResponse;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.InstanceStatus;
import software.amazon.awssdk.services.ec2.model.InstanceStatusEvent;
import software.amazon.awssdk.services.ec2.model.Reservation;
import software.amazon.awssdk.services.ec2.model.Tag;
import software.amazon.awssdk.services.kafka.KafkaClient;
import software.amazon.awssdk.services.kafka.model.BrokerNodeGroupInfo;
import software.amazon.awssdk.services.kafka.model.Cluster;
import software.amazon.awssdk.services.kafka.model.ListClustersV2Request;
import software.amazon.awssdk.services.kafka.model.ListClustersV2Response;
import software.amazon.awssdk.services.kafka.model.ListNodesRequest;
import software.amazon.awssdk.services.kafka.model.ListNodesResponse;
import software.amazon.awssdk.services.kafka.model.NodeInfo;
import software.amazon.awssdk.services.kafka.model.Provisioned;

/**
 * The AWS calls of an account connection in one region on the AWS SDK for Java v2 (docs/27 section
 * 3.1.2): EC2 {@code DescribeInstances} and {@code DescribeInstanceStatus}, MSK {@code
 * ListClustersV2} and {@code ListNodes}, CloudWatch {@code ListMetrics}; {@code GetMetricData} and
 * {@code GetCallerIdentity} through {@link SdkAwsGateway}. Pages are read with the response's next
 * token (no SDK paginator), at most {@link SdkAwsGateway#MAX_PAGES} per list and the caps of {@link
 * AwsAccountGateway}. Nothing else is called (ArchUnit, SEC-141).
 */
final class SdkAwsAccountGateway implements AwsAccountGateway {

  /** Pages of the EC2 calls (1,000 instances each). */
  static final int EC2_PAGES = 5;

  private final SdkAwsGateway base;
  private final CloudWatchClient cloudWatch;
  private final Ec2Client ec2;
  private final KafkaClient kafka;

  SdkAwsAccountGateway(
      SdkAwsGateway base, CloudWatchClient cloudWatch, Ec2Client ec2, KafkaClient kafka) {
    this.base = base;
    this.cloudWatch = cloudWatch;
    this.ec2 = ec2;
    this.kafka = kafka;
  }

  @Override
  public List<Ec2Instance> describeInstances(Map<String, String> tagFilters) {
    List<Filter> filters = new ArrayList<>();
    tagFilters.forEach((k, v) -> filters.add(Filter.builder().name("tag:" + k).values(v).build()));
    List<Ec2Instance> out = new ArrayList<>();
    String token = null;
    int pages = 0;
    do {
      DescribeInstancesRequest.Builder r = DescribeInstancesRequest.builder().maxResults(1000);
      if (!filters.isEmpty()) {
        r.filters(filters);
      }
      if (token != null) {
        r.nextToken(token);
      }
      DescribeInstancesRequest built = r.build();
      DescribeInstancesResponse resp =
          SdkAwsGateway.call("DescribeInstances", () -> ec2.describeInstances(built));
      for (Reservation res : resp.reservations()) {
        for (Instance i : res.instances()) {
          if (out.size() >= MAX_INSTANCES) {
            return out;
          }
          Map<String, String> tags = new LinkedHashMap<>();
          for (Tag t : i.tags()) {
            if (t.key() != null && t.value() != null) {
              tags.put(t.key(), t.value());
            }
          }
          out.add(
              new Ec2Instance(
                  i.instanceId(),
                  i.state() == null ? "unknown" : i.state().nameAsString(),
                  i.instanceTypeAsString(),
                  i.placement() == null ? null : i.placement().availabilityZone(),
                  emptyToNull(i.privateDnsName()),
                  i.launchTime(),
                  tags,
                  i.monitoring() != null && "enabled".equals(i.monitoring().stateAsString())));
        }
      }
      token = emptyToNull(resp.nextToken());
      pages++;
    } while (token != null && pages < EC2_PAGES);
    return out;
  }

  @Override
  public List<Ec2Status> describeInstanceStatus() {
    List<Ec2Status> out = new ArrayList<>();
    String token = null;
    int pages = 0;
    do {
      DescribeInstanceStatusRequest.Builder r =
          DescribeInstanceStatusRequest.builder().includeAllInstances(true).maxResults(1000);
      if (token != null) {
        r.nextToken(token);
      }
      DescribeInstanceStatusRequest built = r.build();
      DescribeInstanceStatusResponse resp =
          SdkAwsGateway.call("DescribeInstanceStatus", () -> ec2.describeInstanceStatus(built));
      for (InstanceStatus s : resp.instanceStatuses()) {
        List<Ec2Event> events = new ArrayList<>();
        for (InstanceStatusEvent e : s.events()) {
          events.add(new Ec2Event(e.codeAsString(), e.notBefore(), e.description()));
        }
        out.add(
            new Ec2Status(
                s.instanceId(),
                s.instanceState() == null ? "unknown" : s.instanceState().nameAsString(),
                s.systemStatus() == null ? null : s.systemStatus().statusAsString(),
                s.instanceStatus() == null ? null : s.instanceStatus().statusAsString(),
                s.attachedEbsStatus() == null ? null : s.attachedEbsStatus().statusAsString(),
                events));
      }
      token = emptyToNull(resp.nextToken());
      pages++;
    } while (token != null && pages < EC2_PAGES);
    return out;
  }

  @Override
  public List<MskCluster> listClusters() {
    List<MskCluster> out = new ArrayList<>();
    String token = null;
    int pages = 0;
    do {
      ListClustersV2Request.Builder r = ListClustersV2Request.builder().maxResults(100);
      if (token != null) {
        r.nextToken(token);
      }
      ListClustersV2Request built = r.build();
      ListClustersV2Response resp =
          SdkAwsGateway.call("ListClustersV2", () -> kafka.listClustersV2(built));
      for (Cluster c : resp.clusterInfoList()) {
        if (out.size() >= MAX_CLUSTERS) {
          return out;
        }
        Provisioned p = c.provisioned();
        BrokerNodeGroupInfo nodes = p == null ? null : p.brokerNodeGroupInfo();
        Integer storage =
            nodes == null
                    || nodes.storageInfo() == null
                    || nodes.storageInfo().ebsStorageInfo() == null
                ? null
                : nodes.storageInfo().ebsStorageInfo().volumeSize();
        out.add(
            new MskCluster(
                c.clusterArn(),
                c.clusterName() == null ? c.clusterArn() : c.clusterName(),
                c.clusterTypeAsString() == null ? "UNKNOWN" : c.clusterTypeAsString(),
                c.stateAsString() == null ? "UNKNOWN" : c.stateAsString(),
                p == null || p.currentBrokerSoftwareInfo() == null
                    ? null
                    : p.currentBrokerSoftwareInfo().kafkaVersion(),
                nodes == null ? null : nodes.instanceType(),
                p == null ? null : p.numberOfBrokerNodes(),
                storage));
      }
      token = emptyToNull(resp.nextToken());
      pages++;
    } while (token != null && pages < SdkAwsGateway.MAX_PAGES);
    return out;
  }

  @Override
  public List<MskBroker> listNodes(String clusterArn) {
    List<MskBroker> out = new ArrayList<>();
    String token = null;
    int pages = 0;
    do {
      ListNodesRequest.Builder r =
          ListNodesRequest.builder().clusterArn(clusterArn).maxResults(100);
      if (token != null) {
        r.nextToken(token);
      }
      ListNodesRequest built = r.build();
      ListNodesResponse resp = SdkAwsGateway.call("ListNodes", () -> kafka.listNodes(built));
      for (NodeInfo n : resp.nodeInfoList()) {
        if (n.brokerNodeInfo() == null || n.brokerNodeInfo().brokerId() == null) {
          continue;
        }
        out.add(
            new MskBroker(
                n.brokerNodeInfo().brokerId().intValue(),
                n.instanceType(),
                n.brokerNodeInfo().endpoints()));
      }
      token = emptyToNull(resp.nextToken());
      pages++;
    } while (token != null && pages < SdkAwsGateway.MAX_PAGES);
    return out;
  }

  @Override
  public List<ListedMetric> listMetrics(
      String namespace, String metricName, Map<String, String> dimensions) {
    return listMetrics(namespace, metricName, dimensions, false);
  }

  @Override
  public List<ListedMetric> listMetrics(
      String namespace, String metricName, Map<String, String> dimensions, boolean recentlyActive) {
    List<DimensionFilter> filters = new ArrayList<>();
    dimensions.forEach(
        (k, v) ->
            filters.add(
                ANY_VALUE.equals(v)
                    ? DimensionFilter.builder().name(k).build()
                    : DimensionFilter.builder().name(k).value(v).build()));
    List<ListedMetric> out = new ArrayList<>();
    String token = null;
    int pages = 0;
    do {
      ListMetricsRequest.Builder r =
          ListMetricsRequest.builder().namespace(namespace).metricName(metricName);
      if (!filters.isEmpty()) {
        r.dimensions(filters);
      }
      if (recentlyActive) {
        r.recentlyActive(RecentlyActive.PT3_H);
      }
      if (token != null) {
        r.nextToken(token);
      }
      ListMetricsRequest built = r.build();
      ListMetricsResponse resp =
          SdkAwsGateway.call("ListMetrics", () -> cloudWatch.listMetrics(built));
      for (Metric m : resp.metrics()) {
        if (out.size() >= MAX_LISTED_METRICS) {
          return out;
        }
        Map<String, String> dims = new LinkedHashMap<>();
        for (Dimension d : m.dimensions()) {
          if (d.name() != null && d.value() != null) {
            dims.put(d.name(), d.value());
          }
        }
        out.add(new ListedMetric(m.namespace(), m.metricName(), dims));
      }
      token = emptyToNull(resp.nextToken());
      pages++;
    } while (token != null && pages < 20);
    return out;
  }

  @Override
  public List<MetricSeries> metricData(List<MetricQuery> queries, Instant start, Instant end) {
    return base.metricData(queries, start, end);
  }

  @Override
  public CallerIdentity callerIdentity() {
    return base.callerIdentity();
  }

  @Override
  public void close() {
    SdkAwsGateway.closeQuietly(ec2);
    SdkAwsGateway.closeQuietly(kafka);
    base.close();
  }

  private static @Nullable String emptyToNull(@Nullable String s) {
    return s == null || s.isEmpty() ? null : s;
  }
}
