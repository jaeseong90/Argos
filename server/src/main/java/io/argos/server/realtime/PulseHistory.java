/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.realtime;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The server memory ring of the {@code pulse} windows (ADR-0011 C-329 (4), {@code GET
 * /live/pulse}): per application the newest {@value #SECONDS} windows, at most {@value #MAX_APPS}
 * applications (a further one is not kept until another leaves; the bus forgets an application it
 * no longer tracks). After a server start the ring holds what was closed since then ({@link
 * #sinceMs}).
 *
 * <p>Memory: the elapsed lists of the instances are kept for the newest {@value
 * #ELAPSED_KEEP_SECONDS} windows of an application only (the console draws its bars from the newest
 * window; history is for the lines), so a ring entry is a few dozen bytes per instance.
 *
 * <p>Thread safety: synchronized (the periodic thread adds, request threads read).
 */
final class PulseHistory {

  /** Windows kept per application (10 minutes). */
  static final int SECONDS = 600;

  /** Applications with a ring at most (the realtime bus's {@code overview} bound). */
  static final int MAX_APPS = RealtimeBus.MAX_OVERVIEW_APPS;

  /** Newest windows of an application that keep their instances' elapsed lists. */
  static final int ELAPSED_KEEP_SECONDS = 10;

  /** A fixed ring of one application, oldest first. */
  private static final class Ring {
    final long[] endMs = new long[SECONDS];
    final PulsePayloads.App[] apps = new PulsePayloads.App[SECONDS];
    int start;
    int size;

    void add(long windowEndMs, PulsePayloads.App app) {
      if (size > 0 && endMs[index(size - 1)] >= windowEndMs) {
        return;
      }
      if (size == SECONDS) {
        start = (start + 1) % SECONDS;
        size--;
      }
      int at = index(size);
      endMs[at] = windowEndMs;
      apps[at] = app;
      size++;
      int old = size - 1 - ELAPSED_KEEP_SECONDS;
      if (old >= 0) {
        int i = index(old);
        apps[i] = apps[i].withoutElapsed();
      }
    }

    int index(int position) {
      return (start + position) % SECONDS;
    }
  }

  private final Map<Integer, Ring> rings = new HashMap<>();
  private long sinceMs = Long.MIN_VALUE;

  /** Adds the windows of one second ({@code apps} by application id). */
  synchronized void add(long windowEndMs, Map<Integer, PulsePayloads.App> apps) {
    if (sinceMs == Long.MIN_VALUE) {
      sinceMs = windowEndMs - 1000;
    }
    for (Map.Entry<Integer, PulsePayloads.App> e : apps.entrySet()) {
      Ring r = rings.get(e.getKey());
      if (r == null) {
        if (rings.size() >= MAX_APPS) {
          continue;
        }
        r = new Ring();
        rings.put(e.getKey(), r);
      }
      r.add(windowEndMs, e.getValue());
    }
  }

  /** Forgets the applications that are not in {@code keep}. */
  synchronized void retain(Collection<Integer> keep) {
    rings.keySet().retainAll(keep);
  }

  /**
   * The windows of {@code apps} whose end is after {@code fromMs}, oldest first; a window lists the
   * applications that have it, in the order of {@code apps}.
   */
  synchronized List<PulsePayloads.Pulse> windows(List<Integer> apps, long fromMs) {
    TreeMap<Long, List<PulsePayloads.App>> byEnd = new TreeMap<>();
    for (int app : apps) {
      Ring r = rings.get(app);
      if (r == null) {
        continue;
      }
      for (int p = 0; p < r.size; p++) {
        int i = r.index(p);
        if (r.endMs[i] > fromMs) {
          byEnd.computeIfAbsent(r.endMs[i], k -> new ArrayList<>()).add(r.apps[i]);
        }
      }
    }
    List<PulsePayloads.Pulse> out = new ArrayList<>(byEnd.size());
    byEnd.forEach((end, list) -> out.add(new PulsePayloads.Pulse(ServerFrames.time(end), list)));
    return out;
  }

  /**
   * The start of the first window this ring received (the server holds nothing older), {@code
   * Long.MIN_VALUE} before the first.
   */
  synchronized long sinceMs() {
    return sinceMs;
  }

  /** Applications with a ring. */
  synchronized int appCount() {
    return rings.size();
  }

  /** Windows held for an application. */
  synchronized int size(int appId) {
    Ring r = rings.get(appId);
    return r == null ? 0 : r.size;
  }
}
