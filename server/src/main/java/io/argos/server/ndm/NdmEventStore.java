/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm;

import io.argos.server.integrations.spi.snmp.NdmEvent;
import io.argos.server.integrations.spi.snmp.NdmSink;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import org.jspecify.annotations.Nullable;

/**
 * Device and interface state events (docs/24 section 9.3). With a writer (the server) every event
 * goes to ClickHouse {@code ndm_event} (CH V010, 90 days) and the API reads that table ({@code
 * sql/ndm/events.sql}); the newest {@value #PER_DEVICE} events of each device and {@value #TOTAL}
 * in all also stay in memory, which is what {@link #query} reads without a writer (unit tests).
 * Thread-safe.
 */
public final class NdmEventStore implements NdmSink {

  /** Events kept per device in memory. */
  public static final int PER_DEVICE = 500;

  /** Events kept in memory in all. */
  public static final int TOTAL = 200_000;

  private final @Nullable NdmEventWriter writer;
  private final Map<Long, Deque<NdmEvent>> byDevice = new HashMap<>();
  private final LongAdder dropped = new LongAdder();
  private int size;

  /** A memory-only store (tests). */
  public NdmEventStore() {
    this(null);
  }

  /** A store that also writes every event through {@code writer}. */
  public NdmEventStore(@Nullable NdmEventWriter writer) {
    this.writer = writer;
  }

  /** Whether events are stored in ClickHouse (the API then reads {@code ndm_event}). */
  public boolean stored() {
    return writer != null;
  }

  @Override
  public void event(NdmEvent event) {
    if (event == null) {
      return;
    }
    NdmEventWriter w = writer;
    if (w != null) {
      w.add(event);
    }
    remember(event);
  }

  private synchronized void remember(NdmEvent event) {
    if (size >= TOTAL) {
      dropped.increment();
      return;
    }
    Deque<NdmEvent> q = byDevice.computeIfAbsent(event.deviceEntityId(), k -> new ArrayDeque<>());
    q.addLast(event);
    size++;
    while (q.size() > PER_DEVICE) {
      q.removeFirst();
      size--;
    }
  }

  /**
   * The events of a device in [from, to) kept in memory, newest first, at most {@code limit}.
   *
   * @param interfaceEntityId only this interface's events when not 0
   */
  public synchronized List<NdmEvent> query(
      long deviceEntityId, long interfaceEntityId, Instant from, Instant to, int limit) {
    Deque<NdmEvent> q = byDevice.get(deviceEntityId);
    List<NdmEvent> out = new ArrayList<>();
    if (q == null) {
      return out;
    }
    Iterator<NdmEvent> it = q.descendingIterator();
    while (it.hasNext() && out.size() < limit) {
      NdmEvent e = it.next();
      if (e.ts().isBefore(from) || !e.ts().isBefore(to)) {
        continue;
      }
      if (interfaceEntityId != 0 && e.interfaceEntityId() != interfaceEntityId) {
        continue;
      }
      out.add(e);
    }
    return out;
  }

  /** Forgets a deleted device in memory (its ClickHouse rows age out with the TTL). */
  public synchronized void forget(long deviceEntityId) {
    Deque<NdmEvent> q = byDevice.remove(deviceEntityId);
    if (q != null) {
      size -= q.size();
    }
  }

  /** Events not kept in memory because it was full. */
  public long dropped() {
    return dropped.sum();
  }
}
