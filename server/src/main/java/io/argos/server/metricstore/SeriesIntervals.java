/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.metricstore;

import io.argos.server.api.dashboard.TimeQueries;
import io.argos.server.storage.query.QueryParams;
import io.argos.server.storage.query.QueryRow;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The collection interval of stored series, the finest automatic step of a chart (ADR-0011 C-345
 * (2)): a host agent collects every 15 s, a check every 30 s, a Kafka poll, an SNMP item or a
 * CloudWatch metric at its configured interval, an OTLP or StatsD source at its own; buckets finer
 * than that are partly empty, and an empty bucket breaks the line (D-09, D-16: a gap is drawn as a
 * gap), so a 10 s step over 15 s points draws a dashed line.
 *
 * <p>Measured from the data, not configured: the 90th percentile of the spacing between consecutive
 * raw points ({@code sql/metricstore/interval.sql}) of at most {@value #MAX_SERIES} series over at
 * most the last {@link #WINDOW} of the range, remembered for {@link #TTL} per name and series (at
 * most {@value #MAX_ENTRIES} entries). Fewer than {@value #MIN_SPACINGS} spacings, or a failing
 * read, is no interval (the level's granularity stays the floor) and is not remembered.
 */
final class SeriesIntervals {

  private static final Logger LOG = LoggerFactory.getLogger(SeriesIntervals.class);

  /** Series read at most. */
  static final int MAX_SERIES = 50;

  /** The longest window read, at the end of the range. */
  static final Duration WINDOW = Duration.ofHours(6);

  /** How long a measured interval is reused. */
  static final Duration TTL = Duration.ofMinutes(5);

  /** Remembered intervals at most. */
  static final int MAX_ENTRIES = 512;

  /** Spacings needed to trust the measure. */
  static final int MIN_SPACINGS = 3;

  /** The largest interval taken into account. */
  static final Duration MAX_INTERVAL = Duration.ofDays(1);

  private final TimeQueries queries;
  private final Map<Key, Entry> cache =
      new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Key, Entry> eldest) {
          return size() > MAX_ENTRIES;
        }
      };

  SeriesIntervals(TimeQueries queries) {
    this.queries = queries;
  }

  private record Key(String name, List<Long> series) {}

  private record Entry(Duration interval, long atNanos) {}

  /**
   * The collection interval of series {@code keys} of {@code name} on {@code entities} at the end
   * of {@code [from, to)}, or null when it cannot be told.
   */
  @Nullable Duration of(
      String name, Collection<Long> entities, long[] keys, Instant from, Instant to) {
    if (keys.length == 0) {
      return null;
    }
    long[] series = Arrays.copyOf(keys, Math.min(keys.length, MAX_SERIES));
    Arrays.sort(series);
    Key key = new Key(name, Arrays.stream(series).boxed().toList());
    long now = System.nanoTime();
    synchronized (cache) {
      Entry e = cache.get(key);
      if (e != null && now - e.atNanos() < TTL.toNanos()) {
        return e.interval();
      }
    }
    Duration interval = measure(name, entities, series, from, to);
    if (interval != null) {
      // An unknown interval (new or sparse series, a failing read) is asked again next time.
      synchronized (cache) {
        cache.put(key, new Entry(interval, now));
      }
    }
    return interval;
  }

  private @Nullable Duration measure(
      String name, Collection<Long> entities, long[] series, Instant from, Instant to) {
    try {
      Instant now = queries.now();
      Instant end = to.isAfter(now) ? now : to;
      Instant start = end.minus(WINDOW).isAfter(from) ? end.minus(WINDOW) : from;
      if (!start.isBefore(end)) {
        return null;
      }
      QueryParams params =
          QueryParams.create()
              .uint64Array("entities", entities)
              .string("name", name)
              .uint64Array("keys", series)
              .dateTime("from", start)
              .dateTime("to", end);
      Iterator<QueryRow> rows = queries.run("metricstore/interval", params).iterator();
      if (!rows.hasNext()) {
        return null;
      }
      QueryRow row = rows.next();
      return interval(row.getLongOrNull("p90"), row.getLongOrNull("n"));
    } catch (RuntimeException e) {
      LOG.debug("Collection interval of {} unavailable: {}", name, e.getClass().getSimpleName());
      return null;
    }
  }

  /** The interval of a measure: the 90th percentile spacing when enough spacings were seen. */
  static @Nullable Duration interval(@Nullable Long p90Seconds, @Nullable Long spacings) {
    if (p90Seconds == null || spacings == null || spacings < MIN_SPACINGS || p90Seconds <= 0) {
      return null;
    }
    Duration d = Duration.ofSeconds(p90Seconds);
    return d.compareTo(MAX_INTERVAL) > 0 ? MAX_INTERVAL : d;
  }
}
