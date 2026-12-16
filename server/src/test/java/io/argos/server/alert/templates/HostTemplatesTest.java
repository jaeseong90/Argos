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
import java.util.ArrayList;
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
      "T-SV-761: nginx_5xx_rate (ADR-0011 C-340): the average nginx_http_5xx_percent of 5 minutes"
          + " per host at or above 5 % for 5 minutes, warning only, no incident")
  void nginx5xxRate() {
    RuleSpec r = spec(HostTemplates.NGINX_5XX_RATE);
    assertThat(r.query().name()).isEqualTo("nginx_http_5xx_percent");
    assertThat(r.query().groupBy()).containsExactly("host");
    assertThat(r.window()).isEqualTo(Duration.ofMinutes(5));
    assertThat(r.condition().operator()).isEqualTo(RuleSpec.Operator.GTE);
    assertThat(r.condition().warn()).isEqualTo(5.0);
    assertThat(r.condition().critical()).isNull();
    assertThat(declares(r)).isFalse();
  }

  @Test
  @DisplayName(
      "T-SV-677e T-SV-812: the V049 inhibition, with nginx_5xx_rate added by V051, the HTTP"
          + " check and agent health templates added by V053 and the CloudWatch agent templates"
          + " added by V055 (C-347), names every host template but host_down and the EC2"
          + " templates as targets, host_down as source, equal on host")
  void inhibition() throws IOException {
    String sql = resource("/db/pg/V049__host_agents.sql");
    int values = sql.indexOf("\"values\": [");
    assertThat(values).isPositive();
    Matcher m =
        Pattern.compile("\"([a-z0-9_]+)\"")
            .matcher(sql.substring(values + 11, sql.indexOf(']', values)));
    Set<String> keys = new LinkedHashSet<>();
    while (m.find()) {
      keys.add(m.group(1));
    }
    String v051 = resource("/db/pg/V051__host_log_inhibition.sql");
    assertThat(v051).contains("'[\"nginx_5xx_rate\"]'::jsonb");
    assertThat(v051).contains("WHERE id = '686f7374-0000-4000-8000-000000000001'");
    keys.add(HostTemplates.NGINX_5XX_RATE);
    String v053 = resource("/db/pg/V053__host_check_inhibition.sql");
    assertThat(v053).contains("WHERE id = '686f7374-0000-4000-8000-000000000001'");
    int added = v053.indexOf("'[\"http_check_down\"");
    assertThat(added).isPositive();
    Matcher a =
        Pattern.compile("\"([a-z0-9_]+)\"")
            .matcher(v053.substring(added, v053.indexOf("]'::jsonb", added)));
    List<String> v053Keys = new ArrayList<>();
    while (a.find()) {
      v053Keys.add(a.group(1));
    }
    assertThat(v053Keys)
        .containsExactly(
            HostTemplates.HTTP_CHECK_DOWN,
            HostTemplates.HOST_AGENT_LOG_QUEUE_FILLING,
            HostTemplates.HOST_AGENT_SEND_FAILING);
    // The guard names the same three keys: a rule that has them all is left as it is.
    for (String k : v053Keys) {
      assertThat(v053).contains("'" + k + "'");
    }
    keys.addAll(v053Keys);
    String v055 = resource("/db/pg/V055__aws_cloudwatch_depth.sql");
    assertThat(v055).contains("WHERE id = '686f7374-0000-4000-8000-000000000001'");
    int added55 = v055.indexOf("'[\"ec2_disk_full\"");
    assertThat(added55).isPositive();
    Matcher b =
        Pattern.compile("\"([a-z0-9_]+)\"")
            .matcher(v055.substring(added55, v055.indexOf("]'::jsonb", added55)));
    List<String> v055Keys = new ArrayList<>();
    while (b.find()) {
      v055Keys.add(b.group(1));
    }
    assertThat(v055Keys).containsExactly(AwsTemplates.EC2_DISK_FULL, AwsTemplates.EC2_MEMORY_HIGH);
    // The guard names the same two keys: a rule that has them both is left as it is.
    for (String k : v055Keys) {
      assertThat(v055).contains("'" + k + "'");
    }
    keys.addAll(v055Keys);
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
            "ec2_cpu_credit",
            "ec2_disk_full",
            "ec2_memory_high"));
    assertThat(keys).containsExactlyInAnyOrderElementsOf(expected);
    assertThat(sql).contains("\"value\": \"host_down\"");
    assertThat(sql).contains("\"equal\": [\"host\"]");
    for (Template t : AwsTemplates.all()) {
      if (t.key().startsWith("ec2_")) {
        assertThat(keys).contains(t.key());
      }
    }
  }

  @Test
  @Tag("req:C-343")
  @DisplayName(
      "T-SV-810: http_check_down: host_http_check_up with no success in a minute, for a minute"
          + " (two minutes failing, 4 checks at 30 s), per host and check, is critical and"
          + " declares an incident like host_down")
  void httpCheckDown() {
    RuleSpec r = spec(HostTemplates.HTTP_CHECK_DOWN);
    assertThat(r.query().name()).isEqualTo("host_http_check_up");
    assertThat(r.query().groupBy()).containsExactly("host", "check");
    assertThat(r.query().timeAggregation()).isEqualTo(Aggregation.MAX);
    assertThat(r.query().spaceAggregation()).isEqualTo(Aggregation.MIN);
    assertThat(r.window()).isEqualTo(Duration.ofMinutes(1));
    assertThat(r.forDuration()).isEqualTo(Duration.ofMinutes(1));
    assertThat(r.condition().operator()).isEqualTo(RuleSpec.Operator.LT);
    assertThat(r.condition().warn()).isNull();
    assertThat(r.condition().critical()).isEqualTo(1.0);
    assertThat(declares(r)).isTrue();
  }

  @Test
  @Tag("req:C-343")
  @DisplayName(
      "T-SV-811: host_agent_log_queue_filling (log exporter queue above 50 % for 10 minutes) and"
          + " host_agent_send_failing (dropped sends for 5 minutes) are warnings without an"
          + " incident")
  void agentHealth() {
    RuleSpec q = spec(HostTemplates.HOST_AGENT_LOG_QUEUE_FILLING);
    assertThat(q.query().name()).isEqualTo("host_agent_queue_percent");
    assertThat(q.query().filters()).containsExactly(Map.entry("signal", List.of("logs")));
    assertThat(q.query().groupBy()).containsExactly("host", "exporter");
    assertThat(q.query().timeAggregation()).isEqualTo(Aggregation.MIN);
    assertThat(q.forDuration()).isEqualTo(Duration.ofMinutes(10));
    assertThat(q.condition().operator()).isEqualTo(RuleSpec.Operator.GT);
    assertThat(q.condition().warn()).isEqualTo(50.0);
    assertThat(q.condition().critical()).isNull();
    assertThat(declares(q)).isFalse();
    RuleSpec s = spec(HostTemplates.HOST_AGENT_SEND_FAILING);
    assertThat(s.query().name()).isEqualTo("host_agent_send_failed");
    assertThat(s.query().groupBy()).containsExactly("host", "signal");
    assertThat(s.query().timeAggregation()).isEqualTo(Aggregation.SUM);
    assertThat(s.window()).isEqualTo(Duration.ofMinutes(5));
    assertThat(s.forDuration()).isEqualTo(Duration.ofMinutes(5));
    assertThat(s.condition().warn()).isEqualTo(0.0);
    assertThat(s.condition().critical()).isNull();
    assertThat(declares(s)).isFalse();
  }

  private static String resource(String path) throws IOException {
    try (InputStream in = HostTemplatesTest.class.getResourceAsStream(path)) {
      assertThat(in).as(path).isNotNull();
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }
}
