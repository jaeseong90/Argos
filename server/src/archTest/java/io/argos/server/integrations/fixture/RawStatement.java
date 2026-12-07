/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.fixture;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/** Negative fixture of the statement rule: a statement outside TargetConnection. */
public final class RawStatement {

  private RawStatement() {}

  /** Runs any text. */
  public static boolean run(Connection connection, String sql) throws SQLException {
    try (Statement st = connection.createStatement()) {
      return st.execute(sql);
    }
  }
}
