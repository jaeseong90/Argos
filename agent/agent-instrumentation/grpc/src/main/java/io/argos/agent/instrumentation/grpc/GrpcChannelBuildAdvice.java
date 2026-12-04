/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.grpc;

import io.argos.agent.bootstrap.Argos;
import net.bytebuddy.asm.Advice;

/**
 * Inlined at the entry of {@code ManagedChannelImplBuilder.build()}: adds the agent's client
 * interceptor to the builder once ({@link GrpcClientHelper#install}). The channel and the builder
 * otherwise stay as the application configured them.
 */
public final class GrpcChannelBuildAdvice {
  private GrpcChannelBuildAdvice() {}

  @Advice.OnMethodEnter(suppress = Throwable.class)
  public static void enter(@Advice.This Object builder) {
    if (Argos.skip(GrpcModule.MODULE_ID)) {
      return;
    }
    GrpcClientHelper.install(builder);
  }
}
