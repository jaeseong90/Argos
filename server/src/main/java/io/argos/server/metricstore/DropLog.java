/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.metricstore;

import io.argos.server.metricstore.PointValidation.DropReason;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The points the store dropped in the last 24 hours, per metric name and per entity, by reason
 * (C-295 (2): "never silent"). The metric query API shows them as warnings next to the result and
 * in the name list; the self metric {@code argos_metricstore_dropped_total{reason}} counts every
 * drop. Memory is bounded: at most {@value #MAX_KEYS} names and entities each; drops of further
 * keys are only counted by the self metric.
 */
public final class DropLog {

  /** Keys (names, entities) remembered at most. */
  static final int MAX_KEYS = 5_000;

  private static final int SLOTS = 24;
  private static final long HOUR_MS = 3_600_000L;

  /** The drops of one reason in the window. */
  public record Drop(String reason, long points, Instant last) {}

  /** 24 hourly counters per reason. */
  private static final class Window {
    private final EnumMap<DropReason, long[]> counts = new EnumMap<>(DropReason.class);
    private final EnumMap<DropReason, long[]> hours = new EnumMap<>(DropReason.class);
    private final EnumMap<DropReason, Long> last = new EnumMap<>(DropReason.class);

    synchronized void add(DropReason reason, long points, long nowMs) {
      long hour = nowMs / HOUR_MS;
      int slot = (int) (hour % SLOTS);
      long[] c = counts.computeIfAbsent(reason, r -> new long[SLOTS]);
      long[] h = hours.computeIfAbsent(reason, r -> new long[SLOTS]);
      if (h[slot] != hour) {
        h[slot] = hour;
        c[slot] = 0;
      }
      c[slot] += points;
      last.put(reason, nowMs);
    }

    synchronized List<Drop> read(long nowMs) {
      long hour = nowMs / HOUR_MS;
      List<Drop> out = new ArrayList<>();
      for (Map.Entry<DropReason, long[]> e : counts.entrySet()) {
        long[] h = hours.get(e.getKey());
        long sum = 0;
        for (int i = 0; i < SLOTS; i++) {
          if (hour - h[i] < SLOTS) {
            sum += e.getValue()[i];
          }
        }
        if (sum > 0) {
          out.add(new Drop(e.getKey().label(), sum, Instant.ofEpochMilli(last.get(e.getKey()))));
        }
      }
      return out;
    }
  }

  private final ConcurrentHashMap<String, Window> byName = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Long, Window> byEntity = new ConcurrentHashMap<>();

  /** Records {@code points} dropped points. */
  void record(String name, long entityId, DropReason reason, long points, long nowMs) {
    window(byName, name).ifPresent(w -> w.add(reason, points, nowMs));
    if (entityId != 0) {
      window(byEntity, entityId).ifPresent(w -> w.add(reason, points, nowMs));
    }
  }

  /** The drops of a name in the last 24 hours (empty when none). */
  public List<Drop> forName(String name, Instant now) {
    Window w = byName.get(name);
    return w == null ? List.of() : w.read(now.toEpochMilli());
  }

  /** The drops of an entity in the last 24 hours (empty when none). */
  public List<Drop> forEntity(long entityId, Instant now) {
    Window w = byEntity.get(entityId);
    return w == null ? List.of() : w.read(now.toEpochMilli());
  }

  private static <K> java.util.Optional<Window> window(ConcurrentHashMap<K, Window> map, K key) {
    Window w = map.get(key);
    if (w != null) {
      return java.util.Optional.of(w);
    }
    if (map.size() >= MAX_KEYS) {
      return java.util.Optional.empty();
    }
    return java.util.Optional.of(map.computeIfAbsent(key, k -> new Window()));
  }
}
