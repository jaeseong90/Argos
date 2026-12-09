// SPDX-License-Identifier: Apache-2.0
//
// Argos APM monorepo (docs/19-repo-build-release-design.md §2, §3.1).

pluginManagement {
  // Convention plugins (argos.java-common, argos.java-agent, ...). See build-logic/.
  includeBuild("build-logic")
  repositories {
    // Plugins only. Internal mirrors are configured per runner via init.gradle, never here.
    gradlePluginPortal()
  }
}

plugins {
  // JDK toolchain auto-provisioning (DSN-19-02). Version catalogs are not available in the
  // settings plugins block, so this version is pinned here (see gradle/libs.versions.toml).
  id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
  // Dependencies come from Maven Central only (19 §3.1). Projects may not add repositories.
  repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
  repositories { mavenCentral() }
}

rootProject.name = "argos"

// Shared protocol definitions (argos.v1) and PROTOCOL_VERSION.
include(":proto")

// Shared SQL normalizer (ADR-0011 C-297): Java 8, no dependencies; the agent ships it relocated
// (io.argos.agent.shaded.io.argos.sql), the server uses it for Database Monitoring query signatures.
include(":sql-normalizer")

// Agent (Java 8 target). One Gradle project per instrumentation package (02 §4.1, 10 §2).
include(":agent:agent-bootstrap")
include(":agent:agent-core")

val instrumentationModules =
  listOf(
    // Framework shared by all instrumentation modules (InstrumentationModule, SafeMatchers, ...).
    "api",
    "servlet",
    "spring-webmvc",
    "jdbc",
    "pool",
    // Tomcat connector registry (10 §6.4, WO-13): AbstractEndpoint.start().
    "tomcat",
    "executor",
    "servlet-async",
    "scheduler",
    "logging",
    "custom",
    "httpclient-jdk",
    "httpclient-apache4",
    "httpclient-apache5",
    "httpclient-okhttp",
    "httpclient-jdk11",
    "httpclient-reactornetty",
    // Redis, Kafka, JMS and Micrometer (F-A16, ADR-0010 C-279 A).
    "redis-lettuce",
    "redis-jedis",
    "kafka",
    "jms",
    "micrometer",
    // System.out / System.err capture of log collection (ADR-0010 C-280 (11)): java.io.PrintStream.
    "console",
    // MongoDB sync driver commands and RabbitMQ (Spring AMQP) sends and listeners (ADR-0010 C-281
    // (1), (2)).
    "mongodb",
    "rabbitmq",
    // gRPC client calls and server calls of grpc-java (ADR-0010 C-281 (3)).
    "grpc",
  )

instrumentationModules.forEach { include(":agent:agent-instrumentation:$it") }

include(":agent:agent-dist")
include(":agent:agent-testing")

// Collector server (Java 21, Spring Boot single module).
include(":server")

// React UI, built by pnpm through Gradle Exec tasks.
include(":ui")

// Installation packages (tarDist, airgapBundle: WO-40).
include(":deploy")

// Sample apps and their tools (18 §4, C-18, WO-01). Development-only: never shipped
// (ArgosProject.isDevelopmentOnly), built with the argos.sample-app convention plugin.
//   common            framework-neutral endpoint catalog, data access, seeds, switches (Java 8)
//   ext-stub          outgoing-call target (normal, delay, no response, 5xx, redirect)
//   smoke             smoke runner behind every app's sampleSmoke task
//   shop-*            the apps of 18 §4.1 (WAR apps use the 18 §4.1 names shop-war-*)
//   load              demo load generator (allow-listed licenses only, ADR-0003 C-33) and bench.js
val sampleApps =
  listOf(
    "common",
    "ext-stub",
    "smoke",
    "shop-boot2",
    "shop-boot3",
    "shop-boot4",
    "shop-heavy",
    "shop-batch",
    "shop-war-javax",
    "shop-war-jakarta",
    // shop-messaging: Redis (Lettuce, Jedis), Kafka, JMS (embedded Artemis), Micrometer meters
    // (ADR-0010 C-279 A)
    "shop-messaging",
    // shop-grpc: grpc-java server and client without code generation (ADR-0010 C-281 (3))
    "shop-grpc",
    "load",
    // demo-app: the public argos-demo-app image (WO-41, ADR-0004 C-43; shipped, so checkLicenses)
    "demo-app",
  )

sampleApps.forEach { include(":sample-apps:$it") }

// Storage PoC tools (WO-03, 13 §15, 18 §9). Development-only (ArgosProject.isDevelopmentOnly).
//   clickhouse-support  pinned ClickHouse image, Testcontainers launcher with deploy/clickhouse
//                       config, HTTP client, schema renderer, lint and applier (shared by the lanes)
//   schema-tests        schema apply, rollup views, dedup token, accounts, 13 §17 confirmations
include(":test:storage:clickhouse-support")
include(":test:storage:schema-tests")
//   queries             Q01..Q20 (13 §6.3, §15), runner, report generator, CI consistency tests
include(":test:storage:queries")
//   generator           13 §15 synthetic telemetry: bulk and replay (WAL -> block -> token) loads,
//                       manifest of expected counts (storageGenerate, storageBench generation phase)
include(":test:storage:generator")

// Agent transport comparison (WO-02 P-3, A-1, A-14). Development-only (ArgosProject.isDevelopmentOnly);
// its comparison jars, smoke and bench run only through the transportPoc* tasks, never in build.
include(":test:agent:transport-poc")

// Agent overhead bench harness (18 §7, DSN-18-07, 01 §7.3; the WO-02 P-2 harness formalised by
// WO-05). Development-only; build and check compile and unit-test it, benchTest runs the protocol
// on a dedicated machine (-Pbench.machine-profile), the measurement itself runs as a standalone jar
// (test/bench/README.md).
include(":test:bench")

// Performance and long-run layers of 18 §2.1/§2.2 (WO-05 skeletons, runners by the named WO).
// Development-only (ArgosProject.isDevelopmentOnly). Each project carries its task, which requires
// -Pbench.machine-profile=<id> and fails before building anything without it (test/README.md):
//   load/fake-agents   serverLoadTest  fake agents at protocol level (18 §8)        WO-29
//   soak               soakTest        72-hour soak (18 §11.2, runner)               WO-52
//   chaos              chaosTest       toxiproxy and docker scenarios (18 §11.1)     WO-52 (runner)
include(":test:load:fake-agents")
include(":test:soak")
include(":test:chaos")
