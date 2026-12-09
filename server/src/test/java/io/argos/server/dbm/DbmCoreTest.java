/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.dbm;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.auth.AuthTestProperties;
import io.argos.server.dbm.text.SqlSignatures;
import io.argos.server.entity.api.DatabaseIdentity;
import io.argos.server.integrations.spi.TargetInfo;
import io.argos.server.integrations.spi.dbm.ActivitySnapshot;
import io.argos.server.integrations.spi.dbm.DeadlockReport;
import io.argos.server.integrations.spi.dbm.IndexSnapshot;
import io.argos.server.integrations.spi.dbm.MissingIndex;
import io.argos.server.integrations.spi.dbm.PlanFormat;
import io.argos.server.integrations.spi.dbm.PlanSample;
import io.argos.server.integrations.spi.dbm.QueryStatColumn;
import io.argos.server.integrations.spi.dbm.QueryStatPoll;
import io.argos.server.integrations.spi.dbm.QueryStatRow;
import io.argos.server.integrations.spi.dbm.SessionState;
import io.argos.server.integrations.spi.dbm.WaitGroup;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.metricstore.api.MetricSink;
import io.argos.server.privacy.settings.PrivacySettingsService;
import io.argos.server.storage.api.Table;
import io.argos.server.storage.postgres.dbm.DbmRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/**
 * The DBM core without databases (ADR-0011 C-306): what it queues for the ClickHouse writer (not
 * started), what it drops and counts, its caps and its derived metrics.
 */
@Tag("req:C-306")
class DbmCoreTest {

  private static final Instant T0 = Instant.parse("2026-12-08T09:00:00Z");

  private final List<MetricPoint> points = new CopyOnWriteArrayList<>();
  private SimpleMeterRegistry meters;
  private DbmWriter writer;
  private DbmCore core;
  private TargetInfo target;

  @BeforeEach
  void setUp() {
    meters = new SimpleMeterRegistry();
    writer = new DbmWriter(AuthTestProperties.defaults(), meters);
    StaticListableBeanFactory beans = new StaticListableBeanFactory();
    MetricSink sink =
        batch -> {
          points.addAll(batch);
          return new MetricSink.WriteResult(batch.size(), 0, 0);
        };
    beans.addBean("metrics", sink);
    core =
        new DbmCore(
            writer,
            null,
            beans.getBeanProvider(MetricSink.class),
            beans.getBeanProvider(PrivacySettingsService.class),
            "masked",
            Clock.fixed(T0, ZoneOffset.UTC),
            meters);
    target =
        new TargetInfo(
            UUID.randomUUID(),
            "orders-db",
            DatabaseIdentity.Vendor.POSTGRESQL,
            77L,
            "postgresql://db.test:5432",
            "shop");
  }

  private double dropped(String kind, String reason) {
    Counter c =
        meters.find("argos.dbm.input.dropped").tag("kind", kind).tag("reason", reason).counter();
    return c == null ? 0 : c.count();
  }

  private static QueryStatRow row(String id, String text, long calls, double time) {
    return new QueryStatRow(
        id,
        "shop",
        "app",
        text,
        false,
        null,
        calls,
        time,
        calls,
        null,
        Map.of(QueryStatColumn.SHARED_BLKS_HIT, calls * 3.0));
  }

  @Test
  @DisplayName(
      "T-SV-157a statistics: the first poll is the baseline (nothing written), the next one"
          + " writes one row per signature, database and user; invalid and duplicate rows are"
          + " dropped and counted; needsText is false once a row's text is known")
  void statistics() {
    assertThat(core.needsText(target, "q1")).isTrue();
    core.queryStats(
        target,
        new QueryStatPoll(
            T0,
            null,
            List.of(
                row("q1", "SELECT * FROM orders WHERE id = 1", 10, 100),
                row("q2", "SELECT * FROM orders WHERE id = 2", 4, 40),
                row("q3", "UPDATE stock SET n = n - 1 WHERE sku = 'a'", 1, 5),
                row("q1", "SELECT 1", 1, 1),
                row("bad", "SELECT 2", -1, 1)),
            false));
    assertThat(writer.queued(Table.DBM_QUERY_STAT)).isZero();
    assertThat(dropped("query_stats", "duplicate")).isEqualTo(1);
    assertThat(dropped("query_stats", "invalid")).isEqualTo(1);
    assertThat(core.needsText(target, "q1")).isFalse();
    assertThat(core.needsText(target, "unknown")).isTrue();
    core.queryStats(
        target,
        new QueryStatPoll(
            T0.plusSeconds(60),
            null,
            List.of(row("q1", null, 15, 150), row("q2", null, 6, 60), row("q3", null, 1, 5)),
            false));
    // q1 and q2 are one query (one signature, same database and user); q3 did not run.
    assertThat(writer.queued(Table.DBM_QUERY_STAT)).isEqualTo(1);
    assertThat(core.known(target.id())).hasSize(3);
    assertThat(core.known(target.id()).stream().map(DbmCore.Known::signature).distinct().count())
        .isEqualTo(2);
  }

  @Test
  @DisplayName(
      "T-SV-157b the overflow row and rows whose text the collector never gave go into the other"
          + " row (signature 0) instead of being lost")
  void overflowToOther() {
    QueryStatRow overflow =
        new QueryStatRow("x", null, null, null, false, null, 100, 1000, 0, null, Map.of());
    core.queryStats(
        target,
        new QueryStatPoll(T0, null, List.of(row("q1", null, 1, 1)), true, List.of(), overflow));
    QueryStatRow more =
        new QueryStatRow("x", null, null, null, false, null, 130, 1300, 0, null, Map.of());
    core.queryStats(
        target,
        new QueryStatPoll(
            T0.plusSeconds(60), null, List.of(row("q1", null, 3, 3)), true, List.of(), more));
    // One other row: the text-less q1 and the overflow share signature 0.
    assertThat(writer.queued(Table.DBM_QUERY_STAT)).isEqualTo(1);
    assertThat(core.lastPollTruncated(target.id())).isTrue();
  }

  @Test
  @DisplayName(
      "T-SV-157c plans: wantsPlan allows 60 plans per query and hour and none for a cut text; a"
          + " plan keeps at most 15 samples per hour and its document once per 10 minutes")
  void planCaps() {
    String text = "SELECT * FROM orders WHERE id = 5";
    int allowed = 0;
    for (int i = 0; i < 70; i++) {
      if (core.wantsPlan(target, text)) {
        allowed++;
      }
    }
    assertThat(allowed).isEqualTo(DbmCore.PLANS_PER_QUERY_HOUR);
    // A text cut by the database or the core cannot be masked with certainty: no plan.
    assertThat(core.wantsPlan(target, "SELECT " + "c, ".repeat(6_000) + "x FROM t")).isFalse();
    String plan =
        "[{\"Plan\": {\"Node Type\": \"Index Scan\", \"Relation Name\": \"orders\", \"Index"
            + " Name\": \"orders_pkey\", \"Index Cond\": \"(id = 5)\", \"Total Cost\": 8.3,"
            + " \"Plan Rows\": 1}}]";
    for (int i = 0; i < 20; i++) {
      core.plan(
          target,
          new PlanSample(
              T0.plusSeconds(i), null, text, PlanFormat.POSTGRESQL_JSON, plan, null, 8.3, 1.0));
    }
    assertThat(writer.queued(Table.DBM_PLAN_SAMPLE)).isEqualTo(DbmCore.SAMPLES_PER_PLAN_HOUR);
    assertThat(writer.queued(Table.DBM_PLAN)).isEqualTo(1);
    assertThat(dropped("plan", "cap")).isEqualTo(5);
  }

  @Test
  @DisplayName(
      "T-SV-157d plan cost change: the first plan of a query is the baseline; a new plan costing"
          + " at least twice the cheapest one adds 1 to db_plan_cost_regressions and writes the"
          + " tagged db_plan_cost_change_ratio (ADR-0011 C-323), once")
  void planRegression() {
    String text = "SELECT * FROM orders WHERE customer_id = 5";
    String cheap =
        "[{\"Plan\": {\"Node Type\": \"Index Scan\", \"Relation Name\": \"orders\", \"Index"
            + " Name\": \"orders_customer_idx\", \"Total Cost\": 10, \"Plan Rows\": 3}}]";
    String scan =
        "[{\"Plan\": {\"Node Type\": \"Seq Scan\", \"Relation Name\": \"orders\", \"Total"
            + " Cost\": 25, \"Plan Rows\": 3}}]";
    core.plan(
        target, new PlanSample(T0, null, text, PlanFormat.POSTGRESQL_JSON, cheap, null, 10.0, 3.0));
    core.plan(
        target, new PlanSample(T0, null, text, PlanFormat.POSTGRESQL_JSON, scan, null, 25.0, 3.0));
    core.plan(
        target,
        new PlanSample(
            T0.plusSeconds(5), null, text, PlanFormat.POSTGRESQL_JSON, scan, null, 25.0, 3.0));
    assertThat(points)
        .filteredOn(p -> p.name().equals("db_plan_cost_regressions"))
        .singleElement()
        .satisfies(
            p -> {
              assertThat(p.value()).isEqualTo(1.0);
              assertThat(p.entityId()).isEqualTo(77L);
            });
    assertThat(points)
        .filteredOn(p -> p.name().equals("db_plan_cost_change_ratio"))
        .singleElement()
        .satisfies(
            p -> {
              assertThat(p.value()).isEqualTo(2.5);
              assertThat(p.labels())
                  .containsEntry("db_entity", "77")
                  .containsKey("query_signature")
                  .doesNotContainKey("database");
            });
  }

  @Test
  @DisplayName(
      "T-SV-422 plan cost change series (ADR-0011 C-323): the ratio point carries the query"
          + " signature, the database of the query's statistics and the entity; the statistics"
          + " polls of the next hour write 0 for it (so the alert resolves), later ones nothing")
  void planChangeTail() {
    String text = "SELECT * FROM orders WHERE customer_id = 5";
    core.queryStats(target, new QueryStatPoll(T0, null, List.of(row("q1", text, 1, 1)), false));
    String cheap =
        "[{\"Plan\": {\"Node Type\": \"Index Scan\", \"Relation Name\": \"orders\","
            + " \"Total Cost\": 10, \"Plan Rows\": 3}}]";
    String scan =
        "[{\"Plan\": {\"Node Type\": \"Seq Scan\", \"Relation Name\": \"orders\", \"Total"
            + " Cost\": 300, \"Plan Rows\": 3}}]";
    core.plan(
        target, new PlanSample(T0, "q1", text, PlanFormat.POSTGRESQL_JSON, cheap, null, 10.0, 3.0));
    core.plan(
        target, new PlanSample(T0, "q1", text, PlanFormat.POSTGRESQL_JSON, scan, null, 300.0, 3.0));
    List<MetricPoint> ratio =
        points.stream().filter(p -> p.name().equals("db_plan_cost_change_ratio")).toList();
    assertThat(ratio)
        .singleElement()
        .satisfies(
            p -> {
              assertThat(p.value()).isEqualTo(30.0);
              assertThat(p.labels())
                  .containsEntry("database", "shop")
                  .containsEntry("db_entity", "77");
            });
    String signature = ratio.get(0).labels().get("query_signature");
    assertThat(signature)
        .isEqualTo(SqlSignatures.format(core.known(target.id()).iterator().next().signature()));
    points.clear();
    core.queryStats(
        target,
        new QueryStatPoll(T0.plusSeconds(600), null, List.of(row("q1", null, 2, 2)), false));
    assertThat(points)
        .filteredOn(p -> p.name().equals("db_plan_cost_change_ratio"))
        .singleElement()
        .satisfies(
            p -> {
              assertThat(p.value()).isZero();
              assertThat(p.labels()).containsEntry("query_signature", signature);
            });
    points.clear();
    core.queryStats(
        target,
        new QueryStatPoll(T0.plusSeconds(4_000), null, List.of(row("q1", null, 3, 3)), false));
    assertThat(points).noneMatch(p -> p.name().equals("db_plan_cost_change_ratio"));
  }

  @Test
  @DisplayName(
      "T-SV-423 replication roles (ADR-0011 C-323): the first role is the baseline (0), a change"
          + " writes db_role_changes 1 with the new role, the next cycles 0; standby and"
          + " secondary read as replica, an unknown role is ignored")
  void roleChanges() {
    core.role(target, "primary", null, T0);
    core.role(target, "master", null, T0.plusSeconds(60));
    core.role(target, "standby", 900L, T0.plusSeconds(120));
    core.role(target, "secondary", 900L, T0.plusSeconds(180));
    core.role(target, "resolving", 900L, T0.plusSeconds(240));
    assertThat(points)
        .filteredOn(p -> p.name().equals("db_role_changes"))
        .extracting(p -> p.labels().get("role") + "=" + (int) p.value())
        .containsExactly("primary=0", "primary=0", "replica=1", "replica=0");
    assertThat(points)
        .filteredOn(p -> p.name().equals("db_role_changes"))
        .allSatisfy(
            p -> {
              assertThat(p.entityId()).isEqualTo(77L);
              assertThat(p.labels()).containsEntry("db_entity", "77");
            });
    assertThat(core.lastRole(target.id())).isEqualTo("replica");
  }

  @Test
  @DisplayName(
      "T-SV-157e activity: one marker row plus one row per session, the db_* metrics of the"
          + " snapshot (blocked sessions, active sessions per wait group); deadlocks are kept once"
          + " per id; forget() drops the target's state")
  void activityDeadlocksForget() {
    List<io.argos.server.integrations.spi.dbm.SessionSample> sessions = new ArrayList<>();
    sessions.add(
        ActivityAnalysisTest.session("1", SessionState.IDLE_IN_TRANSACTION, null, 60, 60, false));
    sessions.add(
        ActivityAnalysisTest.session("2", SessionState.ACTIVE, WaitGroup.LOCK, 9, 9, false, "1"));
    core.activity(target, new ActivitySnapshot(T0, sessions, false));
    assertThat(writer.queued(Table.DBM_ACTIVITY)).isEqualTo(3);
    assertThat(points)
        .filteredOn(p -> p.name().equals("db_blocked_sessions"))
        .singleElement()
        .satisfies(p -> assertThat(p.value()).isEqualTo(1.0));
    assertThat(points)
        .filteredOn(
            p ->
                p.name().equals("db_active_sessions")
                    && p.labels().equals(Map.of("wait_group", "lock")))
        .singleElement()
        .satisfies(p -> assertThat(p.value()).isEqualTo(1.0));
    DeadlockReport report =
        new DeadlockReport(
            T0,
            "xe:1:abc",
            "55",
            List.of(
                new DeadlockReport.Participant(
                    "55", true, "shop", "app", "order-api", "KEY: 5:1", "X", "UPDATE t SET a = 1")),
            "<deadlock/>");
    core.deadlocks(target, List.of(report, report));
    core.deadlocks(target, List.of(report));
    assertThat(writer.queued(Table.DBM_DEADLOCK)).isEqualTo(1);
    core.queryStats(
        target, new QueryStatPoll(T0, null, List.of(row("q1", "SELECT 1", 1, 1)), false));
    assertThat(core.known(target.id())).isNotEmpty();
    core.forget(target.id());
    assertThat(core.known(target.id())).isEmpty();
    assertThat(core.needsText(target, "q1")).isTrue();
  }

  @Test
  @DisplayName(
      "T-SV-157f the storage contract: the engine columns of dbm_query_stat follow QueryStatColumn"
          + " in order (the presence bit is the position), and document tables have small queues")
  void tableColumns() {
    List<String> columns = Table.DBM_QUERY_STAT.columnNames();
    int first = columns.indexOf("present") + 1;
    QueryStatColumn[] values = QueryStatColumn.values();
    assertThat(columns).hasSize(first + values.length);
    for (QueryStatColumn c : values) {
      assertThat(columns.get(first + c.bit()))
          .isEqualTo(c.name().toLowerCase(java.util.Locale.ROOT));
    }
    assertThat(DbmWriter.capacity(Table.DBM_PLAN)).isEqualTo(DbmWriter.DOCUMENT_QUEUE_ROWS);
    assertThat(DbmWriter.capacity(Table.DBM_DEADLOCK)).isEqualTo(DbmWriter.DOCUMENT_QUEUE_ROWS);
    assertThat(DbmWriter.capacity(Table.DBM_QUERY_STAT)).isEqualTo(DbmWriter.QUEUE_ROWS);
  }

  @Test
  @DisplayName(
      "T-SV-157g missing index suggestions: names cleaned (control characters removed), empty"
          + " column names dropped, a suggestion without a table, with negative uses or without"
          + " key columns dropped and counted, impact capped at 100, a negative cost unknown, at"
          + " most 200 kept")
  void missingIndexes() {
    List<MissingIndex> given = new ArrayList<>();
    given.add(
        new MissingIndex(
            "shop",
            "dbo",
            "orders",
            List.of("customer_id", ""),
            List.of(),
            List.of("amount"),
            5,
            1,
            -2.0,
            140.0));
    given.add(
        new MissingIndex(null, "dbo", "", List.of("a"), List.of(), List.of(), 1, 1, 1.0, 1.0));
    given.add(
        new MissingIndex(null, "dbo", "t", List.of(), List.of(), List.of("a"), 1, 1, 1.0, 1.0));
    for (int i = 0; i < 250; i++) {
      given.add(
          new MissingIndex(
              null, "dbo", "t" + i, List.of("a"), List.of(), List.of(), 1, 1, 1.0, 1.0));
    }
    List<DbmRepository.MissingIndexRow> rows =
        core.missingIndexes(new IndexSnapshot(T0, List.of(), false, given));
    assertThat(rows).hasSize(DbmCore.MAX_MISSING_INDEXES);
    DbmRepository.MissingIndexRow first = rows.get(0);
    assertThat(first.table()).isEqualTo("orders");
    assertThat(first.equalityColumns()).containsExactly("customer_id");
    assertThat(first.includedColumns()).containsExactly("amount");
    assertThat(first.avgTotalUserCost()).isNull();
    assertThat(first.avgUserImpact()).isEqualTo(100.0);
    assertThat(rows.get(1).database()).isEmpty();
    assertThat(dropped("indexes", "invalid")).isEqualTo(2);
    assertThat(dropped("indexes", "row_cap")).isEqualTo(1);
    assertThat(new IndexSnapshot(T0, List.of(), false).missing()).isEmpty();
  }
}
