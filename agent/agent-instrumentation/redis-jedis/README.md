# Instrumentation: redis-jedis

Redis commands through Jedis as outgoing-call steps and statistics.

- Gradle project: `:agent:agent-instrumentation:redis-jedis`
- Java package: `io.argos.agent.instrumentation.redisjedis`
- Design: [10 agent design §6.5](../../../docs/10-agent-design.md), ADR-0010 C-279 A (1)
- Build rules: Java 8 target, tests on Java 8, no logging framework on the runtime classpath
  (`argos.java-agent`)
- Disable: `instrumentation.disabled=redis-jedis`

## What is recorded

| Where (`redis.clients.jedis.Connection`) | What |
|---|---|
| `sendCommand(CommandArguments)` (Jedis 4 and later) or `sendCommand(ProtocolCommand, byte[][])` (Jedis 3) | an external-call (`HTTP`) step opens |
| `readProtocolWithCheckingBroken()` (every reply) | the step pending on the connection closes |

- Every Jedis client goes through `Connection`: `Jedis`, `JedisPool`, `JedisPooled`,
  `JedisSentinelPool`, `JedisCluster` and Spring Data Redis with Jedis.
- Host: `redis://host:port` of the connection's `DefaultJedisSocketFactory`; another socket
  factory is `redis://unknown`. The external calls screen, the application map and external-host
  alerts show it like an HTTP host.
- Operation: the command name. Keys and values are not collected. With `redis.capture-key=true`
  (local setting, default false) the first key name of a Jedis 4 and later command follows the
  name (Jedis 3 does not tell keys from other arguments: the name only); values are never read.
- A pipelined command (sent before the previous reply was read) closes the pending step when it
  is sent: every command is counted, its time is the hand-over time except for the last one.
  The handshake a lazily connecting connection sends inside a command (`AUTH`, `SELECT`) is not
  recorded as a command; a pooled connection that Jedis 4 and later creates (and greets with
  `HELLO` or `CLIENT SETINFO`) inside a transaction shows those round trips as commands of it.
- Failures: an error reply (`JedisDataException`) is `OTHER`, a read timeout `TIMEOUT` and a
  refused connection `CONNECT_FAIL` (by the cause). Exceptions and replies reach the application
  unchanged. Outside a transaction nothing is recorded.

## Supported library versions

### Version range and witness

| Library | Supported range | Minimum verified | Maximum verified | Boundary tests |
|---|---|---|---|---|
| Jedis (`redis.clients:jedis`) | 3.8 to 7.4 | 3.8.0 | 7.4.1 | `test` on JDK 8 (3.8.0), `testBoot3` (6.0.0) and `testModern` (7.4.1) on JDK 17: `JedisAdviceTest`, `RedisJedisModuleTest`; end to end `agent-testing` `messaging.MessagingE2eTest` (shop-messaging, Jedis 6.0.0) |

- Witness (`RedisJedisModule.witness()`, resource lookup only): `redis.clients.jedis.Connection` and
  `redis.clients.jedis.commands.ProtocolCommand`.
- Run: `./gradlew :agent:agent-instrumentation:redis-jedis:check` (`test`,
  `:agent:agent-instrumentation:redis-jedis:testBoot3`, `:agent:agent-instrumentation:redis-jedis:testModern`); end to end
  `./gradlew :agent:agent-testing:integrationTest -Pagent.e2e=shop-messaging@21 --tests '*messaging*'`.

### Details

The helper is compiled against Jedis 7.4.1 (no transitive dependencies) and uses on the Jedis 3
path only API that 3.8 and 7.4 share; at run time the application's classes are used. The module
tests run the real Jedis client against a small RESP server of the tests (no Redis).
