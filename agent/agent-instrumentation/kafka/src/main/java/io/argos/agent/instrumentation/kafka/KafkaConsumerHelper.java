/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.kafka;

import io.argos.agent.bootstrap.Argos;
import io.argos.agent.bootstrap.Kind;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.bootstrap.Tracer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.Headers;

/**
 * One MESSAGE transaction per Spring Kafka listener invocation (F-A16, ADR-0010 C-279 A (3)),
 * injected into the class loader of kafka-clients (10 §5.4): bootstrap API, JDK and kafka-clients
 * types only, no static state.
 *
 * <ul>
 *   <li>A record listener's invocation is one transaction, a batch listener's invocation (a {@code
 *       List} of records) is one transaction for the whole batch.
 *   <li>Service name {@code kafka:<topic>} (of the first record of a batch), fixed.
 *   <li>The record's {@code traceparent} and {@code tracestate} headers are adopted (the first
 *       record's for a batch), so that the producer's transaction and this one are one trace.
 *   <li>Only when the thread runs no transaction: the adapters a container chains ({@code
 *       RecordMessagingMessageListenerAdapter} inside a filtering or retrying adapter) add nothing,
 *       and a listener called inside another transaction is part of it.
 *   <li>Status 0 (11 {@code http_status}: no HTTP status); an exception of the listener marks the
 *       transaction as an error and passes unchanged.
 * </ul>
 *
 * A plain {@code KafkaConsumer.poll()} loop has no invocation boundary and creates no transaction.
 */
public final class KafkaConsumerHelper {
  /** Prefix of every service name of a consumed record. */
  static final String PREFIX = "kafka:";

  /** Status of an ended MESSAGE transaction (11 {@code http_status}: 0, no HTTP status). */
  static final int MESSAGE_STATUS = 0;

  /** Characters of a topic in a service name at most (Kafka allows 249). */
  static final int MAX_TOPIC_CHARS = 249;

  private KafkaConsumerHelper() {}

  /**
   * {@link KafkaListenerAdvice} enter: begins the MESSAGE transaction of {@code data} (a {@code
   * ConsumerRecord} or a {@code List} of them) on the current thread; null when the thread runs one
   * already, the data is no record, or the agent cannot record.
   */
  @SuppressWarnings("rawtypes")
  public static TraceContext enter(Object data) {
    try {
      Tracer tracer = Argos.tracer();
      if (tracer.current() != null) {
        return null;
      }
      ConsumerRecord record = null;
      if (data instanceof ConsumerRecord) {
        record = (ConsumerRecord) data;
      } else if (data instanceof List) {
        List list = (List) data;
        Object first = list.isEmpty() ? null : list.get(0);
        record = first instanceof ConsumerRecord ? (ConsumerRecord) first : null;
      }
      if (record == null) {
        return null;
      }
      String topic = record.topic();
      String service =
          PREFIX
              + (topic == null
                  ? "unknown"
                  : topic.length() > MAX_TOPIC_CHARS ? topic.substring(0, MAX_TOPIC_CHARS) : topic);
      Headers headers = record.headers();
      String traceparent = headers == null ? null : text(headers.lastHeader("traceparent"));
      String tracestate = headers == null ? null : text(headers.lastHeader("tracestate"));
      TraceContext context =
          tracer.begin(Kind.MESSAGE, service, System.nanoTime(), traceparent, tracestate);
      if (context != null) {
        tracer.setServiceName(context, service, true);
      }
      return context;
    } catch (Throwable t) {
      Argos.tracer().moduleError(KafkaModule.MODULE_ID, t);
      return null;
    }
  }

  /** {@link KafkaListenerAdvice} exit: ends {@code context}, with the listener's exception. */
  public static void exit(TraceContext context, Throwable error) {
    try {
      Argos.tracer().end(context, MESSAGE_STATUS, null, null, error, System.nanoTime());
    } catch (Throwable t) {
      Argos.tracer().moduleError(KafkaModule.MODULE_ID, t);
    }
  }

  /** The UTF-8 value of a header, or null. */
  static String text(Header header) {
    byte[] value = header == null ? null : header.value();
    return value == null ? null : new String(value, StandardCharsets.UTF_8);
  }
}
