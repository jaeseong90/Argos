/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.sample.messaging;

import java.nio.charset.StandardCharsets;
import java.util.List;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * The Kafka listeners: a record listener on {@value #ORDERS} and a batch listener on {@value
 * #ORDERS_BATCH} (container factory {@code batchFactory} of {@link KafkaConfig}). They start only
 * when {@code SAMPLE_KAFKA_LISTENERS} is true (a broker is configured). Each records what arrived
 * in {@link Received}.
 */
@Component
public class KafkaListeners {
  /** Topic of the record listener. */
  public static final String ORDERS = "orders";

  /** Topic of the batch listener. */
  public static final String ORDERS_BATCH = "orders-batch";

  private final Received received;

  public KafkaListeners(Received received) {
    this.received = received;
  }

  @KafkaListener(id = "orders-listener", topics = ORDERS)
  public void onOrder(ConsumerRecord<String, String> record) {
    received.record("kafka:" + record.topic(), 1, traceparent(record));
  }

  @KafkaListener(
      id = "orders-batch-listener",
      topics = ORDERS_BATCH,
      containerFactory = "batchFactory")
  public void onOrders(List<ConsumerRecord<String, String>> records) {
    if (!records.isEmpty()) {
      received.record("kafka-batch:" + ORDERS_BATCH, records.size(), traceparent(records.get(0)));
    }
  }

  private static String traceparent(ConsumerRecord<String, String> record) {
    Header header = record.headers().lastHeader("traceparent");
    return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
  }
}
