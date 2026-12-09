/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.jdbc;

import io.argos.agent.bootstrap.Argos;
import net.bytebuddy.asm.Advice;

/**
 * Inlined into {@code Statement.close()} implementations at every level (10 §20.1, ADR-0011 C-309;
 * 10 §20.2 C-319): the statement with a state is closed once ({@link JdbcHelper#statementClosed}:
 * its result set's rows go to their step, the transaction leaves {@code IN_FETCH}, its borrow
 * counts one open statement less); a wrapper's inner statement has no state and finds nothing.
 */
public final class StatementCloseAdvice {
  private StatementCloseAdvice() {}

  @Advice.OnMethodEnter(suppress = Throwable.class)
  public static void enter(@Advice.This Object statement) {
    if (Argos.skip(JdbcModule.MODULE_ID)) {
      return;
    }
    JdbcHelper.statementClosed(statement);
  }
}
