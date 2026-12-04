/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.rabbitmq;

import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.LongString;
import io.argos.agent.bootstrap.Argos;
import io.argos.agent.bootstrap.ContextStore;
import io.argos.agent.bootstrap.StepType;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.bootstrap.Tracer;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

/**
 * Records {@code RabbitTemplate} sends as outgoing-call steps (F-A37, ADR-0010 C-281 (2)), injected
 * into the class loader of Spring AMQP (10 §5.4): bootstrap API, JDK, Spring AMQP and amqp-client
 * types only, no static state.
 *
 * <ul>
 *   <li>Host: {@code amqp://host:port} of the broker the channel's connection is connected to (the
 *       host name the connection was opened with, never a reverse lookup), kept per connection; for
 *       a send that could not open a connection, the connection factory's host and port.
 *   <li>Operation: {@code <exchange>/<routing key>}, {@code (default)} for the default (empty)
 *       exchange; the template's default exchange and routing key when the call names none. Neither
 *       the body nor any header value is read, except the propagation headers.
 *   <li>Propagation: {@code traceparent} and {@code tracestate} message headers as {@code
 *       Tracer.outgoingHeaders} decides for the broker's host (ADR-0010 C-142: {@code
 *       propagation.exclude-hosts} sets none, the application's own {@code traceparent} is kept
 *       with {@code propagation.preserve-incoming} and named in the operation, an {@code argos=}
 *       entry only for {@code propagation.argos-state.hosts}). A {@code traceparent} of the
 *       transaction's own trace (a message sent again) is replaced, not kept.
 *   <li>Step: a {@code MESSAGE} step around {@code doSend}: the hand-over to the channel, not a
 *       publisher confirm. A send that throws fails the step (the cause chain classifies it).
 * </ul>
 */
public final class RabbitProducerHelper {
  /** Scheme of the host text (ADR-0010 C-281 (2)). */
  static final String SCHEME = "amqp";

  /** Host of a send whose broker is not known. */
  static final String UNKNOWN_HOST = "unknown";

  /** Operation text of the default (empty) exchange. */
  static final String DEFAULT_EXCHANGE = "(default)";

  static final String TRACEPARENT = "traceparent";
  static final String TRACESTATE = "tracestate";

  /** Characters of an exchange name or a routing key at most (AMQP short strings: 255 bytes). */
  static final int MAX_NAME_CHARS = 255;

  /** Links of a cause chain read at most. */
  static final int MAX_CAUSES = 8;

  private RabbitProducerHelper() {}

  /**
   * {@link RabbitSendAdvice} enter: adds the propagation headers to {@code message} and opens the
   * step; returns {@code {seq, hostId, startNanos}} or null outside a transaction.
   */
  public static long[] start(
      Object template, Object channel, String exchange, String routingKey, Object message) {
    try {
      if (!(message instanceof Message)) {
        return null;
      }
      Tracer tracer = Argos.tracer();
      TraceContext context = tracer.current();
      if (context == null) {
        return null;
      }
      long startNanos = System.nanoTime();
      Connection connection =
          channel instanceof Channel ? ((Channel) channel).getConnection() : null;
      String host = null;
      long hostId = 0L;
      if (connection != null) {
        Long known = ContextStore.of(Connection.class, Long.class).get(connection);
        host = ContextStore.of(Connection.class, String.class).get(connection);
        if (known == null) {
          host = hostName(connection.getAddress());
          hostId = tracer.hostId(SCHEME, host, connection.getPort());
          if (hostId != 0 && host != null) {
            ContextStore.of(Connection.class, Long.class).put(connection, Long.valueOf(hostId));
            ContextStore.of(Connection.class, String.class).put(connection, host);
          }
        } else {
          hostId = known.longValue();
        }
      }
      if (hostId == 0L) {
        String[] fallback = factoryHost(template);
        host = fallback[0];
        hostId = tracer.hostId(SCHEME, host, Integer.parseInt(fallback[1], 10));
      }
      String preserved =
          propagate(tracer, context, host, ((Message) message).getMessageProperties());
      String operation = operation(template, exchange, routingKey);
      if (preserved != null) {
        // As for HTTP clients (10 §8): the application's own traceparent follows the operation.
        operation = operation + " " + preserved;
      }
      int seq = tracer.callStart(context, StepType.MESSAGE, hostId, operation, startNanos);
      return new long[] {seq, hostId, startNanos};
    } catch (Throwable t) {
      Argos.tracer().moduleError(RabbitModule.MODULE_ID, t);
      return null;
    }
  }

  /** {@link RabbitSendAdvice} exit: closes the step with the outcome of {@code doSend}. */
  public static void end(long[] call, Throwable error) {
    try {
      Argos.tracer()
          .httpEnd(
              Argos.tracer().current(),
              (int) call[0],
              call[1],
              0,
              error,
              call[2],
              System.nanoTime());
    } catch (Throwable t) {
      Argos.tracer().moduleError(RabbitModule.MODULE_ID, t);
    }
  }

  /**
   * {@link RabbitConnectFailAdvice} enter: {@code {startNanos}} inside a transaction, else null.
   */
  public static long[] sendStart() {
    try {
      return Argos.tracer().current() == null ? null : new long[] {System.nanoTime()};
    } catch (Throwable t) {
      Argos.tracer().moduleError(RabbitModule.MODULE_ID, t);
      return null;
    }
  }

  /**
   * {@link RabbitConnectFailAdvice} exit: when {@code error} says that no connection to the broker
   * could be opened, records the failed send (step and statistic) of the connection factory's host.
   */
  public static void sendFailed(
      Object template, String exchange, String routingKey, long[] start, Throwable error) {
    if (error == null || !connectFailure(error)) {
      return;
    }
    try {
      Tracer tracer = Argos.tracer();
      TraceContext context = tracer.current();
      if (context == null) {
        return;
      }
      String[] address = factoryHost(template);
      long hostId = tracer.hostId(SCHEME, address[0], Integer.parseInt(address[1], 10));
      int seq =
          tracer.callStart(
              context,
              StepType.MESSAGE,
              hostId,
              operation(template, exchange, routingKey),
              start[0]);
      tracer.httpEnd(context, seq, hostId, 0, error, start[0], System.nanoTime());
    } catch (Throwable t) {
      Argos.tracer().moduleError(RabbitModule.MODULE_ID, t);
    }
  }

  /**
   * True when a {@code ConnectException}, {@code UnknownHostException}, {@code
   * NoRouteToHostException} or {@code SocketTimeoutException} (a connect timeout; subclasses
   * included) is in the first links of the cause chain: no connection could be opened, which a
   * publish on an open channel never reports (a publish writes, it does not wait for a reply).
   */
  @SuppressWarnings("ReferenceEquality") // a self-referencing cause ends the chain (identity)
  static boolean connectFailure(Throwable error) {
    Throwable link = error;
    for (int depth = 0; link != null && depth < MAX_CAUSES; depth++) {
      if (link instanceof java.net.ConnectException
          || link instanceof java.net.UnknownHostException
          || link instanceof java.net.NoRouteToHostException
          || link instanceof java.net.SocketTimeoutException) {
        return true;
      }
      Throwable cause = link.getCause();
      if (cause == link) {
        break;
      }
      link = cause;
    }
    return false;
  }

  /** {@code {host, port}} of the template's connection factory ({@code {"unknown", "0"}}). */
  static String[] factoryHost(Object template) {
    if (template instanceof RabbitTemplate) {
      ConnectionFactory factory = ((RabbitTemplate) template).getConnectionFactory();
      String host = factory == null ? null : factory.getHost();
      if (host != null && !host.isEmpty()) {
        return new String[] {host, String.valueOf(factory.getPort())};
      }
    }
    return new String[] {UNKNOWN_HOST, "0"};
  }

  /**
   * The name the connection was opened with ({@code InetAddress.toString()} is {@code
   * name/address}, without a lookup), else the literal address; null for no address.
   */
  static String hostName(InetAddress address) {
    if (address == null) {
      return null;
    }
    String text = address.toString();
    int slash = text.indexOf('/');
    return slash > 0 ? text.substring(0, slash) : address.getHostAddress();
  }

  /** {@code <exchange>/<routing key>}, the template's defaults for a null exchange or key. */
  static String operation(Object template, String exchange, String routingKey) {
    String e = exchange;
    String k = routingKey;
    if (template instanceof RabbitTemplate) {
      if (e == null) {
        e = ((RabbitTemplate) template).getExchange();
      }
      if (k == null) {
        k = ((RabbitTemplate) template).getRoutingKey();
      }
    }
    return operation(e, k);
  }

  /** {@code <exchange>/<routing key>}; {@code (default)} for an empty exchange. */
  static String operation(String exchange, String routingKey) {
    String e =
        exchange == null || exchange.isEmpty() ? DEFAULT_EXCHANGE : clean(exchange, MAX_NAME_CHARS);
    String k = routingKey == null ? "" : clean(routingKey, MAX_NAME_CHARS);
    return e + "/" + k;
  }

  /** {@code text} cut at {@code max} characters, control characters as {@code ?}. */
  static String clean(String text, int max) {
    int length = Math.min(text.length(), max);
    StringBuilder out = new StringBuilder(length);
    for (int i = 0; i < length; i++) {
      char c = text.charAt(i);
      out.append(c < 0x20 || c == 0x7f ? '?' : c);
    }
    return out.toString();
  }

  /**
   * Sets {@code traceparent} and {@code tracestate} on {@code properties} as the tracer decides for
   * {@code host}; returns the application's own {@code traceparent} when it was kept (null
   * otherwise).
   */
  static String propagate(
      Tracer tracer, TraceContext context, String host, MessageProperties properties) {
    if (properties == null) {
      return null;
    }
    Map<String, Object> headers = properties.getHeaders();
    String existingParent = headers == null ? null : text(headers.get(TRACEPARENT));
    String existingState = headers == null ? null : text(headers.get(TRACESTATE));
    if (existingParent != null && ownTrace(existingParent, context)) {
      // Set by this transaction on an earlier send of the same message: replaced, not kept.
      existingParent = null;
      existingState = null;
    }
    String[] out =
        tracer.outgoingHeaders(
            context, host == null ? UNKNOWN_HOST : host, existingParent, existingState);
    if (out == null) {
      return null;
    }
    if (out[0] != null) {
      properties.setHeader(TRACEPARENT, out[0]);
    }
    if (out[1] != null) {
      properties.setHeader(TRACESTATE, out[1]);
    }
    return out[0] == null ? existingParent : null;
  }

  /** True when {@code traceparent} carries the trace id of {@code context}. */
  static boolean ownTrace(String traceparent, TraceContext context) {
    if (traceparent.length() < 35) {
      return false;
    }
    String traceId = traceparent.substring(3, 35).toLowerCase(Locale.ROOT);
    return traceId.equals(hex16(context.traceIdHi) + hex16(context.traceIdLo));
  }

  private static String hex16(long value) {
    String hex = Long.toHexString(value);
    StringBuilder out = new StringBuilder(16);
    for (int i = hex.length(); i < 16; i++) {
      out.append('0');
    }
    return out.append(hex).toString();
  }

  /**
   * A header value as text: a {@code String}, the UTF-8 of a {@code byte[]}, an amqp-client {@code
   * LongString} (the form a header has before Spring converts it); null for anything else.
   */
  static String text(Object value) {
    if (value instanceof String) {
      return (String) value;
    }
    if (value instanceof byte[]) {
      return new String((byte[]) value, StandardCharsets.UTF_8);
    }
    if (value instanceof LongString) {
      return new String(((LongString) value).getBytes(), StandardCharsets.UTF_8);
    }
    return null;
  }
}
