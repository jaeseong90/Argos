# Instrumentation: kafka

Kafka sends as outgoing-call steps and Spring Kafka listener invocations as MESSAGE transactions.

- Gradle project: `:agent:agent-instrumentation:kafka`
- Java package: `io.argos.agent.instrumentation.kafka`
- Design: [10 agent design §6.5, §6.8](../../../docs/10-agent-design.md), ADR-0010 C-279 A (2), (3)
- Build rules: Java 8 target, tests on Java 8, no logging framework on the runtime classpath
  (`argos.java-agent`)
- Disable: `instrumentation.disabled=kafka`

## What is recorded

| Where | What |
|---|---|
| `KafkaProducer(ProducerConfig, ...)` constructors | the producer's host: `kafka://<first bootstrap server>` |
| `KafkaProducer.doSend(ProducerRecord, Callback)` (every `send`, `KafkaTemplate` included) | a `MESSAGE` external-call step, operation = topic; `traceparent`/`tracestate` record headers |
| `onMessage(ConsumerRecord, ...)` / `onMessage(List, ...)` of every Spring Kafka `GenericMessageListener` class (the adapters behind `@KafkaListener`, record and batch listeners) | one transaction of kind `MESSAGE` per invocation, service name `kafka:<topic>` |

- Producer step: the hand-over to the producer (the wait for metadata and buffer space
  included), not the broker's acknowledgement, which arrives later on the producer's I/O thread
  and could only be timed by replacing the application's callback. A send that throws or returns
  an already failed future fails the step (a metadata timeout of `max.block.ms` is `TIMEOUT`).
- Propagation (ADR-0010 C-142, the HTTP client rules): `propagation.exclude-hosts` matching the
  bootstrap host sets no header, an application's own `traceparent` is kept with
  `propagation.preserve-incoming` (and named in the step's operation), an `argos=` tracestate
  entry is added only for `propagation.argos-state.hosts`. Headers of a record sent before
  (read-only) are left as they are. Brokers older than 0.11 do not accept headers: exclude their
  host.
- Consumer transaction: a batch listener's invocation is one transaction for the whole batch,
  named after the first record's topic and adopting the first record's trace context. The
  record's `traceparent` is adopted, so the producing transaction and this one form one trace.
  Status 0; a listener exception marks the transaction as an error and passes unchanged. An
  adapter chain (filtering, retrying adapters) is one transaction; a listener called inside
  another transaction adds nothing.
- A plain `KafkaConsumer.poll()` loop has no invocation boundary and creates no transaction. A
  listener written as a lambda (no class of its own) is not instrumented.

## Supported library versions

### Version range and witness

| Library | Supported range | Minimum verified | Maximum verified | Boundary tests |
|---|---|---|---|---|
| kafka-clients (`org.apache.kafka:kafka-clients`) | 3.1 to 4.2 | 3.1.2 | 4.2.2 | `test` on JDK 8 (3.1.2) and `testModern` on JDK 17 (4.2.2): `KafkaAdviceTest`, `KafkaModuleTest`; end to end `agent-testing` `messaging.MessagingE2eTest` (shop-messaging, 3.9.2, a broker container) |
| Spring Kafka (`org.springframework.kafka:spring-kafka`) | 2.8 to 4.1 | 2.8.11 | 4.1.2 | `test` (2.8.11) and `testModern` (4.1.2): `KafkaAdviceTest`, `KafkaModuleTest`; end to end `messaging.MessagingE2eTest` (3.3.16) |

- Witness (`KafkaModule.witness()`, resource lookup only): `org.apache.kafka.clients.producer.KafkaProducer`
  and `org.apache.kafka.clients.consumer.ConsumerRecord`.
- Run: `./gradlew :agent:agent-instrumentation:kafka:check` (`test` and
  `:agent:agent-instrumentation:kafka:testModern`); end to end
  `./gradlew :agent:agent-testing:integrationTest -Pagent.e2e=shop-messaging@21 --tests '*messaging*'`.

### Details

The helpers compile against kafka-clients 3.1.2 only; Spring Kafka appears in the matchers by
name. The module tests use a real producer towards a port nobody listens on (a send waits for
metadata and fails) and call real Spring Kafka listener interfaces as the container does.
