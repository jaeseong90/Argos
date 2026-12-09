/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.trap;

import java.net.InetAddress;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The sources of unmatched notifications (docs/24 section 8.4, admin only): count, last trap OID
 * and last time per source, at most {@link TrapLimits#UNMATCHED_SOURCES} sources (least recently
 * seen forgotten first). Memory only: a restart starts again.
 */
public final class UnmatchedSources {

  /**
   * One source.
   *
   * @param source the UDP source
   * @param count notifications since start (or since it was forgotten)
   * @param lastSeen the last notification
   * @param lastTrapOid the OID of the last notification
   * @param rewritten whether the source is the container gateway
   */
  public record Source(
      InetAddress source, long count, Instant lastSeen, String lastTrapOid, boolean rewritten) {}

  private final int max;
  private final Map<InetAddress, Source> sources;

  /** At most {@link TrapLimits#UNMATCHED_SOURCES}. */
  public UnmatchedSources() {
    this(TrapLimits.UNMATCHED_SOURCES);
  }

  UnmatchedSources(int max) {
    this.max = max;
    this.sources = new LinkedHashMap<>(64, 0.75f, true);
  }

  /** Counts one unmatched notification. */
  public synchronized void add(InetAddress source, Instant at, String trapOid, boolean rewritten) {
    Source s = sources.get(source);
    long n = s == null ? 1 : s.count() + 1;
    sources.put(source, new Source(source, n, at, trapOid, rewritten));
    if (sources.size() > max) {
      InetAddress eldest = sources.keySet().iterator().next();
      sources.remove(eldest);
    }
  }

  /** The {@code limit} sources with the most notifications. */
  public synchronized List<Source> top(int limit) {
    List<Source> all = new ArrayList<>(sources.values());
    all.sort(
        Comparator.comparingLong(Source::count)
            .reversed()
            .thenComparing(Source::lastSeen, Comparator.reverseOrder()));
    return all.size() > limit ? List.copyOf(all.subList(0, limit)) : List.copyOf(all);
  }

  /** Sources counted now. */
  public synchronized int size() {
    return sources.size();
  }
}
