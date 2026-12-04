/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.jms;

import io.argos.agent.bootstrap.Argos;
import io.argos.agent.bootstrap.Kind;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.bootstrap.Tracer;

/**
 * One MESSAGE transaction per JMS listener invocation (F-A16, ADR-0010 C-279 A (3)), bootstrap API
 * only, no static state (the namespace helpers {@link JmsHelperJavax} and {@link JmsHelperJakarta}
 * read the message):
 *
 * <ul>
 *   <li>Service name {@code jms:<destination>} (the queue or topic name, {@code jms:unknown} when
 *       the message carries none), fixed.
 *   <li>The message's {@code traceparent} and {@code tracestate} string properties are adopted when
 *       present (a producer that sets them; JMS sending is not instrumented).
 *   <li>Only when the thread runs no transaction: an adapter that delegates to its other {@code
 *       onMessage} adds nothing, and a listener called inside another transaction is part of it.
 *   <li>Status 0 (11 {@code http_status}: no HTTP status); the listener's exception marks the
 *       transaction as an error and passes unchanged.
 * </ul>
 */
public final class JmsHelperCommon {
  /** Prefix of every service name of a consumed message. */
  static final String PREFIX = "jms:";

  static final String TRACEPARENT = "traceparent";
  static final String TRACESTATE = "tracestate";

  /** Characters of a destination in a service name at most. */
  static final int MAX_DESTINATION_CHARS = 200;

  /** Status of an ended MESSAGE transaction (11 {@code http_status}: 0, no HTTP status). */
  static final int MESSAGE_STATUS = 0;

  private JmsHelperCommon() {}

  /** True when the current thread runs a transaction already (nothing is begun then). */
  static boolean busy() {
    return Argos.tracer().current() != null;
  }

  /** Begins the MESSAGE transaction of a message from {@code destination}; null when not. */
  static TraceContext begin(String destination, String traceparent, String tracestate) {
    Tracer tracer = Argos.tracer();
    String name = destination == null || destination.trim().isEmpty() ? "unknown" : destination;
    if (name.length() > MAX_DESTINATION_CHARS) {
      name = name.substring(0, MAX_DESTINATION_CHARS);
    }
    String service = PREFIX + name;
    TraceContext context =
        tracer.begin(Kind.MESSAGE, service, System.nanoTime(), traceparent, tracestate);
    if (context != null) {
      tracer.setServiceName(context, service, true);
    }
    return context;
  }

  /** Ends {@code context}, with the listener's exception. */
  public static void exit(TraceContext context, Throwable error) {
    try {
      Argos.tracer().end(context, MESSAGE_STATUS, null, null, error, System.nanoTime());
    } catch (Throwable t) {
      Argos.tracer().moduleError(JmsModule.MODULE_ID, t);
    }
  }
}
