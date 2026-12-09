/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.jdbc;

import io.argos.agent.bootstrap.Argos;
import io.argos.agent.bootstrap.CallDepth;
import io.argos.agent.bootstrap.ConnTrack;
import io.argos.agent.bootstrap.TraceContext;
import net.bytebuddy.asm.Advice;

/**
 * Inlined into {@code DataSource.getConnection()} and {@code getConnection(String, String)}
 * implementations (10 §6.3, F-A03): inside a transaction, the outermost call ({@code
 * CallDepth.JDBC_DATASOURCE}: a routing data source over a pool over a driver data source is one
 * call) becomes one DBC step, named after the pool ({@link JdbcHelper#connectionEnd}); its time
 * also adds to the transaction's {@code dbc_wait_ms}. Nested calls only hand the pool name they
 * know up to the outermost one.
 *
 * <p>The step is written at exit with the start time taken at enter: the name of a routed pool is
 * known only after the nested call returned. SQL the pool runs inside {@code getConnection}
 * (validation, init SQL) is not recorded ({@link CallDepth#outsideJdbc()}).
 *
 * <p>JDBC resource tracking (10 §20.1, ADR-0011 C-309): the outermost call also hands the borrow to
 * the core, outside a transaction too while {@code jdbc.leak.enabled} is on ({@link
 * ConnTrack#enabled}), so that a connection held long by a batch or a thread of its own is seen.
 * Without a transaction and with tracking off the advice does nothing, as before.
 */
public final class DataSourceGetConnectionAdvice {
  private DataSourceGetConnectionAdvice() {}

  // The advice locals are written here and read by exit(); Error Prone cannot see that link.
  @SuppressWarnings("UnusedVariable")
  @Advice.OnMethodEnter(suppress = Throwable.class)
  public static Object enter(
      @Advice.Local("argosStart") long start, @Advice.Local("argosContext") TraceContext context) {
    if (Argos.skip(JdbcModule.MODULE_ID)) {
      return null;
    }
    context = Argos.tracer().current();
    if (context == null && !ConnTrack.enabled) {
      return null;
    }
    if (CallDepth.depth(CallDepth.JDBC_DATASOURCE) == 0) {
      start = context != null ? JdbcHelper.connectionStart() : JdbcHelper.untrackedStart();
    }
    CallDepth.enter(CallDepth.JDBC_DATASOURCE);
    return true;
  }

  @Advice.OnMethodExit(suppress = Throwable.class, onThrowable = Throwable.class)
  public static void exit(
      @Advice.Enter Object entered,
      @Advice.This Object dataSource,
      @Advice.Return Object connection,
      @Advice.Thrown Throwable error,
      @Advice.Local("argosStart") long start,
      @Advice.Local("argosContext") TraceContext context) {
    if (entered == null) {
      return;
    }
    int depth = CallDepth.exit(CallDepth.JDBC_DATASOURCE);
    JdbcHelper.connectionEnd(context, dataSource, connection, error, depth, start);
  }
}
