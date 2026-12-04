/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.sample.messaging;

import example.messaging.AuditListener;
import jakarta.jms.ConnectionFactory;
import jakarta.jms.JMSException;
import jakarta.jms.Message;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jms.annotation.JmsListener;
import org.springframework.jms.listener.DefaultMessageListenerContainer;

/**
 * The JMS listeners on the embedded Artemis broker: a {@code @JmsListener} on {@value #ORDERS} and
 * a plain {@code jakarta.jms.MessageListener} on {@value #AUDIT} ({@link AuditListener}, in its own
 * listener container). Each records what arrived in {@link Received}.
 */
@Configuration
public class JmsListeners {
  /** Queue of the {@code @JmsListener}. */
  public static final String ORDERS = "orders.queue";

  /** Queue of the plain listener. */
  public static final String AUDIT = "audit.queue";

  private final Received received;

  public JmsListeners(Received received) {
    this.received = received;
  }

  @JmsListener(destination = ORDERS)
  public void onOrder(Message message) throws JMSException {
    received.record("jms:" + ORDERS, 1, property(message));
  }

  /** The plain listener's container (no Spring adapter between the container and it). */
  @Bean
  public DefaultMessageListenerContainer auditContainer(ConnectionFactory connectionFactory) {
    DefaultMessageListenerContainer container = new DefaultMessageListenerContainer();
    container.setConnectionFactory(connectionFactory);
    container.setDestinationName(AUDIT);
    container.setMessageListener(
        new AuditListener(
            (count, traceparent) -> received.record("jms:" + AUDIT, count, traceparent)));
    return container;
  }

  static String property(Message message) throws JMSException {
    return message.propertyExists("traceparent") ? message.getStringProperty("traceparent") : null;
  }
}
