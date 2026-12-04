/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.sample.messaging;

import io.argos.sample.common.diag.JavaRuntime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.bson.Document;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringBootVersion;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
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
 * The endpoints of shop-messaging (README.md). Redis, Kafka, MongoDB and RabbitMQ endpoints answer
 * 503 while their service is not configured.
 */
@RestController
public class MessagingController {
  /**
   * The customer value of {@code GET /api/mongo/orders?seed=true}: stored in and filtered by in
   * MongoDB, never collected by the agent (ADR-0010 C-281 (1); the agent tests look for it in what
   * the collector received).
   */
  public static final String MONGO_SENTINEL = "ARGOS_SEED_MONGO_c281";

  private final StringRedisTemplate redis;
  private final KafkaTemplate<String, String> kafka;
  private final JmsTemplate jms;
  private final Received received;
  private final AppMeters meters;
  private final String redisHost;
  private final int redisPort;
  private final String kafkaBootstrap;
  private final RabbitTemplate rabbit;
  private final MongoStore mongo;
  private final String rabbitHost;
  private final int rabbitPort;
  private volatile JedisPooled jedis;

  public MessagingController(
      StringRedisTemplate redis,
      KafkaTemplate<String, String> kafka,
      JmsTemplate jms,
      Received received,
      AppMeters meters,
      @Value("${sample.redis.host:}") String redisHost,
      @Value("${sample.redis.port:6379}") int redisPort,
      @Value("${sample.kafka.bootstrap:}") String kafkaBootstrap,
      RabbitTemplate rabbit,
      MongoStore mongo,
      @Value("${sample.rabbit.host:}") String rabbitHost,
      @Value("${sample.rabbit.port:5672}") int rabbitPort) {
    this.redis = redis;
    this.kafka = kafka;
    this.jms = jms;
    this.received = received;
    this.meters = meters;
    this.redisHost = redisHost;
    this.redisPort = redisPort;
    this.kafkaBootstrap = kafkaBootstrap;
    this.rabbit = rabbit;
    this.mongo = mongo;
    this.rabbitHost = rabbitHost;
    this.rabbitPort = rabbitPort;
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
    info.put("mongo", mongo.describe());
    info.put("rabbit", rabbitHost.isEmpty() ? "off" : rabbitHost + ":" + rabbitPort);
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

  /**
   * Inserts one order into {@code orders} and reads it back through Spring Data MongoDB (commands
   * {@code insert}, {@code aggregate} for the count, {@code find}); the customer is {@link
   * #MONGO_SENTINEL} with {@code seed=true}.
   */
  @GetMapping("/api/mongo/orders")
  public ResponseEntity<Map<String, Object>> mongoOrders(
      @RequestParam(name = "seed", defaultValue = "false") boolean seed) {
    if (!mongo.enabled()) {
      return off("mongo");
    }
    String customer = seed ? MONGO_SENTINEL : "customer-1";
    mongo.template().insert(new Document("customer", customer).append("amount", 42), "orders");
    Query query = Query.query(Criteria.where("customer").is(customer));
    long count = mongo.template().count(query, "orders");
    int found = mongo.template().find(query, Document.class, "orders").size();
    return ResponseEntity.ok(Map.of("count", count, "found", found));
  }

  /**
   * Sends {@code count} messages (at most 100) through {@code RabbitTemplate} to {@code exchange}
   * (empty: the default exchange) with {@code routingKey}.
   */
  @PostMapping("/api/rabbit/send")
  public ResponseEntity<Map<String, Object>> rabbitSend(
      @RequestParam(name = "exchange", defaultValue = "") String exchange,
      @RequestParam(name = "routingKey", defaultValue = RabbitListeners.ORDERS) String routingKey,
      @RequestParam(name = "count", defaultValue = "1") int count) {
    if (rabbitHost.isEmpty()) {
      return off("rabbit");
    }
    int sent = Math.max(1, Math.min(count, 100));
    for (int i = 0; i < sent; i++) {
      rabbit.convertAndSend(exchange, routingKey, "order-" + i);
    }
    return ResponseEntity.ok(Map.of("exchange", exchange, "routingKey", routingKey, "sent", sent));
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
