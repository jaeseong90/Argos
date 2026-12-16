/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws.account;

import static io.argos.server.integrations.aws.account.AccountFakes.AWS_ACCOUNT;
import static io.argos.server.integrations.aws.account.AccountFakes.REGION;
import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityView;
import io.argos.server.integrations.aws.AwsGateway.MetricQuery;
import io.argos.server.integrations.aws.AwsGatewayFactory.Access;
import io.argos.server.integrations.aws.AwsReasons;
import io.argos.server.integrations.aws.CloudWatchWindow;
import io.argos.server.integrations.aws.account.AccountFakes.Catalog;
import io.argos.server.integrations.aws.account.AccountFakes.Gateway;
import io.argos.server.integrations.aws.account.AccountFakes.ManualClock;
import io.argos.server.integrations.aws.account.AccountFakes.Sink;
import io.argos.server.integrations.aws.account.AccountFakes.Source;
import io.argos.server.integrations.aws.account.AwsAccount.Depth;
import io.argos.server.integrations.aws.account.AwsAccount.Endpoint;
import io.argos.server.integrations.aws.account.AwsAccount.ExtraMetric;
import io.argos.server.integrations.aws.account.AwsAccountGateway.ListedMetric;
import io.argos.server.integrations.aws.account.AwsAccountRunner.Health;
import io.argos.server.metricstore.api.MetricLastPoints;
import io.argos.server.metricstore.api.MetricPoint;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The CloudWatch depth of the AWS account runner (ADR-0011 C-347, docs/27 section 3.1 item 8) on
 * the in-memory gateway, catalog and sink of {@link AccountFakes}: completed points, detailed
 * monitoring, the EC2 additions, the CloudWatch agent, extra metrics on {@code aws_resource}
 * entities, tag import, endpoint overrides and {@code aws_collection_ok}.
 */
@Tag("req:C-347")
class AwsCloudWatchDepthTest {

  private static final Instant T0 = Instant.parse("2026-12-16T03:00:00Z");

  private final ManualClock clock = new ManualClock(T0);
  private final Source source = new Source();
  private final Gateway gateway = new Gateway(clock);
  private final Catalog catalog = new Catalog();
  private final Sink sink = new Sink();
  private final AtomicLong requested = new AtomicLong();
  private final List<Map<String, String>> endpointsOpened = new CopyOnWriteArrayList<>();
  private final Map<MetricLastPoints.Series, Instant> stored = new HashMap<>();
  private final List<Instant> storedSince = new CopyOnWriteArrayList<>();
  private final MetricLastPoints lastPoints =
      new MetricLastPoints() {
        @Override
        public Map<Series, Instant> newest(Collection<Series> series, Instant since) {
          storedSince.add(since);
          Map<Series, Instant> out = new HashMap<>();
          for (Series s : series) {
            Instant t = stored.get(s);
            if (t != null) {
              out.put(s, t);
            }
          }
          return out;
        }
      };
  private final AwsAccountGatewayFactory factory =
      new AwsAccountGatewayFactory() {
        @Override
        public AwsAccountGateway open(Access access) {
          return open(access, Map.of());
        }

        @Override
        public AwsAccountGateway open(Access access, Map<String, String> endpoints) {
          endpointsOpened.add(Map.copyOf(endpoints));
          gateway.opened++;
          return gateway;
        }
      };
  private final AwsAccountRunner runner =
      new AwsAccountRunner(
          source, factory, catalog, catalog, sink, clock, requested::addAndGet, lastPoints);

  private static Depth depth(
      String period,
      String cwagent,
      List<ExtraMetric> extra,
      boolean importTags,
      List<String> excludes,
      List<Endpoint> endpoints,
      List<UUID> teams) {
    return new Depth(period, 3, cwagent, extra, importTags, excludes, endpoints, teams);
  }

  private static Depth depth(String period) {
    return depth(period, "CWAgent", List.of(), true, List.of(), List.of(), List.of());
  }

  private AwsAccount add(List<String> services, double cap, Depth d) {
    AwsAccount a =
        AccountFakes.withDepth(
            AccountFakes.account(services, Map.of(), null, null, List.of(), cap, T0), d);
    source.accounts.add(a);
    runner.refresh(null);
    return a;
  }

  private void poll(AwsAccount a) {
    runner.pollNow(a.id(), REGION);
  }

  private static String host(String id) {
    return "ip-10-0-0-" + id.substring(2) + "." + REGION + ".compute.internal";
  }

  private static long hostId(String id) {
    return EntityIds.of(EntityKind.HOST, host(id));
  }

  private Health health(AwsAccount a, String item) {
    return runner.status(a.id()).get(0).health().get(item);
  }

  private static List<Instant> minutes(int fromAgo, int toAgo) {
    List<Instant> out = new ArrayList<>();
    for (int m = fromAgo; m >= toAgo; m--) {
      out.add(T0.minus(Duration.ofMinutes(m)));
    }
    return out;
  }

  private List<MetricQuery> sent(int call) {
    return gateway.metricCalls.get(call);
  }

  @Test
  @DisplayName(
      "T-SV-951 detailed monitoring: every completed one-minute point after the last written one"
          + " is written once (Sum / 60 s); a period that has not ended plus the settle time is"
          + " held and written by the next poll with its full value")
  void oneMinutePoints() {
    AwsAccount a = add(List.of("ec2"), 50, depth("auto"));
    gateway.ec2("i-1", "running", "m6i.large", Map.of(), true);
    gateway.times = minutes(10, 1);
    gateway.values.put("NetworkIn", 6000.0);
    // 02:57 is still filling at 03:00: CloudWatch answers a partial Sum for it.
    gateway.timedValues.put("NetworkIn|" + T0.minus(Duration.ofMinutes(3)), 3000.0);
    poll(a);

    assertThat(sent(0))
        .filteredOn(q -> q.metricName().equals("NetworkIn"))
        .allSatisfy(q -> assertThat(q.periodSeconds()).isEqualTo(60));
    // The window: 2 x 300 s + 3 min settle + 10 min late, aligned to 5 minutes.
    assertThat(gateway.windows.get(0)[0]).isEqualTo(T0.minus(Duration.ofMinutes(25)));
    assertThat(gateway.windows.get(0)[1]).isEqualTo(T0);
    long id = hostId("i-1");
    List<MetricPoint> in = sink.of(id, "aws_ec2_network_in_bytes");
    // 02:50 to 02:56 are complete (end + 3 min <= 03:00); 02:57 to 02:59 are held.
    assertThat(in).extracting(MetricPoint::ts).containsExactlyElementsOf(minutes(10, 4));
    assertThat(in).allSatisfy(p -> assertThat(p.value()).isEqualTo(100.0));

    // Five minutes later CloudWatch has the full 02:57 Sum: it and the rest are written once.
    gateway.timedValues.clear();
    clock.advance(Duration.ofSeconds(301));
    poll(a);
    in = sink.of(id, "aws_ec2_network_in_bytes");
    assertThat(in).extracting(MetricPoint::ts).containsExactlyElementsOf(minutes(10, 1));
    assertThat(in).allSatisfy(p -> assertThat(p.value()).isEqualTo(100.0));
    assertThat(in).extracting(MetricPoint::ts).doesNotHaveDuplicates();
  }

  @Test
  @DisplayName(
      "T-SV-952 restart backfill: the first poll reads the newest stored point of every series"
          + " (3 h 10 min back), reaches back to the oldest of them and writes only what is newer"
          + " (the gap filled, nothing stored written twice)")
  void restartBackfill() {
    AwsAccount a = add(List.of("ec2"), 50, depth("auto"));
    gateway.ec2("i-1", "running", "m6i.large", Map.of());
    long id = hostId("i-1");
    Instant newestStored = T0.minus(Duration.ofMinutes(60));
    stored.put(new MetricLastPoints.Series(id, "aws_ec2_cpu_utilization", Map.of()), newestStored);
    List<Instant> five = new ArrayList<>();
    for (int m = 120; m >= 5; m -= 5) {
      five.add(T0.minus(Duration.ofMinutes(m)));
    }
    gateway.times = five;
    gateway.values.put("CPUUtilization", 30.0);
    poll(a);

    assertThat(storedSince).isNotEmpty();
    assertThat(storedSince.get(0))
        .isEqualTo(T0.minus(CloudWatchWindow.MAX_BACKFILL).minus(CloudWatchWindow.LATE));
    assertThat(gateway.windows.get(0)[0]).isEqualTo(newestStored);
    List<MetricPoint> cpu = sink.of(id, "aws_ec2_cpu_utilization");
    // 02:05 to 02:50 (a 300 s point is complete 8 minutes after it starts): ten points, all after
    // the stored 02:00.
    assertThat(cpu).hasSize(10);
    assertThat(cpu).allSatisfy(p -> assertThat(p.ts()).isAfter(newestStored));
    assertThat(cpu).extracting(MetricPoint::ts).doesNotHaveDuplicates();
    // The next poll reads no stored point again (the series are known).
    int reads = storedSince.size();
    clock.advance(Duration.ofSeconds(301));
    poll(a);
    assertThat(storedSince).hasSize(reads);
  }

  @Test
  @DisplayName(
      "T-SV-953 period auto: 60 s for an instance with detailed monitoring (Monitoring.State"
          + " enabled), 300 s otherwise; 60 or 300 for every instance; the credit metrics always"
          + " 300 s")
  void period() {
    AwsAccount a = add(List.of("ec2"), 50, depth("auto"));
    gateway.ec2("i-1", "running", "t3.large", Map.of(), true);
    gateway.ec2("i-2", "running", "m6i.large", Map.of(), false);
    gateway.values.put("CPUUtilization", 1.0);
    poll(a);
    Map<String, Integer> periods = new HashMap<>();
    for (MetricQuery q : sent(0)) {
      periods.put(q.dimensions().get("InstanceId") + "/" + q.metricName(), q.periodSeconds());
    }
    assertThat(periods).containsEntry("i-1/CPUUtilization", 60);
    assertThat(periods).containsEntry("i-1/CPUCreditBalance", 300);
    assertThat(periods).containsEntry("i-1/CPUCreditUsage", 300);
    assertThat(periods).containsEntry("i-2/CPUUtilization", 300);
    assertThat(runner.instance(hostId("i-1")).orElseThrow().period()).isEqualTo(60);

    AwsAccount fixed = AccountFakes.withDepth(a, depth("300"));
    source.accounts.set(0, fixed);
    runner.refresh(a.id());
    poll(a);
    assertThat(gateway.metricCalls.get(gateway.metricCalls.size() - 1))
        .filteredOn(q -> q.metricName().equals("CPUUtilization"))
        .allSatisfy(q -> assertThat(q.periodSeconds()).isEqualTo(300));
    source.accounts.set(0, AccountFakes.withDepth(fixed, depth("60")));
    runner.refresh(a.id());
    clock.advance(Duration.ofSeconds(2));
    poll(a);
    assertThat(gateway.metricCalls.get(gateway.metricCalls.size() - 1))
        .filteredOn(q -> q.metricName().equals("CPUUtilization"))
        .allSatisfy(q -> assertThat(q.periodSeconds()).isEqualTo(60));
  }

  @Test
  @DisplayName(
      "T-SV-954 the EC2 additions: packets in and out per second (Sum / period), the EBS IO and"
          + " byte balances (Minimum), t-family credit usage (Sum as is) and surplus balance"
          + " (Maximum); 11 metrics an instance and 3 more for t-family")
  void ec2Additions() {
    AwsAccount a = add(List.of("ec2"), 50, depth("auto"));
    gateway.ec2("i-1", "running", "t3.large", Map.of());
    gateway.ec2("i-2", "running", "m6i.large", Map.of());
    gateway.values.put("NetworkPacketsIn", 30_000.0);
    gateway.values.put("NetworkPacketsOut", 15_000.0);
    gateway.values.put("EBSIOBalance%", 87.0);
    gateway.values.put("EBSByteBalance%", 91.0);
    gateway.values.put("CPUCreditUsage", 4.5);
    gateway.values.put("CPUSurplusCreditBalance", 2.0);
    poll(a);
    assertThat(sent(0)).hasSize(11 + 3 + 11);
    Map<String, String> stats = new LinkedHashMap<>();
    for (MetricQuery q : sent(0)) {
      stats.put(q.metricName(), q.stat());
    }
    assertThat(stats)
        .containsEntry("NetworkPacketsIn", "Sum")
        .containsEntry("NetworkPacketsOut", "Sum")
        .containsEntry("EBSIOBalance%", "Minimum")
        .containsEntry("EBSByteBalance%", "Minimum")
        .containsEntry("CPUCreditUsage", "Sum")
        .containsEntry("CPUSurplusCreditBalance", "Maximum");
    long t = hostId("i-1");
    long m = hostId("i-2");
    assertThat(sink.last(t, "aws_ec2_network_packets_in")).isEqualTo(100.0);
    assertThat(sink.last(t, "aws_ec2_network_packets_out")).isEqualTo(50.0);
    assertThat(sink.of(t, "aws_ec2_network_packets_in").get(0).unit()).isEqualTo("1/s");
    assertThat(sink.last(t, "aws_ec2_ebs_io_balance_percent")).isEqualTo(87.0);
    assertThat(sink.last(t, "aws_ec2_ebs_byte_balance_percent")).isEqualTo(91.0);
    assertThat(sink.of(t, "aws_ec2_ebs_byte_balance_percent").get(0).unit()).isEqualTo("percent");
    assertThat(sink.last(t, "aws_ec2_cpu_credit_usage")).isEqualTo(4.5);
    assertThat(sink.last(t, "aws_ec2_cpu_surplus_credit_balance")).isEqualTo(2.0);
    assertThat(sink.of(m, "aws_ec2_cpu_credit_usage")).isEmpty();
    assertThat(runner.inventory(a.id()).metricsPerPoll()).isEqualTo(25);
  }

  @Test
  @DisplayName(
      "T-SV-955 the CloudWatch agent: ListMetrics (recently active) of the four names in the"
          + " namespace every 15 minutes; series put on the host of their InstanceId, disk by"
          + " path (16 at most, device and fstype dropped); Average, disks Maximum; agents"
          + " without InstanceId warn cwagent_no_instance_id; an empty namespace turns it off")
  void cloudWatchAgent() {
    AwsAccount a = add(List.of("ec2"), 50, depth("auto"));
    gateway.ec2("i-1", "running", "m6i.large", Map.of());
    gateway.ec2("i-2", "running", "m6i.large", Map.of());
    gateway.listed.add(
        new ListedMetric("CWAgent", "mem_used_percent", Map.of("InstanceId", "i-1")));
    gateway.listed.add(
        new ListedMetric(
            "CWAgent",
            "mem_used_percent",
            Map.of("InstanceId", "i-1", "ImageId", "ami-1", "InstanceType", "m6i.large")));
    for (String path : List.of("/", "/data")) {
      gateway.listed.add(
          new ListedMetric(
              "CWAgent",
              "disk_used_percent",
              Map.of("InstanceId", "i-1", "path", path, "device", "nvme0n1p1", "fstype", "xfs")));
    }
    for (int i = 0; i < 20; i++) {
      gateway.listed.add(
          new ListedMetric(
              "CWAgent",
              "disk_used_percent",
              Map.of("InstanceId", "i-2", "path", String.format("/mnt/d%02d", i))));
    }
    // An instance the account does not list.
    gateway.listed.add(
        new ListedMetric("CWAgent", "mem_used_percent", Map.of("InstanceId", "i-9")));
    gateway.values.put("mem_used_percent", 71.5);
    gateway.values.put("disk_used_percent", 93.0);
    poll(a);

    assertThat(gateway.listCalls)
        .contains(
            "CWAgent/mem_used_percent recent",
            "CWAgent/swap_used_percent recent",
            "CWAgent/disk_used_percent recent",
            "CWAgent/disk_inodes_free recent");
    List<MetricQuery> agent =
        sent(0).stream().filter(q -> q.namespace().equals("CWAgent")).toList();
    // i-1: one mem series (the one with the fewest dimensions) and two paths; i-2: 16 paths.
    assertThat(agent).hasSize(1 + 2 + 16);
    assertThat(agent)
        .filteredOn(q -> q.metricName().equals("mem_used_percent"))
        .singleElement()
        .satisfies(
            q -> {
              assertThat(q.dimensions()).isEqualTo(Map.of("InstanceId", "i-1"));
              assertThat(q.stat()).isEqualTo("Average");
            });
    assertThat(agent)
        .filteredOn(q -> q.metricName().equals("disk_used_percent"))
        .allSatisfy(q -> assertThat(q.stat()).isEqualTo("Maximum"));
    long i1 = hostId("i-1");
    assertThat(sink.last(i1, "aws_ec2_mem_used_percent")).isEqualTo(71.5);
    List<MetricPoint> disk = sink.of(i1, "aws_ec2_disk_used_percent");
    assertThat(disk)
        .extracting(p -> p.labels())
        .containsExactlyInAnyOrder(Map.of("path", "/"), Map.of("path", "/data"));
    assertThat(sink.of(hostId("i-2"), "aws_ec2_disk_used_percent")).hasSize(16);
    assertThat(runner.inventory(a.id()).cwagentSeries()).isEqualTo(19);
    assertThat(health(a, AwsAccountRunner.CWAGENT).status()).isEqualTo("ok");
    assertThat(AwsAccountRunner.tier("aws_ec2_disk_used_percent"))
        .isEqualTo(AwsAccountRunner.TIER_OUTAGE);
    assertThat(AwsAccountRunner.tier("aws_ec2_mem_used_percent"))
        .isEqualTo(AwsAccountRunner.TIER_ALERT);

    // Not searched again before 15 minutes.
    int calls = gateway.listCalls.size();
    clock.advance(Duration.ofSeconds(61));
    poll(a);
    assertThat(gateway.listCalls).hasSize(calls);
    clock.advance(Duration.ofMinutes(15));
    poll(a);
    assertThat(gateway.listCalls.size()).isGreaterThan(calls);

    // An agent configured without InstanceId: nothing to put on a host, the item says why.
    Gateway other = new Gateway(clock);
    other.ec2("i-1", "running", "m6i.large", Map.of());
    other.listed.add(
        new ListedMetric("CWAgent", "mem_used_percent", Map.of("host", "ip-10-0-0-1")));
    AwsAccountRunner second =
        new AwsAccountRunner(source, access -> other, catalog, catalog, sink, clock, n -> {}, null);
    AwsAccount b = add(List.of("ec2"), 50, depth("auto"));
    second.pollNow(b.id(), REGION);
    Health h = second.status(b.id()).get(0).health().get(AwsAccountRunner.CWAGENT);
    assertThat(h.status()).isEqualTo("warning");
    assertThat(h.reason()).isEqualTo(AwsReasons.CWAGENT_NO_INSTANCE_ID);
    assertThat(AwsReasons.hint(AwsReasons.CWAGENT_NO_INSTANCE_ID)).contains("append_dimensions");

    // An empty namespace: no agent search, no cwagent item.
    AwsAccount off =
        add(
            List.of("ec2"),
            50,
            depth("auto", "", List.of(), true, List.of(), List.of(), List.of()));
    int before = gateway.listCalls.size();
    poll(off);
    assertThat(gateway.listCalls.subList(before, gateway.listCalls.size()))
        .noneMatch(c -> c.startsWith("CWAgent/"));
    assertThat(runner.status(off.id()).get(0).health()).doesNotContainKey(AwsAccountRunner.CWAGENT);
  }

  @Test
  @DisplayName(
      "T-SV-957a extra metrics: ListMetrics (recently active) per entry; series with exactly the"
          + " entry's dimension names; aws_resource aws:<account>:<region>:<namespace>:<dimension>="
          + "<value> named by the value with the connection's teams; InstanceId on the EC2 host;"
          + " the other dimensions as labels; aws_cw_<namespace>_<metric>; trimmed first by the cap")
  void extraMetrics() {
    UUID team = UUID.randomUUID();
    List<ExtraMetric> extra =
        List.of(
            new ExtraMetric(
                "AWS/ApplicationELB",
                "RequestCount",
                "Sum",
                Map.of("LoadBalancer", "*"),
                "LoadBalancer",
                true,
                60,
                null),
            new ExtraMetric(
                "AWS/ApplicationELB",
                "UnHealthyHostCount",
                "Maximum",
                Map.of("LoadBalancer", "*", "TargetGroup", "*"),
                "LoadBalancer",
                false,
                60,
                null),
            new ExtraMetric(
                "Custom/App",
                "QueueDepth",
                "Average",
                Map.of("InstanceId", "*"),
                null,
                false,
                300,
                "aws_cw_app_queue_depth"),
            new ExtraMetric("AWS/Usage", "CallCount", "Sum", Map.of(), null, false, 300, null));
    AwsAccount a =
        add(
            List.of("ec2"),
            50,
            depth("auto", "CWAgent", extra, true, List.of(), List.of(), List.of(team)));
    gateway.ec2("i-1", "running", "m6i.large", Map.of());
    gateway.listed.add(
        new ListedMetric(
            "AWS/ApplicationELB", "RequestCount", Map.of("LoadBalancer", "app/web/50dc6c49")));
    // Another dimension set of the same metric: not this entry's.
    gateway.listed.add(
        new ListedMetric(
            "AWS/ApplicationELB",
            "RequestCount",
            Map.of("LoadBalancer", "app/web/50dc6c49", "AvailabilityZone", REGION + "a")));
    gateway.listed.add(
        new ListedMetric(
            "AWS/ApplicationELB",
            "UnHealthyHostCount",
            Map.of("LoadBalancer", "app/web/50dc6c49", "TargetGroup", "targetgroup/api/73e2")));
    gateway.listed.add(new ListedMetric("Custom/App", "QueueDepth", Map.of("InstanceId", "i-1")));
    gateway.listed.add(new ListedMetric("Custom/App", "QueueDepth", Map.of("InstanceId", "i-404")));
    gateway.listed.add(new ListedMetric("AWS/Usage", "CallCount", Map.of()));
    gateway.values.put("RequestCount", 1200.0);
    gateway.values.put("UnHealthyHostCount", 1.0);
    gateway.values.put("QueueDepth", 7.0);
    gateway.values.put("CallCount", 42.0);
    poll(a);

    assertThat(gateway.listCalls)
        .contains(
            "AWS/ApplicationELB/RequestCount recent",
            "AWS/ApplicationELB/UnHealthyHostCount recent",
            "Custom/App/QueueDepth recent",
            "AWS/Usage/CallCount recent");
    String identity =
        "aws:" + AWS_ACCOUNT + ":" + REGION + ":AWS/ApplicationELB:LoadBalancer=app/web/50dc6c49";
    EntityView lb = catalog.one(EntityKind.AWS_RESOURCE, identity);
    assertThat(lb).isNotNull();
    assertThat(lb.name()).isEqualTo("app/web/50dc6c49");
    assertThat(lb.tags())
        .containsEntry("cloud_provider", "aws")
        .containsEntry("cloud_region", REGION)
        .containsEntry("aws_account", AWS_ACCOUNT)
        .containsEntry("aws_namespace", "AWS/ApplicationELB");
    assertThat(source.resourceTeams).containsEntry(lb.id(), Set.of(team));
    // RequestCount Sum per second over 60 s: 20/s, one series only.
    List<MetricPoint> requests = sink.of(lb.id(), "aws_cw_applicationelb_requestcount");
    assertThat(requests)
        .singleElement()
        .satisfies(
            p -> {
              assertThat(p.value()).isEqualTo(20.0);
              assertThat(p.labels()).isEmpty();
              assertThat(p.unit()).isEqualTo("1/s");
            });
    assertThat(sink.of(lb.id(), "aws_cw_applicationelb_unhealthyhostcount"))
        .singleElement()
        .satisfies(
            p -> assertThat(p.labels()).isEqualTo(Map.of("targetgroup", "targetgroup/api/73e2")));
    // InstanceId: on the host; an instance the account does not know: nowhere.
    assertThat(sink.last(hostId("i-1"), "aws_cw_app_queue_depth")).isEqualTo(7.0);
    assertThat(sink.named("aws_cw_app_queue_depth")).hasSize(1);
    // No resource dimension: the account and region's resource of the namespace.
    EntityView usage =
        catalog.one(EntityKind.AWS_RESOURCE, "aws:" + AWS_ACCOUNT + ":" + REGION + ":AWS/Usage");
    assertThat(usage).isNotNull();
    assertThat(usage.name()).isEqualTo("AWS/Usage / " + REGION);
    assertThat(sink.last(usage.id(), "aws_cw_usage_callcount")).isEqualTo(42.0);
    assertThat(runner.status(a.id()).get(0).extraMetrics())
        .extracting(AwsAccountRunner.ExtraCount::found, AwsAccountRunner.ExtraCount::polled)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(1, 1),
            org.assertj.core.groups.Tuple.tuple(1, 1),
            org.assertj.core.groups.Tuple.tuple(2, 1),
            org.assertj.core.groups.Tuple.tuple(1, 1));
    assertThat(runner.inventory(a.id()).extraSeries()).isEqualTo(4);
    assertThat(health(a, AwsAccountRunner.EXTRA_METRICS).status()).isEqualTo("ok");

    // A cap that pays for the instance's 11 metrics only: the extra series go first.
    source.accounts.set(
        0, AccountFakes.withDepth(AccountFakes.withCap(a, 1), a.settings().depth()));
    runner.refresh(a.id());
    clock.advance(Duration.ofSeconds(1));
    poll(a);
    List<MetricQuery> last = gateway.metricCalls.get(gateway.metricCalls.size() - 1);
    assertThat(last).hasSize(11);
    assertThat(last).allSatisfy(q -> assertThat(q.namespace()).isEqualTo("AWS/EC2"));
    assertThat(AwsAccountRunner.TIER_EXTRA).isGreaterThan(AwsAccountRunner.TIER_DETAIL);
  }

  @Test
  @DisplayName(
      "T-SV-957b the caps: at most 500 series an entry and 5,000 an account, the first in name"
          + " order; the item warns extra_metrics_capped and still counts as collecting")
  void extraCaps() {
    List<ExtraMetric> extra = new ArrayList<>();
    for (int e = 0; e < 11; e++) {
      extra.add(
          new ExtraMetric(
              "AWS/SQS",
              "M" + e,
              "Maximum",
              Map.of("QueueName", "*"),
              "QueueName",
              false,
              300,
              null));
    }
    AwsAccount a =
        add(
            List.of("ec2"),
            10_000,
            depth("auto", "", extra, true, List.of(), List.of(), List.of()));
    for (int e = 0; e < 11; e++) {
      for (int q = 0; q < (e == 0 ? 501 : 500); q++) {
        gateway.listed.add(
            new ListedMetric("AWS/SQS", "M" + e, Map.of("QueueName", String.format("q%04d", q))));
      }
    }
    poll(a);
    AwsAccountRunner.RegionStatus st = runner.status(a.id()).get(0);
    assertThat(st.extraMetrics().get(0).found()).isEqualTo(501);
    assertThat(st.extraMetrics().get(0).polled()).isEqualTo(500);
    // 11 x 500 found and kept per entry; the account keeps 5,000.
    assertThat(runner.costPlan(a.id()).metricsPerPoll()).isEqualTo(5_000);
    Health h = health(a, AwsAccountRunner.EXTRA_METRICS);
    assertThat(h.status()).isEqualTo("warning");
    assertThat(h.reason()).isEqualTo(AwsReasons.EXTRA_METRICS_CAPPED);
    assertThat(AwsAccountRunner.collectionValue(AwsAccountRunner.EXTRA_METRICS, h, null))
        .isEqualTo(1.0);
    // The kept series of entry 0 are the first queue names.
    List<String> queues =
        gateway.metricCalls.stream()
            .flatMap(List::stream)
            .filter(q -> q.metricName().equals("M0"))
            .map(q -> q.dimensions().get("QueueName"))
            .sorted()
            .toList();
    assertThat(queues).hasSize(500).startsWith("q0000").endsWith("q0499");
  }

  @Test
  @DisplayName(
      "T-SV-958a tag import: the instance's tags on the host (keys normalized, at most 32 entity"
          + " tags), aws: keys and excluded globs never, a removed tag removed, env/team/name"
          + " mapping kept; import off keeps only the mapped tags")
  void tagImport() {
    AwsAccount base =
        AccountFakes.withDepth(
            AccountFakes.account(List.of("ec2"), Map.of(), "Environment", null, List.of(), 50, T0),
            depth(
                "auto",
                "CWAgent",
                List.of(),
                true,
                List.of("secret*", "Owner?Email"),
                List.of(),
                List.of()));
    source.accounts.add(base);
    runner.refresh(null);
    Map<String, String> tags = new LinkedHashMap<>();
    tags.put("Environment", "prod");
    tags.put("Cost-Center", "cc-42");
    tags.put("aws:cloudformation:stack-name", "web");
    tags.put("SecretRef", "x");
    tags.put("Owner_Email", "someone@example.com");
    tags.put("Service", "checkout");
    tags.put("Owner", "payments");
    gateway.ec2("i-1", "running", "m6i.large", tags);
    poll(base);
    long id = hostId("i-1");
    EntityView v = catalog.views.get(id);
    assertThat(v.env()).isEqualTo("prod");
    assertThat(v.tags())
        .containsEntry("cost_center", "cc-42")
        .containsEntry("owner", "payments")
        .containsEntry("environment", "prod")
        .containsEntry("cloud_region", REGION)
        // service is a reserved key (MetricTags.RESERVED): never imported.
        .doesNotContainKeys("service", "secretref", "owner_email", "aws_cloudformation_stack_name");
    assertThat(runner.instance(id).orElseThrow().tags())
        .containsEntry("Cost-Center", "cc-42")
        .containsEntry("Environment", "prod")
        .doesNotContainKeys("aws:cloudformation:stack-name", "SecretRef", "Owner_Email");

    // The tag is removed from the instance: gone from the host at the next status poll.
    tags.remove("Cost-Center");
    gateway.ec2("i-1", "running", "m6i.large", tags);
    clock.advance(Duration.ofSeconds(61));
    poll(base);
    assertThat(catalog.views.get(id).tags()).doesNotContainKey("cost_center");

    // Import off: only the mapped tags.
    source.accounts.set(
        0,
        AccountFakes.withDepth(
            base, depth("auto", "CWAgent", List.of(), false, List.of(), List.of(), List.of())));
    runner.refresh(base.id());
    clock.advance(Duration.ofSeconds(61));
    poll(base);
    assertThat(catalog.views.get(id).tags()).doesNotContainKeys("owner", "environment");
    assertThat(runner.instance(id).orElseThrow().tags()).isEqualTo(Map.of("Environment", "prod"));
  }

  @Test
  @DisplayName(
      "T-SV-959a endpoint overrides reach the gateway per service: a region's entry wins over an"
          + " all-regions one; none without overrides")
  void endpointOverrides() {
    AwsAccount a =
        add(
            List.of("ec2"),
            50,
            depth(
                "auto",
                "CWAgent",
                List.of(),
                true,
                List.of(),
                List.of(
                    new Endpoint(
                        "monitoring",
                        null,
                        "https://vpce-0a1b2c3d.monitoring." + REGION + ".vpce.amazonaws.com"),
                    new Endpoint("ec2", null, "https://ec2.us-east-1.amazonaws.com"),
                    new Endpoint(
                        "ec2",
                        REGION,
                        "https://vpce-0a1b2c3d.ec2." + REGION + ".vpce.amazonaws.com")),
                List.of()));
    gateway.ec2("i-1", "running", "m6i.large", Map.of());
    poll(a);
    assertThat(endpointsOpened)
        .first()
        .isEqualTo(
            Map.of(
                "monitoring",
                "https://vpce-0a1b2c3d.monitoring." + REGION + ".vpce.amazonaws.com",
                "ec2",
                "https://vpce-0a1b2c3d.ec2." + REGION + ".vpce.amazonaws.com"));
    AwsAccount plain = add(List.of("ec2"), 50, depth("auto"));
    poll(plain);
    assertThat(endpointsOpened.get(endpointsOpened.size() - 1)).isEmpty();
  }

  @Test
  @DisplayName(
      "T-SV-960 aws_collection_ok every minute per item on the account and region's aws_resource"
          + " (aws:<account>:<region>, alias aws-conn:<connection>:<region>), labels item and"
          + " connection: 1 ok, 0 failing or no data or capped to nothing; none before the first"
          + " try")
  void collectionOk() {
    AwsAccount a = add(List.of("ec2"), 50, depth("auto"));
    gateway.ec2("i-1", "running", "m6i.large", Map.of());
    // Nothing tried yet: nothing written.
    runner.refresh(null);
    runner.collectionTick(T0);
    assertThat(sink.named(AwsAccountRunner.COLLECTION_OK)).isEmpty();

    // CloudWatch returns nothing for the instance: ec2 ok, cloudwatch no data.
    poll(a);
    runner.collectionTick(T0.plusSeconds(60));
    long entity = EntityIds.of(EntityKind.AWS_RESOURCE, "aws:" + AWS_ACCOUNT + ":" + REGION);
    EntityView v = catalog.views.get(entity);
    assertThat(v).isNotNull();
    assertThat(v.name()).isEqualTo("prod-account / " + REGION);
    assertThat(catalog.resolve(EntityKind.AWS_RESOURCE, "aws-conn:" + a.id() + ":" + REGION))
        .isEqualTo(entity);
    Map<String, Double> byItem = new HashMap<>();
    for (MetricPoint p : sink.of(entity, AwsAccountRunner.COLLECTION_OK)) {
      assertThat(p.labels()).containsEntry("connection", a.id().toString());
      assertThat(p.ts()).isEqualTo(T0.plusSeconds(60));
      byItem.put(p.labels().get("item"), p.value());
    }
    assertThat(byItem)
        .containsEntry("ec2", 1.0)
        .containsEntry(AwsAccountRunner.CLOUDWATCH, 0.0)
        .containsEntry(AwsAccountRunner.CWAGENT, 1.0);
    // Once a minute.
    runner.collectionTick(T0.plusSeconds(90));
    assertThat(sink.of(entity, AwsAccountRunner.COLLECTION_OK)).hasSize(byItem.size());

    // Points again and a denied DescribeInstances: cloudwatch 1, ec2 0.
    gateway.values.put("CPUUtilization", 3.0);
    gateway.fail.put("DescribeInstances", AwsReasons.ACCESS_DENIED);
    clock.advance(Duration.ofSeconds(301));
    poll(a);
    runner.collectionTick(T0.plusSeconds(301));
    Map<String, Double> next = new HashMap<>();
    for (MetricPoint p : sink.of(entity, AwsAccountRunner.COLLECTION_OK)) {
      if (p.ts().equals(T0.plusSeconds(300))) {
        next.put(p.labels().get("item"), p.value());
      }
    }
    assertThat(next).containsEntry("ec2", 0.0).containsEntry(AwsAccountRunner.CLOUDWATCH, 1.0);

    // The cost cap trims everything: 0; trims some: 1.
    Health limited = new Health("warning", AwsReasons.COST_LIMIT, null, null, T0, T0);
    assertThat(
            AwsAccountRunner.collectionValue(
                AwsAccountRunner.CLOUDWATCH,
                limited,
                new AwsAccountRunner.CostPlan(
                    AwsAccountRunner.COST_LIMITED, 10, 0, 1, 100, 0, 100, T0)))
        .isEqualTo(0.0);
    assertThat(
            AwsAccountRunner.collectionValue(
                AwsAccountRunner.CLOUDWATCH,
                limited,
                new AwsAccountRunner.CostPlan(
                    AwsAccountRunner.COST_LIMITED, 10, 1, 1, 100, 11, 89, T0)))
        .isEqualTo(1.0);
    assertThat(AwsAccountRunner.collectionValue("ec2", Health.PENDING, null)).isNull();
  }
}
