/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.alert.engine.AlertEngine;
import io.argos.server.alert.templates.DefaultTemplates;
import io.argos.server.entity.api.DatabaseIdentity;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityUpsert;
import io.argos.server.metricstore.api.Aggregation;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.metricstore.api.MetricQuery;
import io.argos.server.metricstore.api.MetricQueryResult;
import io.argos.server.metricstore.api.MetricQueryService;
import io.argos.server.metricstore.api.MetricSink;
import io.argos.server.storage.postgres.alert.rule.AlertQueryRepository;
import io.argos.server.testing.auth.MutableClock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

/**
 * The {@code metric_query} rule of ADR-0011 C-295 (3) over the real server on real PostgreSQL and
 * ClickHouse: two DATABASE entities, the integration health metric {@code argos_integration_status}
 * written through {@link MetricSink}, the {@code db_status} template rule created through the rule
 * service, evaluated by the engine with the generic metric store's {@link MetricQueryService}: one
 * alert per {@code db_instance}, the group in the event history and the notification labels, the
 * rule's evaluation state, the recovery, and the preview.
 */
@Tag("integration")
@Tag("req:C-292")
class MetricQueryAlertIT {

  private static final MutableClock CLOCK = new MutableClock();
  private static final String METRIC = DefaultTemplates.INTEGRATION_STATUS_METRIC;

  private static AlertStack stack;
  private static long db1;
  private static long db2;

  /** The {@code db_instance} tags the catalog computes ({@code host:port} of the identity). */
  private static final String DB1_INSTANCE = "db1.it.test:5432";

  private static final String DB2_INSTANCE = "db2.it.test:3306";

  @BeforeAll
  static void start() {
    stack = AlertStack.start(CLOCK);
    EntityRegistry entities = stack.server.bean(EntityRegistry.class);
    String key1 =
        DatabaseIdentity.key(DatabaseIdentity.Vendor.POSTGRESQL, "db1.it.test", 5432, null);
    String key2 = DatabaseIdentity.key(DatabaseIdentity.Vendor.MYSQL, "db2.it.test", 3306, null);
    db1 =
        entities.upsert(
            new EntityUpsert(
                EntityKind.DATABASE, key1, "orders-db", "prod", Map.of(), "integration"));
    db2 =
        entities.upsert(
            new EntityUpsert(
                EntityKind.DATABASE, key2, "billing-db", "prod", Map.of(), "integration"));
  }

  @AfterAll
  static void stop() {
    if (stack != null) {
      stack.close();
    }
  }

  /** Writes one status point per database at the server clock's now and waits until queryable. */
  private static void write(double status1, double status2) {
    Instant now = CLOCK.instant();
    MetricSink sink = stack.server.bean(MetricSink.class);
    List<MetricPoint> points = new ArrayList<>();
    for (String item : List.of("connection", "statements")) {
      points.add(
          new MetricPoint(
              db1,
              METRIC,
              Map.of("item", item),
              MetricKind.GAUGE,
              "1",
              now,
              item.equals("connection") ? status1 : 0.0));
      points.add(
          new MetricPoint(
              db2,
              METRIC,
              Map.of("item", item),
              MetricKind.GAUGE,
              "1",
              now,
              item.equals("connection") ? status2 : 0.0));
    }
    MetricSink.WriteResult r = sink.write(points);
    assertThat(r.accepted()).as("points kept: %s", r).isEqualTo(points.size());
    MetricQueryService store = stack.server.bean(MetricQueryService.class);
    Awaitility.await()
        .atMost(30, TimeUnit.SECONDS)
        .pollInterval(Duration.ofMillis(500))
        .until(
            () -> {
              MetricQueryResult q =
                  store.query(
                      new MetricQuery(
                          METRIC,
                          Map.of(),
                          Aggregation.LAST,
                          Aggregation.MAX,
                          List.of("db_instance"),
                          now.minus(Duration.ofMinutes(5)),
                          now.plusSeconds(1),
                          null),
                      null);
              return q.series().size() == 2
                  && q.series().stream()
                      .allMatch(
                          s ->
                              s.values().stream()
                                  .anyMatch(
                                      v ->
                                          v != null
                                              && v
                                                  == (DB1_INSTANCE.equals(
                                                          s.group().get("db_instance"))
                                                      ? status1
                                                      : status2)));
            });
  }

  private static void evaluate() {
    CLOCK.advance(Duration.ofSeconds(61));
    stack.engine().evaluateNow();
  }

  @Test
  @DisplayName(
      "T-SV-139a db_status over real stores: the database whose connection status is 2 fires"
          + " critical with its db_instance group (event and state group values, the event list's"
          + " group, the active alert's group, rule evaluation ok with 2 groups); written back to"
          + " 0 it resolves; the preview has both groups")
  void databaseStatusRule() throws Exception {
    ObjectNode body =
        io.argos.server.alert.rule.RuleCodec.toJson(
            DefaultTemplates.instantiate(
                DefaultTemplates.standard().get(DefaultTemplates.DB_STATUS).orElseThrow(),
                DefaultTemplates.standard()
                    .get(DefaultTemplates.DB_STATUS)
                    .orElseThrow()
                    .parts()
                    .get(0),
                null,
                null));
    body.put("for", "0s");
    AlertRuleService rules = stack.server.bean(AlertRuleService.class);
    UUID ruleId = rules.create(body, null).id();

    write(2.0, 0.0);
    evaluate();
    List<List<Object>> firing =
        stack.rows(
            "SELECT target_kind, target_name, group_values::text, severity, value FROM"
                + " argos.alert_events WHERE rule_id = ? AND to_state = 'FIRING'",
            ruleId);
    assertThat(firing).hasSize(1);
    assertThat(firing.get(0).get(0)).isEqualTo("metric");
    assertThat(firing.get(0).get(1)).isEqualTo("db_instance=" + DB1_INSTANCE);
    assertThat((String) firing.get(0).get(2)).contains(DB1_INSTANCE);
    assertThat(firing.get(0).get(3)).isEqualTo("critical");
    assertThat(((Number) firing.get(0).get(4)).doubleValue()).isEqualTo(2.0);
    assertThat(
            stack.rows(
                "SELECT count(*) FROM argos.alert_events WHERE rule_id = ? AND target_name = ?",
                ruleId,
                "db_instance=" + DB2_INSTANCE))
        .as("the healthy database has no transition")
        .containsExactly(List.of(0L));
    AlertEngine.MetricRuleStatus status = stack.engine().metricRuleStatus().get(ruleId);
    assertThat(status.state()).isEqualTo("ok");
    assertThat(status.groups()).isEqualTo(2);
    assertThat(status.alerting()).isEqualTo(1);
    // The history read path (GET /alerts/events) and the active alerts carry the group. (The
    // notification labels are covered by MetricQueryEngineTest: this rule has no channel, so the
    // engine hands no notification to the delivery side.)
    AlertStatusService.EventPage page =
        stack
            .server
            .bean(AlertStatusService.class)
            .events(
                new AlertQueryRepository.EventFilter(
                    CLOCK.instant().minus(Duration.ofHours(1)),
                    CLOCK.instant().plus(Duration.ofMinutes(1)),
                    null,
                    null,
                    null,
                    "FIRING",
                    ruleId,
                    false),
                null,
                10);
    assertThat(page.events())
        .singleElement()
        .satisfies(
            e -> {
              assertThat(e.targetKind()).isEqualTo("metric");
              assertThat(e.groupValues()).containsExactly(Map.entry("db_instance", DB1_INSTANCE));
              assertThat(e.ruleMetric()).isEqualTo("metric_query");
            });
    assertThat(stack.engine().activeAlerts())
        .filteredOn(a -> a.ruleId().equals(ruleId))
        .singleElement()
        .satisfies(a -> assertThat(a.group()).containsEntry("db_instance", DB1_INSTANCE));
    assertThat(
            stack.rows(
                "SELECT group_values->>'db_instance' FROM argos.alert_states WHERE rule_id = ?"
                    + " AND state = 'FIRING'",
                ruleId))
        .containsExactly(List.of(DB1_INSTANCE));

    RulePreviewService.Preview preview =
        stack.server.bean(RulePreviewService.class).preview(body, 1, null);
    assertThat(preview.groupCount()).isEqualTo(2);

    write(0.0, 0.0);
    evaluate();
    evaluate();
    assertThat(
            stack.rows(
                "SELECT reason FROM argos.alert_events WHERE rule_id = ? AND to_state ="
                    + " 'RESOLVED'",
                ruleId))
        .containsExactly(List.of("resolved"));
  }
}
