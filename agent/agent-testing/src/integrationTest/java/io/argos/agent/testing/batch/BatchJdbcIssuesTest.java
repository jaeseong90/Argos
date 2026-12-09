/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.testing.batch;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.agent.testing.batch.BatchRuns.Combo;
import io.argos.agent.testing.batch.BatchRuns.Profile;
import io.argos.agent.testing.batch.BatchRuns.Run;
import io.argos.agent.testing.collector.Collected;
import io.argos.agent.testing.export.TransactionRecord;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * T-AG-113b (ADR-0011 C-309, 10 §20.1; no false positives of the JDBC resource tracking): the
 * normal runs of shop-batch with the release agent jar give no JDBC resource issue. A detached
 * Spring Batch job (paging reader, chunk transactions, 20,000 per-item queries), both Quartz jobs
 * (JDBC job store polled outside any transaction) and the {@code @Scheduled} methods run; then no
 * transaction carries {@code jdbc_issue_flags} or a {@code JDBC_ISSUE} step, no {@code
 * jdbc_resource_issues_total} sample is above 0 and no {@code JDBC_LEAK_SUSPECTED} event arrived.
 *
 * <p>Result line {@code [jp0-jdbc] T-AG-113b} in the test's standard output.
 */
@Tag("req:C-309")
@ExtendWith(BatchRuns.class)
class BatchJdbcIssuesTest {

  @TestFactory
  @DisplayName("T-AG-113b normal shop-batch runs: no JDBC resource issue")
  Stream<DynamicTest> noFalsePositives() {
    List<DynamicTest> tests = new ArrayList<>();
    for (Combo combo : BatchRuns.combos()) {
      tests.add(
          DynamicTest.dynamicTest(
              "T-AG-113b "
                  + combo
                  + ": detached Spring Batch job, Quartz jobs and @Scheduled runs, no issue",
              () -> checkClean(BatchRuns.run(combo, Profile.MAIN))));
    }
    return tests.stream();
  }

  static void checkClean(Run run) throws Exception {
    run.awaitEstablished();
    int settleBefore = run.transactions(tx -> BatchRuns.SETTLE_STEP.equals(tx.service())).size();
    run.runDetached("settlementJob");
    run.await(tx -> BatchRuns.SETTLE_STEP.equals(tx.service()), settleBefore + 1, BatchRuns.WAIT);
    for (String job : BatchRuns.QUARTZ_JOBS) {
      run.call("POST", "/batch/quartz/" + job, 200);
    }
    // Two metric intervals: every counter of the work above has been sent, and the @Scheduled
    // methods (fixed rate, cron, the long-running one) have run meanwhile.
    Thread.sleep(11_000);
    List<TransactionRecord> transactions = run.collected().transactions();
    long batch =
        transactions.stream()
            .filter(tx -> tx.service() != null && tx.service().startsWith("BATCH "))
            .count();
    List<TransactionRecord> flagged =
        transactions.stream()
            .filter(tx -> tx.jdbcIssueFlags() != null && tx.jdbcIssueFlags() != 0)
            .toList();
    List<TransactionRecord> withSteps =
        transactions.stream().filter(tx -> !tx.steps("JDBC_ISSUE").isEmpty()).toList();
    List<Collected.MetricPoint> samples = new ArrayList<>();
    for (Collected.MetricPoint point : run.collected().metrics().orElse(List.of())) {
      if (point.name().equals("jdbc_resource_issues_total") && point.value() > 0) {
        samples.add(point);
      }
    }
    assertThat(batch).as("BATCH transactions of %s\n%s", run.name, run.describe()).isPositive();
    assertThat(flagged).as("transactions with jdbc_issue_flags on %s", run.name).isEmpty();
    assertThat(withSteps).as("transactions with a JDBC_ISSUE step on %s", run.name).isEmpty();
    assertThat(samples).as("jdbc_resource_issues_total above 0 on %s", run.name).isEmpty();
    assertThat(run.collector.agentEvents("JDBC_LEAK_SUSPECTED"))
        .as("JDBC_LEAK_SUSPECTED on %s", run.name)
        .isEmpty();
    System.out.println(
        "[jp0-jdbc] T-AG-113b "
            + run.name
            + ": transactions="
            + transactions.size()
            + " batch="
            + batch
            + " issues=0");
  }
}
