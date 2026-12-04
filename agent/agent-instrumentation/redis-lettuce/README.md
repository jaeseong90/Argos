# Instrumentation: redis-lettuce

Redis commands through Lettuce as outgoing-call steps and statistics.

- Gradle project: `:agent:agent-instrumentation:redis-lettuce`
- Java package: `io.argos.agent.instrumentation.redislettuce`
- Design: [10 agent design §6.5](../../../docs/10-agent-design.md), ADR-0010 C-279 A (1)
- Build rules: Java 8 target, tests on Java 8, no logging framework on the runtime classpath
  (`argos.java-agent`)
- Disable: `instrumentation.disabled=redis-lettuce`

## What is recorded

| Where | What |
|---|---|
| `AbstractRedisAsyncCommands.dispatch(RedisCommand)` (every command of the asynchronous API and, through it, of the synchronous API; Spring Data Redis with Lettuce included) | an external-call (`HTTP`) step from `dispatch` until the command's future completes |
| `AsyncCommand.completeResult()`, `completeExceptionally(Throwable)`, `cancel(boolean)` | the end of that step, before a waiting thread wakes up |
| `RedisClient` / `RedisClusterClient` `connectStatefulAsync(connection, endpoint, redisURI, ...)` | the host of the connection |

- Host: `redis://host:port` of the `RedisURI` the connection was opened with. A Sentinel URI is
  the first sentinel's address, a Unix socket `redis://localhost`, a cluster connection the
  address it was opened with; a connection opened another way (the wrapper connection of
  Master/Replica) is `redis://unknown`. The call is an external call of that host: the external
  calls screen, the application map and external-host alerts show it like an HTTP host.
- Operation (the step's detail): the command name (`GET`, `SET`, ...). Keys and values are not
  collected. With `redis.capture-key=true` (local setting, default false) the name of the
  command's first key follows the command name (at most 128 characters, control characters
  replaced); values are never read.
- Failures: an error reply (`WRONGTYPE`, ...) is `OTHER`; a timeout of Lettuce's command expiry
  and a cancelled command (the synchronous API cancels a command whose timeout passed) are
  `TIMEOUT`; a refused or lost connection is classified by its cause. Exceptions and results
  reach the application unchanged.
- Outside a transaction nothing is recorded. The reactive API (`RedisReactiveCommands`, Spring
  Data's reactive templates) dispatches elsewhere and is not recorded.

## Supported library versions

### Version range and witness

| Library | Supported range | Minimum verified | Maximum verified | Boundary tests |
|---|---|---|---|---|
| Lettuce (`io.lettuce:lettuce-core`) | 6.1 to 7.5 | 6.1.10 | 7.5.2 | `test` on JDK 8 (6.1.10), `testBoot3` (6.6.0) and `testModern` (7.5.2) on JDK 17: `LettuceAdviceTest`, `RedisLettuceModuleTest`; end to end `agent-testing` `messaging.MessagingE2eTest` (shop-messaging, Lettuce 6.6.0) |

- Witness (`RedisLettuceModule.witness()`, resource lookup only): `io.lettuce.core.AbstractRedisAsyncCommands`,
  `io.lettuce.core.protocol.AsyncCommand` and `io.lettuce.core.RedisURI`.
- Run: `./gradlew :agent:agent-instrumentation:redis-lettuce:check` (`test`,
  `:agent:agent-instrumentation:redis-lettuce:testBoot3`, `:agent:agent-instrumentation:redis-lettuce:testModern`); end to end
  `./gradlew :agent:agent-testing:integrationTest -Pagent.e2e=shop-messaging@21 --tests '*messaging*'`.

### Details

Lettuce is a `compileOnly` dependency at the oldest supported line (Boot 2.7: 6.1.10); at run
time the application's classes are used. The module tests run the real Lettuce client against a
small RESP server of the tests (no Redis). The command name is read with `toString()`: Lettuce
6.5 and 6.6 have no `ProtocolKeyword.name()` (6.1 has it abstract, 7.x as a default). Lettuce 7 is MIT licensed, Lettuce 6 Apache-2.0; both
are test dependencies only.
