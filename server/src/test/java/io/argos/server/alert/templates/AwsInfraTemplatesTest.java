/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.templates;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.alert.rule.RuleSpec;
import io.argos.server.alert.templates.DefaultTemplates.Scope;
import io.argos.server.alert.templates.DefaultTemplates.Template;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SV-656 (docs/27 section 2.3, ADR-0011 C-334): the EC2 and MSK templates of the AWS account
 * connection: manual, server scope, one part over a docs/27 section 2.2 series with the {@code
 * infra=<key>} label; the outage templates (★) declare incidents; the inflow template watches only
 * the flow-watched clusters; the V047 inhibition (an MSK cluster that is not ACTIVE mutes the
 * cluster's other MSK and Kafka alerts) names the other MSK templates.
 */
@Tag("req:C-334")
class AwsInfraTemplatesTest {

  /** The docs/27 section 2.2 names the account runner writes. */
  private static final Set<String> SERIES =
      Set.of(
          "aws_ec2_running",
          "aws_ec2_status_check_failed",
          "aws_ec2_scheduled_events",
          "aws_ec2_cpu_utilization",
          "aws_ec2_cpu_credit_balance",
          "aws_ec2_disk_used_percent",
          "aws_ec2_mem_used_percent",
          "aws_collection_ok",
          "aws_msk_cluster_active",
          "aws_msk_active_controller_count",
          "aws_msk_offline_partitions",
          "aws_msk_under_replicated_partitions",
          "aws_msk_under_min_isr_partitions",
          "aws_msk_data_logs_disk_used_percent",
          "aws_msk_cpu_user_percent",
          "aws_msk_consumer_estimated_max_time_lag_seconds",
          "aws_msk_messages_in_per_sec");

  private static final Set<String> DECLARING =
      Set.of(
          AwsTemplates.EC2_STATUS_CHECK_FAILED,
          AwsTemplates.EC2_DISK_FULL,
          AwsTemplates.MSK_CLUSTER_NOT_ACTIVE,
          AwsTemplates.MSK_NO_ACTIVE_CONTROLLER,
          AwsTemplates.MSK_OFFLINE_PARTITIONS,
          AwsTemplates.MSK_UNDER_MIN_ISR,
          AwsTemplates.MSK_INFLOW_STOPPED);

  private static RuleSpec spec(String key) {
    Template t = DefaultTemplates.standard().get(key).orElseThrow();
    assertThat(t.appliesWhen()).as(key).isEqualTo("manual");
    assertThat(t.parts()).as(key).hasSize(1);
    assertThat(t.parts().get(0).scope()).as(key).isEqualTo(Scope.SERVER);
    RuleSpec r = t.parts().get(0).spec();
    assertThat(r.metric()).isEqualTo("metric_query");
    assertThat(r.labels()).containsEntry(InfraTemplateParts.LABEL, key);
    return r;
  }

  private static boolean declares(RuleSpec r) {
    return r.options() != null
        && r.options().declareIncident() == RuleSpec.DeclareIncident.ON_CRITICAL;
  }

  @Test
  @DisplayName(
      "T-SV-656a every EC2 and MSK template is a manual server rule over a docs/27 2.2 series;"
          + " the seven outage templates (ec2_disk_full of C-347 with them) declare incidents and"
          + " the others do not")
  void templates() {
    // 14 of C-334 and the three of C-347: ec2_disk_full, ec2_memory_high, aws_collection_failing.
    assertThat(AwsTemplates.all()).hasSize(17);
    for (Template t : AwsTemplates.all()) {
      RuleSpec r = spec(t.key());
      assertThat(SERIES).as(t.key()).contains(r.query().name());
      assertThat(declares(r)).as(t.key()).isEqualTo(DECLARING.contains(t.key()));
    }
    RuleSpec status = spec(AwsTemplates.EC2_STATUS_CHECK_FAILED);
    assertThat(status.query().name()).isEqualTo("aws_ec2_status_check_failed");
    assertThat(status.query().groupBy()).containsExactly("host");
    assertThat(status.condition().operator()).isEqualTo(RuleSpec.Operator.GTE);
    assertThat(status.condition().critical()).isEqualTo(1.0);
    assertThat(status.window()).isEqualTo(Duration.ofMinutes(2));
    RuleSpec lag = spec(AwsTemplates.MSK_CONSUMER_LAG);
    assertThat(lag.query().groupBy()).containsExactly("kafka_cluster", "consumer_group", "topic");
    assertThat(lag.condition().warn()).isEqualTo(300.0);
    assertThat(lag.condition().critical()).isEqualTo(900.0);
    RuleSpec inflow = spec(AwsTemplates.MSK_INFLOW_STOPPED);
    assertThat(inflow.query().name()).isEqualTo("aws_msk_messages_in_per_sec");
    assertThat(inflow.query().filters())
        .isEqualTo(Map.of(AwsTemplates.FLOW_WATCH_TAG, List.of("true")));
    assertThat(inflow.query().groupBy()).containsExactly("kafka_cluster");
  }

  @Test
  @DisplayName(
      "T-SV-656b the V047 inhibition: msk_cluster_not_active mutes every other MSK template of the"
          + " same kafka_cluster")
  void inhibition() throws IOException {
    String sql;
    try (InputStream in =
        AwsInfraTemplatesTest.class.getResourceAsStream("/db/pg/V047__aws_accounts.sql")) {
      assertThat(in).isNotNull();
      sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
    assertThat(sql).contains("\"value\": \"msk_cluster_not_active\"");
    assertThat(sql).contains("\"equal\": [\"kafka_cluster\"]");
    int values = sql.indexOf("\"values\": [");
    assertThat(values).isPositive();
    Matcher m =
        Pattern.compile("\"([a-z0-9_]+)\"")
            .matcher(sql.substring(values + 11, sql.indexOf(']', values)));
    Set<String> keys = new LinkedHashSet<>();
    while (m.find()) {
      keys.add(m.group(1));
    }
    for (Template t : AwsTemplates.all()) {
      if (t.key().startsWith("msk_") && !t.key().equals(AwsTemplates.MSK_CLUSTER_NOT_ACTIVE)) {
        assertThat(keys).contains(t.key());
      }
    }
    assertThat(keys).doesNotContain(AwsTemplates.MSK_CLUSTER_NOT_ACTIVE);
    for (Template t : KafkaTemplates.all()) {
      assertThat(keys).as("Kafka template " + t.key()).contains(t.key());
    }
  }
}
