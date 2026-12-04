// SPDX-License-Identifier: Apache-2.0
//
// Redis commands through Jedis as outgoing-call steps (F-A16, ADR-0010 C-279 A (1)). The helper
// uses only API that Jedis 3.8 and 7.4 share (ProtocolCommand.getRaw, DefaultJedisSocketFactory
// .getHostAndPort, HostAndPort) plus CommandArguments of Jedis 4 and later on the Jedis 4 path, so
// it is compiled against the newest line (Boot 4 BOM: Jedis 7.4.1, no transitive dependencies); at
// run time the application's own classes are used.
//
// Tests: the module is installed with the core's own installer into the test JVM (bootstrap API on
// the boot class path, as with the agent jar, and a tiny -javaagent that only hands out the
// Instrumentation: testAgentJar, the pattern of the scheduler module), so that the advice runs
// inside the real Jedis classes against the real tracer and a local RESP server of the tests.
// Library versions (03 §3.1, boundary versions):
// - test: JDK 8, Boot 2 BOM line (Jedis 3.8.0);
// - testModern: JDK 17, Boot 4 BOM line (Jedis 7.4.1);
// - testBoot3: JDK 17, Boot 3 BOM line (Jedis 6.0.0), also end to end in agent-testing (messaging
//   suite, shop-messaging).

import org.gradle.api.artifacts.component.ProjectComponentIdentifier

plugins { id("argos.java-agent") }

description = "Argos agent instrumentation: redis-jedis."

dependencies {
  compileOnly(project(":agent:agent-bootstrap"))
  implementation(project(":agent:agent-instrumentation:api"))
  compileOnly(platform(libs.sample.boot4.bom))
  compileOnly(libs.sample.jedis) { isTransitive = false }

  testImplementation(project(":agent:agent-bootstrap"))
  testImplementation(project(":agent:agent-core"))
  testImplementation(platform(libs.sample.boot2.bom))
  testImplementation(libs.sample.jedis)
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
      include("io/argos/agent/instrumentation/redisjedis/testagent/**")
    }
    manifest {
      attributes(
        "Premain-Class" to
          "io.argos.agent.instrumentation.redisjedis.testagent.InstrumentationHolderAgent",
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
  // The fixtures of com.example.jedis name library types: JUnit discovery must not load them
  // before the module is installed (it reads the methods of every class it is handed).
  exclude("com/example/**")
}

// Boot 4 line: Jedis 7.4.1 wins the version conflict.
val modernLibraries = configurations.dependencyScope("modernLibraries")

dependencies {
  modernLibraries(platform(libs.sample.boot4.bom))
  modernLibraries(libs.sample.jedis)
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
    description = "Runs the module tests on JDK 17 against Jedis 7.4.1."
    group = "verification"
    useJUnitPlatform()
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().output + sourceSets.main.get().output + testRuntimeModern.get()
    javaLauncher = javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(17) }
    // HelloTest pins the Java 8 launcher of the default test task.
    filter { excludeTestsMatching("*HelloTest") }
    shouldRunAfter(tasks.named("test"))
  }

// Boot 3.5 line (Jedis 6.0.0), between the two boundaries: the version shop-messaging runs.
val boot3Libraries = configurations.dependencyScope("boot3Libraries")

dependencies {
  boot3Libraries(platform(libs.sample.boot3.bom))
  boot3Libraries(libs.sample.jedis)
}

val testRuntimeBoot3 =
  configurations.resolvable("testRuntimeBoot3") {
    extendsFrom(
      configurations.testImplementation.get(),
      configurations.testRuntimeOnly.get(),
      boot3Libraries.get(),
    )
    attributes {
      attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
      attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
      attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
      attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL))
    }
  }

val testBoot3 =
  tasks.register<Test>("testBoot3") {
    description = "Runs the module tests on JDK 17 against Jedis 6.0.0 (Boot 3.5)."
    group = "verification"
    useJUnitPlatform()
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().output + sourceSets.main.get().output + testRuntimeBoot3.get()
    javaLauncher = javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(17) }
    filter { excludeTestsMatching("*HelloTest") }
    shouldRunAfter(tasks.named("test"))
  }

tasks.named("check") { dependsOn(testModern, testBoot3) }
