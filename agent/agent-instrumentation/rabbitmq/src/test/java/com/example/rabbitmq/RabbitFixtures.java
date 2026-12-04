/* SPDX-License-Identifier: Apache-2.0 */
package com.example.rabbitmq;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import io.argos.agent.bootstrap.Argos;
import io.argos.agent.bootstrap.TraceContext;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageListener;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.connection.Connection;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.api.ChannelAwareMessageListener;

/**
 * Spring AMQP calls of the rabbitmq module tests, behind signatures with JDK and bootstrap types
 * only (the test classes must not load Spring AMQP before the module is installed). Uses API that
 * Spring AMQP 2.4 and 4.1 share. No broker: a template either publishes through a channel of the
 * tests ({@link #fakeTemplate}: records what reaches {@code basicPublish}) or connects to a port
 * nobody listens on ({@link #refusedTemplate}). An application package, so the agent's ignore rules
 * do not skip it.
 */
public final class RabbitFixtures {
  /** The transaction the last listener saw (bootstrap type), and how often listeners ran. */
  public static volatile TraceContext seen;

  public static final AtomicInteger INVOCATIONS = new AtomicInteger();

  /** The headers of every message that reached {@code basicPublish} of a fake channel. */
  public static final List<Map<String, Object>> PUBLISHED =
      new CopyOnWriteArrayList<Map<String, Object>>();

  private RabbitFixtures() {}

  /**
   * A template whose connection factory hands out a channel of the tests, connected (as {@code
   * getConnection().getAddress()} says) to {@code host}/127.0.0.1 port {@code port}; the factory
   * itself names the host {@code factory-host}.
   */
  public static Object fakeTemplate(String host, int port) throws UnknownHostException {
    final InetAddress address = InetAddress.getByAddress(host, new byte[] {127, 0, 0, 1});
    final int brokerPort = port;
    final Object amqpConnection =
        proxy(
            com.rabbitmq.client.Connection.class,
            (p, m, a) -> {
              if (m.getName().equals("getAddress")) {
                return address;
              }
              if (m.getName().equals("getPort")) {
                return brokerPort;
              }
              return defaults(p, m, a);
            });
    final Object channel =
        proxy(
            Channel.class,
            (p, m, a) -> {
              if (m.getName().equals("getConnection")) {
                return amqpConnection;
              }
              if (m.getName().equals("basicPublish")) {
                for (Object arg : a) {
                  if (arg instanceof AMQP.BasicProperties) {
                    Map<String, Object> headers = ((AMQP.BasicProperties) arg).getHeaders();
                    PUBLISHED.add(
                        headers == null ? new java.util.HashMap<String, Object>() : headers);
                  }
                }
                return null;
              }
              return defaults(p, m, a);
            });
    final Object springConnection =
        proxy(
            Connection.class,
            (p, m, a) -> {
              if (m.getName().equals("createChannel")) {
                return channel;
              }
              if (m.getName().equals("getDelegate")) {
                return amqpConnection;
              }
              return defaults(p, m, a);
            });
    ConnectionFactory factory =
        (ConnectionFactory)
            proxy(
                ConnectionFactory.class,
                (p, m, a) -> {
                  if (m.getName().equals("createConnection")) {
                    return springConnection;
                  }
                  if (m.getName().equals("getHost")) {
                    return "factory-host";
                  }
                  if (m.getName().equals("getPort")) {
                    return 5672;
                  }
                  return defaults(p, m, a);
                });
    return new RabbitTemplate(factory);
  }

  /** A template with a real caching connection factory of 127.0.0.1:{@code port}. */
  public static Object refusedTemplate(int port) {
    CachingConnectionFactory factory = new CachingConnectionFactory("127.0.0.1", port);
    // Long enough for a refusal: Windows reports a refused loopback connect after about 2 s.
    factory.setConnectionTimeout(10_000);
    return new RabbitTemplate(factory);
  }

  public static void destroy(Object template) {
    ConnectionFactory factory = ((RabbitTemplate) template).getConnectionFactory();
    if (factory instanceof CachingConnectionFactory) {
      ((CachingConnectionFactory) factory).destroy();
    }
  }

  /**
   * {@code convertAndSend(exchange, routingKey, "order")}, with the application's own {@code
   * traceparent} header when not null; returns {@code {traceparent, tracestate, outcome}} of the
   * published message ({@code outcome}: "ok" or the exception class name).
   */
  public static String[] send(
      Object template, String exchange, String routingKey, final String appTraceparent) {
    int before = PUBLISHED.size();
    String outcome = "ok";
    try {
      if (appTraceparent == null) {
        ((RabbitTemplate) template).convertAndSend(exchange, routingKey, "order");
      } else {
        ((RabbitTemplate) template)
            .convertAndSend(
                exchange,
                routingKey,
                "order",
                message -> {
                  message.getMessageProperties().setHeader("traceparent", appTraceparent);
                  return message;
                });
      }
    } catch (RuntimeException e) {
      outcome = e.getClass().getName();
    }
    Map<String, Object> headers =
        PUBLISHED.size() > before ? PUBLISHED.get(PUBLISHED.size() - 1) : null;
    return new String[] {
      headers == null ? null : text(headers.get("traceparent")),
      headers == null ? null : text(headers.get("tracestate")),
      outcome
    };
  }

  /** {@code send} of a message without exchange and routing key: the template's defaults. */
  public static void sendDefaults(Object template, String exchange, String routingKey) {
    RabbitTemplate t = (RabbitTemplate) template;
    t.setExchange(exchange);
    t.setRoutingKey(routingKey);
    t.convertAndSend("order");
  }

  private static String text(Object value) {
    if (value == null) {
      return null;
    }
    if (value instanceof byte[]) {
      return new String((byte[]) value, StandardCharsets.UTF_8);
    }
    return value.toString();
  }

  /** A message consumed from {@code queue}, with the {@code traceparent} header when not null. */
  static Message message(String queue, String body, String traceparent) {
    MessageProperties properties = new MessageProperties();
    properties.setConsumerQueue(queue);
    if (traceparent != null) {
      properties.setHeader("traceparent", traceparent);
    }
    return new Message(body.getBytes(StandardCharsets.UTF_8), properties);
  }

  /** A plain message listener; a body {@code boom} makes it throw. */
  static final class RecordListener implements MessageListener {
    @Override
    public void onMessage(Message message) {
      INVOCATIONS.incrementAndGet();
      seen = Argos.tracer().current();
      if ("boom".equals(new String(message.getBody(), StandardCharsets.UTF_8))) {
        throw new IllegalStateException("listener failed");
      }
    }
  }

  /** A channel-aware listener (the shape of the {@code @RabbitListener} adapter). */
  static final class ChannelListener implements ChannelAwareMessageListener {
    @Override
    public void onMessage(Message message, Channel channel) {
      INVOCATIONS.incrementAndGet();
      seen = Argos.tracer().current();
    }
  }

  /** A listener that delegates to another one (an adapter chain). */
  static final class DelegatingListener implements MessageListener {
    private final MessageListener delegate = new RecordListener();

    @Override
    public void onMessage(Message message) {
      delegate.onMessage(message);
    }
  }

  /** A batch listener. */
  static final class BatchListener implements ChannelAwareMessageListener {
    @Override
    public void onMessage(Message message, Channel channel) {
      INVOCATIONS.incrementAndGet();
    }

    @Override
    public void onMessageBatch(List<Message> messages, Channel channel) {
      INVOCATIONS.incrementAndGet();
      seen = Argos.tracer().current();
    }
  }

  /** Calls a plain listener with one message; rethrows its exception. */
  public static void plain(String queue, String body, String traceparent) {
    new RecordListener().onMessage(message(queue, body, traceparent));
  }

  /** Calls a channel-aware listener with one message. */
  public static void channelAware(String queue, String traceparent) throws Exception {
    new ChannelListener().onMessage(message(queue, "v", traceparent), null);
  }

  /** Calls a listener that delegates to a plain listener. */
  public static void delegating(String queue) {
    new DelegatingListener().onMessage(message(queue, "v", null));
  }

  /** Calls a batch listener with {@code count} messages of {@code queue}. */
  public static void batch(String queue, int count, String firstTraceparent) {
    List<Message> messages = new ArrayList<Message>();
    for (int i = 0; i < count; i++) {
      messages.add(message(queue, "v" + i, i == 0 ? firstTraceparent : null));
    }
    new BatchListener().onMessageBatch(messages, null);
  }

  private static Object proxy(Class<?> type, InvocationHandler handler) {
    return Proxy.newProxyInstance(
        RabbitFixtures.class.getClassLoader(), new Class<?>[] {type}, handler);
  }

  /** Object methods by identity, {@code isOpen} true, else the zero value of the return type. */
  @SuppressWarnings("ReferenceEquality") // a proxy equals only itself
  static Object defaults(Object proxy, Method method, Object[] args) {
    String name = method.getName();
    if (name.equals("equals")) {
      return proxy == args[0];
    }
    if (name.equals("hashCode")) {
      return System.identityHashCode(proxy);
    }
    if (name.equals("toString")) {
      return "fake-" + method.getDeclaringClass().getSimpleName();
    }
    if (name.equals("isOpen")) {
      return true;
    }
    Class<?> type = method.getReturnType();
    if (type == boolean.class) {
      return false;
    }
    if (type == int.class) {
      return 0;
    }
    if (type == long.class) {
      return 0L;
    }
    if (type == short.class) {
      return (short) 0;
    }
    if (type == byte.class) {
      return (byte) 0;
    }
    if (type == double.class) {
      return 0.0d;
    }
    if (type == float.class) {
      return 0.0f;
    }
    if (type == char.class) {
      return (char) 0;
    }
    return null;
  }
}
