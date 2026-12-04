/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.testing.remoteconfig;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.agent.testing.collector.ConfigApplyOutcome;
import io.argos.agent.testing.collector.FakeCollector;
import io.argos.agent.testing.export.TransactionRecord;
import io.argos.agent.testing.launcher.RunningApp;
import io.argos.agent.testing.launcher.SelfDiagnostics;
import io.argos.agent.testing.log.AgentLogAssert;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A profiling session in the running agent (F-A18, ADR-0010 C-279 (6), T-AG-082o): shop-boot3 with
 * the release agent, whose local {@code remote-config.allow} names {@code
 * instrumentation.profiling.*}. A push of one application method (the JDBC wrapper of {@code
 * SAMPLE_DRIVER_WRAPPER}) for 60 s is applied (classes retransformed, configuration hash
 * unchanged); the next request records a METHOD step of that method; the agent reverts the session
 * by itself after the TTL (no further push), sends {@code AgentEvent PROFILING_ENDED} and later
 * requests have no such step. The unit cases are agent-core {@code command.ProfilingSessionTest}.
 */
@Tag("req:F-A18")
@Tag("req:SEC-25")
class ProfilingSessionE2eTest {
  private static final String METHODS = "instrumentation.profiling.methods";
  private static final String TTL = "instrumentation.profiling.ttl-seconds";
  // The sample apps live under io.argos., a forbidden prefix (SEC-25): the JDBC wrapper of
  // SAMPLE_DRIVER_WRAPPER is the application code a session may name (as in CustomMethodStepsTest).
  private static final String TARGET = "example.jdbcwrapper.WrappedConnection#prepareStatement";
  private static final String PATH = "/api/orders/1";

  @TempDir Path work;

  @Test
  @DisplayName(
      "T-AG-082o a pushed profiling session adds METHOD steps of its method and the agent reverts"
          + " it by itself after the TTL (PROFILING_ENDED, no step afterwards, hash unchanged)")
  void sessionInTheAgent() throws Exception {
    RemoteConfigRuns.Combo combo = RemoteConfigRuns.firstBoot3().orElse(null);
    Assumptions.assumeTrue(combo != null, "no shop-boot3@<jdk> in -Pagent.e2e");
    try (FakeCollector collector = FakeCollector.builder().tls(true).start()) {
      RunningApp app =
          RemoteConfigRuns.shop(work.resolve("app"), combo, collector)
              .withEnv("SAMPLE_DRIVER_WRAPPER", "true")
              .agentConfig("sampling.profile.normal-rate", "1.0")
              .agentConfig(
                  "remote-config.allow",
                  "[" + RemoteConfigRuns.DEFAULT_ALLOW + ", \"instrumentation.profiling.*\"]")
              .start(Duration.ofMinutes(4));
      try {
        RemoteConfigRuns.awaitEstablished(app, collector);
        assertThat(steps(request(app)).isEmpty()).as("no profiling step before the push").isTrue();
        SelfDiagnostics before = RemoteConfigRuns.selfDiagnostics(app, collector);

        ConfigApplyOutcome start =
            RemoteConfigRuns.push(collector, Map.of(METHODS, "[" + TARGET + "]", TTL, "60"));
        assertThat(start.appliedKeys()).containsExactlyInAnyOrder(METHODS, TTL);
        assertThat(start.retransformedClasses()).isPositive();
        long startedNanos = System.nanoTime();
        SelfDiagnostics running = RemoteConfigRuns.selfDiagnostics(app, collector);
        assertThat(RemoteConfigRuns.extra(running, "profiling_items")).isEqualTo(1);
        assertThat(running.member("config_hash").orElse(null))
            .as("a session is not configuration")
            .isEqualTo(before.member("config_hash").orElse(null));

        List<TransactionRecord.StepRecord> during = steps(request(app));
        assertThat(during).as("METHOD step of %s", TARGET).isNotEmpty();

        assertThat(
                RemoteConfigRuns.await(
                    () -> !collector.agentEvents("PROFILING_ENDED").isEmpty(),
                    Duration.ofSeconds(90)))
            .as("PROFILING_ENDED within 90 s")
            .isTrue();
        long endedAfterS = (System.nanoTime() - startedNanos) / 1_000_000_000L;
        assertThat(endedAfterS).as("not before the TTL").isGreaterThanOrEqualTo(59);
        assertThat(collector.agentEvents("PROFILING_ENDED").get(0).detail()).endsWith(" ttl");
        Thread.sleep(500);
        assertThat(steps(request(app))).as("no step after the revert").isEmpty();
        SelfDiagnostics after = RemoteConfigRuns.selfDiagnostics(app, collector);
        assertThat(RemoteConfigRuns.extra(after, "profiling_sessions_ended")).isEqualTo(1);
        System.out.println(
            "[c279-profiling] retransformed="
                + start.retransformedClasses()
                + " steps="
                + during.size()
                + " endedAfterS="
                + endedAfterS);
        AgentLogAssert.assertThatAgentLog(app.agentLog()).hasNoErrors();
      } finally {
        app.close();
        RemoteConfigRuns.keepEvidence("profiling-" + combo.jdk(), app);
      }
    }
  }

  private static List<TransactionRecord.StepRecord> steps(TransactionRecord tx) {
    return tx.steps("METHOD").stream().filter(s -> s.name().startsWith(TARGET)).toList();
  }

  /** {@code GET /api/orders/1} (200) and its newest transaction with every step. */
  private static TransactionRecord request(RunningApp app) throws Exception {
    Predicate<TransactionRecord> filter = tx -> PATH.equals(tx.path());
    int before = app.collected().transactions().stream().filter(filter).toList().size();
    assertThat(app.get(PATH).status()).as("GET %s", PATH).isEqualTo(200);
    app.collected().awaitTransactions(filter, before + 1, Duration.ofSeconds(30));
    Thread.sleep(500);
    List<TransactionRecord> matching =
        app.collected().awaitTransactions(filter, before + 1, Duration.ofSeconds(2));
    assertThat(matching.size()).as("transactions of %s", PATH).isGreaterThan(before);
    return matching.get(matching.size() - 1);
  }
}
