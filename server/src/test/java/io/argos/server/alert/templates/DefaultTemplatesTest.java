/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.templates;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.alert.metric.AlertMetric;
import io.argos.server.alert.rule.RuleSpec;
import io.argos.server.alert.templates.DefaultTemplates.Part;
import io.argos.server.alert.templates.DefaultTemplates.Scope;
import io.argos.server.alert.templates.DefaultTemplates.Template;
import io.argos.server.metricstore.api.Aggregation;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The 14 default templates of 01 Appendix A as valid rules, and the template difference. */
@Tag("req:F-S24")
class DefaultTemplatesTest {

  @Test
  @DisplayName(
      "T-SV-033, T-SV-084a 14 templates in Appendix A order, the stuck request template (ADR-0010"
          + " C-285 (7)), the JVM crash template (C-282 (2), manual only) and the database status"
          + " template (ADR-0011 C-295 (3), manual only, a metric query rule), the instance busy"
          + " template (ADR-0011 C-320, T-SV-362a/d, recommended); 12 for applications"
          + " (batch only with BATCH transactions), 4 server self rules; every part is a valid rule"
          + " with the 3m warm-up; the templates that capture a thread dump on critical (C-285 (6))"
          + " are at version 2")
  void fourteenTemplates() {
    List<Template> all = DefaultTemplates.standard().all();
    assertThat(all)
        .extracting(Template::key)
        .containsExactly(
            "instance_down",
            "instance_busy",
            "error_rate",
            "p95_latency",
            "active_transactions",
            "connection_pool",
            "stuck_request",
            "heap",
            "gc_pause",
            "ext_timeout",
            "batch_delay",
            "collection",
            "server_disk",
            "ingest_lag",
            "channel_failure",
            "cert_token_expiry",
            "jvm_crash",
            // JDBC resource issues (ADR-0011 C-310, T-SV-362a): two recommended, two manual.
            "jdbc_connection_leak",
            "jdbc_commit_missing",
            "jdbc_statement_leak",
            "jdbc_fetch_excess",
            "db_status",
            "db_connections",
            "db_replication_lag",
            "db_blocked_sessions",
            "db_long_query",
            "db_idle_in_transaction",
            "db_deadlocks",
            "db_plan_regression",
            "db_replication_stopped",
            "db_sqlserver_database",
            "db_sqlserver_availability_group",
            "db_sqlserver_activity",
            "db_role_change",
            "db_recommendations",
            // CloudWatch (docs/21 section 5.4, T-SV-468).
            "db_aws_resources",
            "db_aws_events",
            // Network device monitoring (ADR-0011 C-307 (8), T-SV-336a).
            "ndm_device_down",
            "ndm_snmp_unresponsive",
            "ndm_link_down",
            "ndm_flaps",
            "ndm_bandwidth",
            "ndm_errors",
            "ndm_discards",
            "ndm_speed_degraded",
            "ndm_cpu",
            "ndm_memory",
            "ndm_hardware",
            "ndm_reboot",
            "ndm_bgp_peer_down",
            "ndm_ha",
            "ndm_ups",
            "ndm_collection",
            "ndm_trap",
            // Hosts, EC2, MSK and Kafka (ADR-0011 C-333 to C-336, docs/27 section 2.3): manual,
            // in the order HostTemplates, AwsTemplates, KafkaTemplates (T-SV-623a for Kafka).
            "host_down",
            "host_cpu",
            "host_memory",
            "host_disk_full",
            "host_inodes",
            "host_swap",
            "host_load",
            "host_process_missing",
            "host_network_errors",
            "nginx_down",
            "nginx_dropped_connections",
            "nginx_5xx_rate",
            "http_check_down",
            "host_agent_log_queue_filling",
            "host_agent_send_failing",
            "ec2_status_check_failed",
            "ec2_not_running",
            "ec2_scheduled_event",
            "ec2_cpu",
            "ec2_cpu_credit",
            "msk_cluster_not_active",
            "msk_no_active_controller",
            "msk_offline_partitions",
            "msk_under_replicated",
            "msk_under_min_isr",
            "msk_disk_used",
            "msk_cpu",
            "msk_consumer_lag",
            "msk_inflow_stopped",
            "ec2_disk_full",
            "ec2_memory_high",
            "aws_collection_failing",
            "kafka_cluster_unreachable",
            "kafka_broker_down",
            "kafka_no_controller",
            "kafka_offline_partitions",
            "kafka_under_replicated",
            "kafka_under_min_isr",
            "kafka_consumer_lag",
            "kafka_consumer_stalled",
            "kafka_consumer_no_members",
            "kafka_topic_inflow_stopped");
    assertThat(all.stream().filter(t -> t.appliesWhen().equals("server"))).hasSize(4);
    assertThat(all.stream().filter(t -> t.appliesWhen().equals("manual")))
        .extracting(Template::key)
        .containsExactly(
            "jvm_crash",
            "jdbc_statement_leak",
            "jdbc_fetch_excess",
            "db_status",
            "db_connections",
            "db_replication_lag",
            "db_blocked_sessions",
            "db_long_query",
            "db_idle_in_transaction",
            "db_deadlocks",
            "db_plan_regression",
            "db_replication_stopped",
            "db_sqlserver_database",
            "db_sqlserver_availability_group",
            "db_sqlserver_activity",
            "db_role_change",
            "db_recommendations",
            // CloudWatch (docs/21 section 5.4, T-SV-468).
            "db_aws_resources",
            "db_aws_events",
            // Network device monitoring (ADR-0011 C-307 (8), T-SV-336a).
            "ndm_device_down",
            "ndm_snmp_unresponsive",
            "ndm_link_down",
            "ndm_flaps",
            "ndm_bandwidth",
            "ndm_errors",
            "ndm_discards",
            "ndm_speed_degraded",
            "ndm_cpu",
            "ndm_memory",
            "ndm_hardware",
            "ndm_reboot",
            "ndm_bgp_peer_down",
            "ndm_ha",
            "ndm_ups",
            "ndm_collection",
            "ndm_trap",
            // Hosts, EC2, MSK and Kafka (ADR-0011 C-333 to C-336, docs/27 section 2.3): manual,
            // in the order HostTemplates, AwsTemplates, KafkaTemplates (T-SV-623a for Kafka).
            "host_down",
            "host_cpu",
            "host_memory",
            "host_disk_full",
            "host_inodes",
            "host_swap",
            "host_load",
            "host_process_missing",
            "host_network_errors",
            "nginx_down",
            "nginx_dropped_connections",
            "nginx_5xx_rate",
            "http_check_down",
            "host_agent_log_queue_filling",
            "host_agent_send_failing",
            "ec2_status_check_failed",
            "ec2_not_running",
            "ec2_scheduled_event",
            "ec2_cpu",
            "ec2_cpu_credit",
            "msk_cluster_not_active",
            "msk_no_active_controller",
            "msk_offline_partitions",
            "msk_under_replicated",
            "msk_under_min_isr",
            "msk_disk_used",
            "msk_cpu",
            "msk_consumer_lag",
            "msk_inflow_stopped",
            "ec2_disk_full",
            "ec2_memory_high",
            "aws_collection_failing",
            "kafka_cluster_unreachable",
            "kafka_broker_down",
            "kafka_no_controller",
            "kafka_offline_partitions",
            "kafka_under_replicated",
            "kafka_under_min_isr",
            "kafka_consumer_lag",
            "kafka_consumer_stalled",
            "kafka_consumer_no_members",
            "kafka_topic_inflow_stopped");
    assertThat(all.stream().filter(t -> t.appliesWhen().equals("batch"))).hasSize(1);
    java.util.Set<String> captureTemplates =
        java.util.Set.of("p95_latency", "active_transactions", "connection_pool");
    for (Template t : all) {
      // The plan cost change template is at version 2: the tagged ratio (ADR-0011 C-323).
      boolean v2 = captureTemplates.contains(t.key()) || t.key().equals("db_plan_regression");
      assertThat(t.version()).as(t.key()).isEqualTo(v2 ? 2 : 1);
      for (Part p : t.parts()) {
        RuleSpec r = DefaultTemplates.instantiate(t, p, p.scope() == Scope.APP ? 5 : null, "prod");
        assertThat(r.templateKey()).isEqualTo(t.key());
        assertThat(r.templateVersion()).isEqualTo(t.version());
        // T-SV-362c: the JDBC connection leak and missing commit templates capture a thread dump.
        boolean captures =
            captureTemplates.contains(t.key())
                || t.key().equals("stuck_request")
                || t.key().equals("jdbc_connection_leak")
                || t.key().equals("jdbc_commit_missing");
        assertThat(r.options().onFireCapture())
            .as(t.key())
            .isEqualTo(captures ? RuleSpec.Capture.THREAD_DUMP : RuleSpec.Capture.NONE);
        assertThat(r.warmupGrace()).isEqualTo(Duration.ofMinutes(3));
        assertThat(AlertMetric.of(r.metric())).isNotNull();
        if (AlertMetric.of(r.metric()).request()) {
          assertThat(r.minSamples()).as(t.key()).isPositive();
        }
      }
    }
  }

  @Test
  @DisplayName(
      "T-SV-158 the database templates of docs/21 section 7 (ADR-0011 C-306): manual server-scope"
          + " metric query rules per db_instance (max across a database's series) on the db_*"
          + " metrics with the documented thresholds; never created by the server rules job")
  void databaseTemplates() {
    record Expect(
        String key,
        String metric,
        Aggregation time,
        Duration window,
        Duration forDuration,
        RuleSpec.Operator op,
        Double warn,
        Double critical) {}
    List<Expect> expected =
        List.of(
            new Expect(
                "db_connections",
                "db_connection_usage",
                Aggregation.AVG,
                Duration.ofMinutes(15),
                Duration.ZERO,
                RuleSpec.Operator.GT,
                0.8,
                0.9),
            new Expect(
                "db_replication_lag",
                "db_replication_lag_seconds",
                Aggregation.AVG,
                Duration.ofMinutes(1),
                Duration.ofMinutes(5),
                RuleSpec.Operator.GT,
                30.0,
                60.0),
            new Expect(
                "db_blocked_sessions",
                "db_blocked_sessions",
                Aggregation.AVG,
                Duration.ofMinutes(1),
                Duration.ofMinutes(2),
                RuleSpec.Operator.GT,
                0.0,
                10.0),
            new Expect(
                "db_long_query",
                "db_longest_query_seconds",
                Aggregation.MAX,
                Duration.ofMinutes(1),
                Duration.ofMinutes(1),
                RuleSpec.Operator.GT,
                30.0,
                300.0),
            new Expect(
                "db_idle_in_transaction",
                "db_idle_in_transaction_max_seconds",
                Aggregation.MAX,
                Duration.ofMinutes(1),
                Duration.ZERO,
                RuleSpec.Operator.GT,
                300.0,
                1800.0),
            new Expect(
                "db_deadlocks",
                "db_deadlocks",
                Aggregation.SUM,
                Duration.ofMinutes(5),
                Duration.ZERO,
                RuleSpec.Operator.GTE,
                1.0,
                5.0));
    for (Expect e : expected) {
      Template t = DefaultTemplates.standard().get(e.key()).orElseThrow();
      assertThat(t.appliesWhen()).as(e.key()).isEqualTo("manual");
      assertThat(t.parts()).as(e.key()).hasSize(1);
      Part p = t.parts().get(0);
      assertThat(p.scope()).as(e.key()).isEqualTo(Scope.SERVER);
      RuleSpec r = DefaultTemplates.instantiate(t, p, null, null);
      assertThat(r.metric()).isEqualTo("metric_query");
      assertThat(r.target().type()).isEqualTo(RuleSpec.TargetType.METRIC);
      assertThat(r.window()).as(e.key()).isEqualTo(e.window());
      assertThat(r.forDuration()).as(e.key()).isEqualTo(e.forDuration());
      assertThat(r.condition().operator()).as(e.key()).isEqualTo(e.op());
      assertThat(r.condition().warn()).as(e.key()).isEqualTo(e.warn());
      assertThat(r.condition().critical()).as(e.key()).isEqualTo(e.critical());
      assertThat(r.query().name()).as(e.key()).isEqualTo(e.metric());
      assertThat(r.query().timeAggregation()).as(e.key()).isEqualTo(e.time());
      assertThat(r.query().spaceAggregation()).as(e.key()).isEqualTo(Aggregation.MAX);
      assertThat(r.query().groupBy()).as(e.key()).containsExactly("db_instance");
    }
  }

  @Test
  @DisplayName(
      "T-SV-420 the database templates of ADR-0011 C-323: replication stopped (MySQL I/O and SQL"
          + " threads, PostgreSQL WAL receiver, SQL Server data movement and replica connection),"
          + " SQL Server database state, availability group and activity (Datadog's six SQL Server"
          + " monitors), role change and new high-impact recommendation: manual server-scope"
          + " metric query parts with no_data ignore (no series, no evaluation), the documented"
          + " thresholds and group-by; the plan cost change template (version 2) reads the tagged"
          + " ratio")
  void dbmGapTemplates() {
    record Expect(
        String template,
        String metric,
        Aggregation time,
        Aggregation space,
        List<String> groupBy,
        Duration window,
        Duration forDuration,
        RuleSpec.Operator op,
        Double warn,
        Double critical) {}
    Duration m2 = Duration.ofMinutes(2);
    Duration m5 = Duration.ofMinutes(5);
    List<Expect> expected =
        List.of(
            new Expect(
                "db_replication_stopped",
                "mysql_replica_io_running",
                Aggregation.LAST,
                Aggregation.MIN,
                List.of("db_instance", "channel"),
                m2,
                m2,
                RuleSpec.Operator.LT,
                null,
                1.0),
            new Expect(
                "db_replication_stopped",
                "mysql_replica_sql_running",
                Aggregation.LAST,
                Aggregation.MIN,
                List.of("db_instance", "channel"),
                m2,
                m2,
                RuleSpec.Operator.LT,
                null,
                1.0),
            new Expect(
                "db_replication_stopped",
                "postgresql_wal_receiver_connected",
                Aggregation.LAST,
                Aggregation.MIN,
                List.of("db_instance"),
                m2,
                m2,
                RuleSpec.Operator.LT,
                null,
                1.0),
            new Expect(
                "db_replication_stopped",
                "sqlserver_ao_synchronization_state",
                Aggregation.LAST,
                Aggregation.MIN,
                List.of("db_instance", "ag", "replica", "db"),
                m2,
                m2,
                RuleSpec.Operator.LT,
                null,
                1.0),
            new Expect(
                "db_replication_stopped",
                "sqlserver_ao_replica_connected",
                Aggregation.LAST,
                Aggregation.MIN,
                List.of("db_instance", "ag", "replica"),
                m2,
                m2,
                RuleSpec.Operator.LT,
                null,
                1.0),
            new Expect(
                "db_sqlserver_database",
                "sqlserver_database_state",
                Aggregation.AVG,
                Aggregation.MAX,
                List.of("db_instance", "db"),
                m5,
                Duration.ZERO,
                RuleSpec.Operator.GT,
                null,
                0.0),
            new Expect(
                "db_sqlserver_database",
                "sqlserver_database_sync_with_backup",
                Aggregation.AVG,
                Aggregation.MIN,
                List.of("db_instance", "db"),
                m5,
                Duration.ZERO,
                RuleSpec.Operator.LT,
                null,
                1.0),
            new Expect(
                "db_sqlserver_availability_group",
                "sqlserver_ao_ag_sync_health",
                Aggregation.AVG,
                Aggregation.MIN,
                List.of("db_instance", "ag"),
                m5,
                Duration.ZERO,
                RuleSpec.Operator.LT,
                2.0,
                1.0),
            new Expect(
                "db_sqlserver_availability_group",
                "sqlserver_ao_is_primary_replica",
                Aggregation.MAX,
                Aggregation.SUM,
                List.of("ag"),
                m5,
                Duration.ZERO,
                RuleSpec.Operator.GT,
                null,
                1.0),
            new Expect(
                "db_sqlserver_activity",
                "sqlserver_failed_auto_param_attempts",
                Aggregation.SUM,
                Aggregation.MAX,
                List.of("db_instance"),
                m5,
                Duration.ZERO,
                RuleSpec.Operator.GT,
                null,
                3000.0),
            new Expect(
                "db_sqlserver_activity",
                "sqlserver_processes_blocked",
                Aggregation.AVG,
                Aggregation.MAX,
                List.of("db_instance"),
                m5,
                Duration.ZERO,
                RuleSpec.Operator.GT,
                null,
                50.0),
            new Expect(
                "db_role_change",
                "db_role_changes",
                Aggregation.SUM,
                Aggregation.SUM,
                List.of("db_instance", "db_entity"),
                m5,
                Duration.ZERO,
                RuleSpec.Operator.GT,
                null,
                0.0),
            new Expect(
                "db_recommendations",
                "db_recommendations_new",
                Aggregation.SUM,
                Aggregation.SUM,
                List.of("db_instance", "kind", "db_entity"),
                Duration.ofMinutes(10),
                Duration.ZERO,
                RuleSpec.Operator.GT,
                0.0,
                null),
            new Expect(
                "db_plan_regression",
                "db_plan_cost_change_ratio",
                Aggregation.MAX,
                Aggregation.MAX,
                List.of("db_instance", "database", "query_signature", "db_entity"),
                Duration.ofMinutes(15),
                Duration.ZERO,
                RuleSpec.Operator.GTE,
                2.0,
                10.0));
    java.util.Map<String, Integer> parts = new java.util.LinkedHashMap<>();
    for (Expect e : expected) {
      parts.merge(e.template(), 1, Integer::sum);
      Template t = DefaultTemplates.standard().get(e.template()).orElseThrow();
      assertThat(t.appliesWhen()).as(e.template()).isEqualTo("manual");
      Part p =
          t.parts().stream()
              .filter(x -> x.spec().query().name().equals(e.metric()))
              .findFirst()
              .orElseThrow();
      assertThat(p.scope()).isEqualTo(Scope.SERVER);
      RuleSpec r = DefaultTemplates.instantiate(t, p, null, null);
      assertThat(r.metric()).isEqualTo("metric_query");
      assertThat(r.noData()).as(e.metric()).isEqualTo(RuleSpec.NoData.IGNORE);
      assertThat(r.window()).as(e.metric()).isEqualTo(e.window());
      assertThat(r.forDuration()).as(e.metric()).isEqualTo(e.forDuration());
      assertThat(r.condition().operator()).as(e.metric()).isEqualTo(e.op());
      assertThat(r.condition().warn()).as(e.metric()).isEqualTo(e.warn());
      assertThat(r.condition().critical()).as(e.metric()).isEqualTo(e.critical());
      assertThat(r.query().timeAggregation()).as(e.metric()).isEqualTo(e.time());
      assertThat(r.query().spaceAggregation()).as(e.metric()).isEqualTo(e.space());
      assertThat(r.query().groupBy()).as(e.metric()).isEqualTo(e.groupBy());
      assertThat(r.query().filters()).as(e.metric()).isEmpty();
    }
    // Every part of these templates is listed above: nothing untested.
    parts.forEach(
        (key, n) ->
            assertThat(DefaultTemplates.standard().get(key).orElseThrow().parts())
                .as(key)
                .hasSize(n));
    assertThat(DefaultTemplates.standard().get("db_plan_regression").orElseThrow().version())
        .isEqualTo(2);
  }

  @Test
  @DisplayName(
      "T-SV-130 the database status template (ADR-0011 C-295 (3), docs/21 §7): one server-scope"
          + " metric query rule over argos_integration_status grouped by db_instance (last over"
          + " 5m, max across items), warn at 1, critical at 2 (3 unknown counts as critical), for"
          + " 2m, no_data ignore; never created by the server rules job")
  void databaseStatusTemplate() {
    Template t = DefaultTemplates.standard().get(DefaultTemplates.DB_STATUS).orElseThrow();
    assertThat(t.appliesWhen()).isEqualTo("manual");
    assertThat(t.parts())
        .singleElement()
        .satisfies(p -> assertThat(p.scope()).isEqualTo(Scope.SERVER));
    RuleSpec r = DefaultTemplates.instantiate(t, t.parts().get(0), null, null);
    assertThat(r.metric()).isEqualTo("metric_query");
    assertThat(r.target().type()).isEqualTo(RuleSpec.TargetType.METRIC);
    assertThat(r.target().appId()).isNull();
    assertThat(r.window()).isEqualTo(Duration.ofMinutes(5));
    assertThat(r.forDuration()).isEqualTo(Duration.ofMinutes(2));
    assertThat(r.noData()).isEqualTo(RuleSpec.NoData.IGNORE);
    RuleSpec.MetricQuerySpec q = r.query();
    assertThat(q.name()).isEqualTo("argos_integration_status");
    assertThat(q.timeAggregation()).isEqualTo(io.argos.server.metricstore.api.Aggregation.LAST);
    assertThat(q.spaceAggregation()).isEqualTo(io.argos.server.metricstore.api.Aggregation.MAX);
    assertThat(q.groupBy()).containsExactly("db_instance");
    assertThat(q.filters()).isEmpty();
    assertThat(io.argos.server.alert.engine.StateMachine.level(r.condition(), 0)).isNull();
    assertThat(io.argos.server.alert.engine.StateMachine.level(r.condition(), 1))
        .isEqualTo(io.argos.server.alert.api.AlertNotification.Severity.WARN);
    assertThat(io.argos.server.alert.engine.StateMachine.level(r.condition(), 2))
        .isEqualTo(io.argos.server.alert.api.AlertNotification.Severity.CRITICAL);
    assertThat(io.argos.server.alert.engine.StateMachine.level(r.condition(), 3))
        .isEqualTo(io.argos.server.alert.api.AlertNotification.Severity.CRITICAL);
  }

  @Test
  @DisplayName(
      "T-SV-033 Appendix A thresholds: error rate 5%/20% 1m/5m min 20 recover 2% 2m; p95 3s/10s; GC"
          + " 10%/30%; ext timeouts 10%/50% min 10; ingest lag 30s recover 5s; channel failure"
          + " critical at once")
  void thresholds() {
    Map<String, RuleSpec> byMetric = new HashMap<>();
    for (Template t : DefaultTemplates.standard().all()) {
      for (Part p : t.parts()) {
        byMetric.put(p.spec().metric(), p.spec());
      }
    }
    RuleSpec err = byMetric.get("error_rate");
    assertThat(err.condition().warn()).isEqualTo(0.05);
    assertThat(err.condition().critical()).isEqualTo(0.20);
    assertThat(err.window()).isEqualTo(Duration.ofMinutes(1));
    assertThat(err.forDuration()).isEqualTo(Duration.ofMinutes(5));
    assertThat(err.minSamples()).isEqualTo(20);
    assertThat(err.recover().threshold()).isEqualTo(0.02);
    assertThat(err.recover().forDuration()).isEqualTo(Duration.ofMinutes(2));
    assertThat(byMetric.get("response_time_p95").condition().critical()).isEqualTo(10_000.0);
    assertThat(byMetric.get("jvm_gc_pause_ratio").condition().warn()).isEqualTo(0.10);
    assertThat(byMetric.get("ext_call_timeout_ratio").minSamples()).isEqualTo(10);
    assertThat(byMetric.get("argos_server_ingest_lag_seconds").recover().threshold())
        .isEqualTo(5.0);
    RuleSpec channel = byMetric.get("argos_notification_failures_total");
    assertThat(channel.condition().critical()).isEqualTo(1.0);
    assertThat(channel.forDuration()).isZero();
    assertThat(byMetric.get("instance_state").evaluationUnit())
        .isEqualTo(RuleSpec.EvaluationUnit.INSTANCE);
    assertThat(byMetric.get("batch_elapsed_seconds").condition().warn()).isEqualTo(1800.0);
  }

  @Test
  @DisplayName(
      "T-SV-033 template difference: a rule from version 1 shows the changed fields of version 2"
          + " (for, condition), none at the same version, never for a rule without a template")
  void templateDiff() {
    Template v1 = DefaultTemplates.standard().get("error_rate").orElseThrow();
    RuleSpec rule = DefaultTemplates.instantiate(v1, v1.parts().get(0), 5, "prod");
    assertThat(TemplateDiff.of(rule, DefaultTemplates.standard())).isEmpty();

    RuleSpec base = v1.parts().get(0).spec();
    RuleSpec changed =
        new RuleSpec(
            base.name(),
            base.enabled(),
            null,
            null,
            base.target(),
            base.kind(),
            base.metric(),
            base.window(),
            Duration.ofMinutes(3),
            base.evaluationUnit(),
            new RuleSpec.Condition(RuleSpec.Operator.GTE, 0.03, 0.20),
            base.recover(),
            base.minSamples(),
            base.noData(),
            base.warmupGrace(),
            base.activeTime(),
            base.muteSchedules(),
            base.channels(),
            base.renotifyInterval(),
            base.runbookUrl(),
            base.messageTemplate());
    List<Template> bumped = new ArrayList<>();
    for (Template t : DefaultTemplates.standard().all()) {
      bumped.add(
          t.key().equals("error_rate")
              ? new Template(
                  t.key(), t.name(), 2, t.appliesWhen(), List.of(new Part(Scope.APP, changed)))
              : t);
    }
    TemplateDiff.Diff diff = TemplateDiff.of(rule, new DefaultTemplates(bumped)).orElseThrow();
    assertThat(diff.ruleVersion()).isEqualTo(1);
    assertThat(diff.templateVersion()).isEqualTo(2);
    assertThat(diff.changes())
        .extracting(TemplateDiff.Change::field)
        .containsExactly("for", "condition");
    TemplateDiff.Change cond =
        diff.changes().stream()
            .collect(Collectors.toMap(TemplateDiff.Change::field, c -> c))
            .get("condition");
    assertThat(cond.rule().get("warn").doubleValue()).isEqualTo(0.05);
    assertThat(cond.template().get("warn").doubleValue()).isEqualTo(0.03);

    RuleSpec own =
        new RuleSpec(
            "mine",
            true,
            null,
            null,
            rule.target(),
            rule.kind(),
            rule.metric(),
            rule.window(),
            rule.forDuration(),
            rule.evaluationUnit(),
            rule.condition(),
            rule.recover(),
            rule.minSamples(),
            rule.noData(),
            rule.warmupGrace(),
            rule.activeTime(),
            rule.muteSchedules(),
            rule.channels(),
            rule.renotifyInterval(),
            null,
            null);
    assertThat(TemplateDiff.of(own, new DefaultTemplates(bumped))).isEmpty();
  }
}
