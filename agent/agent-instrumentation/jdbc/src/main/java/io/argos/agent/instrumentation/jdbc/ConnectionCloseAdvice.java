/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.jdbc;

import io.argos.agent.bootstrap.Argos;
import net.bytebuddy.asm.Advice;

/**
 * Inlined into {@code Connection.close()} implementations at every wrapper level, inside and
 * outside a transaction (10 §20.1, ADR-0011 C-309, DSN-10-21): the object that holds a borrow
 * returns it ({@link JdbcHelper#connectionClosed}); a wrapper closing its inner connection, a pool
 * closing a physical connection or a second close only finds nothing. Enter only: a close that
 * throws is still a close (10 §20.1), and nothing is nested, so a pool's own rollback on return
 * stays visible as before.
 */
public final class ConnectionCloseAdvice {
  private ConnectionCloseAdvice() {}

  @Advice.OnMethodEnter(suppress = Throwable.class)
  public static void enter(@Advice.This Object connection) {
    if (Argos.skip(JdbcModule.MODULE_ID)) {
      return;
    }
    JdbcHelper.connectionClosed(connection);
  }
}
