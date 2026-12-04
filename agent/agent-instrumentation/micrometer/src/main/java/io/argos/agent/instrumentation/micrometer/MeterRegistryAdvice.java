/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.micrometer;

import io.argos.agent.bootstrap.Argos;
import net.bytebuddy.asm.Advice;

/**
 * Inlined at the exit of the {@code io.micrometer.core.instrument.MeterRegistry} constructor
 * (ADR-0010 C-279 A (4)): every registry of the application, whatever its subclass, passes here, so
 * it is handed to the core ({@code Tracer.registerMeterRegistry}), which keeps a weak reference and
 * reads the meters later on its metrics thread. Exit advice only (A-7) and without {@code
 * onThrowable}: ByteBuddy cannot catch inside a constructor, and a constructor that throws creates
 * no registry. The subclass constructor has not finished yet: nothing is read here.
 */
public final class MeterRegistryAdvice {
  private MeterRegistryAdvice() {}

  @Advice.OnMethodExit(suppress = Throwable.class)
  public static void exit(@Advice.This Object registry) {
    if (Argos.skip(MicrometerModule.MODULE_ID)) {
      return;
    }
    Argos.tracer().registerMeterRegistry(registry);
  }
}
