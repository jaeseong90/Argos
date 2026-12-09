/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.items;

import io.argos.server.integrations.spi.ItemResult;
import io.argos.server.integrations.spi.snmp.SnmpContext;
import io.argos.server.integrations.spi.snmp.SnmpException;
import io.argos.server.integrations.spi.snmp.SnmpItem;
import io.argos.server.integrations.spi.snmp.SnmpSession;
import io.argos.server.ndm.profile.ProfileEvaluator;
import io.argos.server.ndm.profile.ResolvedProfile;
import io.argos.server.ndm.runner.DeviceRun;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * {@code snmp_health} (docs/24 sections 4, 6.6): the selected profile's device metrics (CPU,
 * memory, sensors, BGP, HA, UPS ...). A run that hits its budget ends with {@code
 * poll_budget_exceeded} and the next run starts with another table (section 5.4).
 */
public final class HealthItem implements SnmpItem {

  /** The item id. */
  public static final String ID = "snmp_health";

  private final Map<UUID, AtomicInteger> rotation = new ConcurrentHashMap<>();

  @Override
  public String id() {
    return ID;
  }

  @Override
  public Duration defaultInterval() {
    return Duration.ofSeconds(60);
  }

  @Override
  public Duration minimumInterval() {
    return Duration.ofSeconds(15);
  }

  /** Forgets a deleted device. */
  public void forget(UUID deviceId) {
    rotation.remove(deviceId);
  }

  @Override
  public ItemResult collect(SnmpContext context) throws SnmpException {
    DeviceRun run = (DeviceRun) context;
    ResolvedProfile profile = run.profile();
    if (profile.metrics().isEmpty()) {
      return ItemResult.ok(Map.of("profile", profile.name(), "metrics", "0"));
    }
    AtomicInteger rot = rotation.computeIfAbsent(run.record().id(), k -> new AtomicInteger());
    ProfileEvaluator.Output out =
        ProfileEvaluator.evaluate(
            profile,
            run.session(),
            run.state().profile,
            SnmpSession.DEFAULT_VARBIND_CAP,
            rot.get(),
            () -> run.remaining().isZero());
    long entity = run.device().entityId();
    Points p = new Points(run.slot());
    double cpu = Double.NaN;
    double memory = Double.NaN;
    for (ProfileEvaluator.SeriesValue v : out.values()) {
      p.add(entity, v.name(), v.labels(), v.kind(), v.unit(), v.value());
      if ("snmp_cpu_utilization_percent".equals(v.name())) {
        cpu = Double.isNaN(cpu) ? v.value() : Math.max(cpu, v.value());
      } else if ("snmp_memory_utilization_percent".equals(v.name())) {
        memory = Double.isNaN(memory) ? v.value() : Math.max(memory, v.value());
      }
    }
    run.state().cpuPercent = cpu;
    run.state().memoryPercent = memory;
    int dropped = p.write(run.metrics());
    Map<String, String> facts = new LinkedHashMap<>();
    facts.put("profile", profile.name());
    facts.put("series", Integer.toString(out.values().size()));
    if (!out.noSuchObject().isEmpty()) {
      facts.put("missing_metrics", Integer.toString(out.noSuchObject().size()));
    }
    if (out.budgetExceeded() || run.session().budgetExceeded()) {
      // A table cut by the budget (not by the varbind cap) also rotates the order (section 5.4).
      rot.incrementAndGet();
      return ItemResult.warning(
          "poll_budget_exceeded",
          "The device did not answer every table within the budget; increase the interval.",
          null,
          facts);
    }
    if (out.truncated()) {
      return ItemResult.warning(
          "poll_varbind_cap", "A table was larger than the varbind cap of one poll.", null, facts);
    }
    if (dropped > 0) {
      return ItemResult.warning(
          "series_cap", "The metric store's series cap dropped device metrics.", null, facts);
    }
    if (!out.duplicates().isEmpty()) {
      return ItemResult.warning(
          "profile_duplicate_series",
          "The profile produced the same series twice; the later definition was dropped.",
          null,
          facts);
    }
    if (!out.noSuchObject().isEmpty() && out.values().isEmpty()) {
      return ItemResult.warning(
          "no_such_object",
          "The device has none of the profile's OIDs; check the profile or the device's SNMP view.",
          null,
          facts);
    }
    return ItemResult.ok(facts);
  }
}
