/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.metric;

import io.argos.proto.v1.Heartbeat;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The liveness signals of the heartbeat (10 §20.3, 11 §4.2 {@code Heartbeat} 10 to 14, ADR-0011
 * C-320): the longest and the summed stop-the-world GC pauses (D-25 pause collectors only), the
 * heap usage right after the last GC and the longest delay of the {@code argos-watch} 1-second
 * tick, each since the previous heartbeat; and the "stall ended" trigger of an early heartbeat.
 *
 * <p>Writers: the JVM's GC notification thread ({@link #gcPause}, {@link #heapAfterGc}, from {@link
 * GcEvents}, whose listener is installed whatever {@code metrics.gc-events.enabled} says) and
 * {@code argos-watch} ({@link #tickDelay}). Reader: {@code argos-io} ({@link #fill} takes and
 * resets). A few atomic updates per GC; never blocks, never throws, no allocation on the update
 * paths.
 *
 * <p>Early heartbeat: a single pause of at least {@value #EARLY_PAUSE_MS} ms or a tick delay of at
 * least {@value #EARLY_STALL_MS} ms runs the {@link #earlyTrigger} (the transport queues a
 * heartbeat with {@code early = true} on its event loop; the caller never waits), at most once per
 * {@value #EARLY_MIN_INTERVAL_MS} ms.
 */
public final class LivenessSignals {

  /** A GC pause from this long on ends with an early heartbeat (ms). */
  public static final long EARLY_PAUSE_MS = 1_000;

  /** A watch tick delay from this long on ends with an early heartbeat (ms). */
  public static final long EARLY_STALL_MS = 2_000;

  /** Early heartbeats are at least this far apart (ms). */
  public static final long EARLY_MIN_INTERVAL_MS = 1_000;

  private static final LivenessSignals INSTANCE = new LivenessSignals(SystemClock.INSTANCE);

  /** A millisecond clock (tests inject one). */
  public interface Clock {
    long millis();
  }

  private enum SystemClock implements Clock {
    INSTANCE;

    @Override
    public long millis() {
      return System.currentTimeMillis();
    }
  }

  private final Clock clock;
  private final AtomicLong pauseMax = new AtomicLong();
  private final AtomicLong pauseTotal = new AtomicLong();
  private final AtomicLong stallMax = new AtomicLong();
  private final AtomicLong lastEarlyMs = new AtomicLong(Long.MIN_VALUE / 2);
  private volatile int heapAfterGcPermille;
  private volatile Runnable earlyTrigger;

  /** Signals on {@code clock} (tests); the agent uses {@link #get()}. */
  public LivenessSignals(Clock clock) {
    this.clock = clock;
  }

  /** The signals of this agent. */
  public static LivenessSignals get() {
    return INSTANCE;
  }

  /** Sets what runs for an early heartbeat (the transport, once per session client). */
  public void earlyTrigger(Runnable trigger) {
    earlyTrigger = trigger;
  }

  /** A stop-the-world GC pause of {@code durationMs} ended (GC notification thread). */
  public void gcPause(long durationMs) {
    if (durationMs <= 0) {
      return;
    }
    max(pauseMax, durationMs);
    pauseTotal.addAndGet(durationMs);
    if (durationMs >= EARLY_PAUSE_MS) {
      early();
    }
  }

  /**
   * The heap after a GC: {@code usedBytes} of {@code maxBytes} (GC notification thread); ignored
   * when the maximum is unknown.
   */
  public void heapAfterGc(long usedBytes, long maxBytes) {
    if (maxBytes <= 0 || maxBytes == Long.MAX_VALUE || usedBytes < 0) {
      return;
    }
    long permille = (long) Math.ceil(usedBytes * 1000.0 / maxBytes);
    heapAfterGcPermille = (int) Math.max(1, Math.min(1000, permille));
  }

  /** The {@code argos-watch} tick ran {@code lateMs} after it was due ({@code argos-watch}). */
  public void tickDelay(long lateMs) {
    if (lateMs <= 0) {
      return;
    }
    max(stallMax, lateMs);
    if (lateMs >= EARLY_STALL_MS) {
      early();
    }
  }

  /**
   * Puts the signals since the previous heartbeat into {@code heartbeat} and starts over (the heap
   * value stays until the next GC); {@code early} marks a heartbeat sent for a stall that ended.
   */
  public Heartbeat.Builder fill(Heartbeat.Builder heartbeat, boolean early) {
    return heartbeat
        .setGcPauseMaxMs(u32(pauseMax.getAndSet(0)))
        .setGcPauseTotalMs(u32(pauseTotal.getAndSet(0)))
        .setHeapAfterGcPermille(heapAfterGcPermille)
        .setStallMaxMs(u32(stallMax.getAndSet(0)))
        .setEarly(early);
  }

  private void early() {
    Runnable trigger = earlyTrigger;
    if (trigger == null) {
      return;
    }
    long now = clock.millis();
    long last = lastEarlyMs.get();
    if (now - last < EARLY_MIN_INTERVAL_MS || !lastEarlyMs.compareAndSet(last, now)) {
      return;
    }
    try {
      trigger.run();
    } catch (RuntimeException ignored) {
      // The transport is stopping: the next periodic heartbeat carries the values.
    }
  }

  private static void max(AtomicLong target, long value) {
    long current;
    do {
      current = target.get();
      if (value <= current) {
        return;
      }
    } while (!target.compareAndSet(current, value));
  }

  private static int u32(long value) {
    return (int) Math.min(0xFFFF_FFFFL, Math.max(0L, value));
  }
}
