# shop-messaging

Redis, Kafka, JMS and Micrometer for the agent's F-A16 modules (ADR-0010 C-279 A). Spring Boot
3.5, Java 17; runs on 17 and 21. No endpoint catalog (`catalog = "none"`); the agent-testing
messaging suite (`agent/agent-testing`, package `messaging`) drives it.

| Part | How | Switch |
|---|---|---|
| Redis | Spring Data Redis with Lettuce (the Boot default) and a `JedisPooled` client | `SAMPLE_REDIS_HOST`, `SAMPLE_REDIS_PORT` (6379); without a host the endpoints answer 503 |
| Kafka | `KafkaTemplate`, `@KafkaListener` record listener on `orders`, batch listener on `orders-batch` | `SAMPLE_KAFKA_BOOTSTRAP` (sends), `SAMPLE_KAFKA_LISTENERS=true` (start the listeners) |
| JMS | embedded Artemis broker in the app (in memory, no container), `JmsTemplate`, `@JmsListener` on `orders.queue`, a plain `MessageListener` on `audit.queue` | always on |
| Micrometer | the Boot actuator's registry with application meters: counter `shop.orders.created{region}`, gauge `shop.queue.depth`, timer `shop.checkout{outcome}`, summary `shop.order.amount`, counter `shop.logins{user.email,channel}` (a personal-data tag key) and `shop.labelled{note}` (a 100-character tag value) | always on |

## Endpoints

| Method and path | What it does |
|---|---|
| `GET /api/runtime` | Java runtime, `redis`, `kafka` (`off` or the address), `jmsBroker` (`embedded`) |
| `GET /api/redis/lettuce?key=` | `SET` then `GET` through Spring Data Redis (Lettuce) |
| `GET /api/redis/jedis?key=` | `SET` then `GET` through the Jedis pool |
| `POST /api/kafka/send?topic=&count=` | sends `count` records (at most 100) and waits for each acknowledgement |
| `POST /api/jms/send?queue=&text=` | sends one text message to a queue of the embedded broker |
| `GET /api/received` | per channel (`kafka:<topic>`, `kafka-batch:<topic>`, `jms:<queue>`): messages, listener invocations, last `traceparent` |
| `POST /api/meters?amount=&millis=&depth=` | moves the application meters |

The Redis server and the Kafka broker of the agent tests are containers pinned by digest
(development only, `docs/licenses/dev-only.md`): Valkey (BSD-3-Clause, protocol compatible with
Redis) and `apache/kafka` (Apache-2.0, KRaft single node).
