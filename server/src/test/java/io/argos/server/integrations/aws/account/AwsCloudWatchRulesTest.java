/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.integrations.TargetRules.Invalid;
import io.argos.server.integrations.aws.AwsRules;
import io.argos.server.integrations.aws.account.AwsAccount.ExtraMetric;
import io.argos.server.integrations.aws.account.AwsAccountGateway.ListedMetric;
import io.argos.server.integrations.aws.account.AwsExtraMetrics.Input;
import io.argos.server.integrations.aws.account.AwsMetricDiscovery.AgentFound;
import io.argos.server.integrations.aws.account.AwsMetricDiscovery.ExtraFound;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The rules of the CloudWatch depth of an AWS account connection (ADR-0011 C-347, docs/27 section
 * 3.1 item 8): tag import, extra metric entries and presets, the agent and extra metric discovery,
 * endpoint overrides and the depth settings.
 */
@Tag("req:C-347")
class AwsCloudWatchRulesTest {

  private static void invalid(ThrowingCallable call, String field, String code) {
    assertThatThrownBy(call)
        .isInstanceOfSatisfying(
            Invalid.class,
            e -> {
              assertThat(e.field()).isEqualTo(field);
              assertThat(e.code()).isEqualTo(code);
            });
  }

  @Test
  @DisplayName(
      "T-SV-961 tag import: aws: keys, excluded globs (* and ?, case ignored), reserved and the"
          + " runner's own keys never; at most 50 in key order, keys clipped at 128 and values at"
          + " 256; entity tags normalized ([a-z_][a-z0-9_]{0,31}, values 128) within the room left")
  void tagImport() {
    Map<String, String> tags = new LinkedHashMap<>();
    tags.put("aws:autoscaling:groupName", "web-asg");
    tags.put("AWS:Other", "x");
    tags.put("Cost-Center", "cc-42");
    tags.put("SecretToken", "not-imported");
    tags.put("owner1email", "not-imported");
    tags.put("Service", "reserved");
    tags.put("instance_type", "own");
    tags.put("k".repeat(200), "v".repeat(300));
    Map<String, String> got =
        AwsTagImport.imported(tags, List.of("secret*", "OWNER?EMAIL"), Set.of("instance_type"));
    assertThat(got).containsEntry("Cost-Center", "cc-42");
    assertThat(got)
        .doesNotContainKeys(
            "aws:autoscaling:groupName",
            "AWS:Other",
            "SecretToken",
            "owner1email",
            "Service",
            "instance_type");
    String longKey = "k".repeat(AwsTagImport.MAX_KEY);
    assertThat(got).containsKey(longKey);
    assertThat(got.get(longKey)).hasSize(AwsTagImport.MAX_VALUE);

    Map<String, String> many = new HashMap<>();
    for (int i = 0; i < 80; i++) {
      many.put(String.format("t%02d", i), "v" + i);
    }
    Map<String, String> fifty = AwsTagImport.imported(many, List.of(), Set.of());
    assertThat(fifty).hasSize(AwsTagImport.MAX_TAGS);
    assertThat(fifty.keySet()).first().isEqualTo("t00");
    assertThat(fifty).containsKey("t49").doesNotContainKey("t50");

    assertThat(AwsTagImport.entityKey("Cost-Center")).isEqualTo("cost_center");
    assertThat(AwsTagImport.entityKey("1st")).isEqualTo("_1st");
    assertThat(AwsTagImport.entityKey("---")).isNull();
    assertThat(AwsTagImport.entityKey("x".repeat(40))).hasSize(32);
    Map<String, String> entity =
        AwsTagImport.entityTags(
            Map.of("Cost-Center", "cc-42", "cost_center", "other", "Team Name", "v".repeat(200)),
            5);
    // "Cost-Center" and "cost_center" normalize alike: the first in key order wins.
    assertThat(entity).containsEntry("cost_center", "cc-42");
    assertThat(entity.get("team_name")).hasSize(AwsTagImport.ENTITY_VALUE);
    assertThat(AwsTagImport.entityTags(fifty, 3)).hasSize(3);
    assertThat(AwsTagImport.entityTags(fifty, 0)).isEmpty();
  }

  private static Input input(
      String ns, String metric, String stat, Map<String, String> dims, String resource) {
    return new Input(ns, metric, stat, dims, resource, null, null, null);
  }

  @Test
  @DisplayName(
      "T-SV-962 extra metric entries: at most 50, namespace, metric and statistic required, at most"
          + " 10 dimensions, the resource dimension among them, per_second only with Sum, period"
          + " 60 or 300, a given name aws_cw_ only, stored names unique; every preset is valid")
  void extraMetricEntries() {
    List<ExtraMetric> ok =
        AwsExtraMetrics.check(
            List.of(
                new Input(
                    "AWS/SQS",
                    "ApproximateAgeOfOldestMessage",
                    "Maximum",
                    Map.of("QueueName", "*"),
                    "QueueName",
                    null,
                    null,
                    null),
                new Input(
                    " Custom/App ",
                    "Requests",
                    "Sum",
                    Map.of(),
                    null,
                    true,
                    60,
                    "aws_cw_app_requests"),
                input("AWS/ApplicationELB", "TargetResponseTime", "p95", Map.of(), null)));
    assertThat(ok).hasSize(3);
    assertThat(ok.get(0).period()).isEqualTo(300);
    assertThat(ok.get(0).perSecond()).isFalse();
    assertThat(ok.get(1).namespace()).isEqualTo("Custom/App");
    assertThat(AwsExtraMetrics.storedName(ok.get(0)))
        .isEqualTo("aws_cw_sqs_approximateageofoldestmessage");
    assertThat(AwsExtraMetrics.storedName(ok.get(1))).isEqualTo("aws_cw_app_requests");
    assertThat(AwsExtraMetrics.derivedName("Custom/App", "Req.Count"))
        .isEqualTo("aws_cw_custom_app_req_count");
    assertThat(AwsExtraMetrics.labelKey("TargetGroup")).isEqualTo("targetgroup");
    assertThat(AwsExtraMetrics.labelKey("Service")).isEqualTo("dim_service");
    assertThat(AwsExtraMetrics.labelKey("3az")).isEqualTo("dim_3az");
    assertThat(AwsExtraMetrics.labelValue("x".repeat(300))).hasSize(128);

    List<Input> tooMany = new ArrayList<>();
    for (int i = 0; i < AwsExtraMetrics.MAX_ENTRIES + 1; i++) {
      tooMany.add(input("AWS/SQS", "M" + i, "Sum", Map.of(), null));
    }
    invalid(() -> AwsExtraMetrics.check(tooMany), "extra_metrics", "too_many");
    invalid(
        () -> AwsExtraMetrics.check(List.of(input(" ", "M", "Sum", Map.of(), null))),
        "extra_metrics[0].namespace",
        "required");
    invalid(
        () -> AwsExtraMetrics.check(List.of(input("AWS/SQS", null, "Sum", Map.of(), null))),
        "extra_metrics[0].metric",
        "required");
    invalid(
        () -> AwsExtraMetrics.check(List.of(input("AWS/SQS", "M", "Median", Map.of(), null))),
        "extra_metrics[0].stat",
        "invalid");
    Map<String, String> eleven = new HashMap<>();
    for (int i = 0; i < 11; i++) {
      eleven.put("D" + i, "*");
    }
    invalid(
        () -> AwsExtraMetrics.check(List.of(input("AWS/SQS", "M", "Sum", eleven, null))),
        "extra_metrics[0].dimensions",
        "too_many");
    invalid(
        () ->
            AwsExtraMetrics.check(
                List.of(input("AWS/SQS", "M", "Sum", Map.of("QueueName", "*"), "Other"))),
        "extra_metrics[0].resource_dimension",
        "not_in_dimensions");
    invalid(
        () ->
            AwsExtraMetrics.check(
                List.of(new Input("AWS/SQS", "M", "Average", Map.of(), null, true, null, null))),
        "extra_metrics[0].per_second",
        "sum_only");
    invalid(
        () ->
            AwsExtraMetrics.check(
                List.of(new Input("AWS/SQS", "M", "Sum", Map.of(), null, null, 120, null))),
        "extra_metrics[0].period",
        "invalid");
    for (String name : List.of("aws_ec2_cpu_utilization", "my_metric", "aws_cw_", "Aws_cw_x")) {
      invalid(
          () ->
              AwsExtraMetrics.check(
                  List.of(new Input("AWS/SQS", "M", "Sum", Map.of(), null, null, null, name))),
          "extra_metrics[0].name",
          "invalid");
    }
    invalid(
        () ->
            AwsExtraMetrics.check(
                List.of(
                    input("AWS/SQS", "Age", "Maximum", Map.of(), null),
                    input("AWS/SQS", "age", "Minimum", Map.of(), null))),
        "extra_metrics[1].name",
        "name_conflict");

    assertThat(AwsExtraMetrics.PRESETS)
        .extracting(AwsExtraMetrics.Preset::key)
        .containsExactly("alb", "nlb", "nat_gateway", "ebs", "sqs", "lambda");
    for (AwsExtraMetrics.Preset p : AwsExtraMetrics.PRESETS) {
      List<Input> in = new ArrayList<>();
      for (AwsExtraMetrics.PresetMetric m : p.metrics()) {
        assertThat(m.dimensions()).containsKey(p.resourceDimension());
        in.add(input(p.namespace(), m.metric(), m.stat(), m.dimensions(), p.resourceDimension()));
      }
      assertThat(AwsExtraMetrics.check(in)).as(p.key()).hasSize(p.metrics().size());
    }
  }

  @Test
  @DisplayName(
      "T-SV-963 discovery: agent series of the account's instances only, the fewest dimensions per"
          + " instance, disks per path (16, in path order, device and fstype not labels), agents"
          + " without InstanceId counted; extra series with exactly the entry's dimension names"
          + " (any without), fixed values matched, other dimensions as labels, 500 an entry")
  void discovery() {
    AwsMetricDiscovery.AgentMetric disk =
        AwsMetricDiscovery.AGENT_METRICS.stream()
            .filter(m -> m.perPath())
            .findFirst()
            .orElseThrow();
    assertThat(AwsMetricDiscovery.AGENT_METRICS)
        .extracting(AwsMetricDiscovery.AgentMetric::cloudWatchName)
        .containsExactly(
            "mem_used_percent", "swap_used_percent", "disk_used_percent", "disk_inodes_free");
    List<ListedMetric> listed = new ArrayList<>();
    for (int i = 19; i >= 0; i--) {
      listed.add(
          new ListedMetric(
              "CWAgent",
              "disk_used_percent",
              Map.of(
                  "InstanceId",
                  "i-1",
                  "path",
                  "/p" + (char) ('a' + i),
                  "device",
                  "d",
                  "fstype",
                  "xfs")));
    }
    listed.add(
        new ListedMetric("CWAgent", "disk_used_percent", Map.of("InstanceId", "i-2", "path", "/")));
    listed.add(new ListedMetric("CWAgent", "disk_used_percent", Map.of("host", "h1", "path", "/")));
    listed.add(new ListedMetric("CWAgent", "disk_used_percent", Map.of("InstanceId", "i-1")));
    AgentFound f = AwsMetricDiscovery.agentSeries(disk, listed, Set.of("i-1"));
    assertThat(f.series()).hasSize(AwsMetricDiscovery.MAX_PATHS);
    assertThat(f.series()).allSatisfy(s -> assertThat(s.instanceId()).isEqualTo("i-1"));
    assertThat(f.series().get(0).labels()).isEqualTo(Map.of("path", "/pa"));
    assertThat(f.series().get(15).labels()).isEqualTo(Map.of("path", "/pp"));
    assertThat(f.withoutInstanceId()).isEqualTo(1);
    assertThat(f.found()).isEqualTo(listed.size());

    AwsMetricDiscovery.AgentMetric mem = AwsMetricDiscovery.AGENT_METRICS.get(0);
    AgentFound m =
        AwsMetricDiscovery.agentSeries(
            mem,
            List.of(
                new ListedMetric(
                    "CWAgent", "mem_used_percent", Map.of("InstanceId", "i-1", "ImageId", "ami-1")),
                new ListedMetric("CWAgent", "mem_used_percent", Map.of("InstanceId", "i-1"))),
            Set.of("i-1"));
    assertThat(m.series())
        .singleElement()
        .satisfies(
            s -> {
              assertThat(s.dimensions()).isEqualTo(Map.of("InstanceId", "i-1"));
              assertThat(s.labels()).isEmpty();
            });

    ExtraMetric tg =
        new ExtraMetric(
            "AWS/ApplicationELB",
            "UnHealthyHostCount",
            "Maximum",
            Map.of("LoadBalancer", "app/web/1", "TargetGroup", "*"),
            "LoadBalancer",
            false,
            60,
            null);
    ExtraFound x =
        AwsMetricDiscovery.extraSeries(
            2,
            tg,
            List.of(
                new ListedMetric(
                    "AWS/ApplicationELB",
                    "UnHealthyHostCount",
                    Map.of("LoadBalancer", "app/web/1", "TargetGroup", "targetgroup/b/2")),
                new ListedMetric(
                    "AWS/ApplicationELB",
                    "UnHealthyHostCount",
                    Map.of("LoadBalancer", "app/web/1", "TargetGroup", "targetgroup/a/1")),
                new ListedMetric(
                    "AWS/ApplicationELB",
                    "UnHealthyHostCount",
                    Map.of("LoadBalancer", "app/other/9", "TargetGroup", "targetgroup/a/1")),
                new ListedMetric(
                    "AWS/ApplicationELB",
                    "UnHealthyHostCount",
                    Map.of(
                        "LoadBalancer", "app/web/1",
                        "TargetGroup", "targetgroup/a/1",
                        "AvailabilityZone", "ap-northeast-2a"))));
    assertThat(x.found()).isEqualTo(2);
    assertThat(x.capped()).isFalse();
    assertThat(x.series())
        .extracting(AwsMetricDiscovery.ExtraSeries::labels)
        .containsExactly(
            Map.of("targetgroup", "targetgroup/a/1"), Map.of("targetgroup", "targetgroup/b/2"));
    assertThat(x.series())
        .allSatisfy(
            s -> {
              assertThat(s.resource()).isEqualTo("app/web/1");
              assertThat(s.index()).isEqualTo(2);
            });

    ExtraMetric any = new ExtraMetric("AWS/SQS", "M", "Sum", Map.of(), null, false, 300, null);
    List<ListedMetric> queues = new ArrayList<>();
    for (int i = 0; i < 600; i++) {
      queues.add(new ListedMetric("AWS/SQS", "M", Map.of("QueueName", String.format("q%03d", i))));
    }
    ExtraFound c = AwsMetricDiscovery.extraSeries(0, any, queues);
    assertThat(c.found()).isEqualTo(600);
    assertThat(c.series()).hasSize(AwsExtraMetrics.MAX_SERIES_PER_ENTRY);
    assertThat(c.capped()).isTrue();
    assertThat(c.series().get(0).labels()).isEqualTo(Map.of("queuename", "q000"));
    assertThat(c.series().get(499).labels()).isEqualTo(Map.of("queuename", "q499"));
  }

  @Test
  @DisplayName(
      "T-SV-964 endpoint overrides: https to the service's own AWS endpoint names (regional, FIPS,"
          + " dual-stack, VPC interface, China) only, port 443, no path, query or user info;"
          + " checked again at use, the signing region the connection's, a test endpoint first")
  void endpointOverrides() {
    for (String[] ok :
        new String[][] {
          {"monitoring", "https://monitoring.ap-northeast-2.amazonaws.com/"},
          {"monitoring", "https://monitoring-fips.us-east-1.amazonaws.com"},
          {"monitoring", "https://monitoring.us-east-1.api.aws"},
          {"monitoring", "https://vpce-0a1b2c3d-4e5f.monitoring.ap-northeast-2.vpce.amazonaws.com"},
          {"ec2", "https://ec2.cn-north-1.amazonaws.com.cn:443"},
          {"ec2", "https://ec2.us-gov-west-1.amazonaws.com"},
          {"sts", "https://sts.amazonaws.com"},
          {"sts", "HTTPS://STS.AP-NORTHEAST-2.AMAZONAWS.COM"},
          {"kafka", "https://kafka.eu-west-1.amazonaws.com"},
        }) {
      String got = AwsRules.endpointOverride(ok[1], ok[0], "url");
      assertThat(got).as(ok[1]).startsWith("https://").doesNotEndWith("/").isLowerCase();
    }
    for (String[] bad :
        new String[][] {
          {"http://monitoring.ap-northeast-2.amazonaws.com", "https_required"},
          {"ftp://monitoring.ap-northeast-2.amazonaws.com", "https_required"},
          {"monitoring.ap-northeast-2.amazonaws.com", "https_required"},
          {"https://evil.example.com", "host_not_allowed"},
          {"https://monitoring.ap-northeast-2.amazonaws.com.evil.example", "host_not_allowed"},
          {"https://abc123.execute-api.ap-northeast-2.amazonaws.com", "host_not_allowed"},
          {"https://my-alb-1.ap-northeast-2.elb.amazonaws.com", "host_not_allowed"},
          {"https://bucket.s3.amazonaws.com", "host_not_allowed"},
          {"https://ec2.ap-northeast-2.amazonaws.com", "host_not_allowed"},
          {"https://169.254.169.254", "host_not_allowed"},
          {"https://user:pw@monitoring.ap-northeast-2.amazonaws.com", "host_not_allowed"},
          {"https://monitoring.ap-northeast-2.amazonaws.com:8443", "port_not_allowed"},
          {"https://monitoring.ap-northeast-2.amazonaws.com/v1", "path_not_allowed"},
          {"https://monitoring.ap-northeast-2.amazonaws.com/?x=1", "path_not_allowed"},
          {"https://monitoring.ap-northeast-2.amazonaws.com#f", "path_not_allowed"},
          {"", "invalid"},
          {"https://monitoring.ap-northeast-2\t.amazonaws.com", "invalid"},
        }) {
      invalid(() -> AwsRules.endpointOverride(bad[0], "monitoring", "url"), "url", bad[1]);
    }

    AwsRules.AccountEndpoints e =
        AwsRules.accountEndpoints(
            "ap-northeast-2",
            null,
            Map.of("monitoring", "https://vpce-1.monitoring.ap-northeast-2.vpce.amazonaws.com"));
    assertThat(e.monitoring())
        .isEqualTo(URI.create("https://vpce-1.monitoring.ap-northeast-2.vpce.amazonaws.com"));
    assertThat(e.ec2()).isEqualTo(URI.create("https://ec2.ap-northeast-2.amazonaws.com"));
    assertThat(e.signingRegion()).isEqualTo("ap-northeast-2");
    // A stored value that no longer passes is refused at use.
    invalid(
        () ->
            AwsRules.accountEndpoints(
                "ap-northeast-2", null, Map.of("sts", "https://sts.evil.example")),
        "endpoints",
        "host_not_allowed");
    // A development build's test endpoint wins over the overrides.
    URI test = URI.create("http://127.0.0.1:4566");
    assertThat(
            AwsRules.accountEndpoints(
                    "ap-northeast-2", test, Map.of("monitoring", "https://sts.evil.example"))
                .monitoring())
        .isEqualTo(test);
  }

  @Test
  @DisplayName(
      "T-SV-965 depth settings: period auto/60/300, settle 1 to 15 minutes, agent namespace"
          + " (default CWAgent, empty off), excluded keys 50, endpoints per service and region of"
          + " the connection once, teams 20 distinct UUIDs, external id format")
  void depthSettings() {
    assertThat(AwsAccountRules.period(null)).isEqualTo(AwsAccount.PERIOD_AUTO);
    assertThat(AwsAccountRules.period(" 60 ")).isEqualTo("60");
    assertThat(AwsAccountRules.period("AUTO")).isEqualTo("auto");
    invalid(() -> AwsAccountRules.period("120"), "period", "invalid");
    assertThat(AwsAccountRules.settleMinutes(null)).isEqualTo(3);
    assertThat(AwsAccountRules.settleMinutes(15)).isEqualTo(15);
    invalid(() -> AwsAccountRules.settleMinutes(0), "settle_minutes", "out_of_range");
    invalid(() -> AwsAccountRules.settleMinutes(16), "settle_minutes", "out_of_range");
    assertThat(AwsAccountRules.cwagentNamespace(null)).isEqualTo("CWAgent");
    assertThat(AwsAccountRules.cwagentNamespace("  ")).isEmpty();
    assertThat(AwsAccountRules.cwagentNamespace("Custom/Agent")).isEqualTo("Custom/Agent");
    invalid(() -> AwsAccountRules.cwagentNamespace("bad ns"), "cwagent_namespace", "invalid");

    assertThat(AwsAccountRules.excludeTagKeys(List.of("a*", "a*", " b ")))
        .containsExactly("a*", "b");
    List<String> tooMany = new ArrayList<>();
    for (int i = 0; i < 51; i++) {
      tooMany.add("k" + i);
    }
    invalid(() -> AwsAccountRules.excludeTagKeys(tooMany), "exclude_tag_keys", "too_many");
    invalid(() -> AwsAccountRules.excludeTagKeys(List.of("")), "exclude_tag_keys", "invalid");

    List<String> regions = List.of("ap-northeast-2", "us-east-1");
    List<AwsAccount.Endpoint> eps =
        AwsAccountRules.endpoints(
            List.of(
                new AwsAccount.Endpoint(
                    "Monitoring", null, "https://monitoring.ap-northeast-2.amazonaws.com/"),
                new AwsAccount.Endpoint(
                    "monitoring", "us-east-1", "https://monitoring-fips.us-east-1.amazonaws.com")),
            regions);
    assertThat(eps)
        .containsExactly(
            new AwsAccount.Endpoint(
                "monitoring", null, "https://monitoring.ap-northeast-2.amazonaws.com"),
            new AwsAccount.Endpoint(
                "monitoring", "us-east-1", "https://monitoring-fips.us-east-1.amazonaws.com"));
    invalid(
        () ->
            AwsAccountRules.endpoints(
                List.of(new AwsAccount.Endpoint("rds", null, "https://rds.amazonaws.com")),
                regions),
        "endpoints[0].service",
        "invalid");
    invalid(
        () ->
            AwsAccountRules.endpoints(
                List.of(
                    new AwsAccount.Endpoint(
                        "ec2", "eu-west-1", "https://ec2.eu-west-1.amazonaws.com")),
                regions),
        "endpoints[0].region",
        "not_in_regions");
    invalid(
        () ->
            AwsAccountRules.endpoints(
                List.of(
                    new AwsAccount.Endpoint("sts", null, "https://sts.amazonaws.com"),
                    new AwsAccount.Endpoint("sts", null, "https://sts.us-east-1.amazonaws.com")),
                regions),
        "endpoints[1].service",
        "duplicate");
    invalid(
        () ->
            AwsAccountRules.endpoints(
                List.of(new AwsAccount.Endpoint("sts", null, "https://sts.evil.example")), regions),
        "endpoints[0].url",
        "host_not_allowed");

    UUID t = UUID.randomUUID();
    assertThat(AwsAccountRules.teams(List.of(t.toString(), " " + t + " "))).containsExactly(t);
    invalid(() -> AwsAccountRules.teams(List.of("not-a-uuid")), "teams", "invalid");
    List<String> many = new ArrayList<>();
    for (int i = 0; i < 21; i++) {
      many.add(UUID.randomUUID().toString());
    }
    invalid(() -> AwsAccountRules.teams(many), "teams", "too_many");

    String generated = UUID.randomUUID().toString();
    assertThat(AwsAccountRules.connectionExternalId(generated)).isEqualTo(generated);
    assertThat(AwsAccountRules.connectionExternalId(" ")).isNull();
    invalid(() -> AwsAccountRules.connectionExternalId("a b"), "external_id", "invalid");
  }
}
