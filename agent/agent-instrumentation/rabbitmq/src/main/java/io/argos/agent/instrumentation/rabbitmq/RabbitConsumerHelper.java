/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.rabbitmq;

import io.argos.agent.bootstrap.Argos;
import io.argos.agent.bootstrap.Kind;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.bootstrap.Tracer;
import java.util.List;
import java.util.Map;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;

/**
 * One MESSAGE transaction per Spring AMQP listener invocation (F-A37, ADR-0010 C-281 (2)), injected
 * into the class loader of Spring AMQP (10 §5.4): bootstrap API, JDK, Spring AMQP and amqp-client
 * types only, no static state.
 *
 * <ul>
 *   <li>A message listener's invocation is one transaction, a batch listener's invocation (a {@code
 *       List} of messages) is one transaction for the whole batch.
 *   <li>Service name {@code rabbitmq:<queue>}: the queue the container consumed from (the first
 *       message's for a batch), fixed; {@code rabbitmq:unknown} when the message names none.
 *   <li>The message's {@code traceparent} and {@code tracestate} headers are adopted (the first
 *       message's for a batch), so that the sending transaction and this one are one trace.
 *   <li>Only when the thread runs no transaction: an adapter that calls the application's listener
 *       adds nothing, and a listener called inside another transaction is part of it.
 *   <li>Status 0 (11 {@code http_status}: no HTTP status); an exception of the listener marks the
 *       transaction as an error and passes unchanged. The message body is never read.
 * </ul>
 */
public final class RabbitConsumerHelper {
  /** Prefix of every service name of a consumed message. */
  static final String PREFIX = "rabbitmq:";

  /** Status of an ended MESSAGE transaction (11 {@code http_status}: 0, no HTTP status). */
  static final int MESSAGE_STATUS = 0;

  /** Characters of a queue name in a service name at most (AMQP short strings: 255 bytes). */
  static final int MAX_QUEUE_CHARS = 255;

  private RabbitConsumerHelper() {}

  /**
   * {@link RabbitListenerAdvice} enter: begins the MESSAGE transaction of {@code data} (a {@code
   * Message} or a {@code List} of them) on the current thread; null when the thread runs one
   * already, the data is no message, or the agent cannot record.
   */
  @SuppressWarnings("rawtypes")
  public static TraceContext enter(Object data) {
    try {
      Tracer tracer = Argos.tracer();
      if (tracer.current() != null) {
        return null;
      }
      Message message = null;
      if (data instanceof Message) {
        message = (Message) data;
      } else if (data instanceof List) {
        List list = (List) data;
        Object first = list.isEmpty() ? null : list.get(0);
        message = first instanceof Message ? (Message) first : null;
      }
      if (message == null) {
        return null;
      }
      MessageProperties properties = message.getMessageProperties();
      String queue = properties == null ? null : properties.getConsumerQueue();
      String service =
          PREFIX
              + (queue == null || queue.isEmpty()
                  ? "unknown"
                  : RabbitProducerHelper.clean(queue, MAX_QUEUE_CHARS));
      Map<String, Object> headers = properties == null ? null : properties.getHeaders();
      String traceparent =
          headers == null ? null : RabbitProducerHelper.text(headers.get("traceparent"));
      String tracestate =
          headers == null ? null : RabbitProducerHelper.text(headers.get("tracestate"));
      TraceContext context =
          tracer.begin(Kind.MESSAGE, service, System.nanoTime(), traceparent, tracestate);
      if (context != null) {
        tracer.setServiceName(context, service, true);
      }
      return context;
    } catch (Throwable t) {
      Argos.tracer().moduleError(RabbitModule.MODULE_ID, t);
      return null;
    }
  }

  /** {@link RabbitListenerAdvice} exit: ends {@code context}, with the listener's exception. */
  public static void exit(TraceContext context, Throwable error) {
    try {
      Argos.tracer().end(context, MESSAGE_STATUS, null, null, error, System.nanoTime());
    } catch (Throwable t) {
      Argos.tracer().moduleError(RabbitModule.MODULE_ID, t);
    }
  }
}
