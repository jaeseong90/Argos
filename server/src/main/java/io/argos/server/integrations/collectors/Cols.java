/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** Nullable reads of result columns for the collectors. */
public final class Cols {
  private Cols() {}

  /** A whole number, or null. */
  public static @Nullable Long longOrNull(ResultSet rs, int column) throws SQLException {
    long v = rs.getLong(column);
    return rs.wasNull() ? null : v;
  }

  /** A number, or null. */
  public static @Nullable Double doubleOrNull(ResultSet rs, int column) throws SQLException {
    double v = rs.getDouble(column);
    return rs.wasNull() ? null : v;
  }

  /** A number, or zero for null. */
  public static double doubleOrZero(ResultSet rs, int column) throws SQLException {
    double v = rs.getDouble(column);
    return rs.wasNull() ? 0 : v;
  }

  /** A boolean, or null. */
  public static @Nullable Boolean boolOrNull(ResultSet rs, int column) throws SQLException {
    boolean v = rs.getBoolean(column);
    return rs.wasNull() ? null : v;
  }

  /** A time with zone, or null. */
  public static @Nullable Instant instant(ResultSet rs, int column) throws SQLException {
    try {
      OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
      return t == null ? null : t.toInstant();
    } catch (SQLException | RuntimeException e) {
      Timestamp ts = rs.getTimestamp(column);
      return ts == null ? null : ts.toInstant();
    }
  }

  /** A text array as a list (empty for null). */
  public static List<String> strings(ResultSet rs, int column) throws SQLException {
    Array a = rs.getArray(column);
    if (a == null) {
      return List.of();
    }
    try {
      Object raw = a.getArray();
      List<String> out = new ArrayList<>();
      if (raw instanceof Object[] values) {
        for (Object v : values) {
          if (v != null) {
            out.add(v.toString());
          }
        }
      }
      return out;
    } finally {
      try {
        a.free();
      } catch (SQLException | RuntimeException e) {
        // freeing is a courtesy to the driver; the array is read already
      }
    }
  }
}
