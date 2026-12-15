/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.metricstore;

import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.metricstore.api.MetricTags;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The checks of one point before the metric store looks at its series (12 §3.11): name, labels,
 * unit, value and time. A failed check names a drop reason ({@link DropReason}); the point is
 * dropped and counted, never thrown back at the producer.
 */
final class PointValidation {

  /** A unit: {@code ms}, {@code bytes}, {@code percent}, {@code 1}, {@code req/s} ... */
  static final Pattern UNIT = Pattern.compile("[A-Za-z0-9_%/.]{1," + 32 + "}");

  private PointValidation() {}

  /**
   * The reason the point is invalid, or null when it may be stored.
   *
   * @param now the server clock
   */
  static DropReason check(MetricPoint p, Instant now) {
    if (!MetricTags.NAME.matcher(p.name()).matches()) {
      return DropReason.INVALID_NAME;
    }
    Map<String, String> labels = p.labels();
    if (labels.size() > MetricTags.MAX_LABELS) {
      return DropReason.INVALID_LABEL;
    }
    for (Map.Entry<String, String> e : labels.entrySet()) {
      String key = e.getKey();
      String value = e.getValue();
      if (key == null
          || !MetricTags.KEY.matcher(key).matches()
          || MetricTags.RESERVED.contains(key)
          || value == null
          || value.isEmpty()
          || value.length() > MetricTags.MAX_VALUE_LENGTH
          || hasControl(value)) {
        return DropReason.INVALID_LABEL;
      }
    }
    if (p.unit() != null && !UNIT.matcher(p.unit()).matches()) {
      return DropReason.INVALID_UNIT;
    }
    if (!Double.isFinite(p.value())) {
      return DropReason.INVALID_VALUE;
    }
    Instant ts = p.ts();
    if (ts.isBefore(now.minus(MetricStoreLimits.MAX_POINT_AGE))
        || ts.isAfter(now.plus(MetricStoreLimits.MAX_POINT_FUTURE))) {
      return DropReason.INVALID_TIMESTAMP;
    }
    if (p.entityId() == 0) {
      return DropReason.UNKNOWN_ENTITY;
    }
    return null;
  }

  /** Whether {@code s} has a control character (labels are one-line text). */
  static boolean hasControl(String s) {
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c < 0x20 || c == 0x7f || (c >= 0x80 && c < 0xa0) || c == 0x2028 || c == 0x2029) {
        return true;
      }
    }
    return false;
  }

  /** Why a point was not stored: the {@code reason} label of the drop counter. */
  enum DropReason {
    INVALID_NAME(false),
    INVALID_LABEL(false),
    INVALID_UNIT(false),
    INVALID_VALUE(false),
    INVALID_TIMESTAMP(false),
    UNKNOWN_ENTITY(false),
    /** The name exists with the other kind (the first point of a name decides). */
    KIND_CONFLICT(false),
    /** The name is an agent metric served by the read adapter (C-291). */
    APM_NAME(false),
    /** Too many metric names. */
    NAME_LIMIT(true),
    CAP_ENTITY(true),
    CAP_NAME(true),
    CAP_TOTAL(true),
    /** The series' origin holds its share of the total (ADR-0011 C-339 (3)). */
    CAP_ORIGIN(true),
    /** The host entity holds its host agent series cap (ADR-0011 C-339 (3)). */
    CAP_ORIGIN_ENTITY(true),
    /** The host entity holds its custom series cap (ADR-0011 C-343 (3)). */
    CAP_CUSTOM_ENTITY(true),
    /** Too many distinct {@code custom_*} names (ADR-0011 C-343 (3)). */
    CUSTOM_NAME_LIMIT(true),
    /** The writer's buffer is full (ClickHouse slow or down for long). */
    QUEUE_FULL(false),
    /** The series dictionary could not be read from PostgreSQL. */
    STORE_UNAVAILABLE(false),
    /** ClickHouse refused the block after every retry. */
    WRITE_FAILED(false);

    private final boolean cap;

    DropReason(boolean cap) {
      this.cap = cap;
    }

    /** Whether the reason is a cardinality cap ({@code droppedByCap}). */
    boolean cap() {
      return cap;
    }

    /** Whether the producer's point was invalid ({@code droppedInvalid}). */
    boolean invalid() {
      return !cap && this != QUEUE_FULL && this != WRITE_FAILED && this != STORE_UNAVAILABLE;
    }

    /** The counter label. */
    String label() {
      return name().toLowerCase(Locale.ROOT);
    }
  }
}
