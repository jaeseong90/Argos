/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.integrations.Variant;
import io.argos.server.integrations.aws.AwsFakes.ManualClock;
import io.argos.server.integrations.aws.AwsFakes.MemorySource;
import io.argos.server.integrations.aws.AwsFakes.RecordingSink;
import io.argos.server.integrations.aws.AwsFakes.StubFactory;
import io.argos.server.integrations.runner.IntegrationRunner;
import io.argos.server.integrations.runner.TargetHealth.ItemHealth;
import io.argos.server.integrations.spi.ItemStatus;
import io.argos.server.metricstore.api.MetricPoint;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * T-SV-456 to T-SV-458 (docs/21 section 5.4): the CloudWatch runner, run synchronously ({@link
 * CloudWatchRunner#runDue()}) against a stub gateway: the {@code cloudwatch} item health and its
 * status gauge, failures with backoff and recovery, the daily metric caps and one cluster poller
 * per Aurora cluster.
 */
class CloudWatchRunnerTest {

  private static final double GIB = 1024.0 * 1024 * 1024;

  private final ManualClock clock = new ManualClock(Instant.parse("2026-12-09T10:00:30Z"));
  private final MemorySource source = new MemorySource();
  private final StubFactory factory = new StubFactory();
  private final RecordingSink sink = new RecordingSink();
  private CloudWatchRunner runner;

  @BeforeEach
  void setUp() {
    factory.gateway.instances.put("orders-1", AwsFakes.rdsInstance("orders-1"));
    factory.gateway.values.put("CPUUtilization", 12.5);
    factory.gateway.values.put("FreeStorageSpace", 50 * GIB);
  }

  @AfterEach
  void tearDown() {
    if (runner != null) {
      runner.close();
    }
  }

  private CloudWatchRunner runner(long perDay, long perTarget) {
    runner =
        new CloudWatchRunner(
            source,
            factory,
            sink,
            clock,
            new CloudWatchRunner.Limits(perDay, perTarget),
            new Random(1));
    return runner;
  }

  private List<MetricPoint> statusPoints() {
    return sink.points.stream()
        .filter(p -> p.name().equals(IntegrationRunner.STATUS_METRIC))
        .toList();
  }

  @Test
  @DisplayName(
      "T-SV-456a a healthy poll: points written, item cloudwatch ok with facts, status gauge 0,"
          + " the newest point remembered, the access of the target's own region")
  void healthy() {
    CloudWatchTarget t =
        AwsFakes.target("orders-1", Variant.AWS_RDS, null, AwsAuth.ACCESS_KEY, clock.instant());
    source.targets.add(t);
    CloudWatchRunner r = runner(1_000_000, 50_000);
    assertThat(r.health(t.id())).isEmpty();
    r.runDue();
    ItemHealth h = r.health(t.id()).orElseThrow();
    assertThat(h.item()).isEqualTo("cloudwatch");
    assertThat(h.status()).isEqualTo(ItemStatus.OK);
    assertThat(h.reason()).isNull();
    assertThat(h.facts())
        .containsEntry("instance_class", "db.m6g.large")
        .containsKey("metrics_today")
        .containsKey("metrics_per_poll");
    assertThat(h.nextRunAt()).isEqualTo(clock.instant().plusSeconds(60));
    assertThat(sink.named(RdsMetric.CPU)).isNotEmpty();
    assertThat(statusPoints())
        .singleElement()
        .satisfies(
            p -> {
              assertThat(p.labels()).containsExactly(Map.entry("item", "cloudwatch"));
              assertThat(p.value()).isZero();
              assertThat(p.entityId()).isEqualTo(t.entityId());
            });
    assertThat(source.written).containsKey(t.id());
    assertThat(factory.opened)
        .singleElement()
        .satisfies(
            a -> {
              assertThat(a.region()).isEqualTo(AwsFakes.REGION);
              assertThat(a.accessKeyId()).isEqualTo(AwsFakes.KEY_ID);
              assertThat(a.toString())
                  .doesNotContain(AwsFakes.SECRET)
                  .doesNotContain(AwsFakes.KEY_ID);
            });
    assertThat(r.requestedToday()).isEqualTo(Long.parseLong(h.facts().get("metrics_per_poll")));
    // Not due yet: nothing runs.
    r.runDue();
    assertThat(factory.gateway.metricCalls).hasSize(1);
    clock.advance(Duration.ofSeconds(60));
    r.runDue();
    assertThat(factory.gateway.metricCalls).hasSize(2);
    // The gateway is kept between polls.
    assertThat(factory.opened).hasSize(1);
  }

  @Test
  @DisplayName(
      "T-SV-456b failures: critical with the reason, hint and status gauge 2, retried after the"
          + " interval at least with backoff, the gateway opened again; recovery clears the"
          + " reason; a missing secret is secret_unavailable")
  void failureAndRecovery() {
    CloudWatchTarget t =
        AwsFakes.target("orders-1", Variant.AWS_RDS, null, AwsAuth.ACCESS_KEY, clock.instant());
    source.targets.add(t);
    CloudWatchRunner r = runner(1_000_000, 50_000);
    factory.openFailure =
        new AwsFailure(AwsReasons.AUTH_FAILED, "Sts HTTP 403 InvalidClientTokenId");
    r.runDue();
    ItemHealth failed = r.health(t.id()).orElseThrow();
    assertThat(failed.status()).isEqualTo(ItemStatus.CRITICAL);
    assertThat(failed.reason()).isEqualTo(AwsReasons.AUTH_FAILED);
    assertThat(failed.hint()).isEqualTo(AwsReasons.hint(AwsReasons.AUTH_FAILED));
    assertThat(failed.detail()).contains("InvalidClientTokenId");
    assertThat(failed.facts()).containsEntry("consecutive_failures", "1");
    assertThat(failed.nextRunAt()).isAfterOrEqualTo(clock.instant().plusSeconds(60));
    assertThat(statusPoints()).last().satisfies(p -> assertThat(p.value()).isEqualTo(2));
    factory.openFailure = null;
    clock.advance(Duration.between(clock.instant(), failed.nextRunAt()));
    r.runDue();
    ItemHealth ok = r.health(t.id()).orElseThrow();
    assertThat(ok.status()).isEqualTo(ItemStatus.OK);
    assertThat(ok.lastOkAt()).isEqualTo(clock.instant());
    assertThat(factory.opened).hasSize(2);

    // A failure of the poll itself closes the gateway (credentials are resolved again).
    factory.gateway.fail.add("GetMetricData");
    clock.advance(Duration.ofSeconds(60));
    r.runDue();
    assertThat(r.health(t.id()).orElseThrow().reason()).isEqualTo(AwsReasons.ACCESS_DENIED);
    assertThat(factory.gateway.closed).isTrue();

    source.noSecret.add(t.id());
    factory.gateway.fail.clear();
    clock.advance(Duration.ofHours(1));
    r.runDue();
    assertThat(r.health(t.id()).orElseThrow().reason()).isEqualTo(AwsReasons.SECRET_UNAVAILABLE);
  }

  @Test
  @DisplayName(
      "T-SV-457 cost caps: a target past its daily metric cap or the server past its cap gets"
          + " the warning aws_cost_limit without a request until the next UTC day")
  void caps() {
    CloudWatchTarget t =
        AwsFakes.target("orders-1", Variant.AWS_RDS, null, AwsAuth.ACCESS_KEY, clock.instant());
    source.targets.add(t);
    CloudWatchRunner r = runner(1_000_000, 1);
    r.runDue();
    // A poll requests more than one metric.
    ItemHealth h = r.health(t.id()).orElseThrow();
    assertThat(h.reason()).isEqualTo(AwsReasons.COST_LIMIT);
    assertThat(h.status()).isEqualTo(ItemStatus.WARNING);
    assertThat(h.nextRunAt()).isEqualTo(Instant.parse("2026-12-10T00:00:00Z"));
    assertThat(factory.gateway.metricCalls).isEmpty();
    assertThat(statusPoints()).last().satisfies(p -> assertThat(p.value()).isEqualTo(1));

    r.close();
    sink.points.clear();
    int perPoll = RdsMetric.instanceMetrics("postgres", false, true, "db.m6g.large").size();
    CloudWatchRunner server = runner(2L * perPoll + 1, 50_000);
    server.runDue();
    assertThat(factory.gateway.metricCalls.get(0)).hasSize(perPoll);
    clock.advance(Duration.ofSeconds(60));
    server.runDue();
    clock.advance(Duration.ofSeconds(60));
    server.runDue();
    assertThat(factory.gateway.metricCalls).hasSize(2);
    assertThat(server.requestedToday()).isEqualTo(2L * perPoll);
    assertThat(server.health(t.id()).orElseThrow().reason()).isEqualTo(AwsReasons.COST_LIMIT);
    int calls = factory.gateway.metricCalls.size();
    // The next UTC day starts a new budget.
    clock.advance(Duration.between(clock.instant(), Instant.parse("2026-12-10T00:00:30Z")));
    server.runDue();
    assertThat(factory.gateway.metricCalls).hasSize(calls + 1);
    assertThat(server.health(t.id()).orElseThrow().status()).isEqualTo(ItemStatus.OK);
  }

  @Test
  @DisplayName(
      "T-SV-458 one poller per Aurora cluster requests the cluster metrics; paused settings are"
          + " not polled and have no health")
  void clusterLeaderAndPaused() {
    factory.gateway.instances.put("orders-a", AwsFakes.auroraInstance("orders-a", "orders"));
    factory.gateway.instances.put("orders-b", AwsFakes.auroraInstance("orders-b", "orders"));
    CloudWatchTarget a =
        AwsFakes.target(
            "orders-a", Variant.AWS_AURORA, "orders", AwsAuth.ACCESS_KEY, clock.instant());
    CloudWatchTarget b =
        AwsFakes.target(
            "orders-b", Variant.AWS_AURORA, "orders", AwsAuth.INSTANCE_ROLE, clock.instant());
    source.targets.add(a);
    source.targets.add(b);
    CloudWatchTarget paused =
        AwsFakes.target("orders-1", Variant.AWS_RDS, null, AwsAuth.ACCESS_KEY, clock.instant());
    CloudWatchSettings s = paused.settings();
    source.targets.add(
        new CloudWatchTarget(
            paused.target(),
            new CloudWatchSettings(
                s.targetId(),
                false,
                s.auth(),
                s.accessKeyId(),
                s.secretSet(),
                s.roleArn(),
                s.externalId(),
                s.instanceIdentifier(),
                s.intervalSeconds(),
                s.updatedAt()),
            null));
    CloudWatchRunner r = runner(1_000_000, 50_000);
    r.runDue();
    long clusterQueries =
        factory.gateway.metricCalls.stream()
            .filter(
                call ->
                    call.stream().anyMatch(q -> q.dimensions().containsKey("DBClusterIdentifier")))
            .count();
    assertThat(clusterQueries).isEqualTo(1);
    assertThat(factory.gateway.metricCalls).hasSize(2);
    assertThat(r.health(paused.id())).isEmpty();
    assertThat(r.healthAll()).containsOnlyKeys(a.id(), b.id());
    assertThat(factory.opened)
        .anySatisfy(
            x -> {
              assertThat(x.auth()).isEqualTo(AwsAuth.INSTANCE_ROLE);
              assertThat(x.secretAccessKey()).isNull();
            });
  }
}
