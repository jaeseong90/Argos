/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.realtime;

import static io.argos.server.realtime.BusFixture.T0;
import static io.argos.server.realtime.BusFixture.point;
import static io.argos.server.realtime.BusFixture.session;
import static org.assertj.core.api.Assertions.assertThat;

import io.argos.proto.v1.ActiveTransaction;
import io.argos.proto.v1.ActiveTransactionSnapshot;
import io.argos.server.api.query.QueryLimits.TxKind;
import io.argos.server.auth.VisibleApps;
import io.argos.server.ingest.api.XlogPoint;
import io.argos.server.realtime.BusFixture.Collector;
import io.argos.server.realtime.BusFixture.Sources;
import io.argos.server.realtime.BusFixture.TestClock;
import io.argos.server.session.AgentSession;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * The live console's {@code pulse} (ADR-0011 C-329 (4)): 1-second windows from the counters'
 * per-second buckets, closed 1.5 s after their end, late rows excluded, the 5-second windows
 * unchanged; the 600-second ring; the per-instance active values from the newest summary or full
 * snapshot; the push and its caps.
 */
@Tag("req:C-329")
class PulseTest {

  private static final int APP = 3;
  private static final int OTHER = 4;

  private static BusPoint p(long tsMs, int elapsed, boolean error, int instance) {
    return new BusPoint(1, tsMs, elapsed, error, instance, 17, 1);
  }

  @Test
  @DisplayName(
      "T-SV-530 a second closes 1,500 ms after its end with its count, elapsed sum, errors and"
          + " instances; the 5-second window of the same rows is unchanged")
  void secondClosesAfterGrace() {
    // Started at T0 + 1.5 s: the first second that can still close is [T0, T0 + 1 s).
    CounterAggregator c = new CounterAggregator(T0 + 1_500);
    c.add(
        APP,
        List.of(
            p(T0 + 100, 100, false, 12),
            p(T0 + 900, 300, true, 12),
            p(T0 + 950, 50, false, 13),
            p(T0 + 1_200, 70, false, 12)),
        T0 + 1_600);
    assertThat(c.closePulse(T0 + 2_499)).isEmpty();
    List<CounterAggregator.PulseSecond> closed = c.closePulse(T0 + 2_500);
    assertThat(closed).hasSize(1);
    CounterAggregator.PulseSecond s = closed.get(0);
    assertThat(s.endMs()).isEqualTo(T0 + 1_000);
    CounterAggregator.PulseApp app = s.apps().get(APP);
    assertThat(app.count()).isEqualTo(3);
    assertThat(app.sumMs()).isEqualTo(450);
    assertThat(app.errors()).isEqualTo(1);
    assertThat(app.instances())
        .containsExactlyInAnyOrderEntriesOf(
            Map.of(
                12, new CounterAggregator.PulseCount(2, 400, 1),
                13, new CounterAggregator.PulseCount(1, 50, 0)));
    assertThat(c.closePulse(T0 + 2_600)).isEmpty();
    assertThat(c.closePulse(T0 + 3_500))
        .singleElement()
        .satisfies(
            x -> {
              assertThat(x.endMs()).isEqualTo(T0 + 2_000);
              assertThat(x.apps().get(APP).count()).isEqualTo(1);
            });

    // The 5-second window [T0, T0 + 5 s) still holds every row (closed at its end + 2 s).
    assertThat(c.close(T0 + 6_999).endMs()).isEqualTo(T0);
    CounterAggregator.Window w = c.close(T0 + 7_000);
    assertThat(w.endMs()).isEqualTo(T0 + 5_000);
    assertThat(w.stats(APP, TxKind.HTTP).count()).isEqualTo(4);
    assertThat(w.stats(APP, TxKind.HTTP).errorRate()).isEqualTo(0.25);
  }

  @Test
  @Tag("req:D-15")
  @DisplayName(
      "T-SV-531 a row of a second whose pulse closed is left out of the pulse and counted as late,"
          + " while the open 5-second window still counts it")
  void lateRowsExcluded() {
    CounterAggregator c = new CounterAggregator(T0 + 1_500);
    assertThat(c.closePulse(T0 + 2_500)).hasSize(1); // second [T0, T0 + 1 s) closes empty
    c.add(APP, List.of(p(T0 + 800, 40, false, 12), p(T0 + 1_100, 60, false, 12)), T0 + 2_600);
    assertThat(c.pulseLate()).isEqualTo(1);
    List<CounterAggregator.PulseSecond> next = c.closePulse(T0 + 3_500);
    assertThat(next)
        .singleElement()
        .satisfies(
            s -> {
              assertThat(s.endMs()).isEqualTo(T0 + 2_000);
              assertThat(s.apps().get(APP).count()).isEqualTo(1);
              assertThat(s.apps().get(APP).instances().get(12).sumMs()).isEqualTo(60);
            });
    assertThat(c.close(T0 + 7_000).stats(APP, TxKind.HTTP).count()).isEqualTo(2);
  }

  @Test
  @DisplayName(
      "T-SV-532 the ring keeps the newest 600 windows per application, elapsed lists only for the"
          + " newest 10, windows merged by end in request order, since = start of the first")
  void ringBounds() {
    PulseHistory h = new PulseHistory();
    for (int i = 1; i <= 700; i++) {
      long end = T0 + i * 1_000L;
      PulsePayloads.App a = app(APP, i, List.of(instance(12, 5L, List.of(900, 30))));
      PulsePayloads.App b = app(OTHER, i, List.of());
      h.add(end, i % 2 == 0 ? Map.of(APP, a, OTHER, b) : Map.of(APP, a));
    }
    assertThat(h.sinceMs()).isEqualTo(T0);
    assertThat(h.size(APP)).isEqualTo(PulseHistory.SECONDS);
    assertThat(h.size(OTHER)).isEqualTo(350);
    h.add(T0 + 700_000, Map.of(APP, app(APP, 999, List.of()))); // not newer: ignored
    assertThat(h.size(APP)).isEqualTo(PulseHistory.SECONDS);

    // OTHER still holds its windows of 2..100 s, which APP dropped: 650 windows in all.
    assertThat(h.windows(List.of(OTHER, APP), Long.MIN_VALUE)).hasSize(650);
    List<PulsePayloads.Pulse> all = h.windows(List.of(OTHER, APP), T0 + 100_000);
    assertThat(all).hasSize(600);
    assertThat(all.get(0).windowEnd()).isEqualTo(ServerFrames.time(T0 + 101_000));
    assertThat(all.get(599).windowEnd()).isEqualTo(ServerFrames.time(T0 + 700_000));
    PulsePayloads.Pulse newest = all.get(599);
    assertThat(newest.apps()).extracting(PulsePayloads.App::appId).containsExactly(OTHER, APP);
    for (int i = 0; i < 600; i++) {
      PulsePayloads.Instance in =
          all.get(i).apps().get(all.get(i).apps().size() - 1).instances().get(0);
      if (i >= 590) {
        assertThat(in.activeElapsedMs()).as("window %d", i).containsExactly(900, 30);
        assertThat(in.activeTruncated()).isFalse();
      } else {
        assertThat(in.activeElapsedMs()).as("window %d", i).isEmpty();
        assertThat(in.activeTruncated()).isTrue();
        assertThat(in.active()).isEqualTo(5L);
      }
    }
    assertThat(h.windows(List.of(APP), T0 + 690_000)).hasSize(10);
    h.retain(List.of(APP));
    assertThat(h.appCount()).isEqualTo(1);
    assertThat(h.windows(List.of(OTHER), Long.MIN_VALUE)).isEmpty();
  }

  @Test
  @DisplayName(
      "T-SV-533 a pulse push every closed second, applications in subscription order, instances"
          + " with their active values from the newest summary or snapshot, elapsed descending and"
          + " capped at 200, nothing for an application the session no longer sees")
  void pushPerSecond() {
    TestClock clock = new TestClock(T0 + 1_500);
    Sources sources = new Sources().app(APP, "prod", 1_000).app(OTHER, "prod", 1_000);
    RealtimeBus bus = BusFixture.bus(sources, clock, new SimpleMeterRegistry());
    AgentSession a = BusFixture.agentSession(APP, "prod", 12, clock.millis());
    AgentSession b = BusFixture.agentSession(APP, "prod", 13, clock.millis());
    sources.sessions.put(APP, List.of(b, a));
    sources.states.put(13, "WARN");
    Collector out = new Collector();
    AtomicReference<VisibleApps> visible = new AtomicReference<>(VisibleApps.ALL);
    bus.subscribe("p1", new TopicRequest.Pulse(List.of(OTHER, APP)), out.outbox, visible::get);

    // Instance 12: an old full snapshot, then a newer summary of 300 elapsed values (ascending
    // on purpose). Instance 13: a full snapshot only, newer than nothing else.
    BusFixture.snapshot(a, T0 + 100, 9);
    List<Integer> elapsed = new ArrayList<>();
    for (int i = 0; i < 300; i++) {
      elapsed.add(i * 10);
    }
    a.replaceSummary(
        new AgentSession.ActiveSnapshot(
            T0 + 800,
            ActiveTransactionSnapshot.newBuilder()
                .setSummaryOnly(true)
                .setTotalActive(320)
                .addAllElapsedMs(elapsed)
                .build()));
    b.replaceSnapshot(
        new AgentSession.ActiveSnapshot(
            T0 + 700,
            ActiveTransactionSnapshot.newBuilder()
                .setTotalActive(2)
                .addItems(ActiveTransaction.newBuilder().setElapsedMs(40))
                .addItems(ActiveTransaction.newBuilder().setElapsedMs(1_500))
                .build()));
    List<XlogPoint> points =
        List.of(point(1, T0 + 600, 100, false, 17), point(2, T0 + 700, 300, true, 17));
    bus.publishXlog(session(APP, "prod", 12, clock.millis()), points);
    bus.publishXlog(
        session(APP, "prod", 13, clock.millis()), List.of(point(3, T0 + 650, 20, false, 17)));
    bus.bundleTick(clock.millis());
    clock.advance(1_000); // T0 + 2.5 s: the second [T0, T0 + 1 s) closes
    bus.periodicTick(clock.millis());

    List<JsonNode> frames = out.drain();
    assertThat(frames).hasSize(1);
    JsonNode f = frames.get(0);
    assertThat(f.get("topic").asString()).isEqualTo("pulse");
    JsonNode data = f.get("data");
    assertThat(data.get("window_end").asString()).isEqualTo(ServerFrames.time(T0 + 1_000));
    JsonNode apps = data.get("apps");
    assertThat(apps).hasSize(2);
    assertThat(apps.get(0).get("app_id").asInt()).isEqualTo(OTHER);
    assertThat(apps.get(0).get("count").asLong()).isZero();
    assertThat(apps.get(0).get("avg_ms").isNull()).isTrue();
    JsonNode app = apps.get(1);
    assertThat(app.get("app_id").asInt()).isEqualTo(APP);
    assertThat(app.get("count").asLong()).isEqualTo(3);
    assertThat(app.get("tps").asDouble()).isEqualTo(3.0);
    assertThat(app.get("avg_ms").asDouble()).isEqualTo(140.0);
    assertThat(app.get("error_count").asLong()).isEqualTo(1);
    assertThat(app.get("active").asLong()).isEqualTo(322);
    JsonNode i12 = app.get("instances").get(0);
    JsonNode i13 = app.get("instances").get(1);
    assertThat(i12.get("instance_id").asInt()).isEqualTo(12);
    assertThat(i12.get("count").asLong()).isEqualTo(2);
    assertThat(i12.get("avg_ms").asDouble()).isEqualTo(200.0);
    assertThat(i12.get("error_count").asLong()).isEqualTo(1);
    assertThat(i12.get("active").asLong()).isEqualTo(320);
    assertThat(i12.get("active_elapsed_ms")).hasSize(RealtimeBus.PULSE_MAX_ELAPSED);
    assertThat(i12.get("active_elapsed_ms").get(0).asInt()).isEqualTo(2_990);
    assertThat(i12.get("active_elapsed_ms").get(199).asInt()).isEqualTo(1_000);
    assertThat(i12.get("active_truncated").asBoolean()).isTrue();
    assertThat(i12.get("active_at").asString()).isEqualTo(ServerFrames.time(T0 + 800));
    assertThat(i12.get("state").asString()).isEqualTo("UP");
    assertThat(i13.get("instance_id").asInt()).isEqualTo(13);
    assertThat(i13.get("active").asLong()).isEqualTo(2);
    assertThat(i13.get("active_elapsed_ms").get(0).asInt()).isEqualTo(1_500);
    assertThat(i13.get("active_elapsed_ms").get(1).asInt()).isEqualTo(40);
    assertThat(i13.get("active_truncated").asBoolean()).isFalse();
    assertThat(i13.get("state").asString()).isEqualTo("WARN");

    // The ring holds the window for the REST history.
    assertThat(bus.pulseWindows(List.of(APP), Long.MIN_VALUE)).hasSize(1);
    assertThat(bus.pulseSinceMs()).isEqualTo(T0);

    // A summary or snapshot older than 15 s gives no active value (10 seconds close at most per
    // round after a stall).
    clock.advance(16_000);
    bus.periodicTick(clock.millis());
    List<JsonNode> later = out.drain();
    assertThat(later).isNotEmpty();
    JsonNode last = later.get(later.size() - 1).get("data").get("apps").get(1);
    assertThat(last.get("active").isNull()).isTrue();
    assertThat(last.get("instances").get(0).get("active").isNull()).isTrue();
    assertThat(last.get("instances").get(0).get("active_elapsed_ms")).isEmpty();

    // An application the session no longer sees is left out of the next pushes.
    visible.set(new VisibleApps(false, java.util.Set.of(APP)));
    clock.advance(1_000);
    bus.periodicTick(clock.millis());
    JsonNode only = out.drain().get(0).get("data").get("apps");
    assertThat(only).hasSize(1);
    assertThat(only.get(0).get("app_id").asInt()).isEqualTo(APP);
  }

  @Test
  @DisplayName(
      "T-SV-534 a 1-second summary never replaces the full snapshot of the active screen and its"
          + " WebSocket topic")
  void summaryKeepsFullSnapshot() {
    AgentSession s = BusFixture.agentSession(APP, "prod", 12, T0);
    BusFixture.snapshot(s, T0, 4);
    AgentSession.ActiveSnapshot full = s.latestSnapshot();
    s.replaceSummary(
        new AgentSession.ActiveSnapshot(
            T0 + 1_000,
            ActiveTransactionSnapshot.newBuilder()
                .setSummaryOnly(true)
                .setTotalActive(7)
                .addElapsedMs(10)
                .build()));
    assertThat(s.latestSnapshot()).isSameAs(full);
    assertThat(s.latestSummary().snapshot().getTotalActive()).isEqualTo(7);
  }

  @Test
  @DisplayName(
      "T-SV-535 waiting pulse pushes are bounded per subscription (oldest dropped) and dropped"
          + " after the xlog pushes over budget; control frames are kept")
  void outboxBounds() {
    SubscriberOutbox o = new SubscriberOutbox(SubscriberOutbox.BUDGET_BYTES, () -> {}, n -> {});
    for (int i = 0; i < SubscriberOutbox.MAX_PENDING_PULSES + 5; i++) {
      o.offerPulse("p1", "{\"n\":" + i + "}");
    }
    o.offerPulse("p2", "{\"other\":1}");
    assertThat(o.droppedPulses()).isEqualTo(5);
    List<String> sent = new ArrayList<>();
    String f;
    while ((f = o.poll()) != null) {
      sent.add(f);
    }
    assertThat(sent).hasSize(SubscriberOutbox.MAX_PENDING_PULSES + 1);
    assertThat(sent.get(0)).isEqualTo("{\"n\":5}");
    assertThat(sent.get(sent.size() - 1)).isEqualTo("{\"other\":1}");

    SubscriberOutbox small = new SubscriberOutbox(64, () -> {}, n -> {});
    small.offerControl("{\"op\":\"ack\",\"id\":\"p1\"}");
    small.offerPulse("p1", "x".repeat(40));
    small.offerPulse("p1", "y".repeat(40));
    assertThat(small.droppedPulses()).isGreaterThanOrEqualTo(1);
    assertThat(small.poll()).isEqualTo("{\"op\":\"ack\",\"id\":\"p1\"}");
    small.forget("p1");
    assertThat(small.poll()).isNull();
  }

  private static PulsePayloads.App app(int appId, long count, List<PulsePayloads.Instance> rows) {
    return new PulsePayloads.App(appId, count, count, 10.0, 0, null, rows);
  }

  private static PulsePayloads.Instance instance(int id, Long active, List<Integer> elapsed) {
    return new PulsePayloads.Instance(
        id, 1, 10.0, 0, active, elapsed, false, ServerFrames.time(T0), "UP");
  }
}
