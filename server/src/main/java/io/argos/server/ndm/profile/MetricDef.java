/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.profile;

import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.metricstore.api.MetricKind;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;

/**
 * One metric definition of a profile (docs/24 section 4.1, {@code metrics[]}).
 *
 * @param name the metric name ({@code snmp_...})
 * @param source the MIB object name (attribution only; the engine never reads it)
 * @param ref a public reference URL, or null
 * @param scalar the scalar instance OID, or null for a table metric
 * @param table the table OID, or null for a scalar
 * @param column the value column, or null for a scalar
 * @param kind gauge or counter
 * @param unit the unit, or null
 * @param scale the multiplier (1 by default)
 * @param offset the addend (0 by default)
 * @param scaleColumn a same-index column the value is multiplied by, or null
 * @param filter the row filter, or null
 * @param statusMap raw value text to {@code ok|warning|critical|unknown|absent}, empty if none
 * @param valueMap raw value text (or {@code default}) to a number, empty if none
 * @param transform the built-in transform, or null
 * @param percentOf the {@code percent_of} columns, or null
 * @param difference the {@code difference} columns, or null
 * @param downAfterUp the {@code down_after_up} parameters, or null
 * @param labels label key to its source, in key order
 * @param origin the profile that declared it (after inheritance)
 */
public record MetricDef(
    String name,
    String source,
    @Nullable String ref,
    @Nullable Oid scalar,
    @Nullable Oid table,
    @Nullable Oid column,
    MetricKind kind,
    @Nullable String unit,
    double scale,
    double offset,
    @Nullable Oid scaleColumn,
    @Nullable Filter filter,
    Map<String, String> statusMap,
    Map<String, Double> valueMap,
    @Nullable Transform transform,
    @Nullable PercentOf percentOf,
    @Nullable Difference difference,
    @Nullable DownAfterUp downAfterUp,
    Map<String, LabelDef> labels,
    String origin) {

  /** Copies the maps. */
  public MetricDef {
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(kind, "kind");
    statusMap = Map.copyOf(statusMap);
    valueMap = Map.copyOf(valueMap);
    labels = java.util.Collections.unmodifiableMap(new TreeMap<>(labels));
  }

  /** Whether it reads a table (else a scalar). */
  public boolean isTable() {
    return table != null;
  }

  /** The same definition attributed to {@code profile}. */
  MetricDef withOrigin(String profile) {
    return new MetricDef(
        name,
        source,
        ref,
        scalar,
        table,
        column,
        kind,
        unit,
        scale,
        offset,
        scaleColumn,
        filter,
        statusMap,
        valueMap,
        transform,
        percentOf,
        difference,
        downAfterUp,
        labels,
        profile);
  }

  /** The key that decides which inherited definition a child overrides: name and label keys. */
  String overrideKey() {
    StringBuilder key = new StringBuilder(name);
    for (Map.Entry<String, LabelDef> l : labels.entrySet()) {
      // Constant label values are part of the key: {fan=system} and {fan=cpu} coexist.
      key.append('|').append(l.getKey());
      if (l.getValue().value() != null) {
        key.append('=').append(l.getValue().value());
      }
    }
    return key.toString();
  }

  /** Every column OID the definition reads (value, filter, scale, transform and label columns). */
  public List<Oid> columns() {
    java.util.LinkedHashSet<Oid> out = new java.util.LinkedHashSet<>();
    if (column != null) {
      out.add(column);
    }
    if (scaleColumn != null) {
      out.add(scaleColumn);
    }
    if (filter != null) {
      out.add(filter.column());
    }
    if (percentOf != null) {
      if (percentOf.total() != null) {
        out.add(percentOf.total());
      }
      if (percentOf.used() != null) {
        out.add(percentOf.used());
      }
      if (percentOf.free() != null) {
        out.add(percentOf.free());
      }
    }
    if (difference != null) {
      out.add(difference.minuend());
      out.add(difference.subtrahend());
    }
    if (downAfterUp != null && downAfterUp.admin() != null) {
      out.add(downAfterUp.admin().column());
    }
    for (LabelDef l : labels.values()) {
      if (l.column() != null) {
        out.add(l.column());
      }
      if (l.lookupIndexFrom() != null) {
        out.add(l.lookupIndexFrom());
      }
    }
    return List.copyOf(out);
  }

  /** Built-in transforms. */
  public enum Transform {
    ENTITY_SENSOR("entity_sensor"),
    PERCENT_OF("percent_of"),
    DIFFERENCE("difference"),
    CHANGE_COUNT("change_count"),
    DOWN_AFTER_UP("down_after_up");

    private final String key;

    Transform(String key) {
      this.key = key;
    }

    /** The YAML name. */
    public String key() {
      return key;
    }

    static @Nullable Transform of(String key) {
      for (Transform t : values()) {
        if (t.key.equals(key)) {
          return t;
        }
      }
      return null;
    }
  }

  /**
   * A row filter: the value of {@code column} (same index) must be one of {@code accepted}, or none
   * of them when {@code negate}.
   *
   * @param column the column
   * @param accepted raw value texts
   * @param negate {@code not_in}
   */
  public record Filter(Oid column, List<String> accepted, boolean negate) {

    /** Copies the list. */
    public Filter {
      accepted = List.copyOf(accepted);
    }

    /** Whether a raw value text passes. */
    public boolean test(@Nullable String raw) {
      boolean in = raw != null && accepted.contains(raw);
      return negate != in;
    }
  }

  /**
   * {@code percent_of}: used / total, (total - free) / total or used / (used + free), times 100
   * (exactly two of the three columns).
   *
   * @param total the total column, or null
   * @param used the used column, or null
   * @param free the free column, or null
   */
  public record PercentOf(@Nullable Oid total, @Nullable Oid used, @Nullable Oid free) {}

  /**
   * {@code difference}: minuend - subtrahend.
   *
   * @param minuend a
   * @param subtrahend b
   */
  public record Difference(Oid minuend, Oid subtrahend) {}

  /**
   * {@code down_after_up}: 1 when the row was up before and is not now, with the admin condition.
   *
   * @param up the raw value texts that mean up
   * @param admin the admin condition, or null
   */
  public record DownAfterUp(List<String> up, @Nullable Filter admin) {

    /** Copies the list. */
    public DownAfterUp {
      up = List.copyOf(up);
    }
  }
}
