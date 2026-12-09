/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.entity;

import io.argos.server.entity.api.EntityKind;
import io.argos.server.metricstore.api.MetricTags;
import java.util.Map;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;

/**
 * Tag rules of the entity catalog (ADR-0011 C-288, C-295 (1)): keys {@code [a-z_][a-z0-9_]{0,31}}
 * ({@link MetricTags#KEY}), values 1 to {@value #MAX_VALUE_CHARS} characters without control
 * characters, at most {@value #MAX_TAGS} per entity and producer. The reserved keys ({@link
 * MetricTags#RESERVED}) are computed by the catalog and never taken from a producer or an operator.
 */
public final class EntityTagRules {

  /** Tags of one producer (and operator tags of one entity) at most (C-295 (1)). */
  public static final int MAX_TAGS = 32;

  /** Longest tag value. */
  public static final int MAX_VALUE_CHARS = 128;

  /** Why a producer tag was not kept. */
  public enum Dropped {
    /** The key breaks the key pattern. */
    INVALID_KEY,
    /** The value is empty, too long or holds a control character. */
    INVALID_VALUE,
    /** A reserved key (computed by the catalog). */
    RESERVED,
    /** Beyond {@value #MAX_TAGS} tags. */
    TOO_MANY
  }

  /** What {@link #clean} kept and how many it dropped. */
  public record Cleaned(Map<String, String> tags, Map<Dropped, Integer> dropped) {}

  private EntityTagRules() {}

  /** Whether {@code key} is a reserved (computed) key. */
  public static boolean reserved(String key) {
    return MetricTags.RESERVED.contains(key);
  }

  /**
   * Whether a producer may set the reserved {@code key} on an entity of {@code kind}: the SNMP
   * producer sets {@code device_vendor} and {@code device_type} of a network device (ADR-0011 C-307
   * (13) PD-2; the catalog computes {@code device}, {@code device_namespace} and {@code
   * interface}).
   */
  public static boolean producerReserved(EntityKind kind, String key) {
    return kind == EntityKind.NETWORK_DEVICE
        && ("device_vendor".equals(key) || "device_type".equals(key));
  }

  /** Whether {@code key} is a valid tag key. */
  public static boolean validKey(String key) {
    return key != null && MetricTags.KEY.matcher(key).matches();
  }

  /** Whether {@code value} is a valid tag value. */
  public static boolean validValue(String value) {
    if (value == null || value.isEmpty() || value.length() > MAX_VALUE_CHARS) {
      return false;
    }
    for (int i = 0; i < value.length(); i++) {
      if (Character.isISOControl(value.charAt(i))) {
        return false;
      }
    }
    return true;
  }

  /**
   * The tags of a producer that the catalog keeps: valid, not reserved, the first {@value
   * #MAX_TAGS} in key order.
   */
  public static Cleaned clean(Map<String, String> tags) {
    return clean(null, tags);
  }

  /**
   * As {@link #clean(Map)}, keeping the reserved keys a producer may set on {@code kind} ({@link
   * #producerReserved}).
   */
  public static Cleaned clean(@Nullable EntityKind kind, Map<String, String> tags) {
    TreeMap<String, String> kept = new TreeMap<>();
    Map<Dropped, Integer> dropped = new TreeMap<>();
    if (tags == null) {
      return new Cleaned(Map.of(), Map.of());
    }
    for (Map.Entry<String, String> e : new TreeMap<>(tags).entrySet()) {
      String key = e.getKey();
      Dropped why = null;
      if (!validKey(key)) {
        why = Dropped.INVALID_KEY;
      } else if (reserved(key) && (kind == null || !producerReserved(kind, key))) {
        why = Dropped.RESERVED;
      } else if (!validValue(e.getValue())) {
        why = Dropped.INVALID_VALUE;
      } else if (kept.size() >= MAX_TAGS) {
        why = Dropped.TOO_MANY;
      }
      if (why == null) {
        kept.put(key, e.getValue());
      } else {
        dropped.merge(why, 1, Integer::sum);
      }
    }
    return new Cleaned(Map.copyOf(kept), Map.copyOf(dropped));
  }
}
