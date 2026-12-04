// SPDX-License-Identifier: Apache-2.0
//
// RabbitMQ (F-A37, ADR-0010 C-281 (2)): RabbitTemplate sends as MESSAGE outgoing-call steps of
// amqp://host:port with the propagation headers in the message, and every Spring AMQP listener
// invocation (@RabbitListener adapters, MessageListener, ChannelAwareMessageListener, batch
// listeners) as a MESSAGE transaction that adopts the message's traceparent. The helpers compile
// against the oldest supported line (Boot 2 BOM: spring-rabbit 2.4.17, amqp-client 5.14.3); at
// run time the application's own classes are used.
//
// Tests: the module is installed with the core's own installer into the test JVM (bootstrap API on
// the boot class path, as with the agent jar, and a tiny -javaagent that only hands out the
// Instrumentation: testAgentJar, the pattern of the kafka module), so that the advice runs inside
// the real Spring AMQP classes against the real tracer, without a broker (a channel of the tests,
// a port nobody listens on). Library versions (03 §3.1, boundary versions):
// - test: JDK 8, Boot 2 BOM line (spring-rabbit 2.4.17, amqp-client 5.14.3);
// - testModern: JDK 17, Boot 4 BOM line (spring-rabbit 4.1.2, amqp-client 5.31.0).
// spring-rabbit 3.2.12 and amqp-client 5.25.0 (Boot 3.5) run end to end against a RabbitMQ
// container in agent-testing (messaging suite, shop-messaging).

import org.gradle.api.artifacts.component.ProjectComponentIdentifier

plugins { id("argos.java-agent") }

description = "Argos agent instrumentation: rabbitmq."

dependencies {
  compileOnly(project(":agent:agent-bootstrap"))
  implementation(project(":agent:agent-instrumentation:api"))
  compileOnly(platform(libs.sample.boot2.bom))
  // The helpers use Spring AMQP (template, message, connection factory) and amqp-client (channel,
  // connection, long string) types; RabbitTemplate's Spring super types (spring-beans,
  // spring-context) come with spring-rabbit's own dependencies, compile time only.
  compileOnly(libs.sample.spring.rabbit)

  testImplementation(project(":agent:agent-bootstrap"))
  testImplementation(project(":agent:agent-core"))
  testImplementation(platform(libs.sample.boot2.bom))
  testImplementation(libs.sample.spring.rabbit)
}

val bootstrapJar: FileCollection =
  configurations.testRuntimeClasspath
    .get()
    .incoming
    .artifactView {
      componentFilter {
        it is ProjectComponentIdentifier && it.projectPath == ":agent:agent-bootstrap"
      }
    }
    .files

val testAgentJar =
  tasks.register<Jar>("testAgentJar") {
    description = "Test-only -javaagent that hands the Instrumentation to the module tests."
    archiveFileName = "instrumentation-holder-agent.jar"
    destinationDirectory = layout.buildDirectory.dir("test-agent")
    from(sourceSets.test.map { it.output }) {
      include("io/argos/agent/instrumentation/rabbitmq/testagent/**")
    }
    manifest {
      attributes(
        "Premain-Class" to
          "io.argos.agent.instrumentation.rabbitmq.testagent.InstrumentationHolderAgent",
        "Can-Retransform-Classes" to "true",
        "Can-Redefine-Classes" to "true",
      )
    }
  }

val testAgentFile = testAgentJar.flatMap { it.archiveFile }

/** JVM arguments of the module tests: bootstrap API on the boot class path, holder agent. */
class AgentJvmArgs(
  @get:Classpath val bootstrap: FileCollection,
  @get:InputFile @get:PathSensitive(PathSensitivity.NONE) val agent: Provider<RegularFile>,
) : CommandLineArgumentProvider {
  override fun asArguments(): Iterable<String> =
    listOf(
      "-Xbootclasspath/a:" + bootstrap.singleFile.absolutePath,
      "-javaagent:" + agent.get().asFile.absolutePath,
    )
}

tasks.withType<Test>().configureEach {
  jvmArgumentProviders.add(AgentJvmArgs(bootstrapJar, testAgentFile))
  // The fixtures of com.example.rabbitmq name library types: JUnit discovery must not load them
  // before the module is installed (it reads the methods of every class it is handed).
  exclude("com/example/**")
}

// Boot 4 line: spring-rabbit 4.1.2 and amqp-client 5.31.0 win the version conflicts.
val modernLibraries = configurations.dependencyScope("modernLibraries")

dependencies {
  modernLibraries(platform(libs.sample.boot4.bom))
  modernLibraries(libs.sample.spring.rabbit)
}

val testRuntimeModern =
  configurations.resolvable("testRuntimeModern") {
    extendsFrom(
      configurations.testImplementation.get(),
      configurations.testRuntimeOnly.get(),
      modernLibraries.get(),
    )
    attributes {
      attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
      attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
      attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
      attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL))
    }
  }

val testModern =
  tasks.register<Test>("testModern") {
    description =
      "Runs the module tests on JDK 17 against spring-rabbit 4.1.2 and amqp-client 5.31.0."
    group = "verification"
    useJUnitPlatform()
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().output + sourceSets.main.get().output + testRuntimeModern.get()
    javaLauncher = javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(17) }
    // HelloTest pins the Java 8 launcher of the default test task.
    filter { excludeTestsMatching("*HelloTest") }
    shouldRunAfter(tasks.named("test"))
  }

tasks.named("check") { dependsOn(testModern) }
