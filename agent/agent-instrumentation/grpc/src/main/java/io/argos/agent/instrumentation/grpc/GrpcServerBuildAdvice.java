/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.grpc;

import io.argos.agent.bootstrap.Argos;
import net.bytebuddy.asm.Advice;

/**
 * Inlined at the entry of {@code ServerImplBuilder.build()}: adds the agent's server interceptor to
 * the builder once, after the application's interceptors, so that it runs first ({@link
 * GrpcServerHelper#install}).
 */
public final class GrpcServerBuildAdvice {
  private GrpcServerBuildAdvice() {}

  @Advice.OnMethodEnter(suppress = Throwable.class)
  public static void enter(@Advice.This Object builder) {
    if (Argos.skip(GrpcModule.MODULE_ID)) {
      return;
    }
    GrpcServerHelper.install(builder);
  }
}
