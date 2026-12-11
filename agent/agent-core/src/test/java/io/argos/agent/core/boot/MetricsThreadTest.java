/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.boot;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.agent.bootstrap.Kind;
import io.argos.agent.core.config.AgentConfig;
import io.argos.agent.core.guard.AgentCounters;
import io.argos.agent.core.trace.TraceRuntime;
import io.argos.agent.core.transport.BatchKind;
import io.argos.agent.core.transport.PreparedBatch;
import io.argos.agent.core.transport.QueueItem;
import io.argos.proto.v1.StatBatch;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The {@code argos-metrics} thread's tick (10 §11, §14; WO-16). */
@Tag("req:F-A22")
class MetricsThreadTest {
  @Test
  @DisplayName("T-AG-061 the tick runs 200 ms after every wall-clock second")
  void tickSchedule() {
    assertThat(MetricsThread.untilNextTick(1_000_000L)).isEqualTo(200);
    assertThat(MetricsThread.untilNextTick(1_000_150L)).isEqualTo(50);
    assertThat(MetricsThread.untilNextTick(1_000_200L)).isEqualTo(1000);
    assertThat(MetricsThread.untilNextTick(1_000_999L)).isEqualTo(201);
  }

  @Test
  @DisplayName(
      "T-AG-061 a tick puts the metric batch of the 5 s grid point and the finished statistics"
          + " windows into their queues; stop() sends the open window once; the active task runs"
          + " on its period")
  void tickAndStop() {
    TraceRuntime runtime =
        TraceRuntime.create(
            AgentConfig.of(Collections.<String, String>emptyMap()), new AgentCounters());
    final AtomicInteger snapshots = new AtomicInteger();
    MetricsThread thread =
        new MetricsThread(
            AgentConfig.of(Collections.<String, String>emptyMap()),
            runtime,
            null,
            new MetricsThread.ActiveTask() {
              @Override
              public void snapshot(long nowMs) {
                snapshots.incrementAndGet();
              }
            });
    long base = (System.currentTimeMillis() / 10_000L) * 10_000L + 200L;
    thread.tick(base);
    List<QueueItem> metrics = drain(runtime, BatchKind.METRICS);
    assertThat(metrics).as("one metric batch at the first tick").hasSize(1);
    assertThat(snapshots.get()).isEqualTo(1);
    thread.tick(base + 1_000L);
    assertThat(drain(runtime, BatchKind.METRICS)).as("not on the grid yet").isEmpty();
    assertThat(snapshots.get()).as("active period 5 s").isEqualTo(1);
    thread.tick(base + 5_000L);
    assertThat(drain(runtime, BatchKind.METRICS)).hasSize(1);
    assertThat(snapshots.get()).isEqualTo(2);

    // A transaction's SQL in the current window: sent by stop() (shutdown), not lost.
    io.argos.agent.bootstrap.TraceContext ctx =
        runtime.tracer().begin(Kind.HTTP, "svc", System.nanoTime());
    runtime.tracer().recordSqlStat(1, 2, 1_000_000L, false, 0);
    runtime.tracer().end(ctx, 200, null, null, null, System.nanoTime());
    thread.stop();
    List<QueueItem> stats = drain(runtime, BatchKind.STATS);
    assertThat(stats).hasSize(1);
    StatBatch batch = (StatBatch) ((PreparedBatch) stats.get(0)).body();
    assertThat(batch.getSql(0).getCount()).isEqualTo(1);
    assertThat(batch.getWindowLenS()).isEqualTo(10);
  }

  @Test
  @DisplayName(
      "T-AG-069 the active snapshot period follows the running configuration (WO-17): a remote"
          + " active.snapshot-interval-seconds applies from the next tick")
  void periodsFollowRunningConfiguration() {
    TraceRuntime runtime =
        TraceRuntime.create(
            AgentConfig.of(Collections.<String, String>emptyMap()), new AgentCounters());
    final AtomicInteger snapshots = new AtomicInteger();
    MetricsThread thread =
        new MetricsThread(
            AgentConfig.of(Collections.<String, String>emptyMap()),
            runtime,
            null,
            new MetricsThread.ActiveTask() {
              @Override
              public void snapshot(long nowMs) {
                snapshots.incrementAndGet();
              }
            });
    io.argos.agent.core.config.LoadedConfig loaded =
        new io.argos.agent.core.config.LoadedConfig(
            AgentConfig.of(Collections.<String, String>emptyMap()),
            new io.argos.agent.core.config.EffectiveConfig(
                Collections.<String, io.argos.agent.core.config.EffectiveConfig.Entry>emptyMap()),
            null,
            Collections.<String>emptyList());
    io.argos.agent.core.config.RuntimeConfig running =
        new io.argos.agent.core.config.RuntimeConfig(loaded);
    io.argos.agent.core.config.RuntimeConfig.install(running);
    try {
      running.publish(
          io.argos.agent.core.config.RuntimeConfig.State.of(
              loaded.config(),
              loaded.effective(),
              Collections.singletonMap("active.snapshot-interval-seconds", "2")));
      long base = (System.currentTimeMillis() / 10_000L) * 10_000L + 200L;
      thread.tick(base);
      assertThat(snapshots.get()).isEqualTo(1);
      thread.tick(base + 2_000L);
      assertThat(snapshots.get()).as("2 s period from the running configuration").isEqualTo(2);
    } finally {
      io.argos.agent.core.config.RuntimeConfig.install(null);
    }
  }

  /** Counts full snapshots and summaries. */
  private static final class CountingTask implements MetricsThread.ActiveTask {
    final AtomicInteger snapshots = new AtomicInteger();
    final AtomicInteger summaries = new AtomicInteger();
    final List<Long> summaryTimes = new ArrayList<Long>();

    @Override
    public void snapshot(long nowMs) {
      snapshots.incrementAndGet();
    }

    @Override
    public void summary(long nowMs) {
      summaries.incrementAndGet();
      summaryTimes.add(nowMs);
    }
  }

  private static TraceRuntime emptyRuntime() {
    return TraceRuntime.create(
        AgentConfig.of(Collections.<String, String>emptyMap()), new AgentCounters());
  }

  private static AgentConfig config(String key, String value) {
    return AgentConfig.of(Collections.singletonMap(key, value));
  }

  /** The first tick of a 10 s grid (a full snapshot is due on it). */
  private static long base() {
    return (System.currentTimeMillis() / 10_000L) * 10_000L + 200L;
  }

  @Test
  @Tag("req:C-329")
  @DisplayName(
      "T-AG-131a the 1-second active summary goes out on every tick without a full snapshot and"
          + " never on the tick of one (active.summary-interval-ms 1000, snapshots every 5 s); an"
          + " extra tick within the second adds none")
  void summaryCadenceSkipsFullTicks() {
    CountingTask task = new CountingTask();
    MetricsThread thread =
        new MetricsThread(
            AgentConfig.of(Collections.<String, String>emptyMap()),
            emptyRuntime(),
            null,
            task,
            () -> true);
    long base = base();
    thread.tick(base);
    assertThat(task.snapshots.get()).isEqualTo(1);
    assertThat(task.summaries.get()).as("the full snapshot's tick").isZero();
    for (int s = 1; s <= 4; s++) {
      thread.tick(base + s * 1_000L);
    }
    assertThat(task.snapshots.get()).isEqualTo(1);
    assertThat(task.summaries.get()).as("ticks 1 to 4").isEqualTo(4);
    thread.tick(base + 5_000L);
    assertThat(task.snapshots.get()).isEqualTo(2);
    assertThat(task.summaries.get()).as("skipped on the full snapshot's tick").isEqualTo(4);
    thread.tick(base + 6_000L);
    thread.tick(base + 6_500L);
    assertThat(task.summaries.get()).as("one per second").isEqualTo(5);
    assertThat(task.summaryTimes)
        .containsExactly(base + 1_000L, base + 2_000L, base + 3_000L, base + 4_000L, base + 6_000L);
  }

  @Test
  @Tag("req:C-329")
  @DisplayName(
      "T-AG-131b active.summary-interval-ms 0 sends no summary; 2000 one every other second; a"
          + " remote change applies from the next tick (0 stops, 1000 resumes)")
  void summaryIntervalAndRemoteChange() {
    CountingTask off = new CountingTask();
    MetricsThread offThread =
        new MetricsThread(
            config("active.summary-interval-ms", "0"), emptyRuntime(), null, off, () -> true);
    long base = base();
    for (int s = 0; s < 12; s++) {
      offThread.tick(base + s * 1_000L);
    }
    assertThat(off.snapshots.get()).isEqualTo(3);
    assertThat(off.summaries.get()).as("interval 0 = off").isZero();

    CountingTask two = new CountingTask();
    MetricsThread twoThread =
        new MetricsThread(
            config("active.summary-interval-ms", "2000"), emptyRuntime(), null, two, () -> true);
    for (int s = 0; s <= 6; s++) {
      twoThread.tick(base + s * 1_000L);
    }
    assertThat(two.summaryTimes)
        .as("on the 2 s grid, not on the full snapshot's tick")
        .containsExactly(base + 2_000L, base + 4_000L, base + 6_000L);

    CountingTask remote = new CountingTask();
    MetricsThread remoteThread =
        new MetricsThread(
            AgentConfig.of(Collections.<String, String>emptyMap()),
            emptyRuntime(),
            null,
            remote,
            () -> true);
    io.argos.agent.core.config.LoadedConfig loaded =
        new io.argos.agent.core.config.LoadedConfig(
            AgentConfig.of(Collections.<String, String>emptyMap()),
            new io.argos.agent.core.config.EffectiveConfig(
                Collections.<String, io.argos.agent.core.config.EffectiveConfig.Entry>emptyMap()),
            null,
            Collections.<String>emptyList());
    io.argos.agent.core.config.RuntimeConfig running =
        new io.argos.agent.core.config.RuntimeConfig(loaded);
    io.argos.agent.core.config.RuntimeConfig.install(running);
    try {
      remoteThread.tick(base);
      remoteThread.tick(base + 1_000L);
      assertThat(remote.summaries.get()).isEqualTo(1);
      running.publish(
          io.argos.agent.core.config.RuntimeConfig.State.of(
              loaded.config(),
              loaded.effective(),
              Collections.singletonMap("active.summary-interval-ms", "0")));
      remoteThread.tick(base + 2_000L);
      remoteThread.tick(base + 3_000L);
      assertThat(remote.summaries.get()).as("remote 0 stops them").isEqualTo(1);
      running.publish(
          io.argos.agent.core.config.RuntimeConfig.State.of(
              loaded.config(),
              loaded.effective(),
              Collections.singletonMap("active.summary-interval-ms", "1000")));
      remoteThread.tick(base + 4_000L);
      assertThat(remote.summaries.get()).as("remote 1000 resumes them").isEqualTo(2);
    } finally {
      io.argos.agent.core.config.RuntimeConfig.install(null);
    }
  }

  @Test
  @Tag("req:C-329")
  @DisplayName(
      "T-AG-132a no summary while the session's server did not announce active_summary (the gate"
          + " is read on every tick, so a new session turns them on or off at the next one); the"
          + " agent's own gate sends none without a session")
  void summaryGate() {
    CountingTask task = new CountingTask();
    final boolean[] accepted = {false};
    MetricsThread thread =
        new MetricsThread(
            AgentConfig.of(Collections.<String, String>emptyMap()),
            emptyRuntime(),
            null,
            task,
            () -> accepted[0]);
    long base = base();
    for (int s = 0; s < 3; s++) {
      thread.tick(base + s * 1_000L);
    }
    assertThat(task.summaries.get()).as("feature not announced").isZero();
    accepted[0] = true;
    thread.tick(base + 3_000L);
    assertThat(task.summaries.get()).as("announced by the next session").isEqualTo(1);
    accepted[0] = false;
    thread.tick(base + 4_000L);
    thread.tick(base + 6_000L);
    assertThat(task.summaries.get()).as("a reconnect to an older server").isEqualTo(1);

    io.argos.agent.core.transport.AgentSession none =
        io.argos.agent.core.transport.AgentSession.current();
    assertThat(
            none == null
                || !none.acceptsNow(io.argos.agent.core.transport.AgentSession.ACTIVE_SUMMARY))
        .as("no established session with active_summary in a unit test")
        .isTrue();
    CountingTask noSession = new CountingTask();
    MetricsThread agentGate =
        new MetricsThread(
            AgentConfig.of(Collections.<String, String>emptyMap()),
            emptyRuntime(),
            null,
            noSession);
    for (int s = 0; s < 4; s++) {
      agentGate.tick(base + s * 1_000L);
    }
    assertThat(noSession.snapshots.get()).isEqualTo(1);
    assertThat(noSession.summaries.get()).as("no session: no summary").isZero();
  }

  private static List<QueueItem> drain(TraceRuntime runtime, BatchKind kind) {
    List<QueueItem> out = new ArrayList<QueueItem>();
    if (kind == BatchKind.METRICS) {
      runtime.queues().metric().drain(1000, out::add);
    } else {
      runtime.queues().stats().drain(1000, out::add);
    }
    return out;
  }
}
