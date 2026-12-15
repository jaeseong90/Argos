/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.templates;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.alert.metric.MetricQueries;
import io.argos.server.alert.rule.RuleSpec;
import io.argos.server.alert.templates.DefaultTemplates.Scope;
import io.argos.server.alert.templates.DefaultTemplates.Template;
import io.argos.server.metricstore.api.Aggregation;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SV-623 (docs/27 section 2.3, ADR-0011 C-335): the Kafka templates: manual, server scope, one
 * part over a docs/27 section 2.2 series with the {@code infra=<key>} label, outage templates
 * declare incidents, and the V048 inhibition (an unreachable cluster mutes the cluster's other
 * Kafka and MSK alerts) names every other Kafka template and the MSK templates but
 * msk_cluster_not_active.
 */
@Tag("req:C-335")
class KafkaTemplatesTest {

  private static RuleSpec spec(String key) {
    Template t = DefaultTemplates.standard().get(key).orElseThrow();
    assertThat(t.appliesWhen()).isEqualTo("manual");
    assertThat(t.parts()).hasSize(1);
    assertThat(t.parts().get(0).scope()).isEqualTo(Scope.SERVER);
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
      "T-SV-623a cluster templates: unreachable (kafka_cluster_up < 1, 2m·2m), no controller,"
          + " offline partitions and under min ISR are critical and declare incidents;"
          + " under-replicated is a warning after 10 minutes")
  void cluster() {
    RuleSpec up = spec(KafkaTemplates.CLUSTER_UNREACHABLE);
    assertThat(up.query().name()).isEqualTo("kafka_cluster_up");
    assertThat(up.query().groupBy()).containsExactly("kafka_cluster");
    assertThat(up.query().spaceAggregation()).isEqualTo(Aggregation.MIN);
    assertThat(up.window()).isEqualTo(Duration.ofMinutes(2));
    assertThat(up.forDuration()).isEqualTo(Duration.ofMinutes(2));
    assertThat(up.condition().operator()).isEqualTo(RuleSpec.Operator.LT);
    assertThat(up.condition().critical()).isEqualTo(1.0);
    assertThat(up.condition().warn()).isNull();
    assertThat(declares(up)).isTrue();
    RuleSpec broker = spec(KafkaTemplates.BROKER_DOWN);
    assertThat(broker.query().name()).isEqualTo("kafka_broker_up");
    assertThat(broker.query().groupBy()).containsExactly("kafka_cluster", "kafka_broker");
    assertThat(declares(broker)).isTrue();
    assertThat(spec(KafkaTemplates.NO_CONTROLLER).query().name())
        .isEqualTo("kafka_controller_present");
    RuleSpec offline = spec(KafkaTemplates.OFFLINE_PARTITIONS);
    assertThat(offline.query().name()).isEqualTo("kafka_partitions_offline");
    assertThat(offline.condition().operator()).isEqualTo(RuleSpec.Operator.GTE);
    assertThat(offline.condition().critical()).isEqualTo(1.0);
    assertThat(declares(offline)).isTrue();
    RuleSpec urp = spec(KafkaTemplates.UNDER_REPLICATED);
    assertThat(urp.query().name()).isEqualTo("kafka_partitions_under_replicated");
    assertThat(urp.condition().warn()).isEqualTo(1.0);
    assertThat(urp.condition().critical()).isNull();
    assertThat(urp.forDuration()).isEqualTo(Duration.ofMinutes(10));
    assertThat(declares(urp)).isFalse();
    RuleSpec minIsr = spec(KafkaTemplates.UNDER_MIN_ISR);
    assertThat(minIsr.query().name()).isEqualTo("kafka_partitions_under_min_isr");
    assertThat(declares(minIsr)).isTrue();
  }

  @Test
  @DisplayName(
      "T-SV-623b consumer and inflow templates: lag seconds 300/900 per cluster, group and topic"
          + " (no incident), stalled and stopped with lag critical with incidents, a watched topic"
          + " idle for its own allowed seconds (kafka_topic_inflow_stopped >= 1) critical with an"
          + " incident")
  void consumers() {
    RuleSpec lag = spec(KafkaTemplates.CONSUMER_LAG);
    assertThat(lag.query().name()).isEqualTo("kafka_consumer_lag_seconds");
    assertThat(lag.query().groupBy()).containsExactly("kafka_cluster", "consumer_group", "topic");
    assertThat(lag.condition().warn()).isEqualTo(300.0);
    assertThat(lag.condition().critical()).isEqualTo(900.0);
    assertThat(declares(lag)).isFalse();
    RuleSpec stalled = spec(KafkaTemplates.CONSUMER_STALLED);
    assertThat(stalled.query().name()).isEqualTo("kafka_consumer_stalled");
    assertThat(stalled.window()).isEqualTo(Duration.ofMinutes(1));
    assertThat(stalled.forDuration()).isEqualTo(Duration.ofMinutes(2));
    assertThat(declares(stalled)).isTrue();
    RuleSpec inactive = spec(KafkaTemplates.CONSUMER_NO_MEMBERS);
    assertThat(inactive.query().name()).isEqualTo("kafka_consumer_inactive_with_lag");
    assertThat(inactive.query().groupBy()).containsExactly("kafka_cluster", "consumer_group");
    assertThat(declares(inactive)).isTrue();
    RuleSpec idle = spec(KafkaTemplates.TOPIC_INFLOW_STOPPED);
    assertThat(idle.query().name()).isEqualTo("kafka_topic_inflow_stopped");
    assertThat(idle.query().timeAggregation()).isEqualTo(Aggregation.MAX);
    assertThat(idle.query().spaceAggregation()).isEqualTo(Aggregation.MAX);
    assertThat(idle.query().groupBy()).containsExactly("kafka_cluster", "topic");
    assertThat(idle.condition().operator()).isEqualTo(RuleSpec.Operator.GTE);
    assertThat(idle.condition().warn()).isNull();
    assertThat(idle.condition().critical()).isEqualTo(1.0);
    assertThat(idle.window()).isEqualTo(Duration.ofMinutes(1));
    assertThat(idle.forDuration()).isEqualTo(Duration.ZERO);
    assertThat(declares(idle)).isTrue();
    assertThat(KafkaTemplates.all()).hasSize(10);
  }

  @Test
  @Tag("req:C-341")
  @DisplayName(
      "T-SV-745 C-341 (2): kafka_consumer_lag takes the last value of a 1-minute window for 5"
          + " minutes, so a lag that cleared in the last poll no longer counts (the largest value"
          + " of a 5-minute window kept it and fired after it cleared)")
  void consumerLagIsCurrent() {
    RuleSpec lag = spec(KafkaTemplates.CONSUMER_LAG);
    assertThat(lag.query().timeAggregation()).isEqualTo(Aggregation.LAST);
    assertThat(lag.query().spaceAggregation()).isEqualTo(Aggregation.MAX);
    assertThat(lag.window()).isEqualTo(Duration.ofMinutes(1));
    assertThat(lag.forDuration()).isEqualTo(Duration.ofMinutes(5));
    // The steps of one series: 20 minutes of lag that cleared at the last poll.
    List<Double> cleared = Arrays.asList(1200.0, null, 1230.0, 4.0);
    assertThat(MetricQueries.reduce(cleared, lag.query().timeAggregation())).isEqualTo(4.0);
    assertThat(MetricQueries.reduce(cleared, Aggregation.MAX)).isEqualTo(1230.0);
    // A lag that is still there counts.
    assertThat(MetricQueries.reduce(Arrays.asList(4.0, 950.0), lag.query().timeAggregation()))
        .isGreaterThanOrEqualTo(lag.condition().critical());
  }

  @Test
  @DisplayName(
      "T-SV-623c the V048 inhibition: kafka_cluster_unreachable mutes every other Kafka template"
          + " and the MSK templates but msk_cluster_not_active, equal on kafka_cluster")
  void inhibition() throws IOException {
    String sql;
    try (InputStream in =
        KafkaTemplatesTest.class.getResourceAsStream("/db/pg/V048__kafka_clusters.sql")) {
      assertThat(in).isNotNull();
      sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
    int values = sql.indexOf("\"values\": [");
    assertThat(values).isPositive();
    Matcher m =
        Pattern.compile("\"([a-z0-9_]+)\"")
            .matcher(sql.substring(values + 11, sql.indexOf(']', values)));
    Set<String> keys = new LinkedHashSet<>();
    while (m.find()) {
      keys.add(m.group(1));
    }
    Set<String> expected = new LinkedHashSet<>();
    for (Template t : KafkaTemplates.all()) {
      if (!t.key().equals(KafkaTemplates.CLUSTER_UNREACHABLE)) {
        expected.add(t.key());
      }
    }
    for (Template t : AwsTemplates.all()) {
      if (t.key().startsWith("msk_") && !t.key().equals(AwsTemplates.MSK_CLUSTER_NOT_ACTIVE)) {
        expected.add(t.key());
      }
    }
    assertThat(keys).containsExactlyInAnyOrderElementsOf(expected);
    assertThat(sql).contains("\"value\": \"kafka_cluster_unreachable\"");
    assertThat(sql).contains("\"equal\": [\"kafka_cluster\"]");
  }
}
