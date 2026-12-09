/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.snmp;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;

/**
 * Rows of a conceptual table read column by column (GETBULK walk of several columns, or GET per
 * index; docs/24 section 5.3). A row is keyed by its index (the OID after the column OID); a cell a
 * device does not return is absent from the row.
 */
public final class SnmpTable {

  /**
   * One row.
   *
   * @param index the row index (OID suffix after the column)
   * @param cells column OID to value, only the columns the device returned
   */
  public record Row(Oid index, Map<Oid, SnmpValue> cells) {

    /** Copies the cells. */
    public Row {
      Objects.requireNonNull(index, "index");
      cells = Collections.unmodifiableMap(new LinkedHashMap<>(cells));
    }

    /** The value of {@code column}, or null. */
    public @Nullable SnmpValue get(Oid column) {
      return cells.get(column);
    }
  }

  private final List<Oid> columns;
  private final Map<Oid, Row> rows;
  private final boolean truncated;

  /**
   * A table.
   *
   * @param columns the requested columns, in request order
   * @param rows the rows (any order; kept in index order)
   * @param truncated whether the read stopped at its varbind limit or budget
   */
  public SnmpTable(List<Oid> columns, List<Row> rows, boolean truncated) {
    this.columns = List.copyOf(columns);
    TreeMap<Oid, Row> sorted = new TreeMap<>();
    for (Row r : rows) {
      sorted.put(r.index(), r);
    }
    this.rows = Collections.unmodifiableMap(sorted);
    this.truncated = truncated;
  }

  /** Builds a table from varbinds of a column walk: each varbind under a column becomes a cell. */
  public static SnmpTable fromVarBinds(
      List<Oid> columns, List<VarBind> varBinds, boolean truncated) {
    Map<Oid, Map<Oid, SnmpValue>> cells = new TreeMap<>();
    for (VarBind vb : varBinds) {
      if (vb.value().isException()) {
        continue;
      }
      for (Oid column : columns) {
        if (vb.oid().startsWith(column) && vb.oid().size() > column.size()) {
          cells
              .computeIfAbsent(vb.oid().suffixAfter(column), k -> new LinkedHashMap<>())
              .put(column, vb.value());
          break;
        }
      }
    }
    List<Row> out = new ArrayList<>(cells.size());
    cells.forEach((index, c) -> out.add(new Row(index, c)));
    return new SnmpTable(columns, out, truncated);
  }

  /** The requested columns. */
  public List<Oid> columns() {
    return columns;
  }

  /** The rows in index order. */
  public List<Row> rows() {
    return List.copyOf(rows.values());
  }

  /** The row of {@code index}, or null. */
  public @Nullable Row row(Oid index) {
    return rows.get(index);
  }

  /** The value at {@code (index, column)}, or null. */
  public @Nullable SnmpValue value(Oid index, Oid column) {
    Row r = rows.get(index);
    return r == null ? null : r.get(column);
  }

  /** Number of rows. */
  public int size() {
    return rows.size();
  }

  /** Whether the read stopped early (limit or budget). */
  public boolean truncated() {
    return truncated;
  }
}
