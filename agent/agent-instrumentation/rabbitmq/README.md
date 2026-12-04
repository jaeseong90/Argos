# Instrumentation: rabbitmq

RabbitMQ through Spring AMQP: `RabbitTemplate` sends as outgoing-call steps and listener
invocations as MESSAGE transactions.

- Gradle project: `:agent:agent-instrumentation:rabbitmq`
- Java package: `io.argos.agent.instrumentation.rabbitmq`
- Design: [10 agent design §6.15](../../../docs/10-agent-design.md), ADR-0010 C-281 (2)
- Build rules: Java 8 target, tests on Java 8, no logging framework on the runtime classpath
  (`argos.java-agent`)
- Disable: `instrumentation.disabled=rabbitmq` (remote on/off like every module)

## What is recorded

| Where | What |
|---|---|
| `RabbitTemplate.doSend(Channel, exchange, routingKey, Message, ..)` (every `send`, `convertAndSend`, request-reply call) | a `MESSAGE` external-call step and statistic of `amqp://host:port`, the broker of the channel's connection; operation `<exchange>/<routing key>` (`(default)/<routing key>` for the default exchange); `traceparent`/`tracestate` message headers |
| `RabbitTemplate.send(exchange, routingKey, Message, CorrelationData)` when no connection could be opened (refused, unknown host, no route, connect timeout) | one failed step of the connection factory's `amqp://host:port`, CONNECT_FAIL (a connect timeout: TIMEOUT) |
| `onMessage(Message[, Channel])` / `onMessageBatch(List[, Channel])` of every Spring AMQP `MessageListener` class (the adapters behind `@RabbitListener`, `MessageListener`, `ChannelAwareMessageListener`, batch listeners) | one transaction of kind `MESSAGE` per invocation, service name `rabbitmq:<queue>` |

- Never collected: message bodies and header values (only the propagation headers are read and
  written).
- Producer step: the hand-over to the channel, not a publisher confirm or a return, which arrive
  later on the connection's thread. A send that throws fails the step (the cause chain classifies
  it: a socket timeout TIMEOUT, a refused connection CONNECT_FAIL, anything else OTHER).
- Propagation (ADR-0010 C-142, the HTTP client rules): `propagation.exclude-hosts` matching the
  broker host sets no header, an application's own `traceparent` is kept with
  `propagation.preserve-incoming` (and named in the step's operation), an `argos=` tracestate
  entry is added only for `propagation.argos-state.hosts`. A message sent again by the same
  transaction gets a new `traceparent`.
- Consumer transaction: the message's `traceparent` is adopted, so the sending transaction and
  this one form one trace. A batch listener's invocation is one transaction for the whole batch,
  named after the first message's queue and adopting its trace context. Status 0; a listener
  exception marks the transaction as an error and passes unchanged. An adapter chain is one
  transaction; a listener called inside another transaction adds nothing. `RabbitTemplate` and
  `AsyncRabbitTemplate`, which are listeners for their own replies, are left out.
- Not instrumented in 1.0: a plain amqp-client `Consumer.handleDelivery` without Spring (its
  queue is known only at `basicConsume`, Spring's own consumers would need excluding and
  `DeliverCallback` lambdas are wrapped by amqp-client's internal consumer; planned for 1.x), a
  plain `Channel.basicPublish` without `RabbitTemplate`, a listener written as a lambda (no class
  of its own).

## Supported library versions

### Version range and witness

| Library | Supported range | Minimum verified | Maximum verified | Boundary tests |
|---|---|---|---|---|
| Spring AMQP (`org.springframework.amqp:spring-rabbit`) | 2.4 to 4.1 | 2.4.17 | 4.1.2 | `test` on JDK 8 (2.4.17) and `testModern` on JDK 17 (4.1.2): `RabbitAdviceTest`, `RabbitModuleTest`; end to end `agent-testing` `messaging.RabbitE2eTest` (shop-messaging, 3.2.12, a RabbitMQ container) |
| RabbitMQ Java client (`com.rabbitmq:amqp-client`) | 5.14 to 5.31 | 5.14.3 | 5.31.0 | `test` (5.14.3) and `testModern` (5.31.0): `RabbitAdviceTest`; end to end `messaging.RabbitE2eTest` (5.25.0) |

- Witness (`RabbitModule.witness()`, resource lookup only):
  `org.springframework.amqp.rabbit.core.RabbitTemplate`, `org.springframework.amqp.core.MessageListener`
  and `com.rabbitmq.client.Channel`.
- Run: `./gradlew :agent:agent-instrumentation:rabbitmq:check` (`test` and
  `:agent:agent-instrumentation:rabbitmq:testModern`); end to end
  `./gradlew :agent:agent-testing:integrationTest -Pagent.e2e=shop-messaging@21 --tests '*RabbitE2e*'`.

### Details

The helpers compile against spring-rabbit 2.4.17 and amqp-client 5.14.3 only. The module tests
need no broker: a template publishes through a channel of the tests (a JDK proxy that records the
published headers and reports a connection to `broker.internal`), a second one connects to a port
nobody listens on, and the listener interfaces are called as the container calls them.
