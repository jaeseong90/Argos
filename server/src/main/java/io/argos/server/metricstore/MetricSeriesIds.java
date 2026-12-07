/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.metricstore;

import io.argos.server.ingest.hash.Xxh3;
import java.util.Map;
import java.util.TreeMap;

/**
 * Series ids of the generic metric store (ADR-0011 C-290, 13 §3.8): {@code xxh3_64} of {@code
 * "<entity id unsigned>|<name>|<k1>=<v1>|<k2>=<v2>..."} with the labels sorted by key, so every
 * producer gives the same series the same id without a dictionary round trip (as the entity ids,
 * DSN-02-10). Keys cannot contain {@code |} or {@code =} ({@code MetricTags.KEY}); a value may, so
 * the value's length goes in front of it to keep the text unambiguous.
 */
public final class MetricSeriesIds {

  private MetricSeriesIds() {}

  /** The id of a series. */
  public static long of(long entityId, String name, Map<String, String> labels) {
    return Xxh3.hash64(canonical(entityId, name, labels));
  }

  /** The hashed text (tests and diagnostics). */
  static String canonical(long entityId, String name, Map<String, String> labels) {
    StringBuilder sb = new StringBuilder(64);
    sb.append(Long.toUnsignedString(entityId)).append('|').append(name);
    Map<String, String> sorted = labels instanceof TreeMap ? labels : new TreeMap<>(labels);
    for (Map.Entry<String, String> e : sorted.entrySet()) {
      String v = e.getValue();
      sb.append('|').append(e.getKey()).append('=').append(v.length()).append(':').append(v);
    }
    return sb.toString();
  }
}
