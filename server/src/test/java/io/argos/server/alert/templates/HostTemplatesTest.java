/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.templates;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.alert.rule.RuleSpec;
import io.argos.server.alert.templates.DefaultTemplates.Scope;
import io.argos.server.alert.templates.DefaultTemplates.Template;
import io.argos.server.metricstore.api.Aggregation;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The host and nginx templates (ADR-0011 C-336, docs/27 section 2.3): manual, server scope, one
 * part over a docs/27 section 2.2 series, the {@code infra=<key>} label, the outage templates
 * declare incidents, and the V049 inhibition (host_down mutes the host's other host and EC2 alerts)
 * names every non-down host template.
 */
class HostTemplatesTest {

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
      "T-SV-677a: host_down: host_agent_up below 1 for 1 minute per host is critical and declares"
          + " an incident")
  void hostDown() {
    RuleSpec r = spec(HostTemplates.HOST_DOWN);
    assertThat(r.query().name()).isEqualTo("host_agent_up");
    assertThat(r.query().groupBy()).containsExactly("host");
    assertThat(r.window()).isEqualTo(Duration.ofMinutes(1));
    assertThat(r.forDuration()).isEqualTo(Duration.ofMinutes(1));
    assertThat(r.condition().operator()).isEqualTo(RuleSpec.Operator.LT);
    assertThat(r.condition().warn()).isNull();
    assertThat(r.condition().critical()).isEqualTo(1.0);
    assertThat(declares(r)).isTrue();
  }

  @Test
  @DisplayName(
      "T-SV-677b: resource templates: CPU and memory 90/95 %, disk 85/95 % per mount point"
          + " (incident), inodes, swap, load per CPU 2/4, network errors per interface")
  void resources() {
    RuleSpec cpu = spec(HostTemplates.HOST_CPU);
    assertThat(cpu.query().name()).isEqualTo("host_cpu_utilization");
    assertThat(cpu.condition().warn()).isEqualTo(90.0);
    assertThat(cpu.condition().critical()).isEqualTo(95.0);
    assertThat(declares(cpu)).isFalse();
    RuleSpec disk = spec(HostTemplates.HOST_DISK_FULL);
    assertThat(disk.query().name()).isEqualTo("host_filesystem_utilization");
    assertThat(disk.query().groupBy()).containsExactly("host", "mountpoint");
    assertThat(disk.query().timeAggregation()).isEqualTo(Aggregation.MAX);
    assertThat(disk.condition().warn()).isEqualTo(85.0);
    assertThat(disk.condition().critical()).isEqualTo(95.0);
    assertThat(declares(disk)).isTrue();
    assertThat(spec(HostTemplates.HOST_INODES).query().name())
        .isEqualTo("host_filesystem_inodes_utilization");
    assertThat(spec(HostTemplates.HOST_MEMORY).query().name()).isEqualTo("host_memory_utilization");
    assertThat(spec(HostTemplates.HOST_SWAP).query().name()).isEqualTo("host_swap_utilization");
    RuleSpec load = spec(HostTemplates.HOST_LOAD);
    assertThat(load.query().name()).isEqualTo("host_load_5m_per_cpu");
    assertThat(load.condition().warn()).isEqualTo(2.0);
    assertThat(load.condition().critical()).isEqualTo(4.0);
    RuleSpec net = spec(HostTemplates.HOST_NETWORK_ERRORS);
    assertThat(net.query().groupBy()).containsExactly("host", "net_interface");
    assertThat(net.condition().operator()).isEqualTo(RuleSpec.Operator.GT);
  }

  @Test
  @DisplayName(
      "T-SV-677c: host_process_missing: the minimum count per host and process below 1 for 1"
          + " minute is critical and declares an incident")
  void processMissing() {
    RuleSpec r = spec(HostTemplates.HOST_PROCESS_MISSING);
    assertThat(r.query().name()).isEqualTo("host_process_count");
    assertThat(r.query().groupBy()).containsExactly("host", "process");
    assertThat(r.query().spaceAggregation()).isEqualTo(Aggregation.MIN);
    assertThat(r.condition().operator()).isEqualTo(RuleSpec.Operator.LT);
    assertThat(r.condition().critical()).isEqualTo(1.0);
    assertThat(declares(r)).isTrue();
  }

  @Test
  @DisplayName(
      "T-SV-677d: nginx_down (nginx_up below 1 per host and endpoint, incident) and"
          + " nginx_dropped_connections (dropped connections above 0, warning)")
  void nginx() {
    RuleSpec down = spec(HostTemplates.NGINX_DOWN);
    assertThat(down.query().name()).isEqualTo("nginx_up");
    assertThat(down.query().groupBy()).containsExactly("host", "nginx");
    assertThat(down.condition().operator()).isEqualTo(RuleSpec.Operator.LT);
    assertThat(down.condition().critical()).isEqualTo(1.0);
    assertThat(down.window()).isEqualTo(Duration.ofMinutes(1));
    assertThat(declares(down)).isTrue();
    RuleSpec dropped = spec(HostTemplates.NGINX_DROPPED_CONNECTIONS);
    assertThat(dropped.query().name()).isEqualTo("nginx_connections_dropped");
    assertThat(dropped.query().groupBy()).containsExactly("host", "nginx");
    assertThat(dropped.condition().operator()).isEqualTo(RuleSpec.Operator.GT);
    assertThat(dropped.condition().warn()).isEqualTo(0.0);
    assertThat(dropped.condition().critical()).isNull();
    assertThat(declares(dropped)).isFalse();
  }

  @Test
  @DisplayName(
      "T-SV-677e: the V049 inhibition names every host template but host_down and the EC2"
          + " templates as targets, host_down as source, equal on host")
  void inhibition() throws IOException {
    String sql;
    try (InputStream in =
        HostTemplatesTest.class.getResourceAsStream("/db/pg/V049__host_agents.sql")) {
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
    for (Template t : HostTemplates.all()) {
      if (!t.key().equals(HostTemplates.HOST_DOWN)) {
        expected.add(t.key());
      }
    }
    expected.addAll(
        List.of(
            "ec2_status_check_failed",
            "ec2_not_running",
            "ec2_scheduled_event",
            "ec2_cpu",
            "ec2_cpu_credit"));
    assertThat(keys).containsExactlyInAnyOrderElementsOf(expected);
    assertThat(sql).contains("\"value\": \"host_down\"");
    assertThat(sql).contains("\"equal\": [\"host\"]");
    for (Template t : AwsTemplates.all()) {
      if (t.key().startsWith("ec2_")) {
        assertThat(keys).contains(t.key());
      }
    }
  }
}
