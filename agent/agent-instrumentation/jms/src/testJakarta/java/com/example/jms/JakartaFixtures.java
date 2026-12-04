/* SPDX-License-Identifier: Apache-2.0 */
package com.example.jms;

import io.argos.agent.bootstrap.Argos;
import io.argos.agent.bootstrap.TraceContext;
import jakarta.jms.Message;
import jakarta.jms.MessageListener;
import jakarta.jms.Queue;
import jakarta.jms.TextMessage;
import jakarta.jms.Topic;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.jms.listener.adapter.MessagingMessageListenerAdapter;
import org.springframework.messaging.handler.annotation.support.DefaultMessageHandlerMethodFactory;

/**
 * jakarta JMS and Spring JMS 6.2 and 7.0 calls of the jms module tests, behind signatures with JDK
 * and bootstrap types only (the test classes must not load JMS before the module is installed).
 * Messages are dynamic proxies of {@code TextMessage} (no broker). An application package, so the
 * agent's ignore rules do not skip it.
 */
@SuppressWarnings("StatementSwitchToExpressionSwitch") // shared with the Java 8 javax fixture
public final class JakartaFixtures {
  /** The transaction the last listener saw, and how often a listener ran. */
  public static volatile TraceContext seen;

  public static final AtomicInteger INVOCATIONS = new AtomicInteger();

  public static volatile String payload;

  private JakartaFixtures() {}

  /**
   * A text message from {@code destination} ({@code queue:<name>} or {@code topic:<name>}) with the
   * string properties {@code properties} (name, value, ...).
   */
  static TextMessage message(String destination, String text, String... properties) {
    final Map<String, String> props = new LinkedHashMap<String, String>();
    for (int i = 0; i + 1 < properties.length; i += 2) {
      props.put(properties[i], properties[i + 1]);
    }
    final Object dest = destination == null ? null : destination(destination);
    final String body = text;
    return (TextMessage)
        Proxy.newProxyInstance(
            JakartaFixtures.class.getClassLoader(),
            new Class<?>[] {TextMessage.class},
            new InvocationHandler() {
              @Override
              public Object invoke(Object proxy, Method method, Object[] args) {
                String name = method.getName();
                switch (name) {
                  case "getJMSDestination":
                    return dest;
                  case "getText":
                    return body;
                  case "propertyExists":
                    return props.containsKey((String) args[0]);
                  case "getStringProperty":
                  case "getObjectProperty":
                    return props.get((String) args[0]);
                  case "getPropertyNames":
                    return Collections.enumeration(props.keySet());
                  case "toString":
                    return "TextMessage(" + destination + ")";
                  case "hashCode":
                    return System.identityHashCode(proxy);
                  case "equals":
                    return same(proxy, args[0]);
                  default:
                    return defaultValue(method.getReturnType());
                }
              }
            });
  }

  private static Object destination(String spec) {
    final boolean topic = spec.startsWith("topic:");
    final String name = spec.substring(spec.indexOf(':') + 1);
    return Proxy.newProxyInstance(
        JakartaFixtures.class.getClassLoader(),
        new Class<?>[] {topic ? Topic.class : Queue.class},
        new InvocationHandler() {
          @Override
          public Object invoke(Object proxy, Method method, Object[] args) {
            if (method.getName().equals("getQueueName")
                || method.getName().equals("getTopicName")) {
              return name;
            }
            if (method.getName().equals("toString")) {
              return spec;
            }
            return defaultValue(method.getReturnType());
          }
        });
  }

  @SuppressWarnings("ReferenceEquality") // proxy identity
  static boolean same(Object a, Object b) {
    return a == b;
  }

  static Object defaultValue(Class<?> type) {
    if (type == boolean.class) {
      return false;
    }
    if (type == int.class) {
      return 0;
    }
    if (type == long.class) {
      return 0L;
    }
    if (type == byte.class) {
      return (byte) 0;
    }
    if (type == short.class) {
      return (short) 0;
    }
    if (type == float.class) {
      return 0f;
    }
    if (type == double.class) {
      return 0d;
    }
    return null;
  }

  /** A plain JMS listener; the text {@code boom} makes it throw. */
  static final class PlainListener implements MessageListener {
    @Override
    public void onMessage(Message message) {
      INVOCATIONS.incrementAndGet();
      seen = Argos.tracer().current();
      try {
        if ("boom".equals(((TextMessage) message).getText())) {
          throw new IllegalStateException("listener failed");
        }
      } catch (jakarta.jms.JMSException e) {
        throw new IllegalStateException(e);
      }
    }
  }

  /** The bean of a {@code @JmsListener} method. */
  public static final class OrderHandler {
    public void handle(String text) {
      INVOCATIONS.incrementAndGet();
      payload = text;
      seen = Argos.tracer().current();
    }
  }

  /** Calls a plain listener with one message; rethrows its exception. */
  public static void plain(String destination, String text, String... properties) {
    new PlainListener().onMessage(message(destination, text, properties));
  }

  /**
   * Calls Spring's {@code MessagingMessageListenerAdapter} (the {@code @JmsListener} adapter) for
   * {@link OrderHandler#handle} with one message, as the container does ({@code onMessage(message,
   * session)}), or through its plain {@code onMessage(message)} when {@code plain}.
   */
  public static void annotated(String destination, String text, boolean plain, String... properties)
      throws Exception {
    DefaultMessageHandlerMethodFactory factory = new DefaultMessageHandlerMethodFactory();
    factory.afterPropertiesSet();
    MessagingMessageListenerAdapter adapter = new MessagingMessageListenerAdapter();
    adapter.setHandlerMethod(
        factory.createInvocableHandlerMethod(
            new OrderHandler(), OrderHandler.class.getMethod("handle", String.class)));
    TextMessage message = message(destination, text, properties);
    if (plain) {
      adapter.onMessage(message);
    } else {
      adapter.onMessage(message, null);
    }
  }
}
