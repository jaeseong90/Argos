/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.metric;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.agent.core.config.AgentConfig;
import io.argos.agent.core.guard.AgentCounters;
import io.argos.agent.core.trace.TraceRuntime;
import io.argos.proto.v1.GcEvent;
import io.argos.proto.v1.MetricBatch;
import io.argos.proto.v1.MetricSample;
import io.argos.proto.v1.MetricSeries;
import java.lang.management.MemoryUsage;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** GC events (ADR-0010 C-282 (1)): notification mapping, queue bound, minute cap, collector. */
@Tag("req:F-A38")
@Tag("req:D-25")
class GcEventsTest {

  private static GcEvent event(long startMs, int durationMs, boolean major, boolean pause) {
    return GcEvent.newBuilder()
        .setStartMs(startMs)
        .setDurationMs(durationMs)
        .setCollector(major ? "G1 Old Generation" : "G1 Young Generation")
        .setGc("g1")
        .setGcType(major ? "old" : "young")
        .setPause(pause)
        .setMajor(major)
        .setGcId(startMs)
        .build();
  }

  @Test
  @DisplayName(
      "T-AG-085a a System.gc() on the running JDK becomes one GC event: JMX notification, D-25"
          + " labels, cause, heap before and after, at most 4 heap pools")
  void systemGcOnTheRunningJdk() throws Exception {
    GcEvents events = new GcEvents(new GcNameMapper());
    assertThat(events.install()).as("this JDK sends GC notifications").isTrue();
    long before = System.currentTimeMillis();
    try {
      List<GcEvent> found = new ArrayList<GcEvent>();
      for (int attempt = 0; attempt < 3 && found.isEmpty(); attempt++) {
        System.gc();
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline && found.isEmpty()) {
          Thread.sleep(50);
          for (GcEvent e : events.drain(System.currentTimeMillis(), 5_000)) {
            if (e.getCause().equals("System.gc()")) {
              found.add(e);
            }
          }
        }
      }
      assertThat(found).as("the System.gc() collection").isNotEmpty();
      GcEvent e = found.get(0);
      GcNameMapper.Mapping m = GcNameMapper.lookup(e.getCollector());
      assertThat(e.getGc()).isEqualTo(m.gc());
      assertThat(e.getGcType()).isEqualTo(m.gcType());
      assertThat(e.getPause()).isEqualTo(m.pause());
      assertThat(e.getAction()).isNotEmpty();
      assertThat(e.getStartMs()).isBetween(before - 60_000, System.currentTimeMillis() + 1_000);
      assertThat(e.getDurationMs()).isNotNegative();
      assertThat(e.getPoolsCount()).isBetween(1, 4);
      assertThat(e.getHeapBeforeBytes()).isPositive();
      long poolsBefore = 0;
      for (int i = 0; i < e.getPoolsCount(); i++) {
        poolsBefore += e.getPools(i).getBeforeBytes();
        if (i > 0) {
          assertThat(e.getPools(i).getBeforeBytes())
              .isLessThanOrEqualTo(e.getPools(i - 1).getBeforeBytes());
        }
      }
      assertThat(poolsBefore).isLessThanOrEqualTo(e.getHeapBeforeBytes());
      assertThat(events.mapFailures()).isZero();
    } finally {
      events.uninstall();
    }
  }

  @Test
  @DisplayName(
      "T-AG-085b event mapping: heap totals over heap pools only, the 4 fullest pools, major from"
          + " the action or gc_type old, D-25 pause flag")
  void mapping() {
    GcEvents events = new GcEvents(new GcNameMapper());
    events.heapPools(
        new HashSet<String>(Arrays.asList("Eden", "Survivor", "Old", "Humongous", "X")));
    Map<String, MemoryUsage> before = new LinkedHashMap<String, MemoryUsage>();
    Map<String, MemoryUsage> after = new LinkedHashMap<String, MemoryUsage>();
    long[][] values = {{100, 0}, {20, 30}, {500, 480}, {50, 50}, {10, 0}};
    String[] names = {"Eden", "Survivor", "Old", "Humongous", "X"};
    for (int i = 0; i < names.length; i++) {
      before.put(names[i], new MemoryUsage(0, values[i][0], 1_000, 1_000));
      after.put(names[i], new MemoryUsage(0, values[i][1], 1_000, 1_000));
    }
    before.put("Metaspace", new MemoryUsage(0, 9_999, 10_000, -1));
    after.put("Metaspace", new MemoryUsage(0, 9_999, 10_000, -1));
    GcEvent e =
        events.event(
            "G1 Young Generation",
            "end of minor GC",
            "G1 Evacuation Pause",
            1_000L,
            12,
            7,
            before,
            after);
    assertThat(e.getHeapBeforeBytes()).isEqualTo(680);
    assertThat(e.getHeapAfterBytes()).isEqualTo(560);
    assertThat(e.getPoolsList())
        .extracting(p -> p.getName())
        .containsExactly("Old", "Eden", "Humongous", "Survivor");
    assertThat(e.getMajor()).isFalse();
    assertThat(e.getPause()).isTrue();
    assertThat(e.getGc()).isEqualTo("g1");
    assertThat(e.getGcType()).isEqualTo("young");
    assertThat(e.getGcId()).isEqualTo(7);
    GcEvent old =
        events.event("G1 Old Generation", "end of GC", "Allocation Failure", 0, 1, 1, null, null);
    assertThat(old.getMajor()).as("gc_type old").isTrue();
    GcEvent cycle = events.event("ZGC Cycles", "end of major GC", "Proactive", 0, 1, 1, null, null);
    assertThat(cycle.getMajor()).as("action major").isTrue();
    assertThat(cycle.getPause()).as("a cycle bean is not pause time (D-25)").isFalse();
  }

  @Test
  @Tag("req:D-13")
  @DisplayName(
      "T-AG-085c the notification queue is bounded at 512: further events are dropped and counted,"
          + " never blocking; off empties the queue and sends nothing")
  void queueBound() {
    GcEvents events = new GcEvents(new GcNameMapper());
    for (int i = 0; i < GcEvents.QUEUE_CAPACITY + 88; i++) {
      events.offer(event(i, 1, false, true));
    }
    assertThat(events.dropped()).isEqualTo(88);
    events.enabled(false);
    assertThat(events.drain(0, 5_000)).isEmpty();
    events.enabled(true);
    assertThat(events.drain(60_000, 5_000)).as("emptied while off").isEmpty();
    events.enabled(false);
    events.handleNotification(null, null);
    assertThat(events.drain(120_000, 5_000)).isEmpty();
  }

  @Test
  @Tag("req:D-13")
  @DisplayName(
      "T-AG-085d at most 120 events a minute: major collections and pauses of 1 s or more first,"
          + " then the longest; a burst early in a minute leaves room for later major ones; the"
          + " rest is counted")
  void minuteCap() {
    GcEventSelector selector = new GcEventSelector();
    // 00:00 grid point, 5 s interval: 12 collections in the minute.
    List<GcEvent> burst = new ArrayList<GcEvent>();
    for (int i = 0; i < 300; i++) {
      burst.add(event(i, i % 50, false, true));
    }
    burst.add(event(400, 2_000, false, true)); // a long pause
    burst.add(event(500, 30, true, true)); // a major collection
    List<GcEvent> first = selector.select(burst, 0, 5_000);
    // share = ceil(120 / 12) = 10: the two important ones and 8 of the longest others.
    assertThat(first).hasSize(10);
    assertThat(first).extracting(GcEvent::getStartMs).contains(400L, 500L);
    assertThat(first).extracting(GcEvent::getStartMs).as("sent in start order").isSorted();
    for (GcEvent e : first) {
      if (!GcEventSelector.important(e)) {
        assertThat(e.getDurationMs()).as("the longest others").isGreaterThanOrEqualTo(48);
      }
    }
    // 00:30 grid point: a major collection still gets through.
    List<GcEvent> later =
        selector.select(Collections.singletonList(event(30_000, 80, true, true)), 30_000, 5_000);
    assertThat(later).hasSize(1);
    // The minute's total never passes 120 however many arrive.
    int total = first.size() + later.size();
    for (long t = 35_000; t < 60_000; t += 5_000) {
      List<GcEvent> many = new ArrayList<GcEvent>();
      for (int i = 0; i < 200; i++) {
        many.add(event(t + i, 5, i == 0, true));
      }
      total += selector.select(many, t, 5_000).size();
    }
    assertThat(total).isLessThanOrEqualTo(GcEventSelector.MAX_PER_MINUTE);
    // A new minute starts over.
    assertThat(
            selector.select(
                Collections.singletonList(event(60_000, 1, false, true)), 60_000, 5_000))
        .hasSize(1);
    assertThat(GcEventSelector.share(120, 55_000, 5_000)).isEqualTo(120);
    assertThat(GcEventSelector.share(120, 0, 120_000)).isEqualTo(120);
  }

  @Test
  @DisplayName(
      "T-AG-085e the drop counter of GcEvents counts what the minute cap left out of the batch")
  void drainCountsCapDrops() {
    GcEvents events = new GcEvents(new GcNameMapper());
    for (int i = 0; i < 200; i++) {
      events.offer(event(i, 1, false, true));
    }
    List<GcEvent> sent = events.drain(0, 60_000);
    assertThat(sent).hasSize(GcEventSelector.MAX_PER_MINUTE);
    assertThat(events.dropped()).isEqualTo(80);
  }

  @Test
  @DisplayName(
      "T-AG-085f, T-AG-122c the metric batch carries the GC events of its interval and the counter"
          + " argos_agent_gc_events_dropped_total; metrics.gc-events.enabled=false sends none but"
          + " keeps the listener for the liveness signals")
  void metricBatchCarriesEvents() throws Exception {
    Map<String, String> on = new HashMap<String, String>();
    TraceRuntime runtime = TraceRuntime.create(AgentConfig.of(on), new AgentCounters());
    MetricCollector collector = MetricCollector.create(AgentConfig.of(on), runtime, null);
    collector.collect(5_000L);
    GcEvents recorder = collector.gcEventRecorder();
    assertThat(recorder).isNotNull();
    try {
      assertThat(recorder.installed()).isTrue();
      recorder.offer(event(5_500, 3, false, true));
      MetricBatch batch = collector.collect(10_000L);
      assertThat(batch.getGcEventsList()).extracting(GcEvent::getStartMs).contains(5_500L);
      boolean counter = false;
      for (MetricSeries s : batch.getSeriesList()) {
        if (s.getName().equals(GcEvents.DROPPED)) {
          counter = true;
          for (MetricSample sample : batch.getSamplesList()) {
            if (sample.getSeriesIndex() == s.getIndex()) {
              assertThat(sample.getValue()).isNotNegative();
            }
          }
        }
      }
      assertThat(counter).isTrue();
    } finally {
      recorder.uninstall();
    }
    Map<String, String> off = new HashMap<String, String>();
    off.put("metrics.gc-events.enabled", "false");
    MetricCollector disabled = MetricCollector.create(AgentConfig.of(off), runtime, null);
    assertThat(disabled.collect(5_000L).getGcEventsCount()).isZero();
    // ADR-0011 C-320, T-AG-122c: the listener is installed for the heartbeat's liveness signals
    // whatever the setting says; no event is sent while it is off.
    GcEvents offRecorder = disabled.gcEventRecorder();
    assertThat(offRecorder).as("installed for the liveness signals while off").isNotNull();
    try {
      assertThat(offRecorder.installed()).isTrue();
      offRecorder.offer(event(10_500, 3, false, true));
      assertThat(disabled.collect(10_000L).getGcEventsCount()).as("no event while off").isZero();
    } finally {
      offRecorder.uninstall();
    }
  }
}
