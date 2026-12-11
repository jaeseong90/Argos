/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.xlog;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.storage.query.QueryParams;
import java.util.List;
import java.util.Locale;
import org.jspecify.annotations.Nullable;

/**
 * The Y-axis rectangle of an XLog drag (ADR-0011 C-331 (3)(6)): {@code y} between {@code y_min} and
 * {@code y_max}, where {@code y} is {@code elapsed_ms} (the default) or one of the stored depth
 * columns of 14 §4.5 {@code fields}. The same parameters and validation on {@code GET .../xlog/
 * groups}, {@code POST .../xlog/summary} and the {@code POST .../transactions/search} filters, so
 * that a drag in another perspective narrows the groups, the summary and the list alike.
 *
 * <p>{@code y_min} defaults to 0, so an unmeasured CPU time (-1, a virtual thread) is outside every
 * {@code cpu_time_ms} rectangle; a negative bound is refused. The templates bound the column with
 * {@code {y:Identifier} >= {y_min:Int64} AND {y:Identifier} <= {y_max:Int64}}: the column name is
 * one of {@link #COLUMNS}, never request text.
 *
 * @param column the bounded column
 * @param min the column at least
 * @param max the column at most
 */
public record YRange(String column, long min, long max) {

  /** The columns {@code y} may name, the default first. */
  public static final List<String> COLUMNS =
      List.of(
          "elapsed_ms",
          "sql_time_ms",
          "ext_time_ms",
          "cpu_time_ms",
          "dbc_wait_ms",
          "sql_count",
          "ext_count");

  private static final long UINT32_MAX = 0xFFFF_FFFFL;

  /** No rectangle: {@code elapsed_ms} between 0 and the largest stored value. */
  public static final YRange NONE = new YRange(COLUMNS.get(0), 0, UINT32_MAX);

  /** Checks the column. */
  public YRange {
    if (!COLUMNS.contains(column)) {
      throw new IllegalArgumentException("Not a Y-axis column: " + column);
    }
  }

  /**
   * Validates the request parameters.
   *
   * @param y the column, case-insensitive (null or blank: {@code elapsed_ms})
   * @param yMin at least (null: 0)
   * @param yMax at most (null: no bound)
   * @throws ApiException 400 {@code invalid_request} {@code y/unsupported_value} for another
   *     column, 400 {@code filter_invalid} {@code y_min|y_max/out_of_range} for a negative bound or
   *     one above 2^32 - 1, {@code y_max/below_y_min} for bounds out of order
   */
  public static YRange parse(@Nullable String y, @Nullable Long yMin, @Nullable Long yMax) {
    String column = y == null || y.isBlank() ? COLUMNS.get(0) : y.strip().toLowerCase(Locale.ROOT);
    if (!COLUMNS.contains(column)) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("y", "unsupported_value");
    }
    long min = bound("y_min", yMin, 0);
    long max = bound("y_max", yMax, UINT32_MAX);
    if (min > max) {
      throw new ApiException(ErrorCode.FILTER_INVALID).detail("y_max", "below_y_min");
    }
    return new YRange(column, min, max);
  }

  /** Whether any of the three parameters was given (the applied filters of a search). */
  public static boolean given(@Nullable String y, @Nullable Long yMin, @Nullable Long yMax) {
    return (y != null && !y.isBlank()) || yMin != null || yMax != null;
  }

  /** {@code params} with {@code y}, {@code y_min} and {@code y_max}. */
  public QueryParams apply(QueryParams params) {
    return params.identifier("y", column).int64("y_min", min).int64("y_max", max);
  }

  private static long bound(String field, @Nullable Long value, long fallback) {
    if (value == null) {
      return fallback;
    }
    if (value < 0 || value > UINT32_MAX) {
      throw new ApiException(ErrorCode.FILTER_INVALID).detail(field, "out_of_range");
    }
    return value;
  }
}
