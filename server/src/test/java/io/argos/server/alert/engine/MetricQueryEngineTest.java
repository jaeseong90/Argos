/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.argos.server.alert.api.AlertNotification;
import io.argos.server.alert.api.AlertTransition;
import io.argos.server.alert.api.NotificationSink;
import io.argos.server.alert.maintenance.MaintenanceFeed;
import io.argos.server.alert.maintenance.MaintenanceWindow;
import io.argos.server.alert.metric.AlertSampleIntake;
import io.argos.server.alert.metric.MetricQueries;
import io.argos.server.alert.templates.TemplateService;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.AuthTestProperties;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricQuery;
import io.argos.server.metricstore.api.MetricQueryResult;
import io.argos.server.metricstore.api.MetricQueryService;
import io.argos.server.realtime.RealtimeBus;
import io.argos.server.session.SessionRegistry;
import io.argos.server.storage.postgres.alert.routing.RoutingRepository;
import io.argos.server.storage.postgres.alert.routing.RoutingRepository.PolicyRow;
import io.argos.server.storage.postgres.alert.rule.AlertEventRepository;
import io.argos.server.storage.postgres.alert.rule.AlertEventRepository.EventRow;
import io.argos.server.storage.postgres.alert.rule.AlertRuleRepository;
import io.argos.server.storage.postgres.alert.rule.AlertRuleRepository.AlertRuleRow;
import io.argos.server.storage.postgres.alert.rule.AlertStateRepository;
import io.argos.server.storage.postgres.alert.rule.AlertStateRepository.StateRow;
import io.argos.server.storage.query.DictionaryNames;
import io.argos.server.storage.query.lookup.AppDirectory;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

/**
 * The {@code metric_query} rules of ADR-0011 C-295 (3) in the engine, with stubbed stores and a
 * fake {@link MetricQueryService}: one unit per group with the group values as labels (routing),
 * the 60-second schedule, a group that disappears (no data per group, expiry after 24 hours, no
 * expiry when nothing reports), a group that appears during maintenance, flapping, the group and
 * rule caps, a metric without series, store errors that change no alert, the restore of groups
 * after a restart and a query change.
 */
@Tag("req:C-292")
@Tag("req:F-S17")
class MetricQueryEngineTest {

  private static final UUID CH = UUID.randomUUID();
  private static final UUID POLICY_CH = UUID.randomUUID();
  private static final String DB1 = "postgresql://db1:5432";
  private static final String DB2 = "mysql://db2:3306";

  private final AtomicLong now =
      new AtomicLong(Instant.parse("2026-12-07T01:00:00Z").toEpochMilli());
  private final Clock clock =
      new Clock() {
        @Override
        public ZoneId getZone() {
          return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
          return this;
        }

        @Override
        public Instant instant() {
          return Instant.ofEpochMilli(now.get());
        }
      };

  private final List<AlertNotification> sent = new CopyOnWriteArrayList<>();
  private final List<EventRow> events = new CopyOnWriteArrayList<>();
  private final List<AlertTransition> transitions = new CopyOnWriteArrayList<>();
  private final Map<String, StateRow> states = new ConcurrentHashMap<>();
  private final List<String> deleted = new CopyOnWriteArrayList<>();
  private final FakeStore store = new FakeStore();
  private final Feed feed = new Feed();
  private volatile List<AlertRuleRow> rows = List.of();
  private volatile List<PolicyRow> policies = List.of();
  private AlertEngine engine;

  // --- harness ---------------------------------------------------------------------------------

  private static String spec(String extra, String query) {
    return "{\"name\":\"db status\",\"target\":{\"type\":\"metric\"},\"metric\":\"metric_query\","
        + "\"window\":\"5m\",\"condition\":{\"operator\":\">=\",\"warn\":1,\"critical\":2},"
        + "\"channels\":{\"warn\":[\""
        + CH
        + "\"],\"critical\":[\""
        + CH
        + "\"]},\"query\":"
        + query
        + extra
        + "}";
  }

  private static String spec(String extra) {
    return spec(
        extra,
        "{\"name\":\"argos_integration_status\",\"time_aggregation\":\"last\","
            + "\"space_aggregation\":\"max\",\"group_by\":[\"db_instance\"]}");
  }

  private static AlertRuleRow row(UUID id, String spec, int version, Instant created) {
    return new AlertRuleRow(
        id, null, null, "db status", null, true, spec, null, created, created, version, null);
  }

  private AlertRuleRow row(UUID id, String spec) {
    return row(id, spec, 1, Instant.parse("2026-12-01T00:00:00Z"));
  }

  private void start(List<AlertRuleRow> ruleRows) {
    start(ruleRows, List.of());
  }

  private void start(List<AlertRuleRow> ruleRows, List<StateRow> restored) {
    rows = ruleRows;
    AlertRuleRepository ruleStore = mock(AlertRuleRepository.class);
    when(ruleStore.listLive()).thenAnswer(i -> rows);
    AlertStateRepository stateStore = mock(AlertStateRepository.class);
    when(stateStore.loadAll()).thenReturn(restored);
    doAnswer(
            i -> {
              StateRow r = i.getArgument(0);
              states.put(r.ruleId() + "|" + r.unitKey(), r);
              return null;
            })
        .when(stateStore)
        .upsert(any());
    doAnswer(
            i -> {
              String k = i.getArgument(0) + "|" + i.getArgument(1);
              states.remove(k);
              deleted.add(k);
              return null;
            })
        .when(stateStore)
        .delete(any(), anyString());
    AlertEventRepository eventStore = mock(AlertEventRepository.class);
    doAnswer(
            i -> {
              events.add(i.getArgument(0));
              return null;
            })
        .when(eventStore)
        .insert(any());
    when(eventStore.find(any())).thenReturn(Optional.empty());
    AppDirectory apps = mock(AppDirectory.class);
    when(apps.app(anyInt())).thenReturn(Optional.empty());
    when(apps.goneInstances(anyCollection())).thenReturn(Set.of());
    when(apps.removedInstances(anyCollection())).thenReturn(Set.of());
    RoutingRepository routing = mock(RoutingRepository.class);
    when(routing.policies()).thenAnswer(i -> policies);
    when(routing.inhibitions()).thenReturn(List.of());
    @SuppressWarnings("unchecked")
    ObjectProvider<RealtimeBus> bus = mock(ObjectProvider.class);
    NotificationSink sink = sent::add;
    engine =
        new AlertEngine(
            AuthTestProperties.of(
                Map.of(
                    "argos.alert.recommended-rules.enabled", "false",
                    "argos.alert.group-window", "0s")),
            clock,
            new SimpleMeterRegistry(),
            ruleStore,
            stateStore,
            eventStore,
            apps,
            mock(DictionaryNames.class),
            mock(SessionRegistry.class),
            null,
            new AlertSampleIntake(clock, new SimpleMeterRegistry()),
            mock(TemplateService.class),
            List.of(sink),
            bus,
            routing);
    engine.metricQuerySource(() -> store.available ? store : null);
    engine.maintenanceFeed(feed);
    engine.transitionListeners(() -> List.of(transitions::add));
    engine.start();
  }

  @AfterEach
  void stop() {
    if (engine != null) {
      engine.stop();
    }
  }

  /** Advances the clock by one evaluation interval and evaluates. */
  private void tick() {
    advance(Duration.ofMillis(AlertEngine.METRIC_QUERY_INTERVAL_MS));
  }

  private void advance(Duration d) {
    now.addAndGet(d.toMillis());
    engine.evaluateNow();
  }

  private static Map<String, Double> groups(Object... dbAndValue) {
    Map<String, Double> out = new LinkedHashMap<>();
    for (int i = 0; i < dbAndValue.length; i += 2) {
      out.put((String) dbAndValue[i], (Double) dbAndValue[i + 1]);
    }
    return out;
  }

  /** One series per db_instance, one step with the value (null: no value in the window). */
  private static MetricQueryResult result(Map<String, Double> byDb, boolean truncated) {
    List<MetricQueryResult.Series> series = new ArrayList<>();
    byDb.forEach(
        (db, v) ->
            series.add(
                new MetricQueryResult.Series(
                    Map.of("db_instance", db), java.util.Collections.singletonList(v))));
    return new MetricQueryResult(
        "argos_integration_status",
        series.isEmpty() ? null : MetricKind.GAUGE,
        "1",
        Duration.ofSeconds(60),
        "raw",
        List.of(Instant.EPOCH),
        series,
        truncated);
  }

  private UnitState unit(UUID rule, String db) {
    return engine.state(rule, MetricQueries.unitKey(Map.of("db_instance", db)));
  }

  private List<EventRow> eventsTo(UUID rule, String db, String to) {
    String text = "db_instance=" + db;
    return events.stream()
        .filter(
            e -> e.ruleId().equals(rule) && text.equals(e.targetName()) && e.toState().equals(to))
        .toList();
  }

  private List<AlertNotification> sentOfKind(AlertNotification.Kind kind) {
    return sent.stream().filter(n -> n.kind() == kind).toList();
  }

  // --- tests -----------------------------------------------------------------------------------

  @Test
  @DisplayName(
      "T-SV-132 one unit per group: db1 (status 2) fires critical, db2 (status 0) stays OK; the"
          + " event names target metric with the group text and values, the notification carries"
          + " the group values as labels and the queried metric in its message, a policy matching"
          + " the group label routes it, and the transition listener gets the incident flag")
  void groupsFireSeparatelyWithLabels() {
    policies =
        List.of(
            new PolicyRow(
                UUID.randomUUID(),
                0,
                "pg dbs",
                true,
                "{\"name\":\"pg dbs\",\"matchers\":[{\"label\":\"db_instance\",\"op\":\"glob\","
                    + "\"value\":\"postgresql://*\"}],\"channels\":[\""
                    + POLICY_CH
                    + "\"]}",
                1,
                null,
                Instant.EPOCH,
                null,
                Instant.EPOCH,
                null));
    UUID rule = UUID.randomUUID();
    store.answer = q -> result(groups(DB1, 2.0, DB2, 0.0), false);
    start(List.of(row(rule, spec(",\"declare_incident\":\"on_critical\""))));
    tick();
    assertThat(unit(rule, DB1).state()).isEqualTo(AlertState.FIRING);
    assertThat(unit(rule, DB1).severity()).isEqualTo(AlertNotification.Severity.CRITICAL);
    assertThat(unit(rule, DB2).state()).isEqualTo(AlertState.OK);
    EventRow firing = eventsTo(rule, DB1, "FIRING").get(0);
    assertThat(firing.targetKind()).isEqualTo("metric");
    assertThat(firing.appId()).isNull();
    assertThat(firing.groupValues()).containsExactly(Map.entry("db_instance", DB1));
    assertThat(firing.value()).isEqualTo(2.0);
    AlertNotification n = sentOfKind(AlertNotification.Kind.FIRING).get(0);
    AlertNotification.Item item = n.items().get(0);
    assertThat(item.labels())
        .containsEntry("db_instance", DB1)
        .containsEntry("metric", "metric_query")
        .containsEntry("target_type", "metric")
        .containsEntry("severity", "critical");
    assertThat(item.variables()).containsEntry("metric", "argos_integration_status");
    assertThat(item.variables()).containsEntry("group", "db_instance=" + DB1);
    assertThat(item.message()).contains("argos_integration_status").contains(DB1).contains("2");
    assertThat(sent).anySatisfy(x -> assertThat(x.recipients().channelIds()).contains(POLICY_CH));
    assertThat(transitions)
        .anySatisfy(
            t -> {
              assertThat(t.targetKind()).isEqualTo("metric");
              assertThat(t.targetName()).isEqualTo("db_instance=" + DB1);
              assertThat(t.toState()).isEqualTo("FIRING");
              assertThat(t.declareIncident()).isTrue();
            });
    assertThat(
            states
                .get(rule + "|" + MetricQueries.unitKey(Map.of("db_instance", DB1)))
                .groupValues())
        .containsEntry("db_instance", DB1);
    AlertEngine.MetricRuleStatus status = engine.metricRuleStatus().get(rule);
    assertThat(status.state()).isEqualTo("ok");
    assertThat(status.groups()).isEqualTo(2);
    assertThat(status.alerting()).isEqualTo(1);
    assertThat(status.unit()).isEqualTo("1");
    assertThat(engine.activeAlerts())
        .singleElement()
        .satisfies(a -> assertThat(a.group()).containsEntry("db_instance", DB1));
  }

  @Test
  @DisplayName(
      "T-SV-133 every 60 seconds: a second evaluation within the interval does not query again,"
          + " the next one after it does")
  void sixtySecondSchedule() {
    UUID rule = UUID.randomUUID();
    store.answer = q -> result(groups(DB1, 0.0), false);
    start(List.of(row(rule, spec(""))));
    tick();
    assertThat(store.calls.get()).isEqualTo(1);
    advance(Duration.ofSeconds(30));
    advance(Duration.ofSeconds(29));
    assertThat(store.calls.get()).isEqualTo(1);
    advance(Duration.ofSeconds(1));
    assertThat(store.calls.get()).isEqualTo(2);
    assertThat(store.principals).containsOnlyNulls();
    MetricQuery q = store.last;
    assertThat(q.to().toEpochMilli() - q.from().toEpochMilli()).isEqualTo(300_000);
  }

  @Test
  @DisplayName(
      "T-SV-134 a group that disappears with no_data warn goes NO_DATA on its own (the other"
          + " group stays OK) and returns with data_returned")
  void missingGroupNoDataPerGroup() {
    UUID rule = UUID.randomUUID();
    store.answer = q -> result(groups(DB1, 0.0, DB2, 0.0), false);
    start(List.of(row(rule, spec(",\"no_data\":\"warn\""))));
    tick();
    store.answer = q -> result(groups(DB1, 0.0), false);
    tick();
    assertThat(unit(rule, DB2).state()).isEqualTo(AlertState.NO_DATA);
    assertThat(unit(rule, DB1).state()).isEqualTo(AlertState.OK);
    assertThat(eventsTo(rule, DB2, "NO_DATA"))
        .singleElement()
        .satisfies(
            e -> {
              assertThat(e.reason()).isEqualTo("no_data");
              assertThat(e.groupValues()).containsEntry("db_instance", DB2);
            });
    store.answer = q -> result(groups(DB1, 0.0, DB2, 0.0), false);
    tick();
    assertThat(unit(rule, DB2).state()).isEqualTo(AlertState.OK);
    assertThat(events).anySatisfy(e -> assertThat(e.reason()).isEqualTo("data_returned"));
  }

  @Test
  @DisplayName(
      "T-SV-134 with no_data ignore a firing group that disappears stays FIRING; after 24 hours"
          + " missing while another group reports it resolves (target_gone, RESOLVED notified)"
          + " and is dropped from memory and alert_states")
  void missingGroupExpires() {
    UUID rule = UUID.randomUUID();
    store.answer = q -> result(groups(DB1, 0.0, DB2, 2.0), false);
    start(List.of(row(rule, spec(""))));
    tick();
    assertThat(unit(rule, DB2).state()).isEqualTo(AlertState.FIRING);
    store.answer = q -> result(groups(DB1, 0.0), false);
    tick();
    assertThat(unit(rule, DB2).state()).isEqualTo(AlertState.FIRING);
    advance(Duration.ofHours(23));
    assertThat(unit(rule, DB2).state()).isEqualTo(AlertState.FIRING);
    advance(Duration.ofHours(1));
    assertThat(unit(rule, DB2)).isNull();
    assertThat(eventsTo(rule, DB2, "RESOLVED"))
        .singleElement()
        .satisfies(e -> assertThat(e.reason()).isEqualTo("target_gone"));
    assertThat(sentOfKind(AlertNotification.Kind.RESOLVED)).hasSize(1);
    assertThat(deleted).contains(rule + "|" + MetricQueries.unitKey(Map.of("db_instance", DB2)));
    // An OK group that disappears has nothing to remember: dropped at once (no_data ignore).
    store.answer = q -> result(groups(DB2, 0.0), false);
    tick();
    assertThat(unit(rule, DB1)).isNull();
  }

  @Test
  @DisplayName(
      "T-SV-134 when the query returns no series at all (the metric stopped, or does not exist)"
          + " a firing group never expires: it stays FIRING with no_data ignore and the rule shows"
          + " no_series")
  void nothingReportsNoExpiry() {
    UUID rule = UUID.randomUUID();
    store.answer = q -> result(groups(DB2, 2.0), false);
    start(List.of(row(rule, spec(""))));
    tick();
    store.answer = q -> result(Map.of(), false);
    advance(Duration.ofHours(25));
    tick();
    assertThat(unit(rule, DB2).state()).isEqualTo(AlertState.FIRING);
    assertThat(eventsTo(rule, DB2, "RESOLVED")).isEmpty();
    assertThat(engine.metricRuleStatus().get(rule).state()).isEqualTo("no_series");
    assertThat(engine.metricRuleStatus().get(rule).message()).contains("argos_integration_status");
  }

  @Test
  @DisplayName(
      "T-SV-135 a store error after a firing changes no alert: the rule shows error/query_failed"
          + " (or invalid_query for a refused query), the unit stays FIRING without a RESOLVED"
          + " event; with the store back the group recovers normally")
  void storeErrorKeepsAlerts() {
    UUID rule = UUID.randomUUID();
    store.answer = q -> result(groups(DB1, 2.0), false);
    start(List.of(row(rule, spec(""))));
    tick();
    assertThat(unit(rule, DB1).state()).isEqualTo(AlertState.FIRING);
    store.answer =
        q -> {
          throw new IllegalStateException("ClickHouse is down");
        };
    tick();
    tick();
    AlertEngine.MetricRuleStatus s = engine.metricRuleStatus().get(rule);
    assertThat(s.state()).isEqualTo("error");
    assertThat(s.errorCode()).isEqualTo("query_failed");
    assertThat(s.message()).doesNotContain("ClickHouse is down");
    assertThat(s.lastEvaluatedAt()).isNotNull().isBefore(s.lastAttemptAt());
    assertThat(unit(rule, DB1).state()).isEqualTo(AlertState.FIRING);
    assertThat(events.stream().filter(e -> e.toState().equals("RESOLVED"))).isEmpty();
    store.answer =
        q -> {
          throw new IllegalArgumentException("range beyond the retention");
        };
    tick();
    assertThat(engine.metricRuleStatus().get(rule).errorCode()).isEqualTo("invalid_query");
    assertThat(engine.metricRuleStatus().get(rule).message())
        .contains("range beyond the retention");
    assertThat(unit(rule, DB1).state()).isEqualTo(AlertState.FIRING);
    store.answer = q -> result(groups(DB1, 0.0), false);
    tick();
    tick();
    tick();
    assertThat(unit(rule, DB1).state()).isIn(AlertState.RESOLVED, AlertState.OK);
    assertThat(engine.metricRuleStatus().get(rule).state()).isEqualTo("ok");
  }

  @Test
  @DisplayName(
      "T-SV-135 without the metric store the rule shows error/store_unavailable and has no unit")
  void storeUnavailable() {
    UUID rule = UUID.randomUUID();
    store.available = false;
    start(List.of(row(rule, spec(""))));
    tick();
    AlertEngine.MetricRuleStatus s = engine.metricRuleStatus().get(rule);
    assertThat(s.state()).isEqualTo("error");
    assertThat(s.errorCode()).isEqualTo("store_unavailable");
    assertThat(engine.ruleHealth().get(rule).units()).isZero();
  }

  @Test
  @DisplayName(
      "T-SV-136 more than 500 groups: the 500 the store returns first (worst first) are"
          + " evaluated, the rule shows group_limit, and a firing unit outside them is not treated"
          + " as missing")
  void groupLimit() {
    UUID rule = UUID.randomUUID();
    store.answer = q -> result(groups("db://outside:1", 2.0), false);
    start(List.of(row(rule, spec(""))));
    tick();
    assertThat(unit(rule, "db://outside:1").state()).isEqualTo(AlertState.FIRING);
    Map<String, Double> many = new LinkedHashMap<>();
    for (int i = 0; i < 600; i++) {
      many.put("db://h" + i + ":1", i < 3 ? 2.0 : 0.0);
    }
    store.answer = q -> result(many, true);
    advance(Duration.ofHours(25));
    AlertEngine.MetricRuleStatus s = engine.metricRuleStatus().get(rule);
    assertThat(s.state()).isEqualTo("group_limit");
    assertThat(s.groups()).isEqualTo(AlertEngine.MAX_METRIC_GROUPS);
    assertThat(s.message()).contains("500");
    assertThat(engine.ruleHealth().get(rule).units()).isEqualTo(AlertEngine.MAX_METRIC_GROUPS + 1);
    assertThat(unit(rule, "db://h0:1").state()).isEqualTo(AlertState.FIRING);
    assertThat(unit(rule, "db://h599:1")).isNull();
    assertThat(unit(rule, "db://outside:1").state()).isEqualTo(AlertState.FIRING);
  }

  @Test
  @DisplayName(
      "T-SV-136 a metric that does not exist: no series, no unit, no event, the rule shows"
          + " no_series with the metric name")
  void unknownMetric() {
    UUID rule = UUID.randomUUID();
    store.answer = q -> result(Map.of(), false);
    start(
        List.of(
            row(rule, spec("", "{\"name\":\"no_such_metric\",\"group_by\":[\"db_instance\"]}"))));
    tick();
    assertThat(engine.metricRuleStatus().get(rule).state()).isEqualTo("no_series");
    assertThat(engine.metricRuleStatus().get(rule).groups()).isZero();
    assertThat(engine.ruleHealth().get(rule).units()).isZero();
    assertThat(events).isEmpty();
    assertThat(store.last.name()).isEqualTo("no_such_metric");
  }

  @Test
  @DisplayName(
      "T-SV-137 more than 200 enabled metric query rules: the first 200 by creation are queried,"
          + " the 201st shows rule_limit and is not queried")
  void ruleLimit() {
    List<AlertRuleRow> many = new ArrayList<>();
    Instant t0 = Instant.parse("2026-12-01T00:00:00Z");
    UUID last = null;
    for (int i = 0; i <= AlertEngine.MAX_METRIC_QUERY_RULES; i++) {
      last = UUID.randomUUID();
      many.add(row(last, spec(""), 1, t0.plusSeconds(i)));
    }
    store.answer = q -> result(Map.of(), false);
    start(many);
    tick();
    assertThat(store.calls.get()).isEqualTo(AlertEngine.MAX_METRIC_QUERY_RULES);
    AlertEngine.MetricRuleStatus s = engine.metricRuleStatus().get(last);
    assertThat(s.state()).isEqualTo("rule_limit");
    assertThat(s.errorCode()).isEqualTo("rule_limit");
    assertThat(engine.metricRuleStatus().get(many.get(0).id()).state()).isEqualTo("no_series");
  }

  @Test
  @DisplayName(
      "T-SV-138 a group that appears during a maintenance window covering the rule fires with"
          + " the window on its event and no notification; when the window ends it gets one"
          + " 'still firing after maintenance' notice")
  void groupAppearsDuringMaintenance() {
    UUID rule = UUID.randomUUID();
    store.answer = q -> result(groups(DB1, 0.0), false);
    start(List.of(row(rule, spec(""))));
    tick();
    Instant from = clock.instant();
    MaintenanceWindow w =
        new MaintenanceWindow(
            UUID.randomUUID(),
            "db patching",
            null,
            MaintenanceWindow.Origin.MAINTENANCE,
            new MaintenanceWindow.Scope(
                true, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(rule)),
            MaintenanceWindow.Schedule.once(from, from.plus(Duration.ofMinutes(10))),
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            1);
    feed.windows = List.of(w);
    store.answer = q -> result(groups(DB1, 0.0, DB2, 2.0), false);
    tick();
    EventRow firing = eventsTo(rule, DB2, "FIRING").get(0);
    assertThat(firing.maintenanceId()).isEqualTo(w.id());
    assertThat(sentOfKind(AlertNotification.Kind.FIRING)).isEmpty();
    advance(Duration.ofMinutes(10));
    tick();
    List<AlertNotification> after =
        sent.stream()
            .filter(
                n ->
                    AlertNotification.Item.NOTICE_AFTER_MAINTENANCE.equals(
                        n.items().get(0).notice()))
            .toList();
    assertThat(after).hasSize(1);
    assertThat(after.get(0).items().get(0).labels()).containsEntry("db_instance", DB2);
  }

  @Test
  @DisplayName(
      "T-SV-139 flapping with for 2m: a value that alternates every minute never fires; a value"
          + " that holds fires once; one good minute does not resolve it (recovery for 1m), two do")
  void flapping() {
    UUID rule = UUID.randomUUID();
    AtomicInteger n = new AtomicInteger();
    store.answer = q -> result(groups(DB1, n.getAndIncrement() % 2 == 0 ? 2.0 : 0.0), false);
    start(List.of(row(rule, spec(",\"for\":\"2m\""))));
    for (int i = 0; i < 6; i++) {
      tick();
    }
    assertThat(eventsTo(rule, DB1, "FIRING")).isEmpty();
    store.answer = q -> result(groups(DB1, 2.0), false);
    tick();
    tick();
    tick();
    assertThat(eventsTo(rule, DB1, "FIRING")).hasSize(1);
    store.answer = q -> result(groups(DB1, 0.0), false);
    tick();
    store.answer = q -> result(groups(DB1, 2.0), false);
    tick();
    assertThat(unit(rule, DB1).state()).isEqualTo(AlertState.FIRING);
    store.answer = q -> result(groups(DB1, 0.0), false);
    tick();
    tick();
    assertThat(eventsTo(rule, DB1, "RESOLVED")).hasSize(1);
    assertThat(eventsTo(rule, DB1, "FIRING")).hasSize(1);
  }

  @Test
  @DisplayName(
      "T-SV-139 after a restart the groups come back from alert_states: the RESOLVED of a restored"
          + " firing carries the group labels and text")
  void restoreGroups() {
    UUID rule = UUID.randomUUID();
    store.answer = q -> result(groups(DB1, 2.0), false);
    start(List.of(row(rule, spec(""))));
    tick();
    List<StateRow> saved = List.copyOf(states.values());
    engine.stop();
    sent.clear();
    events.clear();
    store.answer = q -> result(groups(DB1, 0.0), false);
    start(List.of(row(rule, spec(""))), saved);
    tick();
    tick();
    tick();
    assertThat(eventsTo(rule, DB1, "RESOLVED"))
        .singleElement()
        .satisfies(e -> assertThat(e.groupValues()).containsEntry("db_instance", DB1));
    assertThat(sentOfKind(AlertNotification.Kind.RESOLVED))
        .singleElement()
        .satisfies(x -> assertThat(x.items().get(0).labels()).containsEntry("db_instance", DB1));
  }

  @Test
  @DisplayName(
      "T-SV-139 a query change to other group-by keys resolves the active groups (rule_disabled)"
          + " and drops them; a filter change keeps them")
  void queryChange() {
    UUID rule = UUID.randomUUID();
    store.answer = q -> result(groups(DB1, 2.0), false);
    start(List.of(row(rule, spec(""))));
    tick();
    rows =
        List.of(
            row(
                rule,
                spec(
                    "",
                    "{\"name\":\"argos_integration_status\",\"filters\":{\"env\":[\"prod\"]},"
                        + "\"time_aggregation\":\"last\",\"space_aggregation\":\"max\","
                        + "\"group_by\":[\"db_instance\"]}"),
                2,
                Instant.parse("2026-12-01T00:00:00Z")));
    engine.reload();
    assertThat(unit(rule, DB1).state()).isEqualTo(AlertState.FIRING);
    rows =
        List.of(
            row(
                rule,
                spec("", "{\"name\":\"argos_integration_status\",\"group_by\":[\"env\"]}"),
                3,
                Instant.parse("2026-12-01T00:00:00Z")));
    engine.reload();
    assertThat(unit(rule, DB1)).isNull();
    assertThat(eventsTo(rule, DB1, "RESOLVED"))
        .singleElement()
        .satisfies(e -> assertThat(e.reason()).isEqualTo("rule_disabled"));
  }

  @Test
  @Tag("req:C-337")
  @DisplayName(
      "T-SV-607 a metric_query unit without application: the teams of the entities its group names"
          + " receive the FIRING like owning teams (their channels), and the transition carries the"
          + " notified channels and teams, the group, the entity ids and the self-rule flag")
  void entityTeamsReceiveAndTransitionCarriesAudience() {
    UUID teamId = UUID.randomUUID();
    UUID teamChannel = UUID.randomUUID();
    UUID rule = UUID.randomUUID();
    store.answer = q -> result(groups(DB1, 2.0, DB2, 0.0), false);
    start(List.of(row(rule, spec(",\"declare_incident\":\"on_critical\""))));
    io.argos.server.alert.routing.Audience.Team team =
        new io.argos.server.alert.routing.Audience.Team(
            teamId,
            "dba",
            Set.of(),
            Set.of(),
            List.of(),
            List.of(teamChannel),
            false,
            AlertNotification.Severity.WARN,
            true,
            List.of());
    engine.audienceSource(
        () -> new io.argos.server.alert.routing.Audience(Map.of(teamId, team), List.of()));
    engine.unitEntities(
        () ->
            group ->
                DB1.equals(group.get("db_instance"))
                    ? new io.argos.server.alert.api.AlertUnitEntities.Resolved(
                        List.of(42L), Set.of(teamId))
                    : io.argos.server.alert.api.AlertUnitEntities.NONE);
    tick();
    assertThat(unit(rule, DB1).state()).isEqualTo(AlertState.FIRING);
    assertThat(sentOfKind(AlertNotification.Kind.FIRING))
        .anySatisfy(n -> assertThat(n.recipients().channelIds()).contains(teamChannel));
    org.awaitility.Awaitility.await()
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(
            () ->
                assertThat(transitions)
                    .anySatisfy(
                        t -> {
                          assertThat(t.toState()).isEqualTo("FIRING");
                          assertThat(t.appId()).isNull();
                          assertThat(t.selfRule()).isFalse();
                          assertThat(t.channelIds()).contains(CH, teamChannel);
                          assertThat(t.teamIds()).containsExactly(teamId);
                          assertThat(t.group()).containsExactly(Map.entry("db_instance", DB1));
                          assertThat(t.entityIds()).containsExactly(42L);
                          assertThat(t.held()).isFalse();
                        }));
  }

  // --- fakes -----------------------------------------------------------------------------------

  /** The metric store: answers with {@link #answer}, counts calls, records the principals. */
  private static final class FakeStore implements MetricQueryService {
    volatile Function<MetricQuery, MetricQueryResult> answer = q -> null;
    volatile boolean available = true;
    final AtomicInteger calls = new AtomicInteger();
    final List<ArgosPrincipal> principals = new CopyOnWriteArrayList<>();
    volatile MetricQuery last;

    @Override
    public MetricQueryResult query(MetricQuery query, ArgosPrincipal principal) {
      calls.incrementAndGet();
      principals.add(principal);
      last = query;
      return answer.apply(query);
    }
  }

  /** Maintenance windows as set by a test; start and end events recorded on the window. */
  private static final class Feed implements MaintenanceFeed {
    volatile List<MaintenanceWindow> windows = List.of();

    @Override
    public List<MaintenanceWindow> windows() {
      return windows;
    }

    @Override
    public void started(MaintenanceWindow w, Instant occurrenceStart) {
      windows =
          windows.stream()
              .map(x -> x.id().equals(w.id()) ? with(x, occurrenceStart, x.endEventFor()) : x)
              .toList();
    }

    @Override
    public void ended(MaintenanceWindow w, Instant occurrenceStart, Instant endedAt) {
      windows =
          windows.stream()
              .map(x -> x.id().equals(w.id()) ? with(x, x.startEventFor(), occurrenceStart) : x)
              .toList();
    }

    @Override
    public void housekeeping() {}

    private static MaintenanceWindow with(MaintenanceWindow w, Instant started, Instant ended) {
      return new MaintenanceWindow(
          w.id(),
          w.name(),
          w.reason(),
          w.origin(),
          w.scope(),
          w.schedule(),
          w.endedEarlyAt(),
          w.skipUntil(),
          started,
          ended,
          w.createdBy(),
          w.createdAt(),
          w.updatedBy(),
          w.updatedAt(),
          w.version());
    }
  }
}
