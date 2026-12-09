/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.oracle.fixture;

import io.argos.server.integrations.fixture.ConstantSql;
import io.argos.server.integrations.spi.FixedSql;

/**
 * Negative fixture of the Oracle statement rule (T-SEC-112c): an Oracle collector class that makes
 * its own statement (outside {@code OracleSql}, so the allow-list test would not see it) and uses a
 * statement of another package.
 */
public final class StrayOracleSql {

  private StrayOracleSql() {}

  /** A statement of the Diagnostics Pack, made outside OracleSql. */
  public static final FixedSql ASH = FixedSql.of("SELECT * FROM v$active_session_history");

  /** Uses a statement that is not Oracle's. */
  public static String other() {
    return ConstantSql.VERSION.text();
  }
}
