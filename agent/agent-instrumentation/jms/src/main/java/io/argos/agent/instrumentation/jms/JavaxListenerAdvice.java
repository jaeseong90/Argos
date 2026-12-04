/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.jms;

import io.argos.agent.bootstrap.Argos;
import io.argos.agent.bootstrap.TraceContext;
import net.bytebuddy.asm.Advice;

/**
 * Inlined into {@code onMessage(javax.jms.Message[, Session])} of every javax JMS {@code
 * MessageListener} and Spring {@code SessionAwareMessageListener} class (the adapters behind
 * {@code @JmsListener} included): one invocation is one MESSAGE transaction that adopts the
 * message's {@code traceparent} property ({@link JmsHelperJavax#enter}); a listener called inside
 * it (an adapter delegating to its other {@code onMessage}) or inside another transaction adds
 * nothing. The exception of the listener passes unchanged.
 */
public final class JavaxListenerAdvice {
  private JavaxListenerAdvice() {}

  @Advice.OnMethodEnter(suppress = Throwable.class)
  public static TraceContext enter(@Advice.Argument(0) Object message) {
    if (Argos.skip(JmsModule.MODULE_ID)) {
      return null;
    }
    return JmsHelperJavax.enter(message);
  }

  @Advice.OnMethodExit(suppress = Throwable.class, onThrowable = Throwable.class)
  public static void exit(@Advice.Enter TraceContext context, @Advice.Thrown Throwable error) {
    if (context == null) {
      return;
    }
    JmsHelperCommon.exit(context, error);
  }
}
