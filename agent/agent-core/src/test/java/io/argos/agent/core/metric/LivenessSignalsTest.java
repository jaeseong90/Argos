/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.metric;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.proto.v1.Heartbeat;
import java.lang.management.MemoryUsage;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The heartbeat's liveness signals (10 §20.3, 11 §4.2 Heartbeat 10 to 14, ADR-0011 C-320). */
@Tag("req:F-S28")
@Tag("req:C-320")
class LivenessSignalsTest {

  private final AtomicLong now = new AtomicLong(1_000_000L);
  private final LivenessSignals signals =
      new LivenessSignals(
          new LivenessSignals.Clock() {
            @Override
            public long millis() {
              return now.get();
            }
          });

  private Heartbeat take(boolean early) {
    return signals.fill(Heartbeat.newBuilder(), early).build();
  }

  private static Map<String, MemoryUsage> heapAfter(long used) {
    Map<String, MemoryUsage> after = new HashMap<String, MemoryUsage>();
    after.put("G1 Old Gen", new MemoryUsage(0, used, used, -1));
    after.put("Metaspace", new MemoryUsage(0, 999_999, 999_999, -1));
    return after;
  }

  @Test
  @DisplayName(
      "T-AG-122a gc_pause_max_ms and gc_pause_total_ms count the D-25 pause collectors only;"
          + " T-AG-123b every heartbeat starts over")
  void pausesOnly() {
    GcEvents events = new GcEvents(new GcNameMapper(), signals);
    events.heapPools(Collections.<String>emptySet());
    events.liveness("G1 Young Generation", 120, null);
    events.liveness("G1 Old Generation", 900, null);
    events.liveness("G1 Concurrent GC", 5_000, null);
    events.liveness("ZGC Cycles", 7_000, null);
    events.liveness("ZGC Pauses", 3, null);
    Heartbeat hb = take(false);
    assertThat(hb.getGcPauseMaxMs()).isEqualTo(900);
    assertThat(hb.getGcPauseTotalMs()).isEqualTo(1_023);
    assertThat(hb.getEarly()).isFalse();
    Heartbeat next = take(false);
    assertThat(next.getGcPauseMaxMs()).isZero();
    assertThat(next.getGcPauseTotalMs()).isZero();
  }

  @Test
  @DisplayName(
      "T-AG-122b heap_after_gc_permille = heap pools used after the GC over the maximum heap; it"
          + " stays until the next GC; T-AG-122d no maximum (or no heap pools) leaves 0")
  void heapAfterGc() {
    GcEvents events = new GcEvents(new GcNameMapper(), signals);
    events.heapPools(new HashSet<String>(Collections.singletonList("G1 Old Gen")));
    events.maxHeapBytes(1_000_000);
    events.liveness("G1 Young Generation", 10, heapAfter(905_000));
    assertThat(take(false).getHeapAfterGcPermille()).isEqualTo(905);
    assertThat(take(false).getHeapAfterGcPermille()).as("kept until the next GC").isEqualTo(905);
    events.liveness("G1 Young Generation", 10, heapAfter(1));
    assertThat(take(false).getHeapAfterGcPermille()).as("at least 1 when known").isEqualTo(1);

    LivenessSignals fresh = new LivenessSignals(null);
    GcEvents unknown = new GcEvents(new GcNameMapper(), fresh);
    unknown.heapPools(new HashSet<String>(Collections.singletonList("G1 Old Gen")));
    unknown.maxHeapBytes(Long.MAX_VALUE);
    unknown.liveness("G1 Young Generation", 10, heapAfter(905_000));
    assertThat(fresh.fill(Heartbeat.newBuilder(), false).getHeapAfterGcPermille()).isZero();
  }

  @Test
  @DisplayName(
      "T-AG-123a stall_max_ms is the largest tick delay since the previous heartbeat; T-AG-123b"
          + " then 0")
  void stall() {
    signals.tickDelay(15);
    signals.tickDelay(1_700);
    signals.tickDelay(40);
    signals.tickDelay(-5);
    assertThat(take(false).getStallMaxMs()).isEqualTo(1_700);
    assertThat(take(false).getStallMaxMs()).isZero();
  }

  @Test
  @DisplayName(
      "T-AG-124a,b a GC pause >= 1,000 ms or a tick delay >= 2,000 ms runs the early trigger, at"
          + " most once a second; shorter ones do not")
  void earlyTrigger() {
    final AtomicInteger runs = new AtomicInteger();
    signals.earlyTrigger(
        new Runnable() {
          @Override
          public void run() {
            runs.incrementAndGet();
          }
        });
    signals.gcPause(999);
    signals.tickDelay(1_999);
    assertThat(runs.get()).isZero();
    signals.gcPause(1_000);
    assertThat(runs.get()).isEqualTo(1);
    now.addAndGet(999);
    signals.tickDelay(2_000);
    assertThat(runs.get()).as("within the second").isEqualTo(1);
    now.addAndGet(1);
    signals.tickDelay(2_500);
    assertThat(runs.get()).isEqualTo(2);
    signals.earlyTrigger(null);
    now.addAndGet(5_000);
    signals.gcPause(4_000);
    assertThat(runs.get()).as("no trigger without a transport").isEqualTo(2);
  }

  @Test
  @DisplayName(
      "T-AG-124c the trigger only queues: a failing or slow transport is never waited for by the"
          + " GC notification thread (a throwing trigger is swallowed)")
  void triggerNeverThrows() {
    signals.earlyTrigger(
        new Runnable() {
          @Override
          public void run() {
            throw new IllegalStateException("loop closed");
          }
        });
    signals.gcPause(2_000);
    assertThat(take(true).getEarly()).isTrue();
  }

  @Test
  @DisplayName("C-320 values over 32 bits saturate at the uint32 maximum")
  void saturates() {
    signals.tickDelay(Long.MAX_VALUE / 4);
    assertThat(Integer.toUnsignedLong(take(false).getStallMaxMs())).isEqualTo(0xFFFF_FFFFL);
  }
}
