/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws.account;

import static io.argos.server.integrations.aws.account.AccountFakes.REGION;
import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityView;
import io.argos.server.integrations.aws.AwsGateway.MetricQuery;
import io.argos.server.integrations.aws.AwsReasons;
import io.argos.server.integrations.aws.account.AccountFakes.Catalog;
import io.argos.server.integrations.aws.account.AccountFakes.Gateway;
import io.argos.server.integrations.aws.account.AccountFakes.ManualClock;
import io.argos.server.integrations.aws.account.AccountFakes.Sink;
import io.argos.server.integrations.aws.account.AccountFakes.Source;
import io.argos.server.integrations.aws.account.AwsAccountGateway.Ec2Event;
import io.argos.server.integrations.aws.account.AwsAccountGateway.Ec2Status;
import io.argos.server.integrations.aws.account.AwsAccountGateway.ListedMetric;
import io.argos.server.integrations.aws.account.AwsAccountRunner.Health;
import io.argos.server.integrations.aws.account.AwsInventory.Ec2Fact;
import io.argos.server.metricstore.api.MetricPoint;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The AWS account runner (docs/27 sections 2.1, 2.2 and 3.1, ADR-0011 C-334) on an in-memory
 * gateway, entity catalog and metric sink: EC2 discovery and status checks, terminated instances,
 * MSK cluster, broker and consumer group entities, CloudWatch metrics, failures and the monthly cap
 * (trimmed requests, the trim order, nothing billable before a discovery).
 */
@Tag("req:SEC-141")
class AwsAccountRunnerTest {

  private static final Instant T0 = Instant.parse("2026-12-13T00:00:00Z");

  private final ManualClock clock = new ManualClock(T0);
  private final Source source = new Source();
  private final Gateway gateway = new Gateway(clock);
  private final Catalog catalog = new Catalog();
  private final Sink sink = new Sink();
  private final AtomicLong requested = new AtomicLong();
  private final AwsAccountRunner runner =
      new AwsAccountRunner(
          source,
          access -> {
            gateway.opened++;
            return gateway;
          },
          catalog,
          catalog,
          sink,
          clock,
          requested::addAndGet);

  private AwsAccount add(AwsAccount a) {
    source.accounts.add(a);
    return a;
  }

  private void poll(AwsAccount a) {
    runner.pollNow(a.id(), REGION);
  }

  private static String host(String id) {
    return "ip-10-0-0-" + id.substring(2) + "." + REGION + ".compute.internal";
  }

  private Health health(AwsAccount a, String item) {
    return runner.status(a.id()).get(0).health().get(item);
  }

  @Test
  @DisplayName(
      "T-SV-642 EC2 discovery: only instances of the tag filter; host entity named by the Name"
          + " tag with the private DNS name (lower case, no dot) as identity and alias"
          + " ec2:<instance id>; cloud tags; mapped env; team mapping on first sight only")
  void discovery() {
    AwsAccount a =
        add(
            AccountFakes.account(
                List.of("ec2"), Map.of("env", "prod"), "env", "team", List.of(), 50, T0));
    gateway.ec2(
        "i-1", "running", "m6i.large", Map.of("env", "prod", "Name", "web-1", "team", "payments"));
    gateway.ec2("i-2", "running", "m6i.large", Map.of("env", "dev", "Name", "dev-1"));
    poll(a);

    assertThat(gateway.filtersSeen).containsOnly(Map.of("env", "prod"));
    long id = EntityIds.of(EntityKind.HOST, host("i-1"));
    EntityView v = catalog.views.get(id);
    assertThat(v).isNotNull();
    assertThat(v.name()).isEqualTo("web-1");
    assertThat(v.env()).isEqualTo("prod");
    assertThat(v.tags())
        .containsEntry("cloud_provider", "aws")
        .containsEntry("cloud_region", REGION)
        .containsEntry("aws_instance_id", "i-1")
        .containsEntry("aws_account", AccountFakes.AWS_ACCOUNT)
        .containsEntry("instance_type", "m6i.large")
        .containsEntry("availability_zone", REGION + "a")
        .containsEntry("ec2_state", "running");
    assertThat(catalog.resolve(EntityKind.HOST, "ec2:i-1")).isEqualTo(id);
    assertThat(catalog.views.values()).noneMatch(e -> "dev-1".equals(e.name()));
    assertThat(source.teams).containsExactly(id + "=payments");
    assertThat(runner.instances()).extracting(Ec2Fact::instanceId).containsExactly("i-1");
    assertThat(runner.instance(id))
        .get()
        .extracting(Ec2Fact::tags)
        // The mapped tags and, with import_tags on (the default, C-347), the instance's others.
        .isEqualTo(Map.of("Name", "web-1", "env", "prod", "team", "payments"));
    assertThat(health(a, "ec2").status()).isEqualTo("ok");

    // A host that already exists under the alias keeps its identity (a Java agent host name).
    long agentHost =
        catalog.upsert(
            new io.argos.server.entity.api.EntityUpsert(
                EntityKind.HOST, "web-1.corp", "web-1.corp", null, Map.of(), "agent"));
    catalog.addAlias(EntityKind.HOST, "ec2:i-3", agentHost, "agent");
    gateway.ec2("i-3", "running", "m6i.large", Map.of("env", "prod", "team", "payments"));
    clock.advance(Duration.ofSeconds(61));
    poll(a);
    assertThat(catalog.views.get(agentHost).tags()).containsEntry("aws_instance_id", "i-3");
    assertThat(catalog.views).doesNotContainKey(EntityIds.of(EntityKind.HOST, host("i-3")));
    // The team of i-1 is not assigned again; i-3 is new.
    assertThat(source.teams).containsExactly(id + "=payments", agentHost + "=payments");
  }

  @Test
  @DisplayName(
      "T-SV-643 status checks: impaired 1, ok 0, initializing no value; the summary is 1 when any"
          + " check is impaired; pending scheduled events are counted, completed ones are not")
  void statusChecks() {
    AwsAccount a =
        add(AccountFakes.account(List.of("ec2"), Map.of(), null, null, List.of(), 50, T0));
    gateway.ec2("i-1", "running", "m6i.large", Map.of());
    gateway.ec2("i-2", "running", "m6i.large", Map.of());
    gateway.statuses.put(
        "i-1",
        new Ec2Status(
            "i-1",
            "running",
            "impaired",
            "ok",
            "ok",
            List.of(
                new Ec2Event("system-reboot", T0.plusSeconds(86400), "scheduled reboot"),
                new Ec2Event("instance-stop", T0, "[Completed] stopped"))));
    gateway.statuses.put(
        "i-2", new Ec2Status("i-2", "running", "initializing", "initializing", null, List.of()));
    poll(a);
    long i1 = EntityIds.of(EntityKind.HOST, host("i-1"));
    long i2 = EntityIds.of(EntityKind.HOST, host("i-2"));
    assertThat(sink.last(i1, "aws_ec2_status_check_failed")).isEqualTo(1.0);
    assertThat(sink.last(i1, "aws_ec2_status_check_failed_system")).isEqualTo(1.0);
    assertThat(sink.last(i1, "aws_ec2_status_check_failed_instance")).isEqualTo(0.0);
    assertThat(sink.last(i1, "aws_ec2_status_check_failed_ebs")).isEqualTo(0.0);
    assertThat(sink.last(i1, "aws_ec2_scheduled_events")).isEqualTo(1.0);
    assertThat(sink.last(i1, "aws_ec2_running")).isEqualTo(1.0);
    assertThat(sink.of(i2, "aws_ec2_status_check_failed")).isEmpty();
    assertThat(sink.of(i2, "aws_ec2_status_check_failed_system")).isEmpty();
    assertThat(sink.last(i2, "aws_ec2_scheduled_events")).isEqualTo(0.0);
    assertThat(sink.points).allSatisfy(p -> assertThat(p.unit()).isEqualTo("1"));
    assertThat(runner.instance(i1).orElseThrow().scheduledEvents())
        .extracting(Ec2Event::code)
        .containsExactly("system-reboot");

    // Back to ok: the summary returns to 0.
    gateway.statuses.put("i-1", new Ec2Status("i-1", "running", "ok", "ok", "ok", List.of()));
    clock.advance(Duration.ofSeconds(61));
    poll(a);
    assertThat(sink.last(i1, "aws_ec2_status_check_failed")).isEqualTo(0.0);
    assertThat(sink.last(i1, "aws_ec2_scheduled_events")).isEqualTo(0.0);
  }

  @Test
  @DisplayName(
      "T-SV-644 a terminated instance reports aws_ec2_running 0 while AWS lists it and for 24"
          + " hours after it was first seen terminated, then its host is archived (ec2_state"
          + " archived) and nothing more is written; a stopped instance reports 0")
  void terminated() {
    AwsAccount a =
        add(AccountFakes.account(List.of("ec2"), Map.of(), null, null, List.of(), 50, T0));
    gateway.ec2("i-1", "running", "m6i.large", Map.of());
    gateway.ec2("i-2", "stopped", "m6i.large", Map.of());
    poll(a);
    long i1 = EntityIds.of(EntityKind.HOST, host("i-1"));
    long i2 = EntityIds.of(EntityKind.HOST, host("i-2"));
    assertThat(sink.last(i2, "aws_ec2_running")).isEqualTo(0.0);

    gateway.ec2("i-1", "terminated", "m6i.large", Map.of());
    clock.advance(Duration.ofSeconds(61));
    poll(a);
    assertThat(sink.last(i1, "aws_ec2_running")).isEqualTo(0.0);
    assertThat(catalog.views.get(i1).tags()).containsEntry("ec2_state", "terminated");

    // AWS stops listing it after about an hour; the runner keeps the 0 until 24 hours.
    gateway.instances.remove("i-1");
    gateway.statuses.remove("i-1");
    clock.advance(Duration.ofHours(2));
    poll(a);
    int before = sink.of(i1, "aws_ec2_running").size();
    assertThat(sink.last(i1, "aws_ec2_running")).isEqualTo(0.0);
    clock.advance(Duration.ofHours(21));
    poll(a);
    assertThat(sink.of(i1, "aws_ec2_running")).hasSize(before + 1);
    assertThat(runner.instance(i1).orElseThrow().state()).isEqualTo("terminated");

    clock.advance(Duration.ofHours(1).plusMinutes(1));
    poll(a);
    assertThat(runner.instance(i1).orElseThrow().state()).isEqualTo("archived");
    assertThat(catalog.views.get(i1).tags()).containsEntry("ec2_state", "archived");
    int archived = sink.of(i1, "aws_ec2_running").size();
    clock.advance(Duration.ofMinutes(5));
    poll(a);
    assertThat(sink.of(i1, "aws_ec2_running")).hasSize(archived);
    // An archived instance is not counted in the CloudWatch inventory.
    assertThat(runner.inventory(a.id()).instances()).isZero();
  }

  @Test
  @DisplayName(
      "T-SV-645 MSK: the cluster entity's identity is its ARN and its name the cluster name;"
          + " brokers <arn>/<id> named by broker id, member_of the cluster; aws_msk_cluster_active"
          + " 1 when ACTIVE, 0 otherwise; Serverless clusters are counted as not supported")
  void mskEntities() {
    AwsAccount a =
        add(AccountFakes.account(List.of("msk"), Map.of(), null, null, List.of(), 50, T0));
    gateway.msk("orders", "ACTIVE", 3);
    String arn = Gateway.arn("orders");
    gateway.clusters.put(
        "serverless",
        new AwsAccountGateway.MskCluster(
            "arn:aws:kafka:" + REGION + ":1:cluster/sl/x",
            "sl",
            "SERVERLESS",
            "ACTIVE",
            null,
            null,
            null,
            null));
    poll(a);
    EntityView cluster = catalog.one(EntityKind.KAFKA_CLUSTER, arn);
    assertThat(cluster).isNotNull();
    assertThat(cluster.name()).isEqualTo("orders");
    assertThat(cluster.tags())
        .containsEntry("cloud_provider", "aws")
        .containsEntry("msk_cluster_arn", arn)
        .doesNotContainKey(AwsAccount.FLOW_WATCH_TAG);
    for (int b = 1; b <= 3; b++) {
      EntityView broker = catalog.one(EntityKind.KAFKA_BROKER, arn + "/" + b);
      assertThat(broker).isNotNull();
      assertThat(broker.name()).isEqualTo(Integer.toString(b));
      assertThat(catalog.relations).contains(broker.id() + " MEMBER_OF " + cluster.id());
    }
    assertThat(sink.last(cluster.id(), "aws_msk_cluster_active")).isEqualTo(1.0);
    assertThat(runner.cluster(cluster.id()).orElseThrow().brokers()).containsExactly(1, 2, 3);
    assertThat(runner.status(a.id()).get(0).serverlessClusters()).isEqualTo(1);
    assertThat(catalog.views.values()).noneMatch(v -> "sl".equals(v.name()));

    gateway.msk("orders", "HEALING", 3);
    clock.advance(Duration.ofSeconds(61));
    poll(a);
    assertThat(sink.last(cluster.id(), "aws_msk_cluster_active")).isEqualTo(0.0);
    assertThat(runner.cluster(cluster.id()).orElseThrow().cluster().state()).isEqualTo("HEALING");
  }

  @Test
  @DisplayName(
      "T-SV-646 consumer lag: ListMetrics finds group and topic pairs; group entities <arn>/<group>"
          + " named by group, member_of the cluster; the three lag metrics with label topic on the"
          + " group (time lag in s)")
  void consumerLag() {
    AwsAccount a =
        add(AccountFakes.account(List.of("msk"), Map.of(), null, null, List.of(), 50, T0));
    gateway.msk("orders", "ACTIVE", 1);
    String arn = Gateway.arn("orders");
    for (String[] p :
        new String[][] {{"billing", "orders.v1"}, {"billing", "refunds"}, {"audit", "orders.v1"}}) {
      gateway.listed.add(
          new ListedMetric(
              "AWS/Kafka",
              "EstimatedMaxTimeLag",
              Map.of("Cluster Name", "orders", "Consumer Group", p[0], "Topic", p[1])));
    }
    // A cluster-level series without a group is ignored.
    gateway.listed.add(
        new ListedMetric("AWS/Kafka", "EstimatedMaxTimeLag", Map.of("Cluster Name", "orders")));
    gateway.values.put("EstimatedMaxTimeLag", 420.0);
    gateway.values.put("MaxOffsetLag", 1200.0);
    gateway.values.put("SumOffsetLag", 3000.0);
    poll(a);
    long cluster = EntityIds.of(EntityKind.KAFKA_CLUSTER, arn);
    EntityView billing = catalog.one(EntityKind.KAFKA_CONSUMER_GROUP, arn + "/billing");
    assertThat(billing).isNotNull();
    assertThat(billing.name()).isEqualTo("billing");
    assertThat(catalog.relations).contains(billing.id() + " MEMBER_OF " + cluster);
    List<MetricPoint> lag =
        sink.of(billing.id(), "aws_msk_consumer_estimated_max_time_lag_seconds");
    assertThat(lag)
        .extracting(p -> p.labels().get("topic"))
        .containsExactlyInAnyOrder("orders.v1", "refunds");
    assertThat(lag).allSatisfy(p -> assertThat(p.unit()).isEqualTo("s"));
    assertThat(lag).allSatisfy(p -> assertThat(p.value()).isEqualTo(420.0));
    assertThat(sink.of(billing.id(), "aws_msk_consumer_max_offset_lag")).hasSize(2);
    assertThat(sink.of(billing.id(), "aws_msk_consumer_sum_offset_lag")).hasSize(2);
    assertThat(runner.cluster(cluster).orElseThrow().consumerGroups()).isEqualTo(2);
    assertThat(runner.inventory(a.id()).lagPairs()).isEqualTo(3);
  }

  @Test
  @DisplayName(
      "T-SV-647 CloudWatch: the docs/27 2.2 names and units; Sum divided by the period; CPU credit"
          + " for t-family only; the cluster inflow of a flow-watched cluster is the brokers' sum;"
          + " a point is written once; the self metric counts the metrics requested (T-SV-655)")
  void cloudWatchMetrics() {
    AwsAccount a =
        add(
            AccountFakes.account(
                List.of("ec2", "msk"), Map.of(), null, null, List.of("orders"), 50, T0));
    gateway.ec2("i-1", "running", "t3.large", Map.of());
    gateway.ec2("i-2", "running", "m6i.large", Map.of());
    gateway.msk("orders", "ACTIVE", 2);
    gateway.values.put("CPUUtilization", 42.0);
    gateway.values.put("NetworkIn", 300_000.0);
    gateway.values.put("CPUCreditBalance", 17.0);
    gateway.values.put("OfflinePartitionsCount", 0.0);
    gateway.values.put("KafkaDataLogsDiskUsed", 81.5);
    gateway.dimensionValues.put(
        "MessagesInPerSec|" + new TreeMap<>(Map.of("Cluster Name", "orders", "Broker ID", "1")),
        10.0);
    gateway.dimensionValues.put(
        "MessagesInPerSec|" + new TreeMap<>(Map.of("Cluster Name", "orders", "Broker ID", "2")),
        5.0);
    gateway.pointAt = T0.minus(Duration.ofMinutes(10));
    poll(a);

    long i1 = EntityIds.of(EntityKind.HOST, host("i-1"));
    long i2 = EntityIds.of(EntityKind.HOST, host("i-2"));
    String arn = Gateway.arn("orders");
    long cluster = EntityIds.of(EntityKind.KAFKA_CLUSTER, arn);
    long broker1 = EntityIds.of(EntityKind.KAFKA_BROKER, arn + "/1");
    assertThat(sink.last(i1, "aws_ec2_cpu_utilization")).isEqualTo(42.0);
    assertThat(sink.of(i1, "aws_ec2_cpu_utilization").get(0).unit()).isEqualTo("percent");
    // Sum 300,000 bytes over a 300 s period: 1,000 bytes/s.
    assertThat(sink.last(i1, "aws_ec2_network_in_bytes")).isEqualTo(1000.0);
    assertThat(sink.of(i1, "aws_ec2_network_in_bytes").get(0).unit()).isEqualTo("bytes/s");
    assertThat(sink.last(i1, "aws_ec2_cpu_credit_balance")).isEqualTo(17.0);
    assertThat(sink.of(i2, "aws_ec2_cpu_credit_balance")).isEmpty();
    assertThat(sink.last(cluster, "aws_msk_offline_partitions")).isEqualTo(0.0);
    assertThat(sink.last(broker1, "aws_msk_data_logs_disk_used_percent")).isEqualTo(81.5);
    assertThat(sink.last(broker1, "aws_msk_messages_in_per_sec")).isEqualTo(10.0);
    assertThat(sink.last(cluster, "aws_msk_messages_in_per_sec")).isEqualTo(15.0);
    assertThat(catalog.views.get(cluster).tags()).containsEntry(AwsAccount.FLOW_WATCH_TAG, "true");

    // Every query names a metric of the AWS namespaces with the documented statistic.
    List<MetricQuery> sent = gateway.metricCalls.get(0);
    // EC2 11 a running instance and 3 more for t-family (C-347), MSK 4 + 12 a broker.
    assertThat(sent).hasSize((11 + 3) + 11 + 4 + 2 * 12);
    assertThat(requested.get()).isEqualTo(sent.size());
    assertThat(sent)
        .filteredOn(q -> q.metricName().equals("CPUUtilization"))
        .allSatisfy(
            q -> {
              assertThat(q.stat()).isEqualTo("Average");
              assertThat(q.periodSeconds()).isEqualTo(300);
            });
    assertThat(health(a, AwsAccountRunner.CLOUDWATCH).status()).isEqualTo("ok");

    // The next CloudWatch poll sees the same newest point: it is not written twice.
    assertThat(sink.of(i1, "aws_ec2_cpu_utilization")).hasSize(1);
    clock.advance(Duration.ofSeconds(301));
    poll(a);
    assertThat(sink.of(i1, "aws_ec2_cpu_utilization")).hasSize(1);
    assertThat(requested.get()).isEqualTo(2L * sent.size());
    // A newer point is written.
    gateway.pointAt = T0.minus(Duration.ofMinutes(5));
    gateway.values.put("CPUUtilization", 43.0);
    clock.advance(Duration.ofSeconds(301));
    poll(a);
    assertThat(sink.last(i1, "aws_ec2_cpu_utilization")).isEqualTo(43.0);
  }

  @Test
  @DisplayName(
      "T-SV-648 a denied call shows the reason, its hint's code and the IAM action per item;"
          + " the other service keeps working; a credentials failure fails every item with"
          + " sts:GetCallerIdentity")
  void permissionDenied() {
    AwsAccount a =
        add(AccountFakes.account(List.of("ec2", "msk"), Map.of(), null, null, List.of(), 50, T0));
    gateway.ec2("i-1", "running", "m6i.large", Map.of());
    gateway.msk("orders", "ACTIVE", 1);
    gateway.fail.put("DescribeInstanceStatus", AwsReasons.ACCESS_DENIED);
    gateway.fail.put("ListMetrics", AwsReasons.ACCESS_DENIED);
    poll(a);
    Health ec2 = health(a, "ec2");
    assertThat(ec2.status()).isEqualTo("critical");
    assertThat(ec2.reason()).isEqualTo(AwsReasons.ACCESS_DENIED);
    assertThat(ec2.permission()).isEqualTo("ec2:DescribeInstanceStatus");
    Health msk = health(a, "msk");
    assertThat(msk.reason()).isEqualTo(AwsReasons.ACCESS_DENIED);
    assertThat(msk.permission()).isEqualTo("cloudwatch:ListMetrics");

    gateway.fail.clear();
    gateway.fail.put("GetCallerIdentity", AwsReasons.AUTH_FAILED);
    AwsAccount b =
        add(AccountFakes.account(List.of("ec2", "msk"), Map.of(), null, null, List.of(), 50, T0));
    clock.advance(Duration.ofSeconds(61));
    runner.refresh(null);
    poll(b);
    for (String item : List.of("ec2", "msk", AwsAccountRunner.CLOUDWATCH)) {
      Health h = health(b, item);
      assertThat(h.reason()).as(item).isEqualTo(AwsReasons.AUTH_FAILED);
      assertThat(h.permission()).as(item).isEqualTo("sts:GetCallerIdentity");
    }
    // The first account recovers on its next poll.
    clock.advance(Duration.ofMinutes(10));
    gateway.fail.clear();
    poll(a);
    assertThat(health(a, "ec2").status()).isEqualTo("ok");
    assertThat(health(a, "msk").status()).isEqualTo("ok");
  }

  @Test
  @DisplayName(
      "T-SV-649 the runtime cap: over it the CloudWatch requests are trimmed to what the cap pays"
          + " for (alert series first, instances in id order), the item warns with aws_cost_limit,"
          + " the plan is cost_limited with the estimate, the cap and what was dropped; status"
          + " checks go on; a grown inventory requests no more; a raised cap ends the trim")
  void costGuard() {
    AwsAccount a =
        add(AccountFakes.account(List.of("ec2"), Map.of(), null, null, List.of(), 1, T0));
    for (int i = 10; i < 40; i++) {
      gateway.ec2("i-" + i, "running", "m6i.large", Map.of());
    }
    // CloudWatch answers with points (a poll whose metrics all come back empty warns aws_no_data).
    gateway.values.put("CPUUtilization", 12.0);
    List<AwsAccountRunner.CostPlan> changes = new CopyOnWriteArrayList<>();
    runner.costListener((id, plan) -> changes.add(plan));
    poll(a);
    // 30 instances x 11 metrics x 8,640 polls x USD 0.00001 = USD 28.51 > USD 1, which pays for
    // 11 metrics a poll (11 x USD 0.0864 = USD 0.95): the CPU series of i-10 to i-20.
    assertThat(gateway.metricCalls).hasSize(1);
    List<MetricQuery> sent = gateway.metricCalls.get(0);
    assertThat(sent).allSatisfy(q -> assertThat(q.metricName()).isEqualTo("CPUUtilization"));
    assertThat(sent)
        .extracting(q -> q.dimensions().get("InstanceId"))
        .containsExactlyInAnyOrder(
            "i-10", "i-11", "i-12", "i-13", "i-14", "i-15", "i-16", "i-17", "i-18", "i-19", "i-20");
    assertThat(requested.get()).isEqualTo(11);
    AwsAccountRunner.CostPlan plan = runner.costPlan(a.id());
    assertThat(plan.status()).isEqualTo(AwsAccountRunner.COST_LIMITED);
    assertThat(plan.estimateUsd()).isEqualTo(28.51);
    assertThat(plan.plannedUsd()).isEqualTo(0.95);
    assertThat(plan.limitUsd()).isEqualTo(1.0);
    assertThat(plan.metricsPerPoll()).isEqualTo(330);
    assertThat(plan.requestedPerPoll()).isEqualTo(11);
    assertThat(plan.droppedPerPoll()).isEqualTo(319);
    assertThat(plan.droppedTargets()).isEqualTo(30);
    Health cw = health(a, AwsAccountRunner.CLOUDWATCH);
    assertThat(cw.status()).isEqualTo("warning");
    assertThat(cw.reason()).isEqualTo(AwsReasons.COST_LIMIT);
    assertThat(cw.detail()).contains("28.51").contains("11 of 330");
    assertThat(AwsAccountRules.hint(cw.reason(), null))
        .contains("cap pays for")
        .doesNotContain("max-metrics-per-day");
    assertThat(sink.named("aws_ec2_running")).hasSize(30);
    assertThat(AwsCost.monthlyUsd(runner.inventory(a.id()), 300)).isEqualTo(28.51);
    assertThat(changes)
        .extracting(AwsAccountRunner.CostPlan::status)
        .containsExactly("cost_limited");

    // Ten more instances: the estimate grows, the requests do not.
    for (int i = 40; i < 50; i++) {
      gateway.ec2("i-" + i, "running", "m6i.large", Map.of());
    }
    clock.advance(Duration.ofSeconds(301));
    poll(a);
    assertThat(gateway.metricCalls).hasSize(2);
    assertThat(gateway.metricCalls.get(1))
        .extracting(q -> q.dimensions().get("InstanceId"))
        .containsExactlyInAnyOrderElementsOf(
            sent.stream().map(q -> q.dimensions().get("InstanceId")).toList());
    assertThat(requested.get()).isEqualTo(22);
    assertThat(runner.costPlan(a.id()).metricsPerPoll()).isEqualTo(440);
    assertThat(runner.costPlan(a.id()).estimateUsd()).isEqualTo(38.02);
    assertThat(sink.named("aws_ec2_running")).hasSize(70);
    assertThat(changes).hasSize(1);

    // A cap that pays for everything ends the trim.
    source.accounts.set(0, AccountFakes.withCap(a, 50));
    runner.refresh(a.id());
    poll(a);
    assertThat(gateway.metricCalls.get(2)).hasSize(440);
    assertThat(runner.costPlan(a.id()).status()).isEqualTo(AwsAccountRunner.COST_OK);
    assertThat(health(a, AwsAccountRunner.CLOUDWATCH).status()).isEqualTo("ok");
    assertThat(changes).extracting(AwsAccountRunner.CostPlan::status).endsWith("ok");
  }

  @Test
  @DisplayName(
      "T-SV-657 the trim order: the series of the incident-declaring templates (active"
          + " controllers, offline partitions, under-min-ISR, the inflow of a watched cluster)"
          + " first, then the other template series by stable key, then the rest; a watched"
          + " cluster's inflow total is written only when every broker is requested")
  void trimOrder() {
    AwsAccount a =
        add(
            AccountFakes.account(
                List.of("ec2", "msk"), Map.of(), null, null, List.of("orders"), 1, T0));
    gateway.ec2("i-1", "running", "t3.large", Map.of());
    gateway.ec2("i-2", "running", "m6i.large", Map.of());
    gateway.msk("orders", "ACTIVE", 2);
    gateway.listed.add(
        new ListedMetric(
            "AWS/Kafka",
            "EstimatedMaxTimeLag",
            Map.of("Cluster Name", "orders", "Consumer Group", "billing", "Topic", "orders.v1")));
    gateway.dimensionValues.put(
        "MessagesInPerSec|" + new TreeMap<>(Map.of("Cluster Name", "orders", "Broker ID", "1")),
        10.0);
    gateway.dimensionValues.put(
        "MessagesInPerSec|" + new TreeMap<>(Map.of("Cluster Name", "orders", "Broker ID", "2")),
        5.0);
    gateway.pointAt = T0.minus(Duration.ofMinutes(10));
    poll(a);

    // 56 metrics a poll (EC2 14 + 11, MSK 4 + 2 x 12, one lag pair 3); USD 1 pays for 11: the six
    // outage series, then five of the ten alert series in key order (ec2/i-1, ec2/i-2, broker 1).
    AwsAccountRunner.CostPlan plan = runner.costPlan(a.id());
    assertThat(plan.metricsPerPoll()).isEqualTo(56);
    assertThat(plan.requestedPerPoll()).isEqualTo(11);
    assertThat(plan.droppedTargets()).isEqualTo(6);
    List<String> sent =
        gateway.metricCalls.get(0).stream()
            .map(
                q ->
                    q.metricName()
                        + new TreeMap<>(q.dimensions()).getOrDefault("Broker ID", "")
                        + q.dimensions().getOrDefault("InstanceId", ""))
            .toList();
    assertThat(sent)
        .containsExactlyInAnyOrder(
            "ActiveControllerCount",
            "OfflinePartitionsCount",
            "MessagesInPerSec1",
            "UnderMinIsrPartitionCount1",
            "MessagesInPerSec2",
            "UnderMinIsrPartitionCount2",
            "CPUUtilizationi-1",
            "CPUCreditBalancei-1",
            "CPUUtilizationi-2",
            "CpuUser1",
            "KafkaDataLogsDiskUsed1");
    String arn = Gateway.arn("orders");
    long cluster = EntityIds.of(EntityKind.KAFKA_CLUSTER, arn);
    assertThat(sink.last(cluster, "aws_msk_messages_in_per_sec")).isEqualTo(15.0);
    // The tiers of the template series.
    assertThat(AwsAccountRunner.tier("aws_msk_offline_partitions"))
        .isEqualTo(AwsAccountRunner.TIER_OUTAGE);
    assertThat(AwsAccountRunner.tier("aws_msk_consumer_estimated_max_time_lag_seconds"))
        .isEqualTo(AwsAccountRunner.TIER_ALERT);
    assertThat(AwsAccountRunner.tier("aws_msk_messages_in_per_sec"))
        .as("inflow of a cluster nobody watches")
        .isEqualTo(AwsAccountRunner.TIER_DETAIL);

    // A cap of 4 metrics a poll keeps broker 1's inflow but not broker 2's: no partial total.
    AwsAccount small = AccountFakes.withCap(a, 0.4);
    source.accounts.set(0, small);
    runner.refresh(a.id());
    gateway.pointAt = T0.minus(Duration.ofMinutes(5));
    gateway.dimensionValues.replaceAll((k, v) -> v + 100);
    poll(a);
    assertThat(gateway.metricCalls.get(1)).hasSize(4);
    assertThat(runner.costPlan(a.id()).requestedPerPoll()).isEqualTo(4);
    long broker1 = EntityIds.of(EntityKind.KAFKA_BROKER, arn + "/1");
    assertThat(sink.last(broker1, "aws_msk_messages_in_per_sec")).isEqualTo(110.0);
    assertThat(sink.last(cluster, "aws_msk_messages_in_per_sec")).isEqualTo(15.0);
  }

  @Test
  @DisplayName(
      "T-SV-658 nothing billable before a discovery: a connection whose listing fails requests no"
          + " CloudWatch metric (plan pending) until a discovery has been checked against the"
          + " cap; what the runner found answers the cap on save only for the same regions,"
          + " services and EC2 tag filter")
  void pendingUntilDiscovered() {
    AwsAccount a =
        add(
            AccountFakes.account(
                List.of("ec2"), Map.of("env", "prod"), null, null, List.of(), 50, T0));
    gateway.ec2("i-1", "running", "m6i.large", Map.of("env", "prod"));
    gateway.fail.put("DescribeInstances", AwsReasons.ACCESS_DENIED);
    poll(a);
    assertThat(gateway.metricCalls).isEmpty();
    assertThat(runner.costPlan(a.id()).status()).isEqualTo(AwsAccountRunner.COST_PENDING);
    assertThat(runner.discovered(a.id(), a.settings())).isEmpty();

    gateway.fail.clear();
    clock.advance(Duration.ofMinutes(10));
    poll(a);
    assertThat(runner.costPlan(a.id()).status()).isEqualTo(AwsAccountRunner.COST_OK);
    assertThat(gateway.metricCalls).hasSize(1);
    assertThat(gateway.metricCalls.get(0)).hasSize(11);
    assertThat(runner.discovered(a.id(), a.settings()))
        .get()
        .extracting(AwsCost.Inventory::instances)
        .isEqualTo(1);
    AwsAccount withMsk =
        AccountFakes.account(
            List.of("ec2", "msk"), Map.of("env", "prod"), null, null, List.of(), 50, T0);
    assertThat(runner.discovered(a.id(), withMsk.settings())).as("msk not listed yet").isEmpty();
    AwsAccount otherFilter =
        AccountFakes.account(List.of("ec2"), Map.of("env", "dev"), null, null, List.of(), 50, T0);
    assertThat(runner.discovered(a.id(), otherFilter.settings())).as("another filter").isEmpty();
    assertThat(runner.discovered(UUID.randomUUID(), a.settings())).isEmpty();
  }
}
