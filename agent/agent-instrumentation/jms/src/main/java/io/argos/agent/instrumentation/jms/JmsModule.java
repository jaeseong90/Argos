/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.jms;

import static io.argos.agent.instrumentation.api.SafeMatchers.safeImplements;
import static net.bytebuddy.matcher.ElementMatchers.isAbstract;
import static net.bytebuddy.matcher.ElementMatchers.isBridge;
import static net.bytebuddy.matcher.ElementMatchers.isInterface;
import static net.bytebuddy.matcher.ElementMatchers.isStatic;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.namedOneOf;
import static net.bytebuddy.matcher.ElementMatchers.not;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import io.argos.agent.instrumentation.api.HelperClasses;
import io.argos.agent.instrumentation.api.InstrumentationModule;
import io.argos.agent.instrumentation.api.ModuleIds;
import io.argos.agent.instrumentation.api.TypeInstrumentation;
import io.argos.agent.instrumentation.api.TypeTransformer;
import io.argos.agent.instrumentation.api.Witness;
import java.util.Collections;
import java.util.List;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

/**
 * JMS message consumption (F-A16, ADR-0010 C-279 A (3)): {@code onMessage(Message)} of every class
 * that implements {@code javax.jms.MessageListener} or {@code jakarta.jms.MessageListener}, and
 * {@code onMessage(Message, Session)} of every Spring {@code SessionAwareMessageListener} (the
 * {@code MessagingMessageListenerAdapter} behind {@code @JmsListener}, {@code
 * MessageListenerAdapter}): one invocation, one MESSAGE transaction {@code jms:<destination>} that
 * adopts the message's {@code traceparent} property ({@link JavaxListenerAdvice}, {@link
 * JakartaListenerAdvice}, {@link JmsHelperCommon}). The namespace of the method's {@code Message}
 * parameter picks the advice. JMS sending is not instrumented. Library types appear only in the
 * namespace helpers.
 */
public final class JmsModule implements InstrumentationModule {
  public static final int MODULE_ID = ModuleIds.JMS;

  static final String JAVAX = "javax";
  static final String JAKARTA = "jakarta";
  static final String SESSION_AWARE_LISTENER =
      "org.springframework.jms.listener.SessionAwareMessageListener";

  @Override
  public String id() {
    return "jms";
  }

  @Override
  public int moduleId() {
    return MODULE_ID;
  }

  @Override
  public ElementMatcher<ClassLoader> witness() {
    return Witness.hasClassesNamed(JAVAX + ".jms.MessageListener", JAVAX + ".jms.Message")
        .or(Witness.hasClassesNamed(JAKARTA + ".jms.MessageListener", JAKARTA + ".jms.Message"));
  }

  @Override
  public List<TypeInstrumentation> types() {
    return Collections.<TypeInstrumentation>singletonList(
        new TypeInstrumentation() {
          @Override
          public ElementMatcher<TypeDescription> typeMatcher() {
            return not(isInterface())
                .and(
                    safeImplements(
                        namedOneOf(
                            JAVAX + ".jms.MessageListener",
                            JAKARTA + ".jms.MessageListener",
                            SESSION_AWARE_LISTENER)));
          }

          @Override
          public void transform(TypeTransformer transformer) {
            transformer.applyAdvice(onMessage(JAVAX), JavaxListenerAdvice.class.getName());
            transformer.applyAdvice(onMessage(JAKARTA), JakartaListenerAdvice.class.getName());
          }

          @Override
          public String toString() {
            return "jms(MessageListener.onMessage)";
          }
        });
  }

  /**
   * {@code onMessage(<ns>.jms.Message)} and {@code onMessage(<ns>.jms.Message, <ns>.jms.Session)}.
   */
  static ElementMatcher.Junction<MethodDescription> onMessage(String namespace) {
    return named("onMessage")
        .and(not(isAbstract()))
        .and(not(isBridge()))
        .and(not(isStatic()))
        .and(takesArgument(0, named(namespace + ".jms.Message")))
        .and(
            takesArguments(1)
                .or(takesArguments(2).and(takesArgument(1, named(namespace + ".jms.Session")))));
  }

  @Override
  public List<String> helperClassNames() {
    return HelperClasses.of(
        JmsModule.class, "JmsHelperCommon", "JmsHelperJavax", "JmsHelperJakarta");
  }

  @Override
  public String[] libraryVersionRange() {
    return new String[] {
      "javax.jms 2.0 and jakarta.jms 3.x MessageListener",
      "org.springframework:spring-jms 5.3-7.0 (tested 5.3.31, 6.2.19, 7.0.10; @JmsListener)"
    };
  }
}
