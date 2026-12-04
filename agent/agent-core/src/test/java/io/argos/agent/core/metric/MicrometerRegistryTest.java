/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.metric;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.agent.core.config.AgentConfig;
import io.argos.agent.core.guard.AgentCounters;
import io.argos.agent.core.trace.TraceRuntime;
import io.argos.proto.v1.MetricBatch;
import io.argos.proto.v1.MetricKind;
import io.argos.proto.v1.MetricSample;
import io.argos.proto.v1.MetricSeries;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.LongTaskTimer;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.TimeGauge;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-AG-081h (ADR-0010 C-279 A (4)): the Micrometer reader with real registries and meters of
 * Micrometer 1.9.17 (the Boot 2.7 line): series names and kinds, tags as labels, the denied tag
 * keys, the skipped families, the 64-character tag values, the series cap, composite registries,
 * and the collector's {@code metrics.micrometer.*} settings.
 */
@Tag("req:F-A16")
class MicrometerRegistryTest {

  /** {@code name -> sample} of one collection of {@code meters} into a fresh metric registry. */
  static Map<String, MetricSample> collect(MicrometerRegistry meters, int max) {
    MetricRegistry out = new MetricRegistry(500);
    meters.collect(out, max);
    return app(byName(out.drain(5_000L)));
  }

  static Map<String, MetricSample> byName(MetricBatch batch) {
    Map<Integer, String> names = new HashMap<Integer, String>();
    for (MetricSeries s : batch.getSeriesList()) {
      names.put(s.getIndex(), s.getName());
    }
    Map<String, MetricSample> out = new LinkedHashMap<String, MetricSample>();
    for (MetricSample sample : batch.getSamplesList()) {
      out.put(names.get(sample.getSeriesIndex()), sample);
    }
    return out;
  }

  /** The app_ series of {@code samples} (a drained registry also carries its own counter). */
  static Map<String, MetricSample> app(Map<String, MetricSample> samples) {
    Map<String, MetricSample> out = new LinkedHashMap<String, MetricSample>();
    for (Map.Entry<String, MetricSample> e : samples.entrySet()) {
      if (e.getKey().startsWith(MicrometerRegistry.PREFIX)) {
        out.put(e.getKey(), e.getValue());
      }
    }
    return out;
  }

  static Map<String, MetricKind> kinds(MetricBatch batch) {
    Map<String, MetricKind> out = new LinkedHashMap<String, MetricKind>();
    for (MetricSeries s : batch.getSeriesList()) {
      out.put(s.getName(), s.getKind());
    }
    return out;
  }

  @Test
  @DisplayName(
      "T-AG-081h: Counter, FunctionCounter, Gauge, TimeGauge, Timer (count, sum, max),"
          + " DistributionSummary (count, sum, max) become app_ series with the OpenMetrics kinds;"
          + " tags are labels")
  void seriesAndKinds() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    Counter.builder("shop.orders.created").tag("region", "eu").register(registry).increment(3);
    AtomicInteger depth = new AtomicInteger(7);
    Gauge.builder("shop.queue.depth", depth, AtomicInteger::get).register(registry);
    AtomicInteger handled = new AtomicInteger(5);
    FunctionCounter.builder("shop.events.handled", handled, AtomicInteger::get).register(registry);
    TimeGauge.builder("shop.backlog.age", depth, TimeUnit.MILLISECONDS, AtomicInteger::get)
        .register(registry);
    Timer timer = Timer.builder("shop.checkout").tag("outcome", "ok").register(registry);
    timer.record(Duration.ofMillis(250));
    timer.record(Duration.ofMillis(750));
    DistributionSummary summary =
        DistributionSummary.builder("shop.order.amount").baseUnit("won").register(registry);
    summary.record(100);
    summary.record(300);
    LongTaskTimer.builder("shop.export.running").register(registry);

    MicrometerRegistry meters = new MicrometerRegistry();
    assertThat(meters.register(registry)).isTrue();
    MetricRegistry out = new MetricRegistry(500);
    meters.collect(out, 200);
    MetricBatch batch = out.drain(5_000L);
    Map<String, MetricSample> samples = app(byName(batch));
    Map<String, MetricKind> kinds = kinds(batch);

    assertThat(samples.get("app_shop_orders_created_total{region=\"eu\"}").getValue())
        .isEqualTo(3.0);
    assertThat(kinds.get("app_shop_orders_created_total{region=\"eu\"}"))
        .isEqualTo(MetricKind.COUNTER);
    assertThat(samples.get("app_shop_queue_depth").getValue()).isEqualTo(7.0);
    assertThat(kinds.get("app_shop_queue_depth")).isEqualTo(MetricKind.GAUGE);
    assertThat(samples.get("app_shop_events_handled_total").getValue()).isEqualTo(5.0);
    assertThat(samples.get("app_shop_backlog_age_seconds").getValue()).isEqualTo(0.007);
    assertThat(samples.get("app_shop_checkout_seconds_count{outcome=\"ok\"}").getValue())
        .isEqualTo(2.0);
    assertThat(kinds.get("app_shop_checkout_seconds_count{outcome=\"ok\"}"))
        .isEqualTo(MetricKind.COUNTER);
    assertThat(samples.get("app_shop_checkout_seconds_sum{outcome=\"ok\"}").getValue())
        .isEqualTo(1.0);
    assertThat(samples.get("app_shop_checkout_seconds_max{outcome=\"ok\"}").getValue())
        .isEqualTo(0.75);
    assertThat(kinds.get("app_shop_checkout_seconds_max{outcome=\"ok\"}"))
        .isEqualTo(MetricKind.GAUGE);
    assertThat(samples.get("app_shop_order_amount_won_count").getValue()).isEqualTo(2.0);
    assertThat(samples.get("app_shop_order_amount_won_sum").getValue()).isEqualTo(400.0);
    assertThat(samples.get("app_shop_order_amount_won_max").getValue()).isEqualTo(300.0);
    assertThat(samples.keySet()).noneMatch(n -> n.contains("export_running"));
    assertThat(samples.keySet()).allMatch(n -> n.startsWith(MicrometerRegistry.PREFIX));
    assertThat(meters.getterErrorsTotal()).isZero();
  }

  @Test
  @DisplayName(
      "T-AG-081h: tag keys naming personal data are dropped (user, email, ip as a word, session,"
          + " token, ...), tag values are cut at 64 characters, the agent's own families (jvm.,"
          + " process., system., tomcat., hikaricp., jdbc., http.server.) and the client-library,"
          + " executor and log event families (kafka., lettuce., executor., logback., ...) are"
          + " skipped; business meters stay")
  void privacyAndSkippedFamilies() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    StringBuilder longValue = new StringBuilder();
    for (int i = 0; i < 100; i++) {
      longValue.append('x');
    }
    Counter.builder("shop.logins")
        .tag("user.email", "a@example.com")
        .tag("client_ip", "10.0.0.1")
        .tag("sessionId", "s-1")
        .tag("api.token", "t")
        .tag("userId", "u-1")
        .tag("description", "kept")
        .tag("channel", longValue.toString())
        .register(registry)
        .increment();
    for (String family :
        new String[] {
          "jvm.memory.used",
          "process.cpu.usage",
          "system.cpu.count",
          "tomcat.sessions.active.current",
          "hikaricp.connections.active",
          "jdbc.connections.active",
          "http.server.requests",
          "disk.free",
          "kafka.producer.record.send.total",
          "spring.kafka.template",
          "spring.kafka.listener",
          "lettuce.command.completion",
          "spring.data.redis.repository.invocations",
          "jedis.pool.active",
          "rabbitmq.published",
          "mongodb.driver.commands",
          "executor.completed",
          "logback.events",
          "log4j2.events"
        }) {
      Counter.builder(family).register(registry).increment();
    }
    // Business meters whose names only contain a skipped word stay.
    Counter.builder("shop.kafka.sent").register(registry).increment();
    Counter.builder("kafkaesque.orders").register(registry).increment();
    MicrometerRegistry meters = new MicrometerRegistry();
    meters.register(registry);
    Map<String, MetricSample> samples = collect(meters, 200);

    String cut = longValue.substring(0, MicrometerRegistry.MAX_TAG_VALUE_CHARS);
    assertThat(samples)
        .containsOnlyKeys(
            "app_shop_logins_total{channel=\"" + cut + "\",description=\"kept\"}",
            "app_shop_kafka_sent_total",
            "app_kafkaesque_orders_total");
    assertThat(MicrometerRegistry.deniedTagKey("remoteIP")).isTrue();
    assertThat(MicrometerRegistry.deniedTagKey("ip")).isTrue();
    assertThat(MicrometerRegistry.deniedTagKey("pipeline")).isFalse();
    assertThat(MicrometerRegistry.deniedTagKey("zip")).isFalse();
  }

  @Test
  @DisplayName(
      "T-AG-081h: at most metrics.micrometer.max-series series; admitted series keep their"
          + " places, further ones are counted in argos_agent_registry_overflow_total"
          + "{registry=\"micrometer\"}; 0 sends none")
  void seriesCap() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    for (int i = 0; i < 10; i++) {
      Counter.builder("shop.c" + i).register(registry).increment();
    }
    MicrometerRegistry meters = new MicrometerRegistry();
    meters.register(registry);
    Map<String, MetricSample> first = collect(meters, 4);
    assertThat(first).hasSize(4);
    assertThat(meters.overflowTotal()).isEqualTo(1);
    Map<String, MetricSample> second = collect(meters, 4);
    assertThat(second.keySet()).isEqualTo(first.keySet());
    assertThat(meters.overflowTotal()).isEqualTo(2);
    assertThat(collect(meters, 0)).isEmpty();
    assertThat(meters.counters())
        .containsKeys(
            MicrometerRegistry.OVERFLOW_COUNTER, MicrometerRegistry.GETTER_ERRORS_COUNTER);
  }

  @Test
  @DisplayName(
      "T-AG-081h: a composite registry is not registered (its registries are); the same series in"
          + " two registries is sent once; a registry is registered once")
  void compositeAndDuplicates() {
    SimpleMeterRegistry a = new SimpleMeterRegistry();
    SimpleMeterRegistry b = new SimpleMeterRegistry();
    CompositeMeterRegistry composite = new CompositeMeterRegistry();
    composite.add(a);
    composite.add(b);
    Counter.builder("shop.shared").register(composite).increment(2);

    MicrometerRegistry meters = new MicrometerRegistry();
    assertThat(meters.register(composite)).isFalse();
    assertThat(meters.register(a)).isTrue();
    assertThat(meters.register(a)).isFalse();
    assertThat(meters.register(b)).isTrue();
    assertThat(meters.register(new Object())).isFalse();
    assertThat(meters.size()).isEqualTo(2);
    Map<String, MetricSample> samples = collect(meters, 200);
    assertThat(samples).containsOnlyKeys("app_shop_shared_total");
    assertThat(samples.get("app_shop_shared_total").getValue()).isEqualTo(2.0);
  }

  @Test
  @DisplayName(
      "T-AG-081h: the collector sends app_ series after the agent's own, honours"
          + " metrics.micrometer.enabled=false and metrics.micrometer.max-series")
  void collectorSettings() {
    MeterRegistry registry = new SimpleMeterRegistry();
    Counter.builder("shop.a").register(registry).increment();
    Counter.builder("shop.b").register(registry).increment();

    Map<String, String> on = new HashMap<String, String>();
    on.put("metrics.micrometer.max-series", "1");
    TraceRuntime runtime = TraceRuntime.create(AgentConfig.of(on), new AgentCounters());
    runtime.tracerImpl().registerMeterRegistry(registry);
    MetricCollector collector = MetricCollector.create(AgentConfig.of(on), runtime, null);
    Map<String, MetricSample> samples = byName(collector.collect(5_000L));
    assertThat(samples.keySet().stream().filter(n -> n.startsWith("app_")).count()).isEqualTo(1);
    assertThat(samples).containsKey(MicrometerRegistry.OVERFLOW_COUNTER);

    Map<String, String> off = Collections.singletonMap("metrics.micrometer.enabled", "false");
    TraceRuntime runtimeOff = TraceRuntime.create(AgentConfig.of(off), new AgentCounters());
    runtimeOff.tracerImpl().registerMeterRegistry(registry);
    MetricCollector collectorOff = MetricCollector.create(AgentConfig.of(off), runtimeOff, null);
    assertThat(byName(collectorOff.collect(5_000L)).keySet()).noneMatch(n -> n.startsWith("app_"));
  }

  @Test
  @DisplayName("names: snake case, a leading digit gets '_', base units appended once")
  void names() {
    assertThat(MicrometerRegistry.snake("http.Client-Requests", 128))
        .isEqualTo("http_client_requests");
    assertThat(MicrometerRegistry.snake("..a..b..", 128)).isEqualTo("a_b");
    assertThat(MicrometerRegistry.snake("9lives", 128)).isEqualTo("_9lives");
    assertThat(MicrometerRegistry.withUnit("app_x_bytes", "bytes")).isEqualTo("app_x_bytes");
    assertThat(MicrometerRegistry.withUnit("app_x", "bytes")).isEqualTo("app_x_bytes");
    assertThat(MicrometerRegistry.withUnit("app_x", "Bytes!")).isEqualTo("app_x");
    assertThat(MicrometerRegistry.suffix("app_x_total", "_total")).isEqualTo("app_x_total");
  }
}
