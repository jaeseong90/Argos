/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.metricstore;

import io.argos.server.entity.api.EntityKind;
import io.argos.server.metricstore.PointValidation.DropReason;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.storage.postgres.metricstore.MetricSeriesRepository.ActiveRow;
import io.argos.server.storage.postgres.metricstore.MetricSeriesRepository.NameRow;
import io.argos.server.storage.postgres.metricstore.MetricSeriesRepository.NewSeries;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.jspecify.annotations.Nullable;

/**
 * The in-memory state of the metric store's write side (12 §3.11): the metric names with their kind
 * and unit, the active series (seen within {@link MetricStoreLimits#ACTIVE_WINDOW}) and their
 * counts per entity and per name, and the dictionary rows still to be written to PostgreSQL.
 *
 * <p>The cardinality caps of C-295 (2) count active series: a new series of an entity that already
 * has {@code perEntity} active series, of a name with {@code perName}, or beyond {@code total} is
 * refused (the point is dropped and counted). A series inactive for 24 hours leaves the counts
 * ({@link #expire}); its dictionary row stays, so its old points stay readable, and its next point
 * counts it again.
 *
 * <p>Origin shares (ADR-0011 C-339 (3)): the active series are also counted per origin ({@link
 * MetricOrigins}). The host agent's series ({@code host_*}, {@code nginx_*}) may take at most
 * {@code hostAgentShare} of the total (half) and {@code hostAgentPerEntity} per host entity, so
 * hosts reported through host tokens never take the space of database monitoring, network devices
 * (which alone may need most of the total, C-307 (13) PD-3), AWS or Kafka. A new series beyond them
 * is refused ({@link DropReason#CAP_ORIGIN}, {@link DropReason#CAP_ORIGIN_ENTITY}). The local
 * custom metrics the host agent forwards ({@code custom_*}, ADR-0011 C-343 (3)) count in the host
 * agent's share but have their own cap per host entity ({@code customPerEntity}, {@link
 * DropReason#CAP_CUSTOM_ENTITY}) instead of {@code hostAgentPerEntity}, and their distinct names
 * are bounded ({@code maxCustomNames}, {@link DropReason#CUSTOM_NAME_LIMIT}) since names are never
 * forgotten.
 *
 * <p>Thread-safety: {@link #known} is lock-free (the hot path of every point of a known series);
 * admitting a new series, draining the pending rows and expiring hold the registry's lock.
 */
final class SeriesRegistry {

  /** One active series. */
  static final class Active {
    final long entityId;
    final String name;
    volatile long lastSeenMs;
    volatile long persistedMs;

    Active(long entityId, String name, long lastSeenMs, long persistedMs) {
      this.entityId = entityId;
      this.name = name;
      this.lastSeenMs = lastSeenMs;
      this.persistedMs = persistedMs;
    }
  }

  /** A name's fixed kind and unit. */
  record NameInfo(MetricKind kind, @Nullable String unit) {}

  private final int perEntity;
  private final int perName;
  private final int total;
  private final int maxNames;
  private final int hostAgentShare;
  private final int hostAgentPerEntity;
  private final int customPerEntity;
  private final int maxCustomNames;
  private final Object lock = new Object();

  private final ConcurrentHashMap<Long, Active> active = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, NameInfo> names = new ConcurrentHashMap<>();
  private final Map<Long, Integer> perEntityCount = new HashMap<>(); // guarded by lock
  private final Map<String, Integer> perNameCount = new HashMap<>(); // guarded by lock
  private final Map<String, Integer> perOriginCount = new HashMap<>(); // guarded by lock
  private final Map<Long, Integer> hostAgentPerEntityCount = new HashMap<>(); // guarded by lock
  private final Map<Long, Integer> customPerEntityCount = new HashMap<>(); // guarded by lock
  private int customNames; // guarded by lock
  private final List<NameRow> pendingNames = new ArrayList<>(); // guarded by lock
  private final List<NewSeries> pendingSeries = new ArrayList<>(); // guarded by lock

  /** A registry without a host agent share (the host agent may take the whole total). */
  SeriesRegistry(int perEntity, int perName, int total, int maxNames) {
    this(perEntity, perName, total, maxNames, total, perEntity);
  }

  /**
   * @param hostAgentShare active host agent series at most
   * @param hostAgentPerEntity active host agent series of one entity at most
   */
  SeriesRegistry(
      int perEntity,
      int perName,
      int total,
      int maxNames,
      int hostAgentShare,
      int hostAgentPerEntity) {
    this(
        perEntity,
        perName,
        total,
        maxNames,
        hostAgentShare,
        hostAgentPerEntity,
        MetricStoreLimits.MAX_CUSTOM_SERIES_PER_ENTITY,
        MetricStoreLimits.MAX_CUSTOM_NAMES);
  }

  /**
   * @param hostAgentShare active host agent series at most ({@code custom_*} included)
   * @param hostAgentPerEntity active {@code host_*} and {@code nginx_*} series of one entity at
   *     most
   * @param customPerEntity active {@code custom_*} series of one entity at most
   * @param maxCustomNames distinct {@code custom_*} names at most
   */
  SeriesRegistry(
      int perEntity,
      int perName,
      int total,
      int maxNames,
      int hostAgentShare,
      int hostAgentPerEntity,
      int customPerEntity,
      int maxCustomNames) {
    this.perEntity = perEntity;
    this.perName = perName;
    this.total = total;
    this.maxNames = maxNames;
    this.hostAgentShare = hostAgentShare;
    this.hostAgentPerEntity = hostAgentPerEntity;
    this.customPerEntity = customPerEntity;
    this.maxCustomNames = maxCustomNames;
  }

  /** The registry with the limits of {@link MetricStoreLimits}. */
  static SeriesRegistry withDefaultLimits() {
    return withLimits(
        MetricStoreLimits.MAX_SERIES_TOTAL, MetricStoreLimits.MAX_HOST_AGENT_SERIES_PER_ENTITY);
  }

  /**
   * The registry with the limits of {@link MetricStoreLimits}, a total cap of {@code total} and
   * {@code hostAgentPerEntity} host agent series per host; the host agent may take half the total.
   */
  static SeriesRegistry withLimits(int total, int hostAgentPerEntity) {
    return withLimits(total, hostAgentPerEntity, MetricStoreLimits.MAX_CUSTOM_SERIES_PER_ENTITY);
  }

  /**
   * {@link #withLimits(int, int)} with {@code customPerEntity} {@code custom_*} series per host
   * ({@code argos.host-agent.max-custom-series-per-host}).
   */
  static SeriesRegistry withLimits(int total, int hostAgentPerEntity, int customPerEntity) {
    return new SeriesRegistry(
        MetricStoreLimits.MAX_SERIES_PER_ENTITY,
        MetricStoreLimits.MAX_SERIES_PER_NAME,
        total,
        MetricStoreLimits.MAX_NAMES,
        Math.max(1, (int) (total * MetricStoreLimits.HOST_AGENT_SHARE)),
        hostAgentPerEntity,
        customPerEntity,
        MetricStoreLimits.MAX_CUSTOM_NAMES);
  }

  /** Loads the stored names (at start). */
  void loadNames(List<NameRow> rows) {
    synchronized (lock) {
      for (NameRow r : rows) {
        if (names.putIfAbsent(r.name(), new NameInfo(kindOf(r.kind()), r.unit())) == null
            && MetricOrigins.isCustom(r.name())) {
          customNames++;
        }
      }
    }
  }

  /** Loads the stored active series (at start). */
  void loadActive(List<ActiveRow> rows) {
    synchronized (lock) {
      for (ActiveRow r : rows) {
        if (active.size() >= total) {
          return;
        }
        long seen = r.lastSeen().toEpochMilli();
        if (active.putIfAbsent(r.seriesId(), new Active(r.entityId(), r.name(), seen, seen))
            == null) {
          count(r.entityId(), r.name());
        }
      }
    }
  }

  /** The kind and unit of a name, or null for a name never written. */
  @Nullable NameInfo name(String name) {
    return names.get(name);
  }

  /**
   * Marks a known series as seen and returns true; false when the series is not active (the caller
   * then calls {@link #admit}).
   */
  boolean known(long seriesId, long nowMs) {
    Active a = active.get(seriesId);
    if (a == null) {
      return false;
    }
    if (nowMs > a.lastSeenMs) {
      a.lastSeenMs = nowMs;
    }
    return true;
  }

  /** {@link #admit(long, long, EntityKind, String, Map, MetricKind, String, long, long)} at now. */
  @Nullable DropReason admit(
      long seriesId,
      long entityId,
      @Nullable EntityKind entityKind,
      String name,
      Map<String, String> labels,
      MetricKind kind,
      @Nullable String unit,
      long nowMs) {
    return admit(seriesId, entityId, entityKind, name, labels, kind, unit, nowMs, nowMs);
  }

  /**
   * Admits a series that is not active: checks the name's kind, the name limit and the caps, then
   * counts it and queues its dictionary row.
   *
   * @param entityKind the entity's kind, or null when the entity catalog does not know the entity
   * @param nowMs the server clock (the active window)
   * @param pointMs the time of the point: {@code first_seen} of a new row, so a query of a past
   *     range finds the series by the times of its points ({@code last_seen} is the arrival, which
   *     the hourly persistence moves forward)
   * @return null when admitted, else the reason of the drop
   */
  @Nullable DropReason admit(
      long seriesId,
      long entityId,
      @Nullable EntityKind entityKind,
      String name,
      Map<String, String> labels,
      MetricKind kind,
      @Nullable String unit,
      long nowMs,
      long pointMs) {
    synchronized (lock) {
      Active existing = active.get(seriesId);
      if (existing != null) {
        existing.lastSeenMs = Math.max(existing.lastSeenMs, nowMs);
        return null;
      }
      NameInfo info = names.get(name);
      if (info != null && info.kind() != kind) {
        return DropReason.KIND_CONFLICT;
      }
      if (entityKind == null) {
        return DropReason.UNKNOWN_ENTITY;
      }
      if (info == null && names.size() >= maxNames) {
        return DropReason.NAME_LIMIT;
      }
      boolean custom = MetricOrigins.isCustom(name);
      if (info == null && custom && customNames >= maxCustomNames) {
        return DropReason.CUSTOM_NAME_LIMIT;
      }
      if (perEntityCount.getOrDefault(entityId, 0) >= perEntity) {
        return DropReason.CAP_ENTITY;
      }
      if (perNameCount.getOrDefault(name, 0) >= perName) {
        return DropReason.CAP_NAME;
      }
      if (active.size() >= total) {
        return DropReason.CAP_TOTAL;
      }
      if (MetricOrigins.HOST_AGENT.equals(MetricOrigins.of(name))) {
        if (perOriginCount.getOrDefault(MetricOrigins.HOST_AGENT, 0) >= hostAgentShare) {
          return DropReason.CAP_ORIGIN;
        }
        if (custom) {
          if (customPerEntityCount.getOrDefault(entityId, 0) >= customPerEntity) {
            return DropReason.CAP_CUSTOM_ENTITY;
          }
        } else if (hostAgentPerEntityCount.getOrDefault(entityId, 0) >= hostAgentPerEntity) {
          return DropReason.CAP_ORIGIN_ENTITY;
        }
      }
      if (info == null) {
        names.put(name, new NameInfo(kind, unit));
        pendingNames.add(new NameRow(name, wire(kind), unit));
        if (custom) {
          customNames++;
        }
      }
      active.put(seriesId, new Active(entityId, name, nowMs, nowMs));
      count(entityId, name);
      pendingSeries.add(
          new NewSeries(
              seriesId,
              entityId,
              entityKind.key(),
              name,
              labels,
              Instant.ofEpochMilli(Math.min(pointMs, nowMs)),
              Instant.ofEpochMilli(nowMs)));
      return null;
    }
  }

  /**
   * The dictionary rows to write: the new names (first) and series. The caller writes them and, on
   * a failure, gives them back with {@link #requeue}.
   */
  Pending drainPending() {
    synchronized (lock) {
      Pending p = new Pending(List.copyOf(pendingNames), List.copyOf(pendingSeries));
      pendingNames.clear();
      pendingSeries.clear();
      return p;
    }
  }

  /** Gives back rows whose write failed (they go first next time). */
  void requeue(Pending p) {
    synchronized (lock) {
      pendingNames.addAll(0, p.names());
      pendingSeries.addAll(0, p.series());
    }
  }

  /**
   * The active series whose {@code last_seen} advanced by at least {@code intervalMs} since it was
   * last persisted, marked as persisted at their current time.
   */
  List<Long> toPersist(long intervalMs) {
    List<Long> out = new ArrayList<>();
    for (Map.Entry<Long, Active> e : active.entrySet()) {
      Active a = e.getValue();
      long seen = a.lastSeenMs;
      if (seen - a.persistedMs >= intervalMs) {
        a.persistedMs = seen;
        out.add(e.getKey());
      }
    }
    return out;
  }

  /** Marks the given series as not persisted, so the next check writes them again. */
  void persistFailed(List<Long> seriesIds) {
    for (Long id : seriesIds) {
      Active a = active.get(id);
      if (a != null) {
        a.persistedMs = Long.MIN_VALUE / 2;
      }
    }
  }

  /** Removes the series not seen since {@code beforeMs} from the active set and the counts. */
  int expire(long beforeMs) {
    int removed = 0;
    synchronized (lock) {
      for (var it = active.entrySet().iterator(); it.hasNext(); ) {
        Map.Entry<Long, Active> e = it.next();
        Active a = e.getValue();
        if (a.lastSeenMs < beforeMs) {
          it.remove();
          decrement(perEntityCount, a.entityId);
          decrement(perNameCount, a.name);
          String origin = MetricOrigins.of(a.name);
          decrement(perOriginCount, origin);
          if (MetricOrigins.isCustom(a.name)) {
            decrement(customPerEntityCount, a.entityId);
          } else if (MetricOrigins.HOST_AGENT.equals(origin)) {
            decrement(hostAgentPerEntityCount, a.entityId);
          }
          removed++;
        }
      }
    }
    return removed;
  }

  /** Active series in all. */
  int activeCount() {
    return active.size();
  }

  /** Active series of an entity. */
  int activeOfEntity(long entityId) {
    synchronized (lock) {
      return perEntityCount.getOrDefault(entityId, 0);
    }
  }

  /** Active series of a name. */
  int activeOfName(String name) {
    synchronized (lock) {
      return perNameCount.getOrDefault(name, 0);
    }
  }

  /** Active series of an origin ({@link MetricOrigins}). */
  int activeOfOrigin(String origin) {
    synchronized (lock) {
      return perOriginCount.getOrDefault(origin, 0);
    }
  }

  /** Active series per origin (diagnostics and tests). */
  Map<String, Integer> activeByOrigin() {
    synchronized (lock) {
      return Map.copyOf(perOriginCount);
    }
  }

  /** Names known to the store. */
  int nameCount() {
    return names.size();
  }

  /** Whether {@code name} is a name of this store. */
  boolean hasName(String name) {
    return names.containsKey(name);
  }

  /** The entity of an active series, or null (tests). */
  @Nullable Long entityOf(long seriesId) {
    Active a = active.get(seriesId);
    return a == null ? null : a.entityId;
  }

  /** Counts a newly active series (lock held). */
  private void count(long entityId, String name) {
    perEntityCount.merge(entityId, 1, Integer::sum);
    perNameCount.merge(name, 1, Integer::sum);
    String origin = MetricOrigins.of(name);
    perOriginCount.merge(origin, 1, Integer::sum);
    if (MetricOrigins.isCustom(name)) {
      customPerEntityCount.merge(entityId, 1, Integer::sum);
    } else if (MetricOrigins.HOST_AGENT.equals(origin)) {
      hostAgentPerEntityCount.merge(entityId, 1, Integer::sum);
    }
  }

  /** Active {@code custom_*} series of an entity. */
  int activeCustomOfEntity(long entityId) {
    synchronized (lock) {
      return customPerEntityCount.getOrDefault(entityId, 0);
    }
  }

  /** Distinct {@code custom_*} names known. */
  int customNameCount() {
    synchronized (lock) {
      return customNames;
    }
  }

  private static <K> void decrement(Map<K, Integer> counts, K key) {
    counts.computeIfPresent(key, (k, v) -> v <= 1 ? null : v - 1);
  }

  static MetricKind kindOf(String wire) {
    return MetricKind.valueOf(wire.toUpperCase(Locale.ROOT));
  }

  static String wire(MetricKind kind) {
    return kind.name().toLowerCase(Locale.ROOT);
  }

  /**
   * Dictionary rows to write.
   *
   * @param names new names
   * @param series new series
   */
  record Pending(List<NameRow> names, List<NewSeries> series) {
    boolean isEmpty() {
      return names.isEmpty() && series.isEmpty();
    }
  }
}
