/* SPDX-License-Identifier: Apache-2.0 */
package com.example.micrometer;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Micrometer calls of the micrometer module tests, behind signatures with JDK types only (the test
 * classes must not load Micrometer before the module is installed). Uses API that Micrometer 1.9
 * and 1.17 share. An application package, so the agent's ignore rules do not skip it.
 */
public final class MeterFixtures {
  /** Keeps the gauge's number reachable (Micrometer holds it weakly). */
  private static final AtomicInteger DEPTH = new AtomicInteger(4);

  private MeterFixtures() {}

  /** A new {@code SimpleMeterRegistry} with a counter, a gauge, a timer and a summary. */
  public static Object simpleWithMeters() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    Counter.builder("orders.created").tag("region", "kr").register(registry).increment(2);
    Gauge.builder("orders.queue.depth", DEPTH, AtomicInteger::get).register(registry);
    Timer.builder("orders.checkout").register(registry).record(Duration.ofMillis(500));
    DistributionSummary.builder("orders.amount").register(registry).record(42);
    Counter.builder("jvm.gc.pause.count").register(registry).increment();
    return registry;
  }

  /** A new {@code CompositeMeterRegistry} holding {@code child}. */
  public static Object composite(Object child) {
    CompositeMeterRegistry composite = new CompositeMeterRegistry();
    composite.add((MeterRegistry) child);
    return composite;
  }

  /** Closes a registry. */
  public static void close(Object registry) {
    ((MeterRegistry) registry).close();
  }
}
