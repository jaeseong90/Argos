// SPDX-License-Identifier: Apache-2.0
//
// JMS message consumption (F-A16, ADR-0010 C-279 A (3)): every MessageListener.onMessage (javax
// and jakarta) and Spring's SessionAwareMessageListener.onMessage (behind @JmsListener) as a
// MESSAGE transaction that adopts the message's traceparent property. The helpers compile against
// the javax JMS 2.0 API (Apache Geronimo spec jar, Apache-2.0) and the jakarta JMS 3.1 API; at run
// time the application's own classes are used.
//
// Tests: the module is installed with the core's own installer into the test JVM (bootstrap API on
// the boot class path, as with the agent jar, and a tiny -javaagent that only hands out the
// Instrumentation: testAgentJar, the pattern of the scheduler module), so that the advice runs
// inside the real Spring JMS listener adapters against the real tracer. javax and jakarta Spring
// JMS share class names but not signatures, so the jakarta tests live in their own source set:
// - test: JDK 8, javax: Boot 2 BOM line (Spring JMS 5.3.31) with the Geronimo JMS 2.0 API;
// - testJakarta: JDK 17, jakarta: Boot 3 BOM line (Spring JMS 6.2.19, jakarta.jms-api 3.1.0);
// - testSpring7: JDK 17, the testJakarta classes on the Boot 4 BOM line (Spring JMS 7.0.10).
// Spring JMS 6.2 with an embedded Artemis broker runs end to end in agent-testing (messaging suite,
// shop-messaging).

import org.gradle.api.artifacts.component.ProjectComponentIdentifier

plugins { id("argos.java-agent") }

description = "Argos agent instrumentation: jms."

dependencies {
  compileOnly(project(":agent:agent-bootstrap"))
  implementation(project(":agent:agent-instrumentation:api"))
  compileOnly(libs.sample.geronimo.jms2)
  compileOnly(platform(libs.sample.boot3.bom))
  compileOnly(libs.sample.jakarta.jms.api)

  testImplementation(project(":agent:agent-bootstrap"))
  testImplementation(project(":agent:agent-core"))
  testImplementation(platform(libs.sample.boot2.bom))
  testImplementation(libs.sample.geronimo.jms2)
  testImplementation(libs.sample.spring.jms) { exclude(group = "javax.jms") }
  // DefaultMessageHandlerMethodFactory of the @JmsListener adapter tests needs spring-context.
  testImplementation(libs.sample.spring.context)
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
      include("io/argos/agent/instrumentation/jms/testagent/**")
    }
    manifest {
      attributes(
        "Premain-Class" to "io.argos.agent.instrumentation.jms.testagent.InstrumentationHolderAgent",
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
  // The fixtures of com.example.jms name library types: JUnit discovery must not load them before
  // the module is installed (it reads the methods of every class it is handed).
  exclude("com/example/**")
}

// --- jakarta: own source set (Spring JMS 6+ has the javax class names with jakarta signatures) ---

val testJakarta: SourceSet =
  sourceSets.create("testJakarta") {
    // The shared support classes of src/test (installer, tracer set-up, holder agent): JMS-free.
    compileClasspath += sourceSets.main.get().output + sourceSets.test.get().output
    runtimeClasspath += output + compileClasspath
  }

dependencies {
  "testJakartaImplementation"(project(":agent:agent-bootstrap"))
  "testJakartaImplementation"(project(":agent:agent-core"))
  "testJakartaImplementation"(platform(libs.junit.bom))
  "testJakartaImplementation"(libs.junit.jupiter)
  "testJakartaImplementation"(libs.assertj.core)
  "testJakartaImplementation"(platform(libs.sample.boot3.bom))
  "testJakartaImplementation"(libs.sample.jakarta.jms.api)
  "testJakartaImplementation"(libs.sample.spring.jms)
  "testJakartaImplementation"(libs.sample.spring.context)
  "testJakartaRuntimeOnly"("org.junit.platform:junit-platform-launcher")
}

tasks.named<JavaCompile>(testJakarta.compileJavaTaskName) {
  // jakarta.jms-api 3.1 and Spring 6 are Java 11 and 17 class files: the tests target JDK 17.
  options.release = 17
}

// Boot 4 line for the jakarta tests: Spring JMS 7.0.10 wins the version conflict.
val spring7Libraries = configurations.dependencyScope("spring7Libraries")

dependencies {
  spring7Libraries(platform(libs.sample.boot4.bom))
  spring7Libraries(libs.sample.spring.jms)
  spring7Libraries(libs.sample.spring.context)
}

val testRuntimeSpring7 =
  configurations.resolvable("testRuntimeSpring7") {
    extendsFrom(
      configurations.named("testJakartaImplementation").get(),
      configurations.named("testJakartaRuntimeOnly").get(),
      spring7Libraries.get(),
    )
    attributes {
      attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
      attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
      attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
      attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL))
    }
  }

fun registerJakartaTest(taskName: String, summary: String, runtime: FileCollection) =
  tasks.register<Test>(taskName) {
    description = "Runs the jakarta module tests on JDK 17 against $summary."
    group = "verification"
    useJUnitPlatform()
    testClassesDirs = testJakarta.output.classesDirs
    classpath =
      testJakarta.output + sourceSets.test.get().output + sourceSets.main.get().output + runtime
    javaLauncher = javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(17) }
    shouldRunAfter(tasks.named("test"))
  }

val testJakartaTask =
  registerJakartaTest(
    "testJakarta",
    "Spring JMS 6.2.19 and jakarta.jms-api 3.1.0",
    configurations.named("testJakartaRuntimeClasspath").get(),
  )

val testSpring7 =
  registerJakartaTest("testSpring7", "Spring JMS 7.0.10", testRuntimeSpring7.get())

tasks.named("check") { dependsOn(testJakartaTask, testSpring7) }
