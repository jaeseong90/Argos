// SPDX-License-Identifier: Apache-2.0
//
// Micrometer meters of the application as app_ metric series (ADR-0010 C-279 A (4)): the exit of
// every MeterRegistry constructor hands the registry to the core (Tracer.registerMeterRegistry, a
// weak reference); the core's metrics thread reads its meters through their public methods, never
// in advice. No library type is compiled against.
//
// Tests: the module is installed with the core's own installer into the test JVM (bootstrap API on
// the boot class path, as with the agent jar, and a tiny -javaagent that only hands out the
// Instrumentation: testAgentJar, the pattern of the scheduler module), so that the advice runs in
// the real Micrometer constructors and the core reads the real meters. Library versions (03 §3.1,
// boundary versions):
// - test: JDK 8, Boot 2 BOM line (Micrometer 1.9.17);
// - testModern: JDK 17, Boot 4 BOM line (Micrometer 1.17.2).
// Micrometer 1.15 (Boot 3.5, Spring Boot actuator) runs end to end in agent-testing (messaging
// suite, shop-messaging).

import org.gradle.api.artifacts.component.ProjectComponentIdentifier

plugins { id("argos.java-agent") }

description = "Argos agent instrumentation: micrometer."

dependencies {
  compileOnly(project(":agent:agent-bootstrap"))
  implementation(project(":agent:agent-instrumentation:api"))
  // No library type is compiled against: the advice hands the registry to the core as an Object.

  testImplementation(project(":agent:agent-bootstrap"))
  testImplementation(project(":agent:agent-core"))
  // The core's metric registry (MetricRegistry, MetricBatch) of the reading tests.
  testImplementation(project(":proto"))
  testImplementation(platform(libs.sample.boot2.bom))
  testImplementation(libs.sample.micrometer.core)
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
      include("io/argos/agent/instrumentation/micrometer/testagent/**")
    }
    manifest {
      attributes(
        "Premain-Class" to
          "io.argos.agent.instrumentation.micrometer.testagent.InstrumentationHolderAgent",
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
  // The fixtures of com.example.micrometer name library types: JUnit discovery must not load them
  // before the module is installed (it reads the methods of every class it is handed).
  exclude("com/example/**")
}

// Boot 4 line: Micrometer 1.17.2 wins the version conflict.
val modernLibraries = configurations.dependencyScope("modernLibraries")

dependencies {
  modernLibraries(platform(libs.sample.boot4.bom))
  modernLibraries(libs.sample.micrometer.core)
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
    description = "Runs the module tests on JDK 17 against Micrometer 1.17.2."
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
