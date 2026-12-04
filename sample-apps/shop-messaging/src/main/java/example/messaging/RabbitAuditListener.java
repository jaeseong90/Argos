/* SPDX-License-Identifier: Apache-2.0 */
package example.messaging;

import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageListener;

/**
 * A plain Spring AMQP {@code MessageListener} of shop-messaging. Outside {@code io.argos.*} on
 * purpose: the agent never instruments its own packages, and this is the application class the
 * rabbitmq module instruments (the {@code @RabbitListener} adapter is Spring's).
 */
public final class RabbitAuditListener implements MessageListener {
  private final AuditListener.Received received;

  public RabbitAuditListener(AuditListener.Received received) {
    this.received = received;
  }

  @Override
  public void onMessage(Message message) {
    Object traceparent = message.getMessageProperties().getHeaders().get("traceparent");
    received.record(1, traceparent == null ? null : traceparent.toString());
  }
}
