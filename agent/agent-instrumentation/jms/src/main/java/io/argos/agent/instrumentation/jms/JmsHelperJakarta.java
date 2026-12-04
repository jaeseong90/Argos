/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.jms;

import io.argos.agent.bootstrap.Argos;
import io.argos.agent.bootstrap.TraceContext;
import jakarta.jms.Destination;
import jakarta.jms.Message;
import jakarta.jms.Queue;
import jakarta.jms.Topic;

/**
 * The jakarta JMS part of {@link JmsHelperCommon} (F-A16, ADR-0010 C-279 A (3)), injected into the
 * class loader of the listener (10 §5.4): reads the destination name and the trace context
 * properties of a jakarta.jms {@code Message} (getters only: {@code getJMSDestination}, {@code
 * getQueueName}/{@code getTopicName}, {@code propertyExists}, {@code getStringProperty}). No static
 * state.
 */
public final class JmsHelperJakarta {
  private JmsHelperJakarta() {}

  /** {@link JakartaListenerAdvice} enter. */
  public static TraceContext enter(Object message) {
    try {
      if (!(message instanceof Message) || JmsHelperCommon.busy()) {
        return null;
      }
      Message m = (Message) message;
      return JmsHelperCommon.begin(
          destination(m),
          property(m, JmsHelperCommon.TRACEPARENT),
          property(m, JmsHelperCommon.TRACESTATE));
    } catch (Throwable t) {
      Argos.tracer().moduleError(JmsModule.MODULE_ID, t);
      return null;
    }
  }

  /** The queue or topic name of the message's destination, or null. */
  static String destination(Message message) {
    try {
      Destination destination = message.getJMSDestination();
      if (destination instanceof Queue) {
        return ((Queue) destination).getQueueName();
      }
      if (destination instanceof Topic) {
        return ((Topic) destination).getTopicName();
      }
      return null;
    } catch (Exception e) {
      return null;
    }
  }

  /** A string property of the message, or null (absent or not readable). */
  static String property(Message message, String name) {
    try {
      return message.propertyExists(name) ? message.getStringProperty(name) : null;
    } catch (Exception e) {
      return null;
    }
  }
}
