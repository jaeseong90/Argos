/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.templates;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.alert.rule.RuleSpec;
import io.argos.server.alert.templates.DefaultTemplates.Part;
import io.argos.server.alert.templates.DefaultTemplates.Scope;
import io.argos.server.alert.templates.DefaultTemplates.Template;
import io.argos.server.metricstore.api.Aggregation;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * T-SV-468 (docs/21 sections 5.4 and 7): the managed database templates over the CloudWatch
 * metrics, manual, server scope, one alert per database instance.
 */
class AwsTemplatesTest {

  private static RuleSpec rule(Template t, String metric) {
    Part p =
        t.parts().stream()
            .filter(x -> x.spec().query().name().equals(metric))
            .findFirst()
            .orElseThrow();
    assertThat(p.scope()).isEqualTo(Scope.SERVER);
    RuleSpec r = DefaultTemplates.instantiate(t, p, null, null);
    assertThat(r.metric()).isEqualTo("metric_query");
    assertThat(r.noData()).isEqualTo(RuleSpec.NoData.IGNORE);
    assertThat(r.forDuration()).isEqualTo(Duration.ZERO);
    return r;
  }

  @Test
  @DisplayName(
      "T-SV-468a managed database resources: CPU average above 80/90 %, freeable memory below"
          + " 10/5 %, free storage below 20/10 % over 15 minutes per db_instance and db_entity (the"
          + " alert links to the database), manual")
  void resources() {
    Template t = DefaultTemplates.standard().get(DefaultTemplates.DB_AWS_RESOURCES).orElseThrow();
    assertThat(t.appliesWhen()).isEqualTo("manual");
    assertThat(t.parts()).hasSize(3);
    RuleSpec cpu = rule(t, "aws_rds_cpu_utilization");
    assertThat(cpu.window()).isEqualTo(Duration.ofMinutes(15));
    assertThat(cpu.condition().operator()).isEqualTo(RuleSpec.Operator.GT);
    assertThat(cpu.condition().warn()).isEqualTo(80.0);
    assertThat(cpu.condition().critical()).isEqualTo(90.0);
    assertThat(cpu.query().timeAggregation()).isEqualTo(Aggregation.AVG);
    assertThat(cpu.query().groupBy()).containsExactly("db_instance", "db_entity");
    RuleSpec memory = rule(t, "aws_rds_freeable_memory_percent");
    assertThat(memory.condition().operator()).isEqualTo(RuleSpec.Operator.LT);
    assertThat(memory.condition().warn()).isEqualTo(10.0);
    assertThat(memory.condition().critical()).isEqualTo(5.0);
    RuleSpec storage = rule(t, "aws_rds_free_storage_space_percent");
    assertThat(storage.condition().operator()).isEqualTo(RuleSpec.Operator.LT);
    assertThat(storage.condition().warn()).isEqualTo(20.0);
    assertThat(storage.condition().critical()).isEqualTo(10.0);
    assertThat(storage.query().timeAggregation()).isEqualTo(Aggregation.MIN);
  }

  @Test
  @DisplayName(
      "T-SV-468b RDS events: failover, failure and low storage events within 10 minutes are"
          + " critical per db_instance, category and db_entity, manual")
  void events() {
    Template t = DefaultTemplates.standard().get(DefaultTemplates.DB_AWS_EVENTS).orElseThrow();
    assertThat(t.appliesWhen()).isEqualTo("manual");
    RuleSpec r = rule(t, "aws_rds_events");
    assertThat(r.window()).isEqualTo(Duration.ofMinutes(10));
    assertThat(r.condition().operator()).isEqualTo(RuleSpec.Operator.GT);
    assertThat(r.condition().warn()).isNull();
    assertThat(r.condition().critical()).isEqualTo(0.0);
    assertThat(r.query().filters())
        .isEqualTo(Map.of("category", List.of("failover", "failure", "low_storage")));
    assertThat(r.query().groupBy()).containsExactly("db_instance", "category", "db_entity");
  }
}
