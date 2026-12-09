/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.trap;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.IntSupplier;
import org.jspecify.annotations.Nullable;

/**
 * The trap self-metrics (12 §9.4, docs/24 section 8.3): {@code argos_ndm_traps_total{result}} and
 * {@code argos_ndm_trap_queue_depth}. The totals are also kept here for the API and the tests.
 */
public final class TrapCounters {

  private final Map<TrapResult, LongAdder> totals = new EnumMap<>(TrapResult.class);
  private final Map<TrapResult, Counter> counters = new EnumMap<>(TrapResult.class);

  /** Registers the counters (a null registry keeps the totals only). */
  public TrapCounters(@Nullable MeterRegistry registry) {
    for (TrapResult r : TrapResult.values()) {
      totals.put(r, new LongAdder());
      if (registry != null) {
        counters.put(
            r,
            Counter.builder("argos.ndm.traps")
                .description("SNMP trap datagrams and notifications by result (docs/24 8.3)")
                .tag("result", r.label())
                .register(registry));
      }
    }
  }

  /** Registers the queue depth gauge. */
  public static void queueDepth(@Nullable MeterRegistry registry, IntSupplier depth) {
    if (registry != null) {
      Gauge.builder("argos.ndm.trap.queue.depth", depth, s -> s.getAsInt())
          .description("Decoded SNMP notifications waiting for the trap processor")
          .register(registry);
    }
  }

  /** Counts one. */
  public void count(TrapResult result) {
    count(result, 1);
  }

  /** Counts {@code n}. */
  public void count(TrapResult result, long n) {
    if (n <= 0) {
      return;
    }
    totals.get(result).add(n);
    Counter c = counters.get(result);
    if (c != null) {
      c.increment((double) n);
    }
  }

  /** The total of a result since start. */
  public long total(TrapResult result) {
    return totals.get(result).sum();
  }

  /** Every total since start, in enum order. */
  public Map<TrapResult, Long> totals() {
    Map<TrapResult, Long> out = new EnumMap<>(TrapResult.class);
    totals.forEach((k, v) -> out.put(k, v.sum()));
    return out;
  }
}
