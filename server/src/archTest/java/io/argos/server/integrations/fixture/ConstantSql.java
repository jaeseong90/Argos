/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.fixture;

import io.argos.server.integrations.spi.FixedSql;

/** Positive fixture of the fixed-SQL rule: a constant made in the static initializer. */
public final class ConstantSql {

  private ConstantSql() {}

  /** A fixed statement. */
  public static final FixedSql VERSION = FixedSql.of("SELECT version()");
}
