/* SPDX-License-Identifier: Apache-2.0 */
package com.example.kafka;

import io.argos.agent.bootstrap.Argos;
import io.argos.agent.bootstrap.TraceContext;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.kafka.listener.AcknowledgingConsumerAwareMessageListener;
import org.springframework.kafka.listener.BatchMessageListener;
import org.springframework.kafka.listener.MessageListener;
import org.springframework.kafka.support.Acknowledgment;

/**
 * kafka-clients and Spring Kafka calls of the kafka module tests, behind signatures with JDK and
 * bootstrap types only (the test classes must not load Kafka before the module is installed). Uses
 * API that kafka-clients 3.1 and 4.2 and Spring Kafka 2.8 and 4.1 share. An application package, so
 * the agent's ignore rules do not skip it.
 */
public final class KafkaFixtures {
  /** The transaction the last listener saw (bootstrap type), and how often it ran. */
  public static volatile TraceContext seen;

  public static final AtomicInteger INVOCATIONS = new AtomicInteger();

  private KafkaFixtures() {}

  /**
   * A producer of {@code bootstrap} (nothing listens there): a send waits {@code maxBlockMillis}
   * for metadata and fails with Kafka's {@code TimeoutException}.
   */
  public static Object producer(String bootstrap, long maxBlockMillis) {
    Map<String, Object> config = new HashMap<String, Object>();
    config.put("bootstrap.servers", bootstrap);
    config.put("max.block.ms", maxBlockMillis);
    config.put("client.id", "argos-kafka-module-test");
    return new KafkaProducer<String, String>(
        config, new StringSerializer(), new StringSerializer());
  }

  /**
   * Sends one record to {@code topic} (with the application's own {@code traceparent} header when
   * not null); returns {@code {traceparent, tracestate, outcome}} as the record carries them after
   * {@code send}, {@code outcome} the class name of what send threw or what its future failed with
   * ({@code "ok"} otherwise).
   */
  @SuppressWarnings("unchecked")
  public static String[] send(Object producer, String topic, String appTraceparent) {
    ProducerRecord<String, String> record = new ProducerRecord<String, String>(topic, "k", "v");
    if (appTraceparent != null) {
      record.headers().add("traceparent", appTraceparent.getBytes(StandardCharsets.UTF_8));
    }
    String outcome = "ok";
    try {
      Future<?> future = ((KafkaProducer<String, String>) producer).send(record);
      try {
        future.get();
      } catch (java.util.concurrent.ExecutionException e) {
        outcome = e.getCause() == null ? e.getClass().getName() : e.getCause().getClass().getName();
      }
    } catch (Exception e) {
      outcome = e.getClass().getName();
    }
    return new String[] {
      text(record.headers().lastHeader("traceparent")),
      text(record.headers().lastHeader("tracestate")),
      outcome
    };
  }

  @SuppressWarnings("unchecked")
  public static void close(Object producer) {
    ((KafkaProducer<String, String>) producer).close(Duration.ZERO);
  }

  private static String text(Header header) {
    return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
  }

  /** A record of {@code topic} with the {@code traceparent} header when not null. */
  static ConsumerRecord<String, String> newRecord(String topic, String value, String traceparent) {
    ConsumerRecord<String, String> record =
        new ConsumerRecord<String, String>(topic, 0, 42L, "key", value);
    if (traceparent != null) {
      record.headers().add("traceparent", traceparent.getBytes(StandardCharsets.UTF_8));
    }
    return record;
  }

  /** A record listener; a value {@code boom} makes it throw. */
  static final class RecordListener implements MessageListener<String, String> {
    @Override
    public void onMessage(ConsumerRecord<String, String> data) {
      INVOCATIONS.incrementAndGet();
      seen = Argos.tracer().current();
      if ("boom".equals(data.value())) {
        throw new IllegalStateException("listener failed");
      }
    }
  }

  /** The shape of the {@code @KafkaListener} adapter: record, acknowledgment, consumer. */
  static final class AckListener
      implements AcknowledgingConsumerAwareMessageListener<String, String> {
    @Override
    public void onMessage(
        ConsumerRecord<String, String> data, Acknowledgment ack, Consumer<?, ?> consumer) {
      INVOCATIONS.incrementAndGet();
      seen = Argos.tracer().current();
    }
  }

  /** A container's adapter chain: a listener that delegates to another one. */
  static final class DelegatingListener implements MessageListener<String, String> {
    private final MessageListener<String, String> delegate = new RecordListener();

    @Override
    public void onMessage(ConsumerRecord<String, String> data) {
      delegate.onMessage(data);
    }
  }

  /** A batch listener. */
  static final class BatchListener implements BatchMessageListener<String, String> {
    @Override
    public void onMessage(List<ConsumerRecord<String, String>> data) {
      INVOCATIONS.incrementAndGet();
      seen = Argos.tracer().current();
    }
  }

  /** Calls a record listener with one record; rethrows its exception. */
  public static void record(String topic, String value, String traceparent) {
    new RecordListener().onMessage(newRecord(topic, value, traceparent));
  }

  /** Calls the acknowledging, consumer-aware listener with one record. */
  public static void acknowledging(String topic, String traceparent) {
    new AckListener().onMessage(newRecord(topic, "v", traceparent), null, null);
  }

  /** Calls a listener that delegates to a record listener. */
  public static void delegating(String topic) {
    new DelegatingListener().onMessage(newRecord(topic, "v", null));
  }

  /** Calls a batch listener with {@code count} records of {@code topic}. */
  public static void batch(String topic, int count, String firstTraceparent) {
    List<ConsumerRecord<String, String>> records = new ArrayList<ConsumerRecord<String, String>>();
    for (int i = 0; i < count; i++) {
      records.add(newRecord(topic, "v" + i, i == 0 ? firstTraceparent : null));
    }
    new BatchListener().onMessage(records);
  }
}
