# Instrumentation: micrometer

The application's Micrometer meters as `app_` metric series.

- Gradle project: `:agent:agent-instrumentation:micrometer`
- Java package: `io.argos.agent.instrumentation.micrometer`
- Design: [10 agent design §11](../../../docs/10-agent-design.md), ADR-0010 C-279 A (4)
- Build rules: Java 8 target, tests on Java 8, no logging framework on the runtime classpath
  (`argos.java-agent`)
- Disable: `instrumentation.disabled=micrometer` (module) or `metrics.micrometer.enabled=false`
  (the series, remote setting)

## What is recorded

The exit of the `io.micrometer.core.instrument.MeterRegistry` constructor (every registry passes
it) hands the registry to the core (a weak reference). The core reads the meters once per metric
collection (5 s) on the agent's metrics thread through the public methods of Micrometer's
interfaces, never in advice and never on an application thread:

| Meter | Series |
|---|---|
| `Counter`, `FunctionCounter` | counter `app_<name>_total` |
| `Gauge` | gauge `app_<name>` |
| `TimeGauge` | gauge `app_<name>_seconds` |
| `Timer` | counters `app_<name>_seconds_count`, `app_<name>_seconds_sum`, gauge `app_<name>_seconds_max` |
| `FunctionTimer` | counters `app_<name>_seconds_count`, `app_<name>_seconds_sum` |
| `DistributionSummary` | counters `app_<name>_count`, `app_<name>_sum`, gauge `app_<name>_max` |

- Names in snake case (dots and other characters as `_`, lower case); a base unit that is a word
  is appended once (`app_jobs_queue_bytes`). Tags become labels; values cut at 64 characters.
- Personal data: a tag whose key contains `user`, `email`, `session`, `token`, `password`,
  `secret`, `cookie` or `phone`, or has the word `ip`, is dropped.
- Skipped: the families the agent collects itself (`jvm.`, `process.`, `system.`, `tomcat.`,
  `hikaricp.`, `jdbc.`, `http.server.`, `disk.`); the client libraries whose calls the agent
  records as steps and statistics (`kafka.`, `spring.kafka.`, `lettuce.`, `spring.data.redis.`,
  `jedis.`, `rabbitmq.`, `mongodb.driver.`); executor meters (`executor.`); the log event
  counters (`logback.`, `log4j2.`, the logs feature counts errors). Business meters stay, also
  when their names contain one of these words (`shop.kafka.sent`). Long task timers and other
  meter types, no-op
  meters, and the step meters of push registries (Datadog, StatsD and other step registries:
  their values are per export step, not cumulative). Composite registries are not read (the
  registries they hold are); a series two registries both have is sent once.
- Bounds: at most `metrics.micrometer.max-series` (default 200) series inside the instance's
  `metrics.max-series` (500), after the agent's own series; a series keeps its place while it is
  sent, further ones are counted in `argos_agent_registry_overflow_total{registry="micrometer"}`.
  Failing meter methods count in `argos_agent_registry_getter_errors_total{registry="micrometer"}`.
  At most 16 registries and 5,000 meters per registry are read.

## Supported library versions

### Version range and witness

| Library | Supported range | Minimum verified | Maximum verified | Boundary tests |
|---|---|---|---|---|
| Micrometer (`io.micrometer:micrometer-core`) | 1.9 to 1.17 | 1.9.17 | 1.17.2 | `test` on JDK 8 (1.9.17) and `testModern` on JDK 17 (1.17.2): `MicrometerAdviceTest`, `MicrometerModuleTest`; the reader `agent-core` `MicrometerRegistryTest` (1.9.17); end to end `agent-testing` `messaging.MessagingE2eTest` (shop-messaging, 1.15.12) |

- Witness (`MicrometerModule.witness()`, resource lookup only): `io.micrometer.core.instrument.MeterRegistry`
  and `io.micrometer.core.instrument.Meter`.
- Run: `./gradlew :agent:agent-instrumentation:micrometer:check` (`test` and
  `:agent:agent-instrumentation:micrometer:testModern`); end to end
  `./gradlew :agent:agent-testing:integrationTest -Pagent.e2e=shop-messaging@21 --tests '*messaging*'`.

### Details

No library type is compiled against: the advice hands the registry over as an `Object`, and the
core finds Micrometer's interfaces on the meter's own class hierarchy (no class is loaded) and
keeps its method handles on those classes (no class loader is pinned).
