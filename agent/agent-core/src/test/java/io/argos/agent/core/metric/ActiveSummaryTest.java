/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.metric;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.agent.bootstrap.Kind;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.core.config.AgentConfig;
import io.argos.agent.core.guard.AgentCounters;
import io.argos.agent.core.trace.TraceRuntime;
import io.argos.agent.core.trace.TracerImpl;
import io.argos.agent.core.transport.LatestSlot;
import io.argos.agent.core.transport.PreparedBatch;
import io.argos.agent.core.transport.QueueItem;
import io.argos.proto.v1.ActiveTransactionSnapshot;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The 1-second active summary of the live console (ADR-0011 C-329 (5), 10 §11, 11 §4.4 {@code
 * ActiveTransactionSnapshot.summary_only}, {@code elapsed_ms}): what one summary carries, its cap,
 * and its place in the single-slot {@code active} queue next to the full snapshots.
 */
@Tag("req:C-329")
@Tag("req:F-U04")
class ActiveSummaryTest {
  private static final long MS = 1_000_000L;
  private static final long NOW_MS = 1_765_400_000_000L;

  private final TraceRuntime runtime = runtime();
  private final TracerImpl tracer = runtime.tracerImpl();
  private final ActiveSnapshotter snapshotter = ActiveSnapshotter.create(runtime);
  private final List<TraceContext> open = new ArrayList<TraceContext>();

  private static TraceRuntime runtime() {
    Map<String, String> values = new HashMap<String, String>();
    values.put("app.name", "orders");
    return TraceRuntime.create(AgentConfig.of(values), new AgentCounters());
  }

  @AfterEach
  void endOpen() {
    for (TraceContext ctx : open) {
      if (!ctx.isEnded()) {
        tracer.end(ctx, 200, null, null, null, System.nanoTime());
      }
    }
  }

  /**
   * A transaction started at {@code startNanos}, unbound from this thread so that it keeps running.
   */
  private TraceContext begin(String service, long startNanos) {
    TraceContext ctx = tracer.begin(Kind.HTTP, service, startNanos);
    assertThat(ctx).isNotNull();
    tracer.activate(null);
    open.add(ctx);
    return ctx;
  }

  @Test
  @DisplayName(
      "T-AG-133a a summary: summary_only, no items, total_active counts every running transaction,"
          + " elapsed_ms descending (nanoTime differences); an ended transaction is left out")
  void summaryContent() {
    long now = System.nanoTime();
    begin("young", now - 120 * MS);
    begin("old", now - 9_400 * MS);
    begin("middle", now - 3_050 * MS);
    TraceContext ended = begin("ended", now - 20_000 * MS);
    tracer.end(ended, 200, null, null, null, now);

    ActiveTransactionSnapshot summary = snapshotter.buildSummary(NOW_MS, now);

    assertThat(summary.getSummaryOnly()).isTrue();
    assertThat(summary.getSnapshotTsMs()).isEqualTo(NOW_MS);
    assertThat(summary.getItemsCount()).as("no items, no strings").isZero();
    assertThat(summary.getTotalActive()).isEqualTo(3);
    assertThat(summary.getTruncated()).isFalse();
    assertThat(summary.getElapsedMsList()).containsExactly(9_400, 3_050, 120);

    ActiveTransactionSnapshot none =
        new ActiveSnapshotter(null, runtime.dictionary(), runtime.queues().active())
            .buildSummary(NOW_MS, now);
    assertThat(none.getSummaryOnly()).isTrue();
    assertThat(none.getTotalActive()).isZero();
    assertThat(none.getElapsedMsCount()).isZero();
  }

  @Test
  @DisplayName(
      "T-AG-133b at most 500 elapsed times, the longest running, from the fixed-size heap;"
          + " total_active stays the full count and truncated is set")
  void capAndTruncated() {
    long now = System.nanoTime();
    int total = ActiveSnapshotter.MAX_ITEMS + 137;
    for (int i = 0; i < total; i++) {
      // Shuffled start order: i * 7919 mod total visits every value once (7919 is prime).
      long age = ((long) i * 7919L) % total;
      begin("svc", now - (age + 1) * MS);
    }

    ActiveTransactionSnapshot summary = snapshotter.buildSummary(NOW_MS, now);

    assertThat(summary.getTotalActive()).isEqualTo(total);
    assertThat(summary.getElapsedMsCount()).isEqualTo(ActiveSnapshotter.MAX_ITEMS);
    assertThat(summary.getTruncated()).isTrue();
    assertThat(summary.getItemsCount()).isZero();
    List<Integer> elapsed = summary.getElapsedMsList();
    assertThat(elapsed).isSortedAccordingTo((a, b) -> Integer.compare(b, a));
    assertThat(elapsed.get(0)).isEqualTo(total);
    assertThat(elapsed.get(ActiveSnapshotter.MAX_ITEMS - 1))
        .as("the 500 oldest: ages total .. total-499 ms")
        .isEqualTo(total - ActiveSnapshotter.MAX_ITEMS + 1);

    // The full snapshot of the same registry right after still has its items (shared heap).
    ActiveTransactionSnapshot full = snapshotter.build(NOW_MS, now);
    assertThat(full.getSummaryOnly()).isFalse();
    assertThat(full.getElapsedMsCount()).isZero();
    assertThat(full.getItemsCount()).isEqualTo(ActiveSnapshotter.MAX_ITEMS);
    assertThat(full.getItems(0).getElapsedMs()).isEqualTo(total);
  }

  @Test
  @DisplayName(
      "T-AG-134a a summary never replaces an unsent full snapshot in the single slot; a full"
          + " snapshot replaces an unsent summary; a summary replaces an unsent summary")
  void slotKeepsTheFullSnapshot() {
    long now = System.nanoTime();
    begin("svc", now - 2_000 * MS);
    LatestSlot slot = (LatestSlot) runtime.queues().active();

    snapshotter.snapshot(NOW_MS);
    assertThat(snapshotter.summary(NOW_MS + 1_000)).as("full snapshot not sent yet").isFalse();
    ActiveTransactionSnapshot first = drainOne(slot);
    assertThat(first.getSummaryOnly()).isFalse();
    assertThat(first.getItemsCount()).isOne();

    assertThat(snapshotter.summary(NOW_MS + 2_000)).isTrue();
    assertThat(snapshotter.summary(NOW_MS + 3_000)).as("the newer summary wins").isTrue();
    ActiveTransactionSnapshot summary = drainOne(slot);
    assertThat(summary.getSummaryOnly()).isTrue();
    assertThat(summary.getSnapshotTsMs()).isEqualTo(NOW_MS + 3_000);

    assertThat(snapshotter.summary(NOW_MS + 4_000)).isTrue();
    snapshotter.snapshot(NOW_MS + 5_000);
    ActiveTransactionSnapshot full = drainOne(slot);
    assertThat(full.getSummaryOnly()).isFalse();
    assertThat(full.getSnapshotTsMs()).isEqualTo(NOW_MS + 5_000);

    assertThat(ActiveSnapshotter.isFullSnapshot(PreparedBatch.active(full))).isTrue();
    assertThat(ActiveSnapshotter.isFullSnapshot(PreparedBatch.active(summary))).isFalse();
    assertThat(ActiveSnapshotter.isFullSnapshot(null)).isFalse();
  }

  /**
   * T-AG-139: the cost of one summary tick on {@code argos-metrics} with 500 and 5,000 running
   * transactions (walk, heap, message), a reference value printed as {@code [c329-summary-cost]}.
   * Measured on a shared development machine it is INVALID as a performance figure (18 §7); the
   * bound only catches an order-of-magnitude regression. The real overhead of full normal profiles
   * (C-330) is a bench machine measurement.
   */
  @Test
  @DisplayName(
      "T-AG-139 one summary tick with 500 and 5,000 running transactions: reference cost"
          + " (INVALID on a shared machine)")
  void summaryCost() {
    long now = System.nanoTime();
    for (int i = 0; i < 5_000; i++) {
      begin("svc", now - (i + 1) * MS);
    }
    for (int round = 0; round < 200; round++) {
      snapshotter.buildSummary(NOW_MS, now);
    }
    int rounds = 500;
    long start = System.nanoTime();
    int sink = 0;
    for (int round = 0; round < rounds; round++) {
      sink += snapshotter.buildSummary(NOW_MS, now).getElapsedMsCount();
    }
    double microsAt5000 = (System.nanoTime() - start) / 1_000.0 / rounds;
    int bytes = snapshotter.buildSummary(NOW_MS, now).getSerializedSize();
    assertThat(sink).isEqualTo(rounds * ActiveSnapshotter.MAX_ITEMS);

    for (int i = 500; i < open.size(); i++) {
      tracer.end(open.get(i), 200, null, null, null, now);
    }
    for (int round = 0; round < 200; round++) {
      snapshotter.buildSummary(NOW_MS, now);
    }
    start = System.nanoTime();
    for (int round = 0; round < rounds; round++) {
      sink += snapshotter.buildSummary(NOW_MS, now).getElapsedMsCount();
    }
    double microsAt500 = (System.nanoTime() - start) / 1_000.0 / rounds;
    System.out.printf(
        "[c329-summary-cost] active=500 %.1f us/summary; active=5000 %.1f us/summary,"
            + " %d bytes (INVALID: shared machine, reference only)%n",
        microsAt500, microsAt5000, bytes);
    // 500 uint32 values packed: at most 5 bytes each plus the header fields.
    assertThat(bytes).isLessThan(3_000);
    assertThat(microsAt5000).as("order of magnitude only").isLessThan(50_000.0);
  }

  private static ActiveTransactionSnapshot drainOne(LatestSlot slot) {
    final List<QueueItem> out = new ArrayList<QueueItem>();
    slot.drain(
        Integer.MAX_VALUE,
        new Consumer<QueueItem>() {
          @Override
          public void accept(QueueItem item) {
            out.add(item);
          }
        });
    assertThat(out).hasSize(1);
    return (ActiveTransactionSnapshot) ((PreparedBatch) out.get(0)).body();
  }
}
