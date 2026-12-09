/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm;

import io.argos.server.ndm.poll.SnmpTransport;
import io.argos.server.ndm.poll.TransportStats;
import io.argos.server.ndm.runner.SnmpRunner;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.ToDoubleFunction;
import org.jspecify.annotations.Nullable;

/**
 * The self-metrics of network device monitoring (docs/24 section 6.8, 12 §9.4, ADR-0011 C-307 (13)
 * PD-11).
 */
public final class NdmMetrics implements SnmpRunner.Listener {

  /** Interface intervals skipped by a counter reset (counted by the interfaces item). */
  public final LongAdder counterReset;

  /** Runs that ran out of budget. */
  public final LongAdder budget = new LongAdder();

  /** Runs that hit the varbind cap. */
  public final LongAdder varbindCap = new LongAdder();

  /** Runs whose points the series caps dropped. */
  public final LongAdder seriesCap = new LongAdder();

  /** Utilisation values cut to 100 (rule 7, counted by the interfaces item). */
  public final LongAdder clamped;

  /** Discovery probes by result. */
  public final Map<String, LongAdder> probes = new ConcurrentHashMap<>();

  private final @Nullable MeterRegistry registry;
  private final Map<String, Timer> durations = new ConcurrentHashMap<>();

  /**
   * Registers the meters (a null registry makes every call a no-op).
   *
   * @param clamped the interfaces item's rule 7 counter
   * @param counterReset the interfaces item's skipped-interval counter
   */
  public NdmMetrics(
      @Nullable MeterRegistry registry,
      SnmpRunner runner,
      SnmpTransport transport,
      LongAdder clamped,
      LongAdder counterReset) {
    this.registry = registry;
    this.clamped = clamped;
    this.counterReset = counterReset;
    if (registry == null) {
      return;
    }
    for (String state : List.of("unknown", "up", "unresponsive", "down", "disabled")) {
      Gauge.builder("argos.ndm.devices", runner, r -> r.devicesByState().getOrDefault(state, 0))
          .tag("state", state)
          .description("Network devices by state")
          .register(registry);
    }
    Gauge.builder("argos.ndm.poll.lag.seconds", runner, SnmpRunner::lagSeconds)
        .description("How late the most overdue SNMP run is")
        .register(registry);
    Gauge.builder("argos.ndm.workers.busy", runner, SnmpRunner::busyWorkers)
        .description("SNMP workers running a device")
        .register(registry);
    request(registry, transport, "get", "ok", TransportStats::getOk);
    request(registry, transport, "get", "timeout", TransportStats::getTimeout);
    request(registry, transport, "get", "error", TransportStats::getError);
    request(registry, transport, "getnext", "ok", TransportStats::getNextOk);
    request(registry, transport, "getnext", "timeout", TransportStats::getNextTimeout);
    request(registry, transport, "getnext", "error", TransportStats::getNextError);
    request(registry, transport, "getbulk", "ok", TransportStats::getBulkOk);
    request(registry, transport, "getbulk", "timeout", TransportStats::getBulkTimeout);
    request(registry, transport, "getbulk", "error", TransportStats::getBulkError);
    FunctionCounter.builder("argos.ndm.varbinds", transport, t -> t.stats().varBinds())
        .description("SNMP varbinds received")
        .register(registry);
    dropped(registry, "counter_reset", counterReset);
    dropped(registry, "budget", budget);
    dropped(registry, "varbind_cap", varbindCap);
    dropped(registry, "series_cap", seriesCap);
    FunctionCounter.builder("argos.ndm.utilization.clamped", clamped, LongAdder::sum)
        .description("Interface utilisation values cut to 100 percent")
        .register(registry);
    for (String result : List.of("found", "no_answer", "error")) {
      LongAdder a = probes.computeIfAbsent(result, k -> new LongAdder());
      FunctionCounter.builder("argos.ndm.discovery.probes", a, LongAdder::sum)
          .tag("result", result)
          .description("Network discovery probes")
          .register(registry);
    }
  }

  private static void request(
      MeterRegistry registry,
      SnmpTransport transport,
      String type,
      String result,
      ToDoubleFunction<TransportStats> f) {
    FunctionCounter.builder("argos.ndm.requests", transport, t -> f.applyAsDouble(t.stats()))
        .tag("type", type)
        .tag("result", result)
        .description("SNMP requests")
        .register(registry);
  }

  private static void dropped(MeterRegistry registry, String reason, LongAdder adder) {
    FunctionCounter.builder("argos.ndm.dropped", adder, LongAdder::sum)
        .tag("reason", reason)
        .description("Dropped SNMP intervals and points")
        .register(registry);
  }

  /** Counts a discovery probe. */
  public void probe(String result) {
    probes.computeIfAbsent(result, k -> new LongAdder()).increment();
  }

  @Override
  public void itemRun(String item, long millis, @Nullable String reason) {
    if (reason != null) {
      switch (reason) {
        case "poll_budget_exceeded" -> budget.increment();
        case "poll_varbind_cap" -> varbindCap.increment();
        case "series_cap" -> seriesCap.increment();
        default -> {}
      }
    }
    MeterRegistry r = registry;
    if (r == null) {
      return;
    }
    durations
        .computeIfAbsent(
            item,
            k ->
                Timer.builder("argos.ndm.poll.duration")
                    .tag("item", k)
                    .description("SNMP item run duration")
                    .register(r))
        .record(Duration.ofMillis(millis));
  }
}
