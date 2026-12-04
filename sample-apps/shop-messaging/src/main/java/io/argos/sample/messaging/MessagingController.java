/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.sample.messaging;

import io.argos.sample.common.diag.JavaRuntime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringBootVersion;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.jms.core.JmsTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import redis.clients.jedis.JedisPooled;

/**
 * The endpoints of shop-messaging (README.md). Redis and Kafka endpoints answer 503 while their
 * service is not configured.
 */
@RestController
public class MessagingController {
  private final StringRedisTemplate redis;
  private final KafkaTemplate<String, String> kafka;
  private final JmsTemplate jms;
  private final Received received;
  private final AppMeters meters;
  private final String redisHost;
  private final int redisPort;
  private final String kafkaBootstrap;
  private volatile JedisPooled jedis;

  public MessagingController(
      StringRedisTemplate redis,
      KafkaTemplate<String, String> kafka,
      JmsTemplate jms,
      Received received,
      AppMeters meters,
      @Value("${sample.redis.host:}") String redisHost,
      @Value("${sample.redis.port:6379}") int redisPort,
      @Value("${sample.kafka.bootstrap:}") String kafkaBootstrap) {
    this.redis = redis;
    this.kafka = kafka;
    this.jms = jms;
    this.received = received;
    this.meters = meters;
    this.redisHost = redisHost;
    this.redisPort = redisPort;
    this.kafkaBootstrap = kafkaBootstrap;
  }

  /** The smoke's readiness probe (catalog "none" asks for {@code /}). */
  @GetMapping("/")
  public Map<String, Object> root() {
    return Map.of("app", ShopMessagingApplication.APP_NAME);
  }

  @GetMapping("/api/runtime")
  public Map<String, Object> runtime() {
    Map<String, Object> info = new LinkedHashMap<>(JavaRuntime.describe());
    info.put("app", ShopMessagingApplication.APP_NAME);
    info.put("framework", "Spring Boot " + SpringBootVersion.getVersion());
    info.put("clients", List.of());
    info.put("redis", redisHost.isEmpty() ? "off" : redisHost + ":" + redisPort);
    info.put("kafka", kafkaBootstrap.isEmpty() ? "off" : kafkaBootstrap);
    info.put("jmsBroker", "embedded");
    return info;
  }

  /** {@code SET key value} then {@code GET key} through Spring Data Redis (Lettuce). */
  @GetMapping("/api/redis/lettuce")
  public ResponseEntity<Map<String, Object>> lettuce(
      @RequestParam(name = "key", defaultValue = "order:1") String key) {
    if (redisHost.isEmpty()) {
      return off("redis");
    }
    redis.opsForValue().set(key, "value-of-" + key);
    return ResponseEntity.ok(Map.of("client", "lettuce", "value", redis.opsForValue().get(key)));
  }

  /** {@code SET key value} then {@code GET key} through a Jedis pool. */
  @GetMapping("/api/redis/jedis")
  public ResponseEntity<Map<String, Object>> jedis(
      @RequestParam(name = "key", defaultValue = "order:2") String key) {
    if (redisHost.isEmpty()) {
      return off("redis");
    }
    JedisPooled client = jedisClient();
    client.set(key, "value-of-" + key);
    return ResponseEntity.ok(Map.of("client", "jedis", "value", client.get(key)));
  }

  /** Sends {@code count} records to {@code topic} and waits for the broker's acknowledgements. */
  @PostMapping("/api/kafka/send")
  public ResponseEntity<Map<String, Object>> kafka(
      @RequestParam(name = "topic", defaultValue = KafkaListeners.ORDERS) String topic,
      @RequestParam(name = "count", defaultValue = "1") int count)
      throws Exception {
    if (kafkaBootstrap.isEmpty()) {
      return off("kafka");
    }
    long last = -1;
    for (int i = 0; i < Math.max(1, Math.min(count, 100)); i++) {
      SendResult<String, String> result =
          kafka.send(topic, "key-" + i, "order-" + i).get(15, TimeUnit.SECONDS);
      last = result.getRecordMetadata().offset();
    }
    return ResponseEntity.ok(Map.of("topic", topic, "offset", last));
  }

  /** Sends one text message to {@code queue} of the embedded broker. */
  @PostMapping("/api/jms/send")
  public Map<String, Object> jms(
      @RequestParam(name = "queue", defaultValue = JmsListeners.ORDERS) String queue,
      @RequestParam(name = "text", defaultValue = "hello") String text) {
    jms.convertAndSend(queue, text);
    return Map.of("queue", queue);
  }

  /** What the listeners received so far ({@link Received}). */
  @GetMapping("/api/received")
  public Map<String, Object> received() {
    return received.describe();
  }

  /** Moves the application meters ({@link AppMeters}). */
  @PostMapping("/api/meters")
  public Map<String, Object> meters(
      @RequestParam(name = "amount", defaultValue = "100") double amount,
      @RequestParam(name = "millis", defaultValue = "250") long millis,
      @RequestParam(name = "depth", defaultValue = "3") int depth) {
    meters.record(amount, millis, depth);
    return Map.of("recorded", true);
  }

  private JedisPooled jedisClient() {
    JedisPooled client = jedis;
    if (client == null) {
      synchronized (this) {
        client = jedis;
        if (client == null) {
          client = new JedisPooled(redisHost, redisPort);
          jedis = client;
        }
      }
    }
    return client;
  }

  private static ResponseEntity<Map<String, Object>> off(String service) {
    return ResponseEntity.status(503).body(Map.of("error", service + " is not configured"));
  }
}
