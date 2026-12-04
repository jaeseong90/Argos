/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.kafka;

import io.argos.agent.bootstrap.Argos;
import io.argos.agent.bootstrap.ContextStore;
import io.argos.agent.bootstrap.StepType;
import io.argos.agent.bootstrap.TraceContext;
import io.argos.agent.bootstrap.Tracer;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.Headers;

/**
 * Records {@code KafkaProducer} sends as outgoing-call steps (F-A16, ADR-0010 C-279 A (2)),
 * injected into the class loader of kafka-clients (10 §5.4): bootstrap API, JDK and kafka-clients
 * types only, no static state.
 *
 * <ul>
 *   <li>Host: {@code kafka://host:port} of the first {@code bootstrap.servers} entry, kept on the
 *       producer ({@link #created}); {@code kafka://unknown} for a producer created before the
 *       agent.
 *   <li>Operation: the record's topic (business information, not personal data).
 *   <li>Propagation: {@code traceparent} and {@code tracestate} record headers as {@code
 *       Tracer.outgoingHeaders} decides for the bootstrap host (ADR-0010 C-142: {@code
 *       propagation.exclude-hosts} sets none, the application's own {@code traceparent} is kept
 *       with {@code propagation.preserve-incoming}, an {@code argos=} entry only for {@code
 *       propagation.argos-state.hosts}). Headers of a record that is read-only (sent before) are
 *       left as they are.
 *   <li>Step: a {@code MESSAGE} step around {@code doSend}: the hand-over to the producer (the wait
 *       for metadata and buffer space included), not the broker's acknowledgement, which arrives on
 *       the producer's I/O thread, often after the transaction ended, and would need the
 *       application's callback replaced. A send that throws or returns an already failed future (a
 *       metadata timeout is {@code TIMEOUT}) fails the step.
 * </ul>
 */
public final class KafkaProducerHelper {
  /** Scheme of the host text (ADR-0010 C-279 A (2)). */
  static final String SCHEME = "kafka";

  /** Host of a producer whose bootstrap servers are not known. */
  static final String UNKNOWN_HOST = "unknown";

  static final String TRACEPARENT = "traceparent";
  static final String TRACESTATE = "tracestate";

  /** Characters of a topic in the operation text at most (Kafka allows 249). */
  static final int MAX_TOPIC_CHARS = 249;

  private KafkaProducerHelper() {}

  /** {@link KafkaProducerConstructorAdvice}: {@code producer} was created with {@code config}. */
  @SuppressWarnings("rawtypes")
  public static void created(Object producer, Object config) {
    try {
      if (!(producer instanceof KafkaProducer) || !(config instanceof ProducerConfig)) {
        return;
      }
      List<String> servers =
          ((ProducerConfig) config).getList(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG);
      String first = servers == null || servers.isEmpty() ? null : servers.get(0);
      String[] address = address(first);
      if (address == null) {
        return;
      }
      long hostId = Argos.tracer().hostId(SCHEME, address[0], Integer.parseInt(address[1], 10));
      if (hostId != 0) {
        ContextStore.of(KafkaProducer.class, Long.class)
            .put((KafkaProducer) producer, Long.valueOf(hostId));
        ContextStore.of(KafkaProducer.class, String.class)
            .put((KafkaProducer) producer, address[0]);
      }
    } catch (Throwable t) {
      Argos.tracer().moduleError(KafkaModule.MODULE_ID, t);
    }
  }

  /**
   * {@link KafkaSendAdvice} enter: adds the propagation headers to {@code record} and opens the
   * step; returns {@code {seq, hostId, startNanos}} or null outside a transaction.
   */
  @SuppressWarnings("rawtypes")
  public static long[] start(Object producer, Object record) {
    try {
      if (!(record instanceof ProducerRecord)) {
        return null;
      }
      Tracer tracer = Argos.tracer();
      TraceContext context = tracer.current();
      if (context == null) {
        return null;
      }
      long startNanos = System.nanoTime();
      ProducerRecord sent = (ProducerRecord) record;
      Long known = null;
      String host = null;
      if (producer instanceof KafkaProducer) {
        known = ContextStore.of(KafkaProducer.class, Long.class).get((KafkaProducer) producer);
        host = ContextStore.of(KafkaProducer.class, String.class).get((KafkaProducer) producer);
      }
      long hostId = known != null ? known.longValue() : tracer.hostId(SCHEME, UNKNOWN_HOST, 0);
      String preserved = propagate(tracer, context, host, sent.headers());
      String topic = sent.topic();
      String operation =
          topic == null
              ? null
              : topic.length() > MAX_TOPIC_CHARS ? topic.substring(0, MAX_TOPIC_CHARS) : topic;
      if (preserved != null && operation != null) {
        // As for HTTP clients (10 §8): the application's own traceparent follows the operation.
        operation = operation + " " + preserved;
      }
      int seq = tracer.callStart(context, StepType.MESSAGE, hostId, operation, startNanos);
      return new long[] {seq, hostId, startNanos};
    } catch (Throwable t) {
      Argos.tracer().moduleError(KafkaModule.MODULE_ID, t);
      return null;
    }
  }

  /**
   * Sets {@code traceparent} and {@code tracestate} on {@code headers} as the tracer decides for
   * {@code host}; returns the application's own {@code traceparent} when it was kept (null
   * otherwise). A read-only header set (a record sent before) is left alone.
   */
  static String propagate(Tracer tracer, TraceContext context, String host, Headers headers) {
    if (headers == null) {
      return null;
    }
    String existingParent = text(headers.lastHeader(TRACEPARENT));
    String existingState = text(headers.lastHeader(TRACESTATE));
    String[] out =
        tracer.outgoingHeaders(
            context, host == null ? UNKNOWN_HOST : host, existingParent, existingState);
    if (out == null) {
      return null;
    }
    try {
      if (out[0] != null) {
        headers.remove(TRACEPARENT);
        headers.add(TRACEPARENT, out[0].getBytes(StandardCharsets.UTF_8));
      }
      if (out[1] != null) {
        headers.remove(TRACESTATE);
        headers.add(TRACESTATE, out[1].getBytes(StandardCharsets.UTF_8));
      }
    } catch (IllegalStateException readOnly) {
      // The record was sent before (its headers are read-only): sent again without new headers.
    }
    return out[0] == null ? existingParent : null;
  }

  /** The UTF-8 value of a header, or null. */
  static String text(Header header) {
    byte[] value = header == null ? null : header.value();
    return value == null ? null : new String(value, StandardCharsets.UTF_8);
  }

  /** {@link KafkaSendAdvice} exit: closes the step with the outcome of {@code doSend}. */
  public static void end(long[] call, Object future, Throwable error) {
    try {
      Throwable failure = error != null ? error : failure(future);
      Argos.tracer()
          .httpEnd(
              Argos.tracer().current(),
              (int) call[0],
              call[1],
              0,
              classifiable(failure),
              call[2],
              System.nanoTime());
    } catch (Throwable t) {
      Argos.tracer().moduleError(KafkaModule.MODULE_ID, t);
    }
  }

  /**
   * The error of a future that {@code doSend} returned already failed (its {@code FutureFailure}),
   * read without waiting; null for any other future.
   */
  static Throwable failure(Object future) {
    if (!(future instanceof Future)
        || !future.getClass().getName().endsWith("FutureFailure")
        || !((Future<?>) future).isDone()) {
      return null;
    }
    try {
      ((Future<?>) future).get();
      return null;
    } catch (ExecutionException e) {
      return e.getCause() != null ? e.getCause() : e;
    } catch (Throwable t) {
      return t;
    }
  }

  /**
   * The error the tracer classifies: Kafka's {@code TimeoutException} (the metadata or buffer wait
   * of {@code max.block.ms}, by its class name) is TIMEOUT through a {@code SocketTimeoutException}
   * stand-in (C-223 (3)); any other error is passed as it is.
   */
  static Throwable classifiable(Throwable error) {
    if (error != null && error.getClass().getName().endsWith("TimeoutException")) {
      return new SocketTimeoutException("timeout");
    }
    return error;
  }

  /**
   * {@code {host, port}} of a {@code bootstrap.servers} entry ({@code host:port}, {@code
   * [v6]:port}, a scheme prefix such as {@code PLAINTEXT://} removed); null when it has no port.
   */
  static String[] address(String server) {
    if (server == null) {
      return null;
    }
    String s = server.trim();
    int scheme = s.indexOf("://");
    if (scheme >= 0) {
      s = s.substring(scheme + 3);
    }
    int colon = s.lastIndexOf(':');
    if (colon <= 0 || colon == s.length() - 1) {
      return null;
    }
    String host = s.substring(0, colon);
    String port = s.substring(colon + 1);
    for (int i = 0; i < port.length(); i++) {
      if (port.charAt(i) < '0' || port.charAt(i) > '9') {
        return null;
      }
    }
    if (port.length() > 5) {
      return null;
    }
    if (host.startsWith("[") && host.endsWith("]")) {
      host = host.substring(1, host.length() - 1);
    }
    return host.isEmpty() ? null : new String[] {host, port};
  }
}
