/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.metric;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.argos.agent.bootstrap.Kind;
import io.argos.agent.bootstrap.PoolKind;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.core.config.AgentConfig;
import io.argos.agent.core.guard.AgentCounters;
import io.argos.agent.core.trace.TraceRuntime;
import io.argos.agent.core.trace.TracerImpl;
import io.argos.proto.v1.MetricBatch;
import io.argos.proto.v1.MetricSample;
import io.argos.proto.v1.MetricSeries;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The interval maxima of ADR-0010 C-277 (5), C-279 (7): {@code argos_http_inflight_max} (HTTP
 * transactions between begin and end) and {@code jdbc_pool_active_max{pool}} (the pool's active
 * count read at each DBC acquisition and at the collector's sample), counted by the agent itself
 * within each 5-second metrics cycle.
 */
@Tag("req:F-A10")
class IntervalPeaksTest {

  @Test
  @DisplayName(
      "T-AG-082k PeakGauge keeps the largest count of the interval, starts the next interval at the"
          + " count in progress and never goes below zero")
  void peakGauge() {
    PeakGauge gauge = new PeakGauge();
    assertThat(gauge.seen()).isFalse();
    gauge.increment();
    gauge.increment();
    gauge.increment();
    gauge.decrement();
    gauge.decrement();
    assertThat(gauge.seen()).isTrue();
    assertThat(gauge.current()).isEqualTo(1);
    assertThat(gauge.drain()).as("interval 1: three at once").isEqualTo(3);
    assertThat(gauge.drain()).as("interval 2: one still in progress").isEqualTo(1);
    gauge.decrement();
    gauge.decrement();
    assertThat(gauge.current()).as("clamped").isZero();
    assertThat(gauge.drain()).isEqualTo(1);
    assertThat(gauge.drain()).isZero();
  }

  @Test
  @DisplayName(
      "T-AG-082l the tracer counts HTTP transactions in progress from begin to their single end"
          + " (other kinds are not counted); 8 concurrent requests give a peak of 8")
  void httpInflight() throws Exception {
    TraceRuntime runtime =
        TraceRuntime.create(
            AgentConfig.of(Collections.<String, String>emptyMap()), new AgentCounters());
    final TracerImpl tracer = runtime.tracerImpl();
    TraceContext batch = tracer.begin(Kind.BATCH, "job", System.nanoTime());
    tracer.end(batch, 0, null, null, null, System.nanoTime());
    assertThat(tracer.httpInflight().seen()).isFalse();

    final int threads = 8;
    final CountDownLatch started = new CountDownLatch(threads);
    final CountDownLatch release = new CountDownLatch(1);
    List<Thread> workers = new ArrayList<Thread>();
    for (int i = 0; i < threads; i++) {
      Thread t =
          new Thread(
              new Runnable() {
                @Override
                public void run() {
                  TraceContext ctx = tracer.begin(Kind.HTTP, "/orders", System.nanoTime());
                  started.countDown();
                  try {
                    release.await(10, TimeUnit.SECONDS);
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                  }
                  tracer.end(ctx, 200, null, null, null, System.nanoTime());
                  // A second end of the same transaction is not counted again.
                  tracer.end(ctx, 200, null, null, null, System.nanoTime());
                }
              });
      workers.add(t);
      t.start();
    }
    assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
    assertThat(tracer.httpInflight().current()).isEqualTo(threads);
    release.countDown();
    for (Thread t : workers) {
      t.join(10_000);
    }
    assertThat(tracer.httpInflight().current()).isZero();
    assertThat(tracer.httpInflight().drain()).isEqualTo(threads);
    assertThat(tracer.httpInflight().drain()).isZero();
  }

  @Test
  @DisplayName(
      "T-AG-082m jdbc_pool_active_max: the active count read at each acquisition of a registered"
          + " pool (through its data source) is the interval maximum even when the connections"
          + " were returned before the sample; other data sources are ignored")
  void poolActiveMax() throws Exception {
    HikariConfig config = new HikariConfig();
    config.setJdbcUrl("jdbc:h2:mem:c279-peaks;DB_CLOSE_DELAY=-1");
    config.setUsername("sa");
    config.setPassword("");
    config.setPoolName("peak-pool");
    config.setMaximumPoolSize(5);
    config.setMinimumIdle(1);
    config.setRegisterMbeans(false);
    try (HikariDataSource ds = new HikariDataSource(config)) {
      TraceRuntime runtime =
          TraceRuntime.create(
              AgentConfig.of(Collections.<String, String>emptyMap()), new AgentCounters());
      TracerImpl tracer = runtime.tracerImpl();
      tracer.registerPool(ds.getHikariPoolMXBean(), PoolKind.HIKARI);

      List<Connection> held = new ArrayList<Connection>();
      for (int i = 0; i < 3; i++) {
        held.add(ds.getConnection());
        tracer.poolAcquired(ds);
      }
      tracer.poolAcquired(new Object());
      for (Connection c : held) {
        c.close();
      }
      Map<String, Long> peaks = tracer.pools().drainActivePeaks();
      assertThat(peaks).containsOnlyKeys("peak-pool");
      assertThat(peaks.get("peak-pool")).isEqualTo(3L);
      assertThat(tracer.pools().drainActivePeaks()).as("started over").isEmpty();

      // Through the collector: the sample alone would say 0 active, the maximum says 2.
      Connection a = ds.getConnection();
      tracer.poolAcquired(ds);
      Connection b = ds.getConnection();
      tracer.poolAcquired(ds);
      b.close();
      a.close();
      MetricCollector collector = MetricCollector.create(null, runtime, null);
      MetricBatch batch = collector.collect(5_000L);
      Map<String, Double> values = values(batch);
      assertThat(values).containsEntry("jdbc_pool_active{pool=\"peak-pool\"}", 0.0);
      assertThat(values).containsEntry("jdbc_pool_active_max{pool=\"peak-pool\"}", 2.0);
      assertThat(values).doesNotContainKey("argos_http_inflight_max");

      tracer.end(
          tracer.begin(Kind.HTTP, "/x", System.nanoTime()),
          200,
          null,
          null,
          null,
          System.nanoTime());
      Map<String, Double> next = values(collector.collect(10_000L));
      assertThat(next).containsEntry("jdbc_pool_active_max{pool=\"peak-pool\"}", 0.0);
      assertThat(next).containsEntry("argos_http_inflight_max", 1.0);
    }
  }

  private static Map<String, Double> values(MetricBatch batch) {
    Map<Integer, String> names = new HashMap<Integer, String>();
    for (MetricSeries s : batch.getSeriesList()) {
      names.put(s.getIndex(), s.getName());
    }
    Map<String, Double> out = new HashMap<String, Double>();
    for (MetricSample sample : batch.getSamplesList()) {
      out.put(names.get(sample.getSeriesIndex()), sample.getValue());
    }
    return out;
  }
}
