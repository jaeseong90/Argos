/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.jdbc;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.agent.bootstrap.DictKind;
import io.argos.agent.bootstrap.Kind;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.core.guard.AgentCounters;
import io.argos.agent.core.guard.SelfDiagnostics;
import io.argos.agent.core.guard.SelfDiagnosticsCollector;
import io.argos.agent.core.trace.Dictionary;
import io.argos.agent.core.trace.Sampler;
import io.argos.agent.core.trace.TracerImpl;
import io.argos.agent.core.trace.Transaction;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The per-second cap of normal profiles at the end of a transaction in the real tracer (ADR-0011
 * C-330 (2), 10 §9.2 step 3): the cap counts in the wall-clock second of the end, and the reasons
 * that are never held back by it (error, slow, the forced {@code JDBC_ISSUE} of C-310) still send
 * their profile when the second's cap is used up.
 */
@Tag("req:C-330")
@Tag("req:DSN-10-08")
class NormalProfileCapTracerTest {
  private final List<Transaction> ended =
      Collections.synchronizedList(new ArrayList<Transaction>());
  private final Dictionary dictionary = new Dictionary();
  private final JdbcLeakTrackerTest.FakeClock clock = new JdbcLeakTrackerTest.FakeClock();
  private final AgentCounters counters = new AgentCounters();
  private TracerImpl core;
  private long poolId;

  @BeforeEach
  void setUp() {
    core =
        TracerImpl.builder()
            .dictionary(dictionary)
            .sink(
                new TracerImpl.Sink() {
                  @Override
                  public void accept(Transaction tx) {
                    ended.add(tx);
                  }
                })
            .clock(clock)
            .counters(counters)
            // Every normal transaction is chosen, at most 2 a second; GET /slow is slow at 10 ms.
            .sampler(new Sampler(1_000, Collections.singletonMap("GET /slow", 10), 1.0, 2, null))
            .retainSteps(true)
            .maxSteps(1000)
            .errorThreshold(100)
            .build();
    poolId = dictionary.id(DictKind.POOL, "HikariPool-orders");
    // Start at a full wall-clock second.
    long ms = clock.currentTimeMillis();
    clock.advance(1_000L - Math.floorMod(ms, 1_000L));
  }

  @AfterEach
  void endLeftover() {
    TraceContext leftover = core.current();
    if (leftover != null) {
      core.end(leftover, 0, null, null, null, clock.nanoTime());
    }
  }

  private Transaction normal() {
    TraceContext ctx = core.begin(Kind.HTTP, "GET /api/orders", clock.nanoTime());
    clock.advance(1);
    return end(ctx, 200, null);
  }

  private Transaction end(TraceContext ctx, int status, Throwable error) {
    int before = ended.size();
    core.end(ctx, status, null, null, error, clock.nanoTime());
    assertThat(ended).hasSize(before + 1);
    return ended.get(before);
  }

  @Test
  @DisplayName(
      "T-AG-135d the tracer's normal profiles stop at normal-max-per-second within one wall-clock"
          + " second; error, slow and JDBC_ISSUE transactions still keep theirs; the next second"
          + " starts anew")
  void capInTheTracer() {
    assertThat(normal().profileCaptured()).isTrue();
    assertThat(normal().profileCaptured()).isTrue();
    assertThat(normal().profileCaptured()).as("third normal of the second").isFalse();

    TraceContext failing = core.begin(Kind.HTTP, "GET /api/orders", clock.nanoTime());
    clock.advance(1);
    assertThat(end(failing, 500, new IllegalStateException("boom")).profileCaptured())
        .as("error")
        .isTrue();

    TraceContext slow = core.begin(Kind.HTTP, "GET /slow", clock.nanoTime());
    clock.advance(10);
    assertThat(end(slow, 200, null).profileCaptured()).as("slow, same second").isTrue();
    assertThat(normal().profileCaptured()).as("still capped").isFalse();

    // Back to a fresh second for the JDBC issue case, cap used up first.
    long ms = clock.currentTimeMillis();
    clock.advance(1_000L - Math.floorMod(ms, 1_000L));
    assertThat(normal().profileCaptured()).isTrue();
    assertThat(normal().profileCaptured()).isTrue();
    TraceContext leaking = core.begin(Kind.HTTP, "GET /api/orders", clock.nanoTime());
    assertThat(
            core.jdbcBorrow(leaking, "dataSource", new Object(), poolId, 0L, -1, clock.nanoTime()))
        .isNotNull();
    clock.advance(1);
    Transaction issue = end(leaking, 200, null);
    assertThat(issue.jdbcIssueFlags()).as("connection not closed").isNotZero();
    assertThat(issue.profileCaptured()).as("forced JDBC_ISSUE profile").isTrue();
    assertThat(normal().profileCaptured()).as("the cap still holds for normal ones").isFalse();

    clock.advance(1_000);
    assertThat(normal().profileCaptured()).as("the next second").isTrue();
  }

  @Test
  @DisplayName(
      "T-AG-135e argos_agent_profiles_capped_total counts the normal transactions the per-second"
          + " cap left without a profile, not errors, slow ones, those the rate skipped or a"
          + " capped one sent anyway as JDBC_ISSUE; the same count is in the self-diagnosis")
  void cappedCounter() {
    assertThat(counters.profilesCapped()).isZero();
    assertThat(normal().profileCaptured()).isTrue();
    assertThat(normal().profileCaptured()).isTrue();
    assertThat(normal().profileCaptured()).isFalse();
    assertThat(normal().profileCaptured()).isFalse();
    assertThat(counters.profilesCapped()).as("two held back").isEqualTo(2);

    TraceContext failing = core.begin(Kind.HTTP, "GET /api/orders", clock.nanoTime());
    clock.advance(1);
    assertThat(end(failing, 500, new IllegalStateException("boom")).profileCaptured()).isTrue();
    TraceContext slow = core.begin(Kind.HTTP, "GET /slow", clock.nanoTime());
    clock.advance(10);
    assertThat(end(slow, 200, null).profileCaptured()).isTrue();
    TraceContext leaking = core.begin(Kind.HTTP, "GET /api/orders", clock.nanoTime());
    assertThat(
            core.jdbcBorrow(leaking, "dataSource", new Object(), poolId, 0L, -1, clock.nanoTime()))
        .isNotNull();
    clock.advance(1);
    assertThat(end(leaking, 200, null).profileCaptured()).as("JDBC_ISSUE").isTrue();
    assertThat(counters.profilesCapped()).as("error, slow, JDBC_ISSUE: not counted").isEqualTo(2);

    // The rate skips a transaction: no profile, but not because of the cap.
    TracerImpl none =
        TracerImpl.builder()
            .dictionary(new Dictionary())
            .clock(clock)
            .counters(counters)
            .sampler(new Sampler(1_000, null, 0.0, 2, null))
            .build();
    TraceContext skipped = none.begin(Kind.HTTP, "GET /api/orders", clock.nanoTime());
    clock.advance(1);
    none.end(skipped, 200, null, null, null, clock.nanoTime());
    assertThat(counters.profilesCapped()).as("rate 0: not the cap").isEqualTo(2);

    assertThat(counters.snapshot()).containsEntry("argos_agent_profiles_capped_total", 2L);
    SelfDiagnostics diagnostics = new SelfDiagnosticsCollector(null, counters, null).snapshot();
    assertThat(diagnostics.counters()).containsEntry("argos_agent_profiles_capped_total", 2L);
    assertThat(diagnostics.toJson()).contains("\"argos_agent_profiles_capped_total\":2");
  }
}
