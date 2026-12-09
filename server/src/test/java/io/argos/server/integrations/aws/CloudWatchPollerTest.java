/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.integrations.Variant;
import io.argos.server.integrations.aws.AwsFakes.MemorySource;
import io.argos.server.integrations.aws.AwsFakes.StubGateway;
import io.argos.server.integrations.aws.AwsGateway.ClusterMember;
import io.argos.server.integrations.aws.AwsGateway.DbClusterInfo;
import io.argos.server.integrations.aws.AwsGateway.MetricQuery;
import io.argos.server.integrations.aws.AwsGateway.RdsEvent;
import io.argos.server.integrations.spi.ItemStatus;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricPoint;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * T-SV-452 to T-SV-455 (docs/21 section 5.4): the CloudWatch poll of one target against a stub
 * gateway: the metric plan per engine, scaling and derived percentages, late values written once,
 * restart backfill, events, the Aurora cluster metrics and the warnings.
 */
class CloudWatchPollerTest {

  private static final double GIB = 1024.0 * 1024 * 1024;

  private final Instant t0 = Instant.parse("2026-12-09T10:00:30Z");
  private StubGateway gateway;
  private MemorySource source;

  @BeforeEach
  void setUp() {
    gateway = new StubGateway();
    gateway.instances.put("orders-1", AwsFakes.rdsInstance("orders-1"));
    gateway.values.put("CPUUtilization", 42.0);
    gateway.values.put("FreeableMemory", 2 * GIB);
    gateway.values.put("FreeStorageSpace", 25 * GIB);
    gateway.values.put("DiskQueueDepth", 0.5);
    gateway.values.put("ReadLatency", 0.002);
    source = new MemorySource();
  }

  private static List<MetricPoint> named(CloudWatchPoller.Outcome o, String name) {
    return o.points().stream().filter(p -> p.name().equals(name)).toList();
  }

  @Test
  @DisplayName(
      "T-SV-452 the metric plan: RDS PostgreSQL adds storage, replica lag, PostgreSQL metrics;"
          + " Aurora adds local storage and replica lag in ms; burstable classes add credits;"
          + " class memory")
  void plan() {
    Set<String> rds =
        RdsMetric.instanceMetrics("postgres", false, true, "db.m6g.large").stream()
            .map(RdsMetric::cloudWatchName)
            .collect(Collectors.toSet());
    assertThat(rds)
        .contains(
            "CPUUtilization",
            "FreeableMemory",
            "DiskQueueDepth",
            "FreeStorageSpace",
            "ReplicaLag",
            "MaximumUsedTransactionIDs",
            "OldestReplicationSlotLag")
        .doesNotContain("FreeLocalStorage", "AuroraReplicaLag", "CPUCreditBalance");
    Set<String> aurora =
        RdsMetric.instanceMetrics("aurora-postgresql", true, true, "db.t4g.medium").stream()
            .map(RdsMetric::cloudWatchName)
            .collect(Collectors.toSet());
    assertThat(aurora)
        .contains("FreeLocalStorage", "AuroraReplicaLag", "CPUCreditBalance")
        .doesNotContain("FreeStorageSpace", "ReplicaLag", "OldestReplicationSlotLag");
    assertThat(RdsMetric.instanceMetrics("mysql", false, false, "db.r6g.xlarge"))
        .extracting(RdsMetric::cloudWatchName)
        .doesNotContain("MaximumUsedTransactionIDs");
    assertThat(RdsMetric.clusterMetrics())
        .extracting(RdsMetric::cloudWatchName)
        .contains("VolumeBytesUsed");
    assertThat(RdsMetric.classMemoryBytes("db.r6g.large")).isEqualTo(16 * GIB);
    assertThat(RdsMetric.classMemoryBytes("db.m6g.2xlarge")).isEqualTo(32 * GIB);
    assertThat(RdsMetric.classMemoryBytes("db.t4g.medium")).isEqualTo(4 * GIB);
    assertThat(RdsMetric.classMemoryBytes("db.serverless")).isNull();
    // Every metric name is a valid store name with a unit.
    for (RdsMetric m : RdsMetric.ALL) {
      assertThat(m.name()).matches("aws_rds_[a-z0-9_]+");
      assertThat(m.unit()).isNotBlank();
    }
  }

  @Test
  @DisplayName(
      "T-SV-453a a poll writes one gauge per minute per metric of the window, scaled, with free"
          + " storage and freeable memory percentages and the capacity gauges; facts describe"
          + " the instance")
  void firstPoll() {
    CloudWatchTarget target =
        AwsFakes.target("orders-1", Variant.AWS_RDS, null, AwsAuth.ACCESS_KEY, t0);
    CloudWatchPoller poller = new CloudWatchPoller(target);
    CloudWatchPoller.Outcome o = poller.poll(gateway, source, t0);
    assertThat(o.status()).isEqualTo(ItemStatus.OK);
    assertThat(o.reason()).isNull();
    // Window end 10:00, start 09:49 (interval 1 min + late window 10 min), newest 09:59.
    List<MetricPoint> cpu = named(o, RdsMetric.CPU);
    assertThat(cpu).hasSize(11);
    assertThat(cpu).allSatisfy(p -> assertThat(p.value()).isEqualTo(42.0));
    assertThat(cpu).allSatisfy(p -> assertThat(p.kind()).isEqualTo(MetricKind.GAUGE));
    assertThat(cpu).allSatisfy(p -> assertThat(p.entityId()).isEqualTo(target.entityId()));
    assertThat(cpu.stream().map(MetricPoint::ts).max(Instant::compareTo))
        .contains(Instant.parse("2026-12-09T09:59:00Z"));
    assertThat(named(o, RdsMetric.READ_LATENCY).get(0).value()).isEqualTo(0.002);
    assertThat(named(o, RdsMetric.FREE_STORAGE_PERCENT).get(0).value()).isEqualTo(25.0);
    // db.m6g.large: 8 GiB.
    assertThat(named(o, RdsMetric.FREEABLE_MEMORY_PERCENT).get(0).value()).isEqualTo(25.0);
    assertThat(named(o, RdsMetric.STORAGE_TOTAL))
        .singleElement()
        .satisfies(p -> assertThat(p.value()).isEqualTo(100 * GIB));
    assertThat(named(o, RdsMetric.STORAGE_MAX))
        .singleElement()
        .satisfies(p -> assertThat(p.value()).isEqualTo(200 * GIB));
    assertThat(named(o, RdsMetric.MEMORY_TOTAL)).hasSize(1);
    assertThat(o.metricsRequested()).isEqualTo(poller.plannedMetrics());
    assertThat(gateway.metricCalls).hasSize(1);
    assertThat(gateway.metricCalls.get(0))
        .allSatisfy(
            q -> {
              assertThat(q.namespace()).isEqualTo("AWS/RDS");
              assertThat(q.dimensions())
                  .containsExactly(Map.entry("DBInstanceIdentifier", "orders-1"));
              assertThat(q.periodSeconds()).isEqualTo(60);
            });
    assertThat(o.newestPoint()).isEqualTo(Instant.parse("2026-12-09T09:59:00Z"));
    assertThat(o.facts())
        .containsEntry("instance_class", "db.m6g.large")
        .containsEntry("multi_az", "true")
        .containsEntry("allocated_storage_gib", "100")
        .containsEntry("instance_status", "available");
  }

  @Test
  @DisplayName(
      "T-SV-453b late values: a later poll writes the minutes that arrived late and never a"
          + " minute twice; after a restart the stored newest point bounds the backfill")
  void lateValuesAndRestart() {
    CloudWatchTarget target =
        AwsFakes.target("orders-1", Variant.AWS_RDS, null, AwsAuth.ACCESS_KEY, t0);
    CloudWatchPoller poller = new CloudWatchPoller(target);
    gateway.lag = Duration.ofMinutes(5);
    CloudWatchPoller.Outcome first = poller.poll(gateway, source, t0);
    assertThat(named(first, RdsMetric.CPU)).hasSize(7);
    gateway.lag = Duration.ofMinutes(1);
    CloudWatchPoller.Outcome second = poller.poll(gateway, source, t0.plusSeconds(60));
    // 09:56..09:59 arrived late, 10:00 is new: 5 points, none repeated.
    assertThat(named(second, RdsMetric.CPU))
        .extracting(MetricPoint::ts)
        .containsExactly(
            Instant.parse("2026-12-09T09:56:00Z"),
            Instant.parse("2026-12-09T09:57:00Z"),
            Instant.parse("2026-12-09T09:58:00Z"),
            Instant.parse("2026-12-09T09:59:00Z"),
            Instant.parse("2026-12-09T10:00:00Z"));
    CloudWatchPoller.Outcome third = poller.poll(gateway, source, t0.plusSeconds(120));
    assertThat(named(third, RdsMetric.CPU))
        .singleElement()
        .satisfies(p -> assertThat(p.ts()).isEqualTo(Instant.parse("2026-12-09T10:01:00Z")));

    // A restart: the stored newest point is 09:30, two hours of backfill are read from 09:30 on,
    // and nothing at or before 09:30 is written again.
    CloudWatchTarget restarted =
        new CloudWatchTarget(
            target.target(), target.settings(), Instant.parse("2026-12-09T09:30:00Z"));
    CloudWatchPoller after = new CloudWatchPoller(restarted);
    CloudWatchPoller.Outcome o = after.poll(gateway, source, t0);
    assertThat(named(o, RdsMetric.CPU))
        .extracting(MetricPoint::ts)
        .allSatisfy(ts -> assertThat(ts).isAfter(Instant.parse("2026-12-09T09:30:00Z")))
        .hasSize(29);
    // Never more than three hours back.
    CloudWatchTarget old =
        new CloudWatchTarget(
            target.target(), target.settings(), Instant.parse("2026-12-08T00:00:00Z"));
    CloudWatchPoller.Outcome capped = new CloudWatchPoller(old).poll(gateway, source, t0);
    assertThat(named(capped, RdsMetric.CPU)).hasSize(180);
  }

  @Test
  @DisplayName(
      "T-SV-454a RDS events are stored once per entity with a category counter point; a later"
          + " poll reads the last minutes again without duplicates")
  void events() {
    CloudWatchTarget target =
        AwsFakes.target("orders-1", Variant.AWS_RDS, null, AwsAuth.ACCESS_KEY, t0);
    CloudWatchPoller poller = new CloudWatchPoller(target);
    RdsEvent failover =
        new RdsEvent(
            "orders-1",
            "db-instance",
            Instant.parse("2026-12-09T09:59:10Z"),
            List.of("failover"),
            "Multi-AZ instance failover completed.");
    gateway.events.add(failover);
    gateway.events.add(
        new RdsEvent(
            "other-db", "db-instance", Instant.parse("2026-12-09T09:58:20Z"), List.of(), "x"));
    CloudWatchPoller.Outcome o = poller.poll(gateway, source, t0);
    assertThat(o.newEvents()).isEqualTo(1);
    assertThat(named(o, RdsMetric.EVENTS))
        .singleElement()
        .satisfies(
            p -> {
              assertThat(p.kind()).isEqualTo(MetricKind.COUNTER);
              assertThat(p.labels())
                  .containsOnly(
                      Map.entry("category", "failover"),
                      Map.entry(
                          CloudWatchPoller.ENTITY_LABEL, Long.toUnsignedString(p.entityId())));
              assertThat(p.value()).isEqualTo(1);
            });
    assertThat(source.stored.get(target.entityId())).containsExactly(failover);
    // Five minutes later the events are read again from two minutes before the last read: the
    // failover at 09:59:10 comes back and is not stored twice.
    CloudWatchPoller.Outcome later = poller.poll(gateway, source, t0.plus(Duration.ofMinutes(5)));
    assertThat(later.newEvents()).isZero();
    assertThat(source.stored.get(target.entityId())).containsExactly(failover);
    assertThat(
            CloudWatchPoller.category(
                new RdsEvent("x", "db-instance", t0, List.of("Low Storage!"), "m")))
        .isEqualTo("low_storage");
    assertThat(CloudWatchPoller.category(new RdsEvent("x", "db-instance", t0, List.of(), "m")))
        .isEqualTo("other");
  }

  @Test
  @DisplayName(
      "T-SV-454b Aurora: the cluster poller adds the cluster volume metrics to the cluster entity"
          + " and the writer fact; other members request instance metrics only")
  void auroraCluster() {
    gateway.instances.put("orders-a", AwsFakes.auroraInstance("orders-a", "orders"));
    gateway.clusters.put(
        "orders",
        new DbClusterInfo(
            "orders",
            "aurora-postgresql",
            "available",
            true,
            List.of(new ClusterMember("orders-a", true), new ClusterMember("orders-b", false))));
    gateway.values.put("VolumeBytesUsed", 10 * GIB);
    CloudWatchTarget a =
        AwsFakes.target("orders-a", Variant.AWS_AURORA, "orders", AwsAuth.ACCESS_KEY, t0);
    CloudWatchPoller leader = new CloudWatchPoller(a);
    leader.clusterPoller(true);
    CloudWatchPoller.Outcome o = leader.poll(gateway, source, t0);
    assertThat(named(o, "aws_rds_volume_bytes_used"))
        .isNotEmpty()
        .allSatisfy(p -> assertThat(p.entityId()).isEqualTo(a.clusterEntityId()));
    assertThat(gateway.metricCalls.get(0))
        .anySatisfy(
            q ->
                assertThat(q.dimensions())
                    .containsExactly(Map.entry("DBClusterIdentifier", "orders")));
    assertThat(o.facts())
        .containsEntry("cluster", "orders")
        .containsEntry("cluster_writer", "orders-a");
    // Aurora: no allocated storage gauges.
    assertThat(named(o, RdsMetric.STORAGE_TOTAL)).isEmpty();

    gateway.metricCalls.clear();
    CloudWatchPoller member = new CloudWatchPoller(a);
    member.poll(gateway, source, t0);
    assertThat(gateway.metricCalls.get(0))
        .extracting(MetricQuery::dimensions)
        .allSatisfy(d -> assertThat(d).containsKey("DBInstanceIdentifier"));
  }

  @Test
  @DisplayName(
      "T-SV-455 warnings and failures: DescribeDBInstances or DescribeEvents denied is a warning"
          + " and metrics still flow; no data is a warning; a missing instance or a failed"
          + " GetMetricData fails the poll")
  void warnings() {
    CloudWatchTarget target =
        AwsFakes.target("orders-1", Variant.AWS_RDS, null, AwsAuth.ACCESS_KEY, t0);
    gateway.fail.add("DescribeDBInstances");
    CloudWatchPoller.Outcome denied = new CloudWatchPoller(target).poll(gateway, source, t0);
    assertThat(denied.status()).isEqualTo(ItemStatus.WARNING);
    assertThat(denied.reason()).isEqualTo(AwsReasons.ACCESS_DENIED);
    assertThat(denied.detail()).startsWith("DescribeDBInstances:");
    assertThat(named(denied, RdsMetric.CPU)).isNotEmpty();

    gateway.fail.clear();
    gateway.fail.add("DescribeEvents");
    CloudWatchPoller.Outcome noEvents = new CloudWatchPoller(target).poll(gateway, source, t0);
    assertThat(noEvents.reason()).isEqualTo(AwsReasons.ACCESS_DENIED);
    assertThat(noEvents.detail()).startsWith("DescribeEvents:");

    gateway.fail.clear();
    gateway.values.clear();
    CloudWatchPoller.Outcome empty = new CloudWatchPoller(target).poll(gateway, source, t0);
    assertThat(empty.status()).isEqualTo(ItemStatus.WARNING);
    assertThat(empty.reason()).isEqualTo(AwsReasons.NO_DATA);
    assertThat(empty.detail()).isEqualTo("instance status available");

    gateway.instances.clear();
    assertThatThrownBy(() -> new CloudWatchPoller(target).poll(gateway, source, t0))
        .isInstanceOfSatisfying(
            AwsFailure.class, f -> assertThat(f.reason()).isEqualTo(AwsReasons.INSTANCE_NOT_FOUND));

    gateway.instances.put("orders-1", AwsFakes.rdsInstance("orders-1"));
    gateway.fail.add("GetMetricData");
    assertThatThrownBy(() -> new CloudWatchPoller(target).poll(gateway, source, t0))
        .isInstanceOf(AwsFailure.class);
  }
}
