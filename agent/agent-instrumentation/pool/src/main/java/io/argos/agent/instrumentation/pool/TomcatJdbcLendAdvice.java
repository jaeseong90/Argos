/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.pool;

import io.argos.agent.bootstrap.Argos;
import io.argos.agent.bootstrap.ConnTrack;
import net.bytebuddy.asm.Advice;

/**
 * Inlined at the exit of Tomcat JDBC's {@code ConnectionPool.setupConnection(PooledConnection)} (10
 * §20.1, ADR-0011 C-309): the pool lends the pooled connection as a JDK proxy, which the agent
 * never instruments, so the statement, auto-commit and commit calls of the application reach only
 * the pooled physical connection. The core remembers the pair on this thread until the outermost
 * {@code getConnection} hands the proxy's borrow over ({@code Tracer.jdbcPoolLent}).
 */
public final class TomcatJdbcLendAdvice {
  private TomcatJdbcLendAdvice() {}

  @Advice.OnMethodExit(suppress = Throwable.class, onThrowable = Throwable.class)
  public static void exit(
      @Advice.Argument(0) Object pooledConnection,
      @Advice.Return Object proxy,
      @Advice.Thrown Throwable error) {
    if (Argos.skip(PoolModule.MODULE_ID)) {
      return;
    }
    if (error == null && ConnTrack.enabled) {
      Argos.tracer().jdbcPoolLent(pooledConnection, proxy);
    }
  }
}
