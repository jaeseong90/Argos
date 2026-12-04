/* SPDX-License-Identifier: Apache-2.0 */
package example.messaging;

import jakarta.jms.JMSException;
import jakarta.jms.Message;
import jakarta.jms.MessageListener;
import jakarta.jms.TextMessage;

/**
 * A plain {@code jakarta.jms.MessageListener} of shop-messaging. Outside {@code io.argos.*} on
 * purpose: the agent never instruments its own packages, and this is the application class the jms
 * module instruments (the {@code @JmsListener} adapter is Spring's).
 */
public final class AuditListener implements MessageListener {
  private final Received received;

  public AuditListener(Received received) {
    this.received = received;
  }

  /** What the listener reports per message: the message count (0 or 1) and its traceparent. */
  @FunctionalInterface
  public interface Received {
    void record(int count, String traceparent);
  }

  @Override
  public void onMessage(Message message) {
    try {
      String text = message instanceof TextMessage t ? t.getText() : null;
      String traceparent =
          message.propertyExists("traceparent") ? message.getStringProperty("traceparent") : null;
      received.record(text == null ? 0 : 1, traceparent);
    } catch (JMSException e) {
      throw new IllegalStateException(e);
    }
  }
}
