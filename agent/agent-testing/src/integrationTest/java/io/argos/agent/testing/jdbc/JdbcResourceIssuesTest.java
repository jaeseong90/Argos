/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.testing.jdbc;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.agent.testing.collector.AgentEventInfo;
import io.argos.agent.testing.collector.Collected;
import io.argos.agent.testing.export.TransactionRecord;
import io.argos.agent.testing.jdbc.JdbcRuns.Combo;
import io.argos.agent.testing.jdbc.JdbcRuns.Profile;
import io.argos.agent.testing.jdbc.JdbcRuns.Run;
import io.argos.agent.testing.launcher.HttpResult;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * JDBC resource tracking end to end (10 §20.1, ADR-0011 C-309 to C-311; 18 A.28): the release agent
 * jar on the shop apps over in-memory H2, its batches through gRPC to the {@code FakeCollector}
 * (which announces {@code jdbc_issue_step} like the current server).
 *
 * <ul>
 *   <li>T-AG-113a/c: 10,000 requests of the normal paths (Spring {@code @Transactional} with {@code
 *       TransactionTemplate} commit and rollback, JPA reads, JdbcTemplate lists, a plain statement)
 *       give no issue: no flag, no {@code JDBC_ISSUE} step, no {@code jdbc_resource_issues_total}
 *       sample, no {@code JDBC_LEAK_SUSPECTED}; also through the routing data source and the
 *       delegating driver wrapper ({@code SAMPLE_ROUTING_DS}, {@code SAMPLE_DRIVER_WRAPPER}).
 *   <li>T-AG-114a-f: each fault of shop-boot3's {@code /api/jdbc-fault?kind=} gives its step, flag
 *       and metric (outside a transaction the event), the application's response unchanged.
 * </ul>
 *
 * Result lines {@code [jp0-jdbc]} in the test's standard output.
 */
@Tag("req:F-A03")
@Tag("req:C-309")
@ExtendWith(JdbcRuns.class)
class JdbcResourceIssuesTest {
  /** Normal requests of T-AG-113a per app. */
  static final int NORMAL_REQUESTS = 10_000;

  /** Requests through the nested data sources of T-AG-113c per app. */
  static final int NESTED_REQUESTS = 1_000;

  /** The normal paths of the shop catalog: JPA, JdbcTemplate, TransactionTemplate, Statement. */
  static final String[][] NORMAL_PATHS = {
    {"GET", "/api/orders/7"},
    {"GET", "/api/orders"},
    {"GET", "/api/orders/11/items"},
    {"POST", "/api/tx/commit"},
    {"POST", "/api/tx/rollback"},
    {"GET", "/api/stmt"}
  };

  static final String[] KINDS = {
    null,
    "connection_not_closed",
    "statement_not_closed",
    "resultset_not_closed",
    "commit_missing",
    "fetch_excess",
    "connection_held_long"
  };

  @TestFactory
  @DisplayName("T-AG-113a/c normal paths and nested data sources: no JDBC resource issue")
  Stream<DynamicTest> noFalsePositives() {
    List<DynamicTest> tests = new ArrayList<>();
    for (Combo combo : JdbcRuns.jarCombos()) {
      tests.add(
          DynamicTest.dynamicTest(
              "T-AG-113a " + combo + ": " + NORMAL_REQUESTS + " normal requests, no issue",
              () ->
                  checkClean(
                      JdbcRuns.run(combo, JdbcDatabase.H2, Profile.DEFAULT), NORMAL_REQUESTS)));
      tests.add(
          DynamicTest.dynamicTest(
              "T-AG-113c " + combo + ": routing data source and driver wrapper, no issue",
              () ->
                  checkClean(
                      JdbcRuns.run(combo, JdbcDatabase.H2, Profile.NESTED), NESTED_REQUESTS)));
    }
    return tests.stream();
  }

  static void checkClean(Run run, int requests) throws Exception {
    int before = run.collected().transactions().size();
    Map<Integer, Integer> statuses = new TreeMap<>();
    for (int i = 0; i < requests; i++) {
      String[] path = NORMAL_PATHS[i % NORMAL_PATHS.length];
      HttpResult result = run.call(path[0], path[1]);
      statuses.merge(result.status(), 1, Integer::sum);
    }
    assertThat(statuses).as("statuses of %s", run.name).containsOnlyKeys(200);
    run.settle();
    // Two metric intervals: every counter of the requests has been sent.
    Thread.sleep(11_000);
    List<TransactionRecord> transactions = run.collected().transactions();
    long withFlags =
        transactions.stream()
            .skip(before)
            .filter(tx -> tx.jdbcIssueFlags() != null && tx.jdbcIssueFlags() != 0)
            .count();
    long withSteps =
        transactions.stream().skip(before).filter(tx -> !tx.steps("JDBC_ISSUE").isEmpty()).count();
    assertThat(transactions.size() - before)
        .as("transactions of %s", run.name)
        .isGreaterThanOrEqualTo(requests);
    assertThat(withFlags).as("transactions with jdbc_issue_flags on %s", run.name).isZero();
    assertThat(withSteps).as("transactions with a JDBC_ISSUE step on %s", run.name).isZero();
    assertThat(issueSamples(run.collected()))
        .as("jdbc_resource_issues_total samples above 0 on %s", run.name)
        .isEmpty();
    assertThat(run.collector.agentEvents("JDBC_LEAK_SUSPECTED"))
        .as("JDBC_LEAK_SUSPECTED on %s", run.name)
        .isEmpty();
    System.out.println(
        "[jp0-jdbc] T-AG-113 "
            + run.name
            + ": requests="
            + requests
            + " transactions="
            + (transactions.size() - before)
            + " issues=0");
  }

  /** Every {@code jdbc_resource_issues_total} sample with a value above 0. */
  static List<Collected.MetricPoint> issueSamples(Collected collected) {
    List<Collected.MetricPoint> out = new ArrayList<>();
    for (Collected.MetricPoint point : collected.metrics().orElse(List.of())) {
      if (point.name().equals("jdbc_resource_issues_total") && point.value() > 0) {
        out.add(point);
      }
    }
    return out;
  }

  @TestFactory
  @DisplayName("T-AG-114a-f each fault of /api/jdbc-fault: step, flag, metric, response unchanged")
  Stream<DynamicTest> faults() {
    List<DynamicTest> tests = new ArrayList<>();
    for (Combo combo : JdbcRuns.combosOf("shop-boot3")) {
      tests.add(
          DynamicTest.dynamicTest(
              "T-AG-114 " + combo + ": the six kinds of /api/jdbc-fault",
              () -> checkFaults(JdbcRuns.run(combo, JdbcDatabase.H2, Profile.LEAKS))));
    }
    return tests.stream();
  }

  static void checkFaults(Run run) throws Exception {
    for (int kind = 1; kind <= 6; kind++) {
      String path = "/api/jdbc-fault?kind=" + KINDS[kind];
      TransactionRecord tx = run.request("GET", path, 200);
      int bit = 1 << (kind - 1);
      assertThat(tx.jdbcIssueFlags())
          .as("jdbc_issue_flags of %s on %s: %s", KINDS[kind], run.name, tx)
          .isNotNull();
      assertThat(tx.jdbcIssueFlags() & bit).as("bit of %s", KINDS[kind]).isEqualTo(bit);
      List<TransactionRecord.StepRecord> steps = tx.steps("JDBC_ISSUE");
      final int expected = kind;
      assertThat(steps)
          .as("JDBC_ISSUE steps of %s on %s", KINDS[kind], run.name)
          .anySatisfy(
              step -> assertThat(JdbcRuns.number(step, "status")).isEqualTo((long) expected));
      assertThat(tx.profileCaptured()).as("profile of %s", KINDS[kind]).isTrue();
      System.out.println(
          "[jp0-jdbc] T-AG-114 "
              + run.name
              + " "
              + KINDS[kind]
              + ": flags="
              + tx.jdbcIssueFlags()
              + " steps="
              + steps.size());
    }
    // Outside a transaction: a connection held over the threshold on a thread of the app.
    HttpResult outside =
        run.call("GET", "/api/jdbc-fault?kind=connection_held_long&outside=true&ms=8000");
    assertThat(outside.status()).isEqualTo(200);
    List<AgentEventInfo> events =
        run.collector.awaitAgentEvents("JDBC_LEAK_SUSPECTED", 1, Duration.ofSeconds(30));
    assertThat(events).as("JDBC_LEAK_SUSPECTED on %s", run.name).isNotEmpty();
    assertThat(events.get(0).detail()).matches("\\S+ held=\\d+s count=\\d+");
    // The metrics of every kind (counters of the pool, lower-case kinds).
    Thread.sleep(11_000);
    List<String> kinds = new ArrayList<>();
    for (Collected.MetricPoint point : issueSamples(run.collected())) {
      String label = point.labels().get("kind");
      if (label != null && !kinds.contains(label)) {
        kinds.add(label);
      }
    }
    assertThat(kinds)
        .as("kinds of jdbc_resource_issues_total on %s", run.name)
        .contains(KINDS[1], KINDS[2], KINDS[3], KINDS[4], KINDS[5], KINDS[6]);
    System.out.println(
        "[jp0-jdbc] T-AG-114 "
            + run.name
            + ": event="
            + events.get(0).detail()
            + " metric_kinds="
            + kinds);
  }
}
