/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.mongodb;

import io.argos.agent.bootstrap.Argos;
import net.bytebuddy.asm.Advice;

/**
 * Inlined into the waits for a server of the driver's cluster classes ({@code selectServer(..)},
 * the sync path of every operation, and the blocking {@code getDescription()} of 4.x; {@code
 * selectServerAsync} is another method): the entry keeps the start time when the thread runs a
 * transaction ({@link MongoClusterHelper#start}); when the selection throws (no server answered
 * within {@code serverSelectionTimeoutMS}), no command was sent and the exit records one failed
 * step {@code (server selection)} ({@link MongoClusterHelper#failed}). A successful selection
 * records nothing: the command listener records the commands. The result and the exception reach
 * the driver unchanged.
 */
public final class MongoSelectServerAdvice {
  private MongoSelectServerAdvice() {}

  @Advice.OnMethodEnter(suppress = Throwable.class)
  public static long[] enter() {
    if (Argos.skip(MongoModule.MODULE_ID)) {
      return null;
    }
    return MongoClusterHelper.start();
  }

  @Advice.OnMethodExit(suppress = Throwable.class, onThrowable = Throwable.class)
  public static void exit(
      @Advice.Enter long[] start, @Advice.This Object cluster, @Advice.Thrown Throwable error) {
    if (start == null) {
      return;
    }
    MongoClusterHelper.failed(cluster, start, error);
  }
}
