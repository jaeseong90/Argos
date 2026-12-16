/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.integrations.TargetRules.Invalid;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SV-640, T-SV-641, T-SV-657: the AWS account connection's validation, monthly cost estimate and
 * the most metrics a cap pays for.
 */
@Tag("req:SEC-141")
class AwsAccountRulesTest {

  private static void invalid(Runnable r, String field, String code) {
    assertThatThrownBy(r::run)
        .isInstanceOf(Invalid.class)
        .satisfies(
            e -> {
              assertThat(((Invalid) e).field()).isEqualTo(field);
              assertThat(((Invalid) e).code()).isEqualTo(code);
            });
  }

  @Test
  @DisplayName(
      "T-SV-640 regions: 1 to 10, distinct, one supported partition; services ec2 and msk only;"
          + " tag filters at most 10 without aws: keys; intervals 60 to 3600; cap 1 to 10000")
  void validation() {
    assertThat(AwsAccountRules.regions(List.of(" AP-NORTHEAST-2 ", "us-east-1")))
        .containsExactly("ap-northeast-2", "us-east-1");
    invalid(() -> AwsAccountRules.regions(List.of()), "regions", "required");
    invalid(() -> AwsAccountRules.regions(List.of("seoul")), "regions", "invalid");
    invalid(
        () -> AwsAccountRules.regions(List.of("us-east-1", "us-east-1")), "regions", "duplicate");
    invalid(
        () -> AwsAccountRules.regions(List.of("us-east-1", "cn-north-1")),
        "regions",
        "partition_mismatch");
    invalid(() -> AwsAccountRules.regions(Arrays.asList(new String[11])), "regions", "too_many");
    assertThat(AwsAccountRules.services(List.of("EC2", "msk"))).containsExactly("ec2", "msk");
    invalid(() -> AwsAccountRules.services(List.of("rds")), "services", "invalid");
    invalid(() -> AwsAccountRules.services(null), "services", "required");
    assertThat(AwsAccountRules.tagFilters(Map.of("env", "prod"))).containsEntry("env", "prod");
    invalid(
        () -> AwsAccountRules.tagFilters(Map.of("aws:cloudformation:stack-name", "x")),
        "ec2_tag_filters",
        "invalid");
    Map<String, String> many = new LinkedHashMap<>();
    for (int i = 0; i < 11; i++) {
      many.put("k" + i, "v");
    }
    invalid(() -> AwsAccountRules.tagFilters(many), "ec2_tag_filters", "too_many");
    assertThat(AwsAccountRules.mappedTag(" ", "env_tag")).isNull();
    assertThat(AwsAccountRules.mappedTag("Environment", "env_tag")).isEqualTo("Environment");
    assertThat(AwsAccountRules.flowWatch(List.of("orders", "orders"))).containsExactly("orders");
    invalid(() -> AwsAccountRules.flowWatch(List.of("bad name")), "flow_watch_clusters", "invalid");
    assertThat(AwsAccountRules.interval(null, 300, "cloudwatch_interval_seconds")).isEqualTo(300);
    invalid(
        () -> AwsAccountRules.interval(30, 300, "cloudwatch_interval_seconds"),
        "cloudwatch_interval_seconds",
        "out_of_range");
    assertThat(AwsAccountRules.costLimit(null)).isEqualTo(50.0);
    invalid(() -> AwsAccountRules.costLimit(0.5), "monthly_cost_limit_usd", "out_of_range");
    invalid(() -> AwsAccountRules.name("  "), "name", "required");
    invalid(
        () -> AwsAccountRules.accessKeyId("ASIAIOSFODNN7EXAMPLE"),
        "access_key_id",
        "temporary_key");
    invalid(() -> AwsAccountRules.secretAccessKey(""), "secret_access_key", "required");
    // A denied call names the IAM action, not the RDS actions of the CloudWatch target hint.
    assertThat(
            AwsAccountRules.hint(
                io.argos.server.integrations.aws.AwsReasons.ACCESS_DENIED, "kafka:ListNodes"))
        .contains("does not allow kafka:ListNodes")
        .doesNotContain("rds:");
    assertThat(AwsAccountRules.hint(io.argos.server.integrations.aws.AwsReasons.AUTH_FAILED, null))
        .isEqualTo(
            io.argos.server.integrations.aws.AwsReasons.hint(
                io.argos.server.integrations.aws.AwsReasons.AUTH_FAILED));
    invalid(
        () ->
            AwsAccountRules.roleArn(
                "arn:aws-cn:iam::123456789012:role/argos", List.of("ap-northeast-2")),
        "role_arn",
        "partition_mismatch");
  }

  @Test
  @DisplayName(
      "T-SV-641 the monthly estimate is metrics per poll x polls in 30 days x USD 0.01 per 1,000:"
          + " EC2 11 per instance (+3 for t-family, C-347), MSK 4 per cluster, 12 per broker, 3"
          + " per lag pair, one per CloudWatch agent and extra metric series")
  void cost() {
    AwsCost.Inventory i = new AwsCost.Inventory(10, 2, 1, 3, 5);
    assertThat(i.metricsPerPoll()).isEqualTo(10 * 11 + 2 * 3 + 4 + 3 * 12 + 5 * 3);
    // 171 metrics every 300 s: 8,640 polls a month, 1,477,440 metrics, USD 14.77.
    assertThat(AwsCost.monthlyMetrics(i, 300)).isEqualTo(171L * 8640);
    assertThat(AwsCost.monthlyUsd(i, 300)).isEqualTo(14.77);
    assertThat(AwsCost.monthlyUsd(i, 60)).isEqualTo(73.87);
    AwsCost.Inventory deep = new AwsCost.Inventory(10, 2, 1, 3, 5, 40, 25);
    assertThat(deep.metricsPerPoll()).isEqualTo(171 + 40 + 25);
    assertThat(deep.plus(deep).extraSeries()).isEqualTo(50);
    assertThat(deep.plus(deep).cwagentSeries()).isEqualTo(80);
    assertThat(AwsCost.monthlyUsd(AwsCost.Inventory.EMPTY, 60)).isZero();
    assertThat(i.plus(new AwsCost.Inventory(1, 0, 0, 0, 0)).instances()).isEqualTo(11);
    assertThat(AwsCost.burstable("t3.micro")).isTrue();
    assertThat(AwsCost.burstable("t4g.large")).isTrue();
    assertThat(AwsCost.burstable("m6i.large")).isFalse();
    assertThat(AwsCost.burstable(null)).isFalse();
  }

  @Test
  @DisplayName(
      "T-SV-657 the most metrics a poll the cap pays for: their monthly cost is within the cap and"
          + " one more is over it")
  void maxMetrics() {
    // USD 0.0864 a metric a month at 300 s: USD 1 pays for 11, USD 50 for 578.
    assertThat(AwsCost.maxMetricsPerPoll(1, 300)).isEqualTo(11);
    assertThat(AwsCost.maxMetricsPerPoll(50, 300)).isEqualTo(578);
    assertThat(AwsCost.monthlyUsd(578, 300)).isLessThanOrEqualTo(50);
    assertThat(AwsCost.monthlyUsd(579, 300)).isGreaterThan(50);
    // USD 0.432 a metric a month at 60 s: USD 50 pays for 115.
    assertThat(AwsCost.maxMetricsPerPoll(50, 60)).isEqualTo(115);
    assertThat(AwsCost.monthlyUsd(116, 60)).isGreaterThan(50);
    // Exactly at the cap: 25 metrics at 300 s cost USD 2.16.
    assertThat(AwsCost.maxMetricsPerPoll(2.16, 300)).isEqualTo(25);
    assertThat(AwsCost.maxMetricsPerPoll(0, 300)).isZero();
    assertThat(AwsCost.polls(300)).isEqualTo(8640);
  }
}
