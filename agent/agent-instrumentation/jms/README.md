# Instrumentation: jms

JMS listener invocations (javax and jakarta, Spring `@JmsListener`) as MESSAGE transactions.

- Gradle project: `:agent:agent-instrumentation:jms`
- Java package: `io.argos.agent.instrumentation.jms`
- Design: [10 agent design §6.8](../../../docs/10-agent-design.md), ADR-0010 C-279 A (3)
- Build rules: Java 8 target, tests on Java 8 (javax) and 17 (jakarta), no logging framework on
  the runtime classpath (`argos.java-agent`)
- Disable: `instrumentation.disabled=jms`

## What is recorded

| Where | What |
|---|---|
| `onMessage(Message)` of every class that implements `javax.jms.MessageListener` or `jakarta.jms.MessageListener` | one transaction of kind `MESSAGE` per invocation |
| `onMessage(Message, Session)` of every Spring `SessionAwareMessageListener` (`MessagingMessageListenerAdapter` behind `@JmsListener`, `MessageListenerAdapter`) | the same |

- Service name `jms:<destination>`: the queue or topic name of `getJMSDestination()`
  (`jms:unknown` without one), fixed.
- The message's `traceparent` and `tracestate` string properties are adopted when present (a
  producer that sets them); JMS sending is not instrumented, so a trace joins only when the
  producer propagates.
- An adapter delegating to its other `onMessage` is one transaction; a listener called inside
  another transaction adds nothing. Status 0; a listener exception marks the transaction as an
  error and passes unchanged.

## Supported library versions

### Version range and witness

| Library | Supported range | Minimum verified | Maximum verified | Boundary tests |
|---|---|---|---|---|
| Spring JMS (`org.springframework:spring-jms`) with javax JMS 2.0 | 5.3 | 5.3.31 | 5.3.31 | `test` on JDK 8: `JavaxListenerTest`, `JmsModuleTest` |
| Spring JMS with jakarta JMS 3.x | 6.2 to 7.0 | 6.2.19 | 7.0.10 | `testJakarta` (6.2.19, jakarta.jms-api 3.1.0) and `testSpring7` (7.0.10) on JDK 17: `JakartaListenerTest`; end to end `agent-testing` `messaging.MessagingE2eTest` (shop-messaging, embedded Artemis 2.40) |

- Witness (`JmsModule.witness()`, resource lookup only), one of: `javax.jms.MessageListener` with
  `javax.jms.Message`; `jakarta.jms.MessageListener` with `jakarta.jms.Message`.
- Run: `./gradlew :agent:agent-instrumentation:jms:check` (`test`,
  `:agent:agent-instrumentation:jms:testJakarta`, `:agent:agent-instrumentation:jms:testSpring7`);
  end to end `./gradlew :agent:agent-testing:integrationTest -Pagent.e2e=shop-messaging@21 --tests '*messaging*'`.

### Details

The helpers compile against the javax JMS 2.0 API of the Apache Geronimo spec jar (Apache-2.0)
and jakarta.jms-api 3.1.0 (a dev-only row, never shipped). javax and jakarta Spring JMS share
class names but not signatures, so the jakarta tests have their own source set
(`src/testJakarta`). Messages in the module tests are dynamic proxies (no broker).
