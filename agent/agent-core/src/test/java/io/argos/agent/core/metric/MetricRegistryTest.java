/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.metric;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.proto.v1.MetricBatch;
import io.argos.proto.v1.MetricKind;
import io.argos.proto.v1.MetricSample;
import io.argos.proto.v1.MetricSeries;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-ACC-16, agent part (D-16, C-15, DSN-13-04, 13 §4.6, 11 §4.4): counter deltas with reset
 * correction, gauge delta 0, the series cap with the 501st series dropped and counted in {@code
 * argos_agent_metric_series_dropped_total}, name caps and label escaping. The server part (the 1m
 * increase, gauge avg/min/max and {@code sample_count} in ClickHouse) is {@code MetricKindsIT}.
 */
@Tag("req:D-16")
@Tag("req:T-ACC-16")
class MetricRegistryTest {

  private static Map<String, MetricSample> byName(MetricBatch batch) {
    return CgroupReaderTest.byName(batch);
  }

  @Test
  @DisplayName(
      "T-ACC-16 counter delta: the first sample of the process is its value (previous 0), then the"
          + " increase, and after a reset (a lower value) the new value itself")
  void counterDelta() {
    MetricRegistry r = new MetricRegistry(500);
    double[] values = {7, 10, 10, 15, 3, 4, 0, 2};
    double[] expected = {7, 3, 0, 5, 3, 1, 0, 2};
    for (int i = 0; i < values.length; i++) {
      r.counter("jvm_classes_unloaded_total", values[i]);
      MetricSample s = byName(r.drain(5_000L * (i + 1))).get("jvm_classes_unloaded_total");
      assertThat(s.getValue()).isEqualTo(values[i]);
      assertThat(s.getDelta()).as("delta of sample %d", i).isEqualTo(expected[i]);
      assertThat(s.getTsMs()).isEqualTo(5_000L * (i + 1));
    }
  }

  @Test
  @DisplayName(
      "C-277 (2) baseline counter (host-origin, e.g. /proc/net/dev): the first sample sets the"
          + " baseline with delta 0, then the increase, and after a reset the new value itself")
  void baselineCounterDelta() {
    MetricRegistry r = new MetricRegistry(500);
    String name = "system_network_receive_bytes_total{iface=\"eth0\"}";
    // About 50 GiB since host boot at the first sample: history, not an increase of this bucket.
    double boot = 50.0 * 1024 * 1024 * 1024;
    double[] values = {boot, boot + 100, boot + 100, boot + 350, 30, 45};
    double[] expected = {0, 100, 0, 250, 30, 15};
    for (int i = 0; i < values.length; i++) {
      r.baselineCounter(name, values[i]);
      MetricSample s = byName(r.drain(5_000L * (i + 1))).get(name);
      assertThat(s.getValue()).isEqualTo(values[i]);
      assertThat(s.getDelta()).as("delta of sample %d", i).isEqualTo(expected[i]);
    }
    assertThat(r.isBaseline(name)).isTrue();
  }

  @Test
  @DisplayName(
      "C-277 (2) both kinds side by side: a process counter's first delta is its value, a baseline"
          + " counter's is 0; the kind is COUNTER for both; missing values are skipped")
  void bothCounterKinds() {
    MetricRegistry r = new MetricRegistry(500);
    r.counter("jvm_classes_unloaded_total", 12);
    r.baselineCounter("container_cpu_throttled_seconds_total", 3600.5);
    r.baselineCounter("system_network_transmit_bytes_total{iface=\"eth0\"}", 9_000_000_000L);
    r.baselineCounter("system_network_transmit_bytes_total{iface=\"eth1\"}", -1);
    r.baselineCounter("system_network_transmit_bytes_total{iface=\"eth2\"}", Double.NaN);
    MetricBatch first = r.drain(5_000);
    Map<String, MetricSample> v = byName(first);
    assertThat(v.get("jvm_classes_unloaded_total").getDelta()).isEqualTo(12);
    assertThat(v.get("container_cpu_throttled_seconds_total").getDelta()).isZero();
    assertThat(v.get("container_cpu_throttled_seconds_total").getValue()).isEqualTo(3600.5);
    assertThat(v.get("system_network_transmit_bytes_total{iface=\"eth0\"}").getDelta()).isZero();
    assertThat(v)
        .doesNotContainKeys(
            "system_network_transmit_bytes_total{iface=\"eth1\"}",
            "system_network_transmit_bytes_total{iface=\"eth2\"}");
    for (MetricSeries s : first.getSeriesList()) {
      assertThat(s.getKind()).as(s.getName()).isEqualTo(MetricKind.COUNTER);
    }
    assertThat(r.isBaseline("jvm_classes_unloaded_total")).isFalse();
    assertThat(r.isBaseline("container_cpu_throttled_seconds_total")).isTrue();

    // One name keeps the kind of its first registration: a later counter() of a baseline name
    // (or the reverse) does not change the first-sample rule of the registered series.
    r.counter("container_cpu_throttled_seconds_total", 3601.5);
    r.baselineCounter("jvm_classes_unloaded_total", 15);
    Map<String, MetricSample> second = byName(r.drain(10_000));
    assertThat(second.get("container_cpu_throttled_seconds_total").getDelta()).isEqualTo(1.0);
    assertThat(second.get("jvm_classes_unloaded_total").getDelta()).isEqualTo(3);
    assertThat(r.isBaseline("container_cpu_throttled_seconds_total")).isTrue();
    assertThat(r.isBaseline("jvm_classes_unloaded_total")).isFalse();
  }

  @Test
  @DisplayName(
      "C-277 (2) expiry and return: a baseline counter silent for 120 collections starts a new"
          + " baseline (delta 0) when it comes back; a process counter starts from 0 (delta value)")
  void baselineExpiry() {
    MetricRegistry r = new MetricRegistry(500);
    String net = "system_network_receive_bytes_total{iface=\"veth1\"}";
    String waits = "jdbc_pool_wait_count_total{pool=\"p\"}";
    r.baselineCounter(net, 1_000);
    r.counter(waits, 5);
    r.drain(0);
    r.baselineCounter(net, 1_500);
    r.counter(waits, 7);
    Map<String, MetricSample> second = byName(r.drain(5_000));
    assertThat(second.get(net).getDelta()).isEqualTo(500);
    assertThat(second.get(waits).getDelta()).isEqualTo(2);
    for (int i = 0; i < MetricRegistry.EXPIRE_AFTER; i++) {
      r.drain(10_000L + i);
    }
    assertThat(r.size()).as("both expired, the dropped counter stays").isEqualTo(1);
    r.baselineCounter(net, 900_000);
    r.counter(waits, 9);
    Map<String, MetricSample> back = byName(r.drain(999_000));
    assertThat(back.get(net).getDelta()).as("a new baseline, not 900,000 bytes at once").isZero();
    assertThat(back.get(waits).getDelta()).isEqualTo(9);
    r.baselineCounter(net, 900_250);
    assertThat(byName(r.drain(1_004_000)).get(net).getDelta()).isEqualTo(250);
  }

  @Test
  @DisplayName("T-ACC-16 gauge: value as sampled, delta 0, kind GAUGE; counter kind COUNTER")
  void gaugeDelta() {
    MetricRegistry r = new MetricRegistry(500);
    r.gauge("jvm_threads_live", 12);
    r.counter("jvm_classes_unloaded_total", 1);
    MetricBatch first = r.drain(5_000);
    r.gauge("jvm_threads_live", 30);
    MetricBatch second = r.drain(10_000);
    assertThat(byName(first).get("jvm_threads_live").getDelta()).isZero();
    assertThat(byName(second).get("jvm_threads_live").getValue()).isEqualTo(30);
    assertThat(byName(second).get("jvm_threads_live").getDelta()).isZero();
    Map<String, MetricKind> kinds = new HashMap<String, MetricKind>();
    for (MetricSeries s : first.getSeriesList()) {
      kinds.put(s.getName(), s.getKind());
    }
    assertThat(kinds.get("jvm_threads_live")).isEqualTo(MetricKind.GAUGE);
    assertThat(kinds.get("jvm_classes_unloaded_total")).isEqualTo(MetricKind.COUNTER);
    assertThat(kinds.get(MetricRegistry.SERIES_DROPPED)).isEqualTo(MetricKind.COUNTER);
    assertThat(byName(second))
        .as("a series not recorded in a collection has no sample in it")
        .doesNotContainKey("jvm_classes_unloaded_total");
  }

  @Test
  @DisplayName(
      "T-ACC-16 series cap 500: the dropped counter holds one place, 499 more series fit, the"
          + " 501st series is dropped and counted in argos_agent_metric_series_dropped_total (once"
          + " per dropped sample)")
  void seriesCap() {
    MetricRegistry r = new MetricRegistry(500);
    for (int i = 0; i < 499; i++) {
      r.gauge("jvm_memory_pool_used_bytes{pool=\"p" + i + "\"}", i);
    }
    r.gauge("jvm_memory_pool_used_bytes{pool=\"the-501st\"}", 1);
    MetricBatch first = r.drain(5_000);
    assertThat(first.getSeriesCount()).isEqualTo(500);
    assertThat(first.getSamplesCount()).isEqualTo(500);
    assertThat(r.size()).isEqualTo(500);
    Map<String, MetricSample> v = byName(first);
    assertThat(v).doesNotContainKey("jvm_memory_pool_used_bytes{pool=\"the-501st\"}");
    assertThat(v.get(MetricRegistry.SERIES_DROPPED).getValue()).isEqualTo(1);
    assertThat(v.get(MetricRegistry.SERIES_DROPPED).getDelta()).isEqualTo(1);
    Set<Integer> indexes = new HashSet<Integer>();
    for (MetricSeries s : first.getSeriesList()) {
      assertThat(indexes.add(s.getIndex())).as("unique index %s", s.getIndex()).isTrue();
      assertThat(s.getIndex()).isBetween(0, 499);
    }

    // Next collection: the same 501 series; the known ones keep their places.
    for (int i = 0; i < 499; i++) {
      r.gauge("jvm_memory_pool_used_bytes{pool=\"p" + i + "\"}", i);
    }
    r.gauge("jvm_memory_pool_used_bytes{pool=\"the-501st\"}", 1);
    Map<String, MetricSample> second = byName(r.drain(10_000));
    assertThat(second.get(MetricRegistry.SERIES_DROPPED).getValue()).isEqualTo(2);
    assertThat(second.get(MetricRegistry.SERIES_DROPPED).getDelta()).isEqualTo(1);
    assertThat(r.droppedTotal()).isEqualTo(2);
  }

  @Test
  @DisplayName(
      "T-ACC-16 a series silent for 120 collections gives its place back; when it returns it starts"
          + " from a previous value of 0")
  void expiry() {
    MetricRegistry r = new MetricRegistry(2);
    r.counter("jdbc_pool_wait_count_total{pool=\"old\"}", 40);
    r.drain(0);
    r.counter("jdbc_pool_wait_count_total{pool=\"new\"}", 1);
    r.drain(5_000);
    assertThat(r.droppedTotal()).as("full: the dropped counter and 'old'").isEqualTo(1);
    for (int i = 0; i < MetricRegistry.EXPIRE_AFTER; i++) {
      r.drain(10_000L + i);
    }
    assertThat(r.size()).isEqualTo(1);
    r.counter("jdbc_pool_wait_count_total{pool=\"new\"}", 3);
    Map<String, MetricSample> v = byName(r.drain(999_000));
    assertThat(v.get("jdbc_pool_wait_count_total{pool=\"new\"}").getDelta()).isEqualTo(3);
  }

  @Test
  @DisplayName(
      "T-ACC-16 missing values are skipped: NaN, infinities, negative counters; one name keeps its"
          + " first kind")
  void missingAndKinds() {
    MetricRegistry r = new MetricRegistry(500);
    r.gauge("a_ratio", Double.NaN);
    r.gauge("b_ratio", Double.POSITIVE_INFINITY);
    r.counter("c_total", -1);
    r.gauge("d_total", 5);
    r.counter("d_total", 6);
    Map<String, MetricSample> v = byName(r.drain(0));
    assertThat(v).doesNotContainKeys("a_ratio", "b_ratio", "c_total");
    assertThat(v.get("d_total").getValue()).isEqualTo(5);
  }

  @Test
  @DisplayName(
      "names: OpenMetrics labels escaped (backslash, quote, newline), cut to 256 UTF-8 bytes"
          + " without splitting an escape or a surrogate pair; an over-long base is dropped")
  void names() {
    assertThat(MetricRegistry.name("jdbc_pool_active", "pool", "a\"b\\c\nd"))
        .isEqualTo("jdbc_pool_active{pool=\"a\\\"b\\\\c\\nd\"}");
    assertThat(MetricRegistry.name("jvm_threads_live")).isEqualTo("jvm_threads_live");
    assertThat(MetricRegistry.name("x", "a", null, "b", "1")).isEqualTo("x{b=\"1\"}");

    StringBuilder longValue = new StringBuilder();
    for (int i = 0; i < 400; i++) {
      longValue.append(i % 3 == 0 ? "\"" : i % 3 == 1 ? "😀" : "가");
    }
    String name = MetricRegistry.name("system_disk_used_bytes", "mount", longValue.toString());
    assertThat(name.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(256);
    assertThat(name).startsWith("system_disk_used_bytes{mount=\"").endsWith("\"}");
    String value = name.substring("system_disk_used_bytes{mount=\"".length(), name.length() - 2);
    assertThat(value).doesNotEndWith("\\");
    assertThat(Character.isHighSurrogate(value.charAt(value.length() - 1))).isFalse();

    MetricRegistry r = new MetricRegistry(500);
    StringBuilder base = new StringBuilder("x");
    while (base.length() <= 260) {
      base.append("_x");
    }
    r.gauge(base.toString(), 1);
    assertThat(byName(r.drain(0))).doesNotContainKey(base.toString());
    assertThat(r.droppedTotal()).isEqualTo(1);
  }
}
