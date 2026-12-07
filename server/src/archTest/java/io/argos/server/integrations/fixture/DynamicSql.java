/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.fixture;

import io.argos.server.integrations.spi.FixedSql;

/** Negative fixture of the fixed-SQL rule: a SQL text built at run time. */
public final class DynamicSql {

  private DynamicSql() {}

  /** Builds SQL from input. */
  public static FixedSql of(String table) {
    return FixedSql.of("SELECT * FROM " + table);
  }
}
