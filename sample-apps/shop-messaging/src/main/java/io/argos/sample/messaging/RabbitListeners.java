/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.sample.messaging;

import java.util.List;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

/**
 * The {@code @RabbitListener} methods (ADR-0010 C-281 (2)): a record listener on {@value #ORDERS}
 * (reached through the default exchange) and a batch listener on {@value #ORDERS_BATCH} (container
 * factory {@code rabbitBatchFactory} of {@link RabbitConfig}, batches of up to 5 messages). The
 * queues, the exchange {@value #EVENTS} and the plain listener of {@value #AUDIT} are declared in
 * {@link RabbitConfig}. The listeners start only when {@code SAMPLE_RABBIT_LISTENERS} is true (a
 * broker is configured). Each records what arrived in {@link Received}.
 */
@Component
public class RabbitListeners {
  public static final String ORDERS = "shop.orders";
  public static final String ORDERS_BATCH = "shop.orders.batch";
  public static final String AUDIT = "shop.audit";
  public static final String EVENTS = "shop.events";
  public static final String AUDIT_KEY = "audit";

  private final Received received;

  public RabbitListeners(Received received) {
    this.received = received;
  }

  @RabbitListener(id = "rabbit-orders-listener", queues = ORDERS)
  public void onOrder(Message message) {
    received.record("rabbitmq:" + ORDERS, 1, traceparent(message));
  }

  @RabbitListener(
      id = "rabbit-orders-batch-listener",
      queues = ORDERS_BATCH,
      containerFactory = "rabbitBatchFactory")
  public void onOrders(List<Message> messages) {
    if (!messages.isEmpty()) {
      received.record(
          "rabbitmq-batch:" + ORDERS_BATCH, messages.size(), traceparent(messages.get(0)));
    }
  }

  static String traceparent(Message message) {
    Object value = message.getMessageProperties().getHeaders().get("traceparent");
    return value == null ? null : value.toString();
  }
}
