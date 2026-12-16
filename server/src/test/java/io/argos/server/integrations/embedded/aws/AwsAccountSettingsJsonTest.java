/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.embedded.aws;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.integrations.aws.account.AwsAccount;
import io.argos.server.integrations.aws.account.AwsAccount.Depth;
import io.argos.server.integrations.aws.account.AwsAccount.Endpoint;
import io.argos.server.integrations.aws.account.AwsAccount.ExtraMetric;
import io.argos.server.storage.postgres.aws.AwsAccountRepository.Row;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The stored settings of an AWS account connection with the CloudWatch depth (ADR-0011 C-347): what
 * is saved reads back the same, a connection saved before C-347 reads with the defaults, and the
 * audited fields carry the depth but never a secret.
 */
@Tag("req:C-347")
class AwsAccountSettingsJsonTest {

  private static final Instant T0 = Instant.parse("2026-12-16T03:00:00Z");

  private static Row row(UUID id, String json) {
    return new Row(
        id,
        "prod",
        true,
        "role",
        null,
        "v1:sealed-envelope",
        "arn:aws:iam::123456789012:role/argos-read",
        "ext-" + id,
        json,
        T0,
        T0,
        null);
  }

  @Test
  @DisplayName(
      "T-SV-966 the depth settings are stored and read back unchanged; settings saved before C-347"
          + " read as period auto, settle 3 minutes, agent namespace CWAgent, tag import on and"
          + " nothing else; the audit fields name the depth and whether an external id is set,"
          + " never the secret; endpoint overrides per region, a region's entry first")
  void roundTrip() {
    UUID team = UUID.randomUUID();
    Depth depth =
        new Depth(
            "60",
            7,
            "Custom/Agent",
            List.of(
                new ExtraMetric(
                    "AWS/SQS",
                    "ApproximateAgeOfOldestMessage",
                    "Maximum",
                    Map.of("QueueName", "*"),
                    "QueueName",
                    false,
                    300,
                    null),
                new ExtraMetric(
                    "Custom/App", "Requests", "Sum", Map.of(), null, true, 60, "aws_cw_app_rps")),
            false,
            List.of("secret*", "owner?email"),
            List.of(
                new Endpoint("monitoring", null, "https://monitoring.ap-northeast-2.amazonaws.com"),
                new Endpoint(
                    "monitoring",
                    "us-east-1",
                    "https://vpce-1.monitoring.us-east-1.vpce.amazonaws.com")),
            List.of(team));
    AwsAccount.Settings settings =
        new AwsAccount.Settings(
            List.of("ap-northeast-2", "us-east-1"),
            new LinkedHashSet<>(List.of("ec2")),
            Map.of("Env", "prod"),
            "Env",
            null,
            null,
            List.of(),
            60,
            300,
            50,
            depth);
    UUID id = UUID.randomUUID();
    String json = AwsAccountService.settingsJson(settings);
    AwsAccount back = AwsAccountService.account(row(id, json));
    assertThat(back.settings().depth()).isEqualTo(depth);
    assertThat(back.settings().regions()).isEqualTo(settings.regions());
    assertThat(AwsAccountService.settingsJson(back.settings())).isEqualTo(json);
    assertThat(json).doesNotContain("sealed-envelope");

    assertThat(AwsAccountService.endpoints(back.settings(), "ap-northeast-2"))
        .isEqualTo(Map.of("monitoring", "https://monitoring.ap-northeast-2.amazonaws.com"));
    assertThat(AwsAccountService.endpoints(back.settings(), "us-east-1"))
        .isEqualTo(Map.of("monitoring", "https://vpce-1.monitoring.us-east-1.vpce.amazonaws.com"));

    // Saved before C-347: no depth fields at all.
    String old =
        "{\"regions\":[\"ap-northeast-2\"],\"services\":[\"ec2\"],\"ec2_tag_filters\":{},"
            + "\"flow_watch_clusters\":[],\"status_interval_seconds\":60,"
            + "\"cloudwatch_interval_seconds\":300,\"monthly_cost_limit_usd\":50.0}";
    Depth d = AwsAccountService.account(row(UUID.randomUUID(), old)).settings().depth();
    assertThat(d).isEqualTo(Depth.DEFAULTS);
    assertThat(d.period()).isEqualTo(AwsAccount.PERIOD_AUTO);
    assertThat(d.settleMinutes()).isEqualTo(3);
    assertThat(d.cwagentNamespace()).isEqualTo("CWAgent");
    assertThat(d.importTags()).isTrue();
    assertThat(d.extraMetrics()).isEmpty();
    assertThat(d.endpoints()).isEmpty();
    assertThat(d.teams()).isEmpty();

    Map<String, Object> fields = AwsAccountService.fields(back);
    assertThat(fields)
        .containsEntry("period", "60")
        .containsEntry("settle_minutes", 7)
        .containsEntry("cwagent_namespace", "Custom/Agent")
        .containsEntry(
            "extra_metrics", List.of("aws_cw_sqs_approximateageofoldestmessage", "aws_cw_app_rps"))
        .containsEntry("import_tags", false)
        .containsEntry("teams", List.of(team.toString()))
        .containsEntry("external_id_set", true)
        .containsEntry("secret_stored", true);
    assertThat(fields.toString()).doesNotContain("sealed-envelope").doesNotContain("ext-" + id);
  }
}
