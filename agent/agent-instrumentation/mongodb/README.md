# Instrumentation: mongodb

MongoDB commands of the Java sync driver as outgoing-call steps and statistics.

- Gradle project: `:agent:agent-instrumentation:mongodb`
- Java package: `io.argos.agent.instrumentation.mongodb`
- Design: [10 agent design §6.15](../../../docs/10-agent-design.md), ADR-0010 C-281 (1)
- Build rules: Java 8 target, tests on Java 8, no logging framework on the runtime classpath
  (`argos.java-agent`)
- Disable: `instrumentation.disabled=mongodb` (remote on/off like every module)

## What is recorded

| Where | What |
|---|---|
| `MongoClientSettings.Builder.build()` (every client: `MongoClients.create`, Spring Boot, Spring Data MongoDB) | the agent's `CommandListener` is added once (a copied builder or a second `build()` adds none) |
| every command the driver sends (`commandStarted` to `commandSucceeded`/`commandFailed`) | one external-call step and statistic of `mongodb://host:port`, the server the command went to; operation `<command> <collection>` (`find orders`, `insert orders`, `getMore orders`), the command name alone without a collection (`ping`, `listCollections`) |
| the waits for a server of the driver's cluster classes (`selectServer`; 4.x also the blocking `getDescription()` of the implicit session check), when one throws | for each such wait one failed step `(server selection)` of the first seed host (`mongodb://host:port`, or the SRV name of `mongodb+srv://`), CONNECT_FAIL: no server answered within `serverSelectionTimeoutMS`, so no command was sent |

- Never collected: filters, documents, values, update specifications, projections, the bodies of
  authentication and user management commands (the driver hands the listener an empty document
  for them; the agent reads only the string value of the command's own key, and of `collection`
  for `getMore`).
- Failure classes: a socket read timeout, a client-side operation timeout (`timeoutMS`, 5.2 and
  later) and the server's `maxTimeMS` are TIMEOUT; a connection the driver could not open
  (`ConnectException` in the cause chain) and a failed server selection CONNECT_FAIL; a server
  error (`MongoCommandException`, a write error) OTHER. The driver's exception reaches the
  application unchanged.
- Outside a transaction nothing is recorded. A client built while the module is switched off has
  no agent listener until the application builds it again.
- A connection the pool fails to open after a server was selected (rare: the driver's monitor
  marks an unreachable server first) is part of the transaction's error, not a step.
- Not instrumented in 1.0: the reactive streams driver (`mongodb-driver-reactivestreams`; its
  commands complete on the driver's threads) and the 3.x legacy driver.

## Supported library versions

### Version range and witness

| Library | Supported range | Minimum verified | Maximum verified | Boundary tests |
|---|---|---|---|---|
| MongoDB Java sync driver (`org.mongodb:mongodb-driver-sync`) | 4.0 to 5.8 | 4.0.6 | 5.8.1 | `test` on JDK 8 (4.0.6) and `testModern` on JDK 17 (5.8.1): `MongoAdviceTest`, `MongoModuleTest`; end to end `agent-testing` `messaging.MongoE2eTest` (shop-messaging, 5.5.2 with Spring Data MongoDB, a MongoDB container) |

- Witness (`MongoModule.witness()`, resource lookup only): `com.mongodb.MongoClientSettings$Builder`,
  `com.mongodb.event.CommandListener` and `com.mongodb.internal.connection.Cluster` (moved there in
  4.0; 3.x had `com.mongodb.connection.Cluster`).
- Run: `./gradlew :agent:agent-instrumentation:mongodb:check` (`test` and
  `:agent:agent-instrumentation:mongodb:testModern`); end to end
  `./gradlew :agent:agent-testing:integrationTest -Pagent.e2e=shop-messaging@21 --tests '*MongoE2e*'`.

### Details

One hook point serves every 4.x and 5.x version: the public command monitoring API
(`CommandListener`, `MongoClientSettings.Builder.addCommandListener`), whose signatures did not
change from 4.0 to 5.8. The driver's internal command path did change (`InternalStreamConnection`
takes an `OperationContext` in 5.x, the operation executor moved from `MongoClientDelegate` to
`MongoClusterImpl` in 5.2), which is why the module does not hook it. The server wait hooks match
`selectServer` by name (one argument in 4.x, two in 5.x) and the blocking `getDescription()` of 4.x,
which the implicit session check calls first; 5.x may wait twice (session check and the operation's
own selection), so one failing operation can show two `(server selection)` steps, and a wait nested
in another (the same exception passing out of both) counts once. The helpers compile against 4.0.6;
the module tests use the real driver against a fake MongoDB server of the tests (wire protocol
`OP_MSG` and `OP_QUERY`) that answers every command, fails the collection `fails` and answers `slow`
late.
