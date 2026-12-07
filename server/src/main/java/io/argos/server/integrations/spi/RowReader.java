/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi;

import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * Reads one row of a {@link SqlSession#query} result (the cursor is on the row; do not move it).
 *
 * @param <T> the value of a row
 */
@FunctionalInterface
public interface RowReader<T> {

  /** The value of the current row. */
  T read(ResultSet row) throws SQLException;
}
