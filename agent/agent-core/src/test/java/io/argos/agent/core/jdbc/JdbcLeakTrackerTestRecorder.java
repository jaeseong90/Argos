/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.jdbc;

import io.argos.agent.bootstrap.DictKind;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.core.trace.Dictionary;
import io.argos.agent.core.trace.TracerImpl;

/**
 * A {@link JdbcLeakTracker.Recorder} without transactions (borrows outside a transaction): names
 * and frames from a dictionary, no steps, unknown pool auto-commit.
 */
final class JdbcLeakTrackerTestRecorder implements JdbcLeakTracker.Recorder {
  private final Dictionary dictionary;

  JdbcLeakTrackerTestRecorder(Dictionary dictionary) {
    this.dictionary = dictionary;
  }

  @Override
  public JdbcTxState state(TraceContext ctx, boolean create) {
    return null;
  }

  @Override
  public void step(
      TraceContext ctx,
      int kind,
      int parentSeq,
      long nameId,
      long targetId,
      long startNanos,
      long endNanos,
      long rows,
      long[] frames) {}

  @Override
  public long sqlId(String rawSql, long dbId) {
    return dictionary.id(DictKind.SQL, rawSql);
  }

  @Override
  public long frameId(StackTraceElement frame) {
    return dictionary.id(DictKind.FRAME, TracerImpl.frameText(frame, true));
  }

  @Override
  public String text(long id) {
    return dictionary.text(id);
  }

  @Override
  public int poolDefaultAutoCommit(Object dataSource, String poolName) {
    return -1;
  }
}
