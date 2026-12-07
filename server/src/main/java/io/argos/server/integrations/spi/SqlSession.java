/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi;

import io.argos.server.entity.api.DatabaseIdentity;
import java.sql.SQLException;
import java.util.List;

/**
 * The SQL side of one target for a collection item (docs/21 section 3.3): the runner's single
 * read-only connection to the target, with the vendor's statement and lock timeouts already set.
 * Every statement gets a query timeout of at most {@link #STATEMENT_TIMEOUT_SECONDS} seconds and at
 * most the time left of the item's budget; results are cut at {@code maxRows}.
 *
 * <p>Not thread-safe: an item uses it on the thread that runs it, and only during its run.
 */
public interface SqlSession {

  /** The statement timeout set on every statement and, where the vendor has one, the session. */
  int STATEMENT_TIMEOUT_SECONDS = 5;

  /** Most rows a query may return to a collector. */
  int MAX_ROWS = 10_000;

  /** The vendor of the target. */
  DatabaseIdentity.Vendor vendor();

  /**
   * Runs a fixed query with bound parameters and reads at most {@code maxRows} rows.
   *
   * @param sql the statement (a constant of the collector)
   * @param maxRows 1 to {@link #MAX_ROWS}
   * @param reader reads each row
   * @param parameters bound in order (strings, numbers, booleans, or null)
   * @throws SQLException as the driver throws it (the runner classifies it)
   */
  <T> List<T> query(FixedSql sql, int maxRows, RowReader<T> reader, Object... parameters)
      throws SQLException;

  /** The driver's product version of the server (from the connection's metadata). */
  String productVersion() throws SQLException;
}
