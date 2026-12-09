/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.integrations.TargetRules;
import java.net.URI;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** T-SV-450 (docs/21 section 5.4): the CloudWatch settings rules and the regional endpoints. */
@Tag("req:SEC-100")
class AwsRulesTest {

  private static void invalid(Runnable r, String field, String code) {
    assertThatThrownBy(r::run)
        .isInstanceOfSatisfying(
            TargetRules.Invalid.class,
            e -> {
              assertThat(e.field()).isEqualTo(field);
              assertThat(e.code()).isEqualTo(code);
            });
  }

  @Test
  @DisplayName(
      "T-SV-450a access keys: AKIA ids only (temporary ASIA keys refused), 40-character secrets,"
          + " the error never echoes the secret")
  void keys() {
    assertThat(AwsRules.accessKeyId(" AKIAIOSFODNN7EXAMPLE ")).isEqualTo("AKIAIOSFODNN7EXAMPLE");
    invalid(() -> AwsRules.accessKeyId(null), "cloudwatch.access_key_id", "required");
    invalid(
        () -> AwsRules.accessKeyId("ASIAIOSFODNN7EXAMPLE"),
        "cloudwatch.access_key_id",
        "temporary_key");
    invalid(() -> AwsRules.accessKeyId("AKIA123"), "cloudwatch.access_key_id", "invalid");
    String secret = "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY";
    assertThat(AwsRules.secretAccessKey(secret)).isEqualTo(secret);
    invalid(() -> AwsRules.secretAccessKey(" "), "cloudwatch.secret_access_key", "required");
    assertThatThrownBy(() -> AwsRules.secretAccessKey(secret + "x"))
        .hasMessageNotContaining(secret)
        .isInstanceOf(TargetRules.Invalid.class);
    assertThat(AwsRules.maskKeyId("AKIAIOSFODNN7EXAMPLE")).isEqualTo("****************MPLE");
    assertThat(AwsRules.maskKeyId(null)).isNull();
  }

  @Test
  @DisplayName(
      "T-SV-450b role ARN in the region's partition, external id only with a role, auth and"
          + " interval 60..3600")
  void roles() {
    String arn = "arn:aws:iam::123456789012:role/argos-cloudwatch";
    assertThat(AwsRules.roleArn(arn, "ap-northeast-2")).isEqualTo(arn);
    assertThat(AwsRules.roleArn(" ", "ap-northeast-2")).isNull();
    invalid(() -> AwsRules.roleArn(arn, "cn-north-1"), "cloudwatch.role_arn", "partition_mismatch");
    invalid(
        () -> AwsRules.roleArn("arn:aws:iam::12:user/x", "us-east-1"),
        "cloudwatch.role_arn",
        "invalid");
    assertThat(AwsRules.externalId("argos-external-1", arn)).isEqualTo("argos-external-1");
    invalid(
        () -> AwsRules.externalId("argos-external-1", null),
        "cloudwatch.external_id",
        "requires_role_arn");
    assertThat(AwsRules.auth("instance_role")).isEqualTo(AwsAuth.INSTANCE_ROLE);
    invalid(() -> AwsRules.auth("profile"), "cloudwatch.auth", "invalid");
    assertThat(AwsRules.interval(null)).isEqualTo(60);
    invalid(() -> AwsRules.interval(30), "cloudwatch.interval_seconds", "out_of_range");
    invalid(() -> AwsRules.interval(3601), "cloudwatch.interval_seconds", "out_of_range");
  }

  @Test
  @DisplayName(
      "T-SV-450c the instance identifier comes from an RDS instance endpoint; a cluster or proxy"
          + " endpoint needs it given")
  void instanceIdentifier() {
    String host = "orders-1.abcdefghij12.ap-northeast-2.rds.amazonaws.com";
    assertThat(AwsRules.instanceFromHost(host)).contains("orders-1");
    assertThat(AwsRules.instanceIdentifier(null, host)).isEqualTo("orders-1");
    assertThat(AwsRules.storedInstanceIdentifier("ORDERS-1", host)).isNull();
    assertThat(AwsRules.storedInstanceIdentifier("orders-2", host)).isEqualTo("orders-2");
    String cluster = "orders.cluster-abcdefghij12.ap-northeast-2.rds.amazonaws.com";
    assertThat(AwsRules.instanceFromHost(cluster)).isEmpty();
    invalid(
        () -> AwsRules.instanceIdentifier(null, cluster),
        "cloudwatch.instance_identifier",
        "required");
    invalid(
        () -> AwsRules.instanceIdentifier(null, "db.internal.example.com"),
        "cloudwatch.instance_identifier",
        "required");
    invalid(
        () -> AwsRules.instanceIdentifier("1orders", cluster),
        "cloudwatch.instance_identifier",
        "invalid");
  }

  @Test
  @DisplayName(
      "T-SV-450d DSN-02-22: the clients call the target's own regional endpoints only (aws, aws-cn,"
          + " aws-us-gov); isolated partitions are refused")
  void endpoints() {
    AwsRules.Endpoints seoul = AwsRules.endpoints("ap-northeast-2", null);
    assertThat(seoul.monitoring()).hasToString("https://monitoring.ap-northeast-2.amazonaws.com");
    assertThat(seoul.rds()).hasToString("https://rds.ap-northeast-2.amazonaws.com");
    assertThat(seoul.sts()).hasToString("https://sts.ap-northeast-2.amazonaws.com");
    assertThat(seoul.signingRegion()).isEqualTo("ap-northeast-2");
    assertThat(AwsRules.endpoints("cn-north-1", null).rds())
        .hasToString("https://rds.cn-north-1.amazonaws.com.cn");
    assertThat(AwsRules.partition("us-gov-west-1")).contains(AwsRules.Partition.AWS_US_GOV);
    assertThat(AwsRules.partition("us-iso-east-1")).isEmpty();
    invalid(() -> AwsRules.endpoints("us-iso-east-1", null), "aws_region", "partition_unsupported");
    URI test = URI.create("http://127.0.0.1:9999");
    AwsRules.Endpoints t = AwsRules.endpoints("eu-west-1", test);
    assertThat(t.monitoring()).isEqualTo(test);
    assertThat(t.signingRegion()).isEqualTo("eu-west-1");
  }
}
