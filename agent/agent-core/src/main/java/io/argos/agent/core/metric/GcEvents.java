/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.metric;

import com.sun.management.GarbageCollectionNotificationInfo;
import com.sun.management.GcInfo;
import io.argos.agent.core.log.AgentLogger;
import io.argos.agent.core.transport.Utf8;
import io.argos.proto.ProtocolLimits;
import io.argos.proto.v1.GcEvent;
import io.argos.proto.v1.GcPoolUsage;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import javax.management.Notification;
import javax.management.NotificationEmitter;
import javax.management.NotificationListener;
import javax.management.openmbean.CompositeData;

/**
 * GC events (ADR-0010 C-282 (1), 10 §11.2): one {@link GcEvent} per garbage collection the JVM
 * notifies ({@code GarbageCollectionNotificationInfo}).
 *
 * <p>Threads. {@link #handleNotification} runs on the JVM's notification thread (the HotSpot
 * service or notification thread, never an application thread): it maps the notification into one
 * {@code GcEvent} and hands it to a lock-free queue bounded at {@value #QUEUE_CAPACITY}; a full
 * queue drops the event and counts it. It never blocks and never throws. Everything else runs on
 * {@code argos-metrics}: {@link #install} (first collection, never premain), {@link #drain} at each
 * metric collection, where {@link GcEventSelector} applies the cap of {@value
 * GcEventSelector#MAX_PER_MINUTE} events an instance and minute.
 *
 * <p>The D-25 classification of the collector bean ({@link GcNameMapper}) is reused: {@code gc},
 * {@code gc_type} and whether its time is pause time. A JVM whose collector beans send no
 * notifications (no {@code NotificationEmitter}, or no {@code com.sun.management} GC notification
 * class) has no GC events: {@link #install} returns false with one INFO line and the GC metrics
 * stay as they are.
 *
 * <p>Off ({@code metrics.gc-events.enabled: false}): no event is queued (not counted) and the queue
 * is emptied at the next collection. The listener is installed either way: every notification also
 * feeds the heartbeat's liveness signals ({@link LivenessSignals}: pause length of the D-25 pause
 * collectors and the heap after GC, 10 §20.3, ADR-0011 C-320), which do not depend on that setting.
 */
public final class GcEvents implements NotificationListener {
  /** Events waiting for the next collection at most (about 25 s at 20 collections a second). */
  static final int QUEUE_CAPACITY = 512;

  /** Heap pools of one event at most (the ones with the most used bytes before it). */
  static final int MAX_POOLS = ProtocolLimits.MAX_GC_EVENT_POOLS;

  /** Collector beans followed at most. */
  static final int MAX_COLLECTORS = 16;

  /** Self metric of the events not sent (queue full or over the minute cap). */
  public static final String DROPPED = "argos_agent_gc_events_dropped_total";

  private final ConcurrentLinkedQueue<GcEvent> queue = new ConcurrentLinkedQueue<GcEvent>();
  private final AtomicInteger queued = new AtomicInteger();
  private final AtomicLong dropped = new AtomicLong();
  private final AtomicLong mapFailures = new AtomicLong();
  private final GcEventSelector selector = new GcEventSelector();
  private final GcNameMapper names;
  private final LivenessSignals signals;
  private volatile long maxHeapBytes = -1;
  private volatile boolean enabled = true;
  private volatile boolean installed;
  private volatile Set<String> heapPools = Collections.<String>emptySet();
  private volatile long jvmStartMs;
  private boolean unavailable;
  private final List<NotificationEmitter> emitters = new ArrayList<NotificationEmitter>();

  /** A recorder that maps collector names with {@code names} (its unknown-name WARN). */
  public GcEvents(GcNameMapper names) {
    this(names, LivenessSignals.get());
  }

  /** A recorder that also feeds {@code signals} (null: none; tests). */
  GcEvents(GcNameMapper names, LivenessSignals signals) {
    this.names = names == null ? new GcNameMapper() : names;
    this.signals = signals;
  }

  /** Turns the events on or off (the configuration in force at each collection). */
  public void enabled(boolean value) {
    enabled = value;
  }

  /** True once a listener is registered. */
  public boolean installed() {
    return installed;
  }

  /** True when the JVM sends no GC notifications ({@link #install} gave up). */
  public boolean unavailable() {
    return unavailable;
  }

  /**
   * Registers this listener on every collector bean that sends notifications; reads the heap pool
   * names and the JVM start time. Idempotent. False (one INFO line) when the JVM has no GC
   * notifications. Metrics thread only; never throws.
   */
  public boolean install() {
    if (installed) {
      return true;
    }
    if (unavailable) {
      return false;
    }
    try {
      // Resolves the com.sun.management notification classes (the constant alone is inlined): a
      // JVM without them has no GC events (LinkageError below).
      if (GarbageCollectionNotificationInfo.class.getName().isEmpty()
          || GcInfo.class.getName().isEmpty()) {
        return giveUp();
      }
      Set<String> heap = new HashSet<String>();
      for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
        if (pool.getType() == MemoryType.HEAP) {
          heap.add(pool.getName());
        }
      }
      heapPools = Collections.unmodifiableSet(heap);
      jvmStartMs = ManagementFactory.getRuntimeMXBean().getStartTime();
      maxHeapBytes = Runtime.getRuntime().maxMemory();
      int count = 0;
      for (GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans()) {
        if (count >= MAX_COLLECTORS) {
          break;
        }
        if (bean instanceof NotificationEmitter) {
          NotificationEmitter emitter = (NotificationEmitter) bean;
          emitter.addNotificationListener(this, null, null);
          emitters.add(emitter);
          count++;
        }
      }
      if (count == 0) {
        return giveUp();
      }
      installed = true;
      return true;
    } catch (LinkageError e) {
      return giveUp();
    } catch (RuntimeException e) {
      return giveUp();
    }
  }

  private boolean giveUp() {
    unavailable = true;
    AgentLogger.info(
        "GC events are off: this JVM sends no garbage collection notifications (GC metrics are"
            + " unchanged)");
    return false;
  }

  /** Removes the listeners (tests, agent shutdown). Never throws. */
  public void uninstall() {
    for (NotificationEmitter emitter : emitters) {
      try {
        emitter.removeNotificationListener(this);
      } catch (Exception ignored) {
        // Already gone.
      }
    }
    emitters.clear();
    installed = false;
  }

  /**
   * One notification (the JVM's notification thread): mapped and queued, or dropped and counted
   * when the queue is full. Never blocks, never throws.
   */
  @Override
  public void handleNotification(Notification notification, Object handback) {
    if (notification == null) {
      return;
    }
    try {
      if (!GarbageCollectionNotificationInfo.GARBAGE_COLLECTION_NOTIFICATION.equals(
          notification.getType())) {
        return;
      }
      Object data = notification.getUserData();
      if (!(data instanceof CompositeData)) {
        return;
      }
      GarbageCollectionNotificationInfo info =
          GarbageCollectionNotificationInfo.from((CompositeData) data);
      GcInfo gc = info.getGcInfo();
      if (gc != null) {
        liveness(nz(info.getGcName()), gc.getDuration(), gc.getMemoryUsageAfterGc());
      }
      if (!enabled) {
        return;
      }
      offer(map(info));
    } catch (Throwable t) {
      mapFailures.incrementAndGet();
    }
  }

  /**
   * Feeds the liveness signals of one collection (10 §20.3): its length when {@code collector} is a
   * pause collector (D-25), and the heap used after it over the JVM's maximum heap.
   */
  void liveness(String collector, long durationMs, Map<String, MemoryUsage> after) {
    LivenessSignals s = signals;
    if (s == null) {
      return;
    }
    if (names.map(collector).pause()) {
      s.gcPause(durationMs);
    }
    if (after != null) {
      long used = 0;
      Set<String> heap = heapPools;
      for (Map.Entry<String, MemoryUsage> e : after.entrySet()) {
        if (e.getKey() != null && heap.contains(e.getKey()) && e.getValue() != null) {
          used += Math.max(0L, e.getValue().getUsed());
        }
      }
      if (!heap.isEmpty()) {
        s.heapAfterGc(used, maxHeapBytes);
      }
    }
  }

  /** The maximum heap used for the heap-after-GC share (tests). */
  void maxHeapBytes(long value) {
    maxHeapBytes = value;
  }

  /** Queues {@code event}, or counts it as dropped when {@value #QUEUE_CAPACITY} are waiting. */
  void offer(GcEvent event) {
    if (event == null) {
      return;
    }
    if (queued.incrementAndGet() > QUEUE_CAPACITY) {
      queued.decrementAndGet();
      dropped.incrementAndGet();
      return;
    }
    queue.offer(event);
  }

  /** The event of one notification. */
  GcEvent map(GarbageCollectionNotificationInfo info) {
    GcInfo gc = info.getGcInfo();
    String collector = nz(info.getGcName());
    String action = nz(info.getGcAction());
    return event(
        collector,
        action,
        nz(info.getGcCause()),
        gc == null ? jvmStartMs : jvmStartMs + gc.getStartTime(),
        gc == null ? 0L : gc.getDuration(),
        gc == null ? 0L : gc.getId(),
        gc == null ? null : gc.getMemoryUsageBeforeGc(),
        gc == null ? null : gc.getMemoryUsageAfterGc());
  }

  /**
   * The event of a collection: the D-25 labels of {@code collector}, the heap totals over the heap
   * pools ({@link #heapPools}) and the {@value #MAX_POOLS} heap pools with the most used bytes
   * before it.
   */
  GcEvent event(
      String collector,
      String action,
      String cause,
      long startMs,
      long durationMs,
      long gcId,
      Map<String, MemoryUsage> before,
      Map<String, MemoryUsage> after) {
    GcNameMapper.Mapping m = names.map(collector);
    long heapBefore = 0;
    long heapAfter = 0;
    List<GcPoolUsage> pools = new ArrayList<GcPoolUsage>();
    Set<String> heap = heapPools;
    if (before != null) {
      for (Map.Entry<String, MemoryUsage> e : before.entrySet()) {
        String pool = e.getKey();
        if (pool == null || !heap.contains(pool) || e.getValue() == null) {
          continue;
        }
        long b = Math.max(0L, e.getValue().getUsed());
        MemoryUsage a = after == null ? null : after.get(pool);
        long aft = a == null ? b : Math.max(0L, a.getUsed());
        heapBefore += b;
        heapAfter += aft;
        pools.add(
            GcPoolUsage.newBuilder()
                .setName(Utf8.cut(pool, ProtocolLimits.MAX_GC_NAME_BYTES))
                .setBeforeBytes(b)
                .setAfterBytes(aft)
                .build());
      }
    }
    Collections.sort(pools, GcEvents::byBeforeDescending);
    if (pools.size() > MAX_POOLS) {
      pools = new ArrayList<GcPoolUsage>(pools.subList(0, MAX_POOLS));
    }
    boolean major =
        action.toLowerCase(java.util.Locale.ROOT).contains("major") || "old".equals(m.gcType());
    return GcEvent.newBuilder()
        .setStartMs(startMs)
        .setDurationMs((int) Math.max(0L, Math.min(Integer.MAX_VALUE, durationMs)))
        .setCollector(Utf8.cut(collector, ProtocolLimits.MAX_GC_NAME_BYTES))
        .setGc(Utf8.cut(m.gc(), ProtocolLimits.MAX_GC_NAME_BYTES))
        .setGcType(Utf8.cut(m.gcType(), ProtocolLimits.MAX_GC_NAME_BYTES))
        .setPause(m.pause())
        .setAction(Utf8.cut(action, ProtocolLimits.MAX_GC_NAME_BYTES))
        .setCause(Utf8.cut(cause, ProtocolLimits.MAX_GC_CAUSE_BYTES))
        .setMajor(major)
        .setHeapBeforeBytes(heapBefore)
        .setHeapAfterBytes(heapAfter)
        .addAllPools(pools)
        .setGcId(Math.max(0L, gcId))
        .build();
  }

  private static int byBeforeDescending(GcPoolUsage a, GcPoolUsage b) {
    int c = Long.compare(b.getBeforeBytes(), a.getBeforeBytes());
    return c != 0 ? c : a.getName().compareTo(b.getName());
  }

  /** The heap pool names (tests). */
  void heapPools(Set<String> names) {
    heapPools = Collections.unmodifiableSet(new HashSet<String>(names));
  }

  /**
   * The events to send with the batch of grid point {@code gridTsMs}: what waited since the last
   * collection, after the minute cap ({@link GcEventSelector}); the rest is counted as dropped.
   * Off: the queue is emptied and nothing is sent. Metrics thread only.
   *
   * @param intervalMs the metric interval ({@code metrics.interval-seconds})
   */
  public List<GcEvent> drain(long gridTsMs, long intervalMs) {
    List<GcEvent> waiting = new ArrayList<GcEvent>();
    GcEvent e;
    while (waiting.size() < QUEUE_CAPACITY && (e = queue.poll()) != null) {
      queued.decrementAndGet();
      waiting.add(e);
    }
    if (!enabled) {
      return new ArrayList<GcEvent>(0);
    }
    List<GcEvent> selected = selector.select(waiting, gridTsMs, intervalMs);
    dropped.addAndGet(waiting.size() - selected.size());
    return selected;
  }

  /** Events not sent since the start: queue full or over the minute cap. */
  public long dropped() {
    return dropped.get();
  }

  /** Notifications that could not be mapped (tests). */
  long mapFailures() {
    return mapFailures.get();
  }

  private static String nz(String s) {
    return s == null ? "" : s;
  }
}
