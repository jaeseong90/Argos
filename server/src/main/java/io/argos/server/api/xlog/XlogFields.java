/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.xlog;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.ingest.api.XlogPoint;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * The extra XLog columns of the Y-axis views (ADR-0011 C-331 (1)(2)): the stored {@code xlog}
 * columns that {@code GET /apps/{appId}/xlog?fields=} and the WebSocket {@code xlog} subscription
 * {@code fields} add to the points, under the same names. A response or push carries only the
 * columns asked for, in this order. {@code fetch} time has no stored column and is not one of them.
 */
public enum XlogFields {
  /** {@code sql_time_ms}. */
  SQL_TIME_MS("sql_time_ms"),
  /** {@code ext_time_ms}. */
  EXT_TIME_MS("ext_time_ms"),
  /** {@code cpu_time_ms}: -1 when not measured (D-23: virtual threads, disabled CPU timing). */
  CPU_TIME_MS("cpu_time_ms"),
  /** {@code dbc_wait_ms}. */
  DBC_WAIT_MS("dbc_wait_ms"),
  /** {@code sql_count}. */
  SQL_COUNT("sql_count"),
  /** {@code ext_count}. */
  EXT_COUNT("ext_count");

  /** Every name in order (the documentation of the parameter). */
  public static final String NAMES =
      "sql_time_ms, ext_time_ms, cpu_time_ms, dbc_wait_ms, sql_count, ext_count";

  private final String wire;

  XlogFields(String wire) {
    this.wire = wire;
  }

  /** The parameter, column and response name. */
  public String wire() {
    return wire;
  }

  /** The stored value of this column of a point. */
  public int value(XlogPoint.Depth d) {
    return switch (this) {
      case SQL_TIME_MS -> d.sqlTimeMs();
      case EXT_TIME_MS -> d.extTimeMs();
      case CPU_TIME_MS -> d.cpuTimeMs();
      case DBC_WAIT_MS -> d.dbcWaitMs();
      case SQL_COUNT -> d.sqlCount();
      case EXT_COUNT -> d.extCount();
    };
  }

  /** The column of a name, empty for an unknown one. */
  public static Optional<XlogFields> of(String name) {
    if (name == null) {
      return Optional.empty();
    }
    String n = name.strip().toLowerCase(Locale.ROOT);
    for (XlogFields f : values()) {
      if (f.wire.equals(n)) {
        return Optional.of(f);
      }
    }
    return Optional.empty();
  }

  /**
   * The columns of the REST parameter: comma-separated names, repeatable ({@code fields=a,b} or
   * {@code fields=a&fields=b}); null or empty is none. Duplicates count once.
   *
   * @throws ApiException 400 {@code invalid_request} ({@code fields/unsupported_value}) for an
   *     unknown name
   */
  public static Set<XlogFields> parse(Collection<String> values) {
    Set<XlogFields> out = EnumSet.noneOf(XlogFields.class);
    if (values == null) {
      return out;
    }
    for (String value : values) {
      if (value == null) {
        continue;
      }
      for (String part : value.split(",", -1)) {
        if (part.isBlank()) {
          continue;
        }
        out.add(
            of(part)
                .orElseThrow(
                    () ->
                        new ApiException(ErrorCode.INVALID_REQUEST)
                            .detail("fields", "unsupported_value")));
      }
    }
    return out;
  }

  /** The columns of one REST parameter value (see {@link #parse(Collection)}). */
  public static Set<XlogFields> parse(String value) {
    return parse(value == null ? List.of() : List.of(value));
  }
}
