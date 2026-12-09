/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.pool;

import io.argos.agent.bootstrap.Argos;
import io.argos.agent.bootstrap.ConnTrack;
import net.bytebuddy.asm.Advice;

/**
 * Inlined at the enter of Tomcat JDBC's {@code ConnectionPool.returnConnection(PooledConnection)}
 * (10 §20.1, ADR-0011 C-309): the close of the lent JDK proxy, which the agent cannot see, returns
 * the borrow ({@code Tracer.jdbcPoolReturned}). Judged at the enter, before the pool resets the
 * physical connection.
 */
public final class TomcatJdbcReturnAdvice {
  private TomcatJdbcReturnAdvice() {}

  @Advice.OnMethodEnter(suppress = Throwable.class)
  public static void enter(@Advice.Argument(0) Object pooledConnection) {
    if (Argos.skip(PoolModule.MODULE_ID)) {
      return;
    }
    if (ConnTrack.enabled) {
      Argos.tracer().jdbcPoolReturned(pooledConnection);
    }
  }
}
