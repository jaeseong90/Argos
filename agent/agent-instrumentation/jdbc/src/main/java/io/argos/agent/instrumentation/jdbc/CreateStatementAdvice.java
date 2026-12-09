/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.jdbc;

import io.argos.agent.bootstrap.Argos;
import io.argos.agent.bootstrap.CallDepth;
import io.argos.agent.bootstrap.TraceContext;
import net.bytebuddy.asm.Advice;

/**
 * Inlined into {@code Connection.createStatement(..)} implementations (10 §20.1, ADR-0011 C-309):
 * inside a transaction, the outermost call (pool proxy over driver connection: one level per
 * wrapper, {@code CallDepth.JDBC_CONNECTION}) gives the returned plain statement its {@code
 * SqlState} (the connection's target) and counts it as an open statement of the connection's borrow
 * ({@link JdbcHelper#statementCreated}).
 */
public final class CreateStatementAdvice {
  private CreateStatementAdvice() {}

  @Advice.OnMethodEnter(suppress = Throwable.class)
  public static TraceContext enter() {
    if (Argos.skip(JdbcModule.MODULE_ID)) {
      return null;
    }
    TraceContext context = Argos.tracer().current();
    if (context == null) {
      return null;
    }
    CallDepth.enter(CallDepth.JDBC_CONNECTION);
    return context;
  }

  @Advice.OnMethodExit(suppress = Throwable.class, onThrowable = Throwable.class)
  public static void exit(
      @Advice.Enter TraceContext context,
      @Advice.This Object connection,
      @Advice.Return Object statement,
      @Advice.Thrown Throwable error) {
    if (context == null) {
      return;
    }
    // Depth 0 after leaving: this was the outermost call (the statement the application holds).
    if (CallDepth.exit(CallDepth.JDBC_CONNECTION) == 0 && error == null) {
      JdbcHelper.statementCreated(context, connection, statement);
    }
  }
}
