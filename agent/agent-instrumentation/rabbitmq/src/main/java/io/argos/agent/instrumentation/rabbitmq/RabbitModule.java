/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.rabbitmq;

import static io.argos.agent.instrumentation.api.SafeMatchers.safeImplements;
import static net.bytebuddy.matcher.ElementMatchers.isAbstract;
import static net.bytebuddy.matcher.ElementMatchers.isBridge;
import static net.bytebuddy.matcher.ElementMatchers.isInterface;
import static net.bytebuddy.matcher.ElementMatchers.isStatic;
import static net.bytebuddy.matcher.ElementMatchers.nameStartsWith;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.not;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import io.argos.agent.instrumentation.api.HelperClasses;
import io.argos.agent.instrumentation.api.InstrumentationModule;
import io.argos.agent.instrumentation.api.ModuleIds;
import io.argos.agent.instrumentation.api.TypeInstrumentation;
import io.argos.agent.instrumentation.api.TypeTransformer;
import io.argos.agent.instrumentation.api.Witness;
import java.util.Arrays;
import java.util.List;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

/**
 * RabbitMQ through Spring AMQP (F-A37, ADR-0010 C-281 (2)):
 *
 * <ul>
 *   <li>Producer: {@code RabbitTemplate.doSend(Channel, exchange, routingKey, Message, ..)}, the
 *       publish of every {@code send}, {@code convertAndSend} and request-reply call, records a
 *       {@code MESSAGE} outgoing-call step and statistic for {@code amqp://host:port} (the broker
 *       of the channel's connection) with the operation {@code <exchange>/<routing key>} ({@code
 *       (default)} for the default exchange) and puts {@code traceparent}/{@code tracestate} into
 *       the message headers ({@link RabbitSendAdvice}, {@link RabbitProducerHelper}). A {@code
 *       send(exchange, routingKey, Message, CorrelationData)} that fails because no connection to
 *       the broker could be opened (no channel, so no {@code doSend}) is one failed step too
 *       ({@link RabbitConnectFailAdvice}).
 *   <li>Consumer: {@code onMessage(Message[, Channel])} and {@code onMessageBatch(List[, Channel])}
 *       of every Spring AMQP {@code MessageListener} class ({@code @RabbitListener} adapters,
 *       {@code MessageListener}, {@code ChannelAwareMessageListener}; batch listeners): one
 *       invocation, one MESSAGE transaction {@code rabbitmq:<queue>} that adopts the message's
 *       trace context ({@link RabbitListenerAdvice}, {@link RabbitConsumerHelper}). {@code
 *       RabbitTemplate} and {@code AsyncRabbitTemplate}, listeners only for their own replies, are
 *       left out.
 * </ul>
 *
 * A plain amqp-client {@code Consumer.handleDelivery} (no Spring) is outside 1.0. Library types
 * appear only in the helpers; in the matchers by name.
 */
public final class RabbitModule implements InstrumentationModule {
  public static final int MODULE_ID = ModuleIds.RABBITMQ;

  static final String RABBIT_TEMPLATE = "org.springframework.amqp.rabbit.core.RabbitTemplate";
  static final String ASYNC_RABBIT_TEMPLATE = "org.springframework.amqp.rabbit.AsyncRabbitTemplate";
  static final String MESSAGE = "org.springframework.amqp.core.Message";
  static final String MESSAGE_LISTENER = "org.springframework.amqp.core.MessageListener";
  static final String CHANNEL = "com.rabbitmq.client.Channel";

  @Override
  public String id() {
    return "rabbitmq";
  }

  @Override
  public int moduleId() {
    return MODULE_ID;
  }

  /** A loader that sees Spring AMQP's Rabbit template and the amqp-client channel. */
  @Override
  public ElementMatcher<ClassLoader> witness() {
    return Witness.hasClassesNamed(RABBIT_TEMPLATE, MESSAGE_LISTENER, CHANNEL);
  }

  @Override
  public List<TypeInstrumentation> types() {
    return Arrays.<TypeInstrumentation>asList(new Template(), new Listeners());
  }

  @Override
  public List<String> helperClassNames() {
    return HelperClasses.of(RabbitModule.class, "RabbitProducerHelper", "RabbitConsumerHelper");
  }

  @Override
  public String[] libraryVersionRange() {
    return new String[] {
      "org.springframework.amqp:spring-rabbit 2.4-4.1 (tested 2.4.17, 3.2.12, 4.1.2)",
      "com.rabbitmq:amqp-client 5.14-5.31 (tested 5.14.3, 5.25.0, 5.31.0)"
    };
  }

  /** {@code doSend(Channel, String, String, Message, boolean, CorrelationData)}. */
  static ElementMatcher.Junction<MethodDescription> doSend() {
    return named("doSend")
        .and(takesArguments(6))
        .and(takesArgument(0, named(CHANNEL)))
        .and(takesArgument(3, named(MESSAGE)));
  }

  /** {@code send(String exchange, String routingKey, Message, CorrelationData)}. */
  static ElementMatcher.Junction<MethodDescription> send() {
    return named("send")
        .and(takesArguments(4))
        .and(takesArgument(0, String.class))
        .and(takesArgument(1, String.class))
        .and(takesArgument(2, named(MESSAGE)));
  }

  /** {@code onMessage(Message[, ..])} and {@code onMessageBatch(List[, ..])} of a class. */
  static ElementMatcher.Junction<MethodDescription> onMessage() {
    return named("onMessage")
        .and(takesArgument(0, named(MESSAGE)))
        .or(named("onMessageBatch").and(takesArgument(0, named("java.util.List"))))
        .and(not(isAbstract()))
        .and(not(isBridge()))
        .and(not(isStatic()));
  }

  /** Base with a readable name for the agent's debug output. */
  abstract static class Named implements TypeInstrumentation {
    private final String name;

    Named(String name) {
      this.name = name;
    }

    @Override
    public String toString() {
      return "rabbitmq(" + name + ")";
    }
  }

  /** The template. */
  static final class Template extends Named {
    Template() {
      super("RabbitTemplate");
    }

    @Override
    public ElementMatcher<TypeDescription> typeMatcher() {
      return named(RABBIT_TEMPLATE);
    }

    @Override
    public void transform(TypeTransformer transformer) {
      transformer.applyAdvice(doSend(), RabbitSendAdvice.class.getName());
      transformer.applyAdvice(send(), RabbitConnectFailAdvice.class.getName());
    }
  }

  /** Spring AMQP listener classes. */
  static final class Listeners extends Named {
    Listeners() {
      super("MessageListener.onMessage");
    }

    @Override
    public ElementMatcher<TypeDescription> typeMatcher() {
      return not(isInterface())
          .and(not(named(RABBIT_TEMPLATE)))
          .and(not(nameStartsWith(ASYNC_RABBIT_TEMPLATE)))
          .and(safeImplements(named(MESSAGE_LISTENER)));
    }

    @Override
    public void transform(TypeTransformer transformer) {
      transformer.applyAdvice(onMessage(), RabbitListenerAdvice.class.getName());
    }
  }
}
