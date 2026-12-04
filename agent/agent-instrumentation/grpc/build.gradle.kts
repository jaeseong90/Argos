// SPDX-License-Identifier: Apache-2.0
//
// gRPC (grpc-java, ADR-0010 C-281 (3)): every client call is an outgoing-call step and statistic of
// grpc://<authority> with the propagation headers in the call's Metadata, every server call an HTTP
// transaction "GRPC /pkg.Service/Method" that adopts the incoming traceparent. The agent adds one
// interceptor of its own to every ManagedChannelImplBuilder and ServerImplBuilder at build(). The
// helpers compile against grpc-api 1.36.0, the oldest supported line; at run time the application's
// own classes are used. The agent ships its own relocated gRPC for its transport, so agent-dist
// restores this module's io.grpc references after relocation (AgentShading.APP_LIBRARY_REFERENCES,
// checkAppLibraryReferences).
//
// Tests: the module is installed with the core's own installer into the test JVM (bootstrap API on
// the boot class path, a tiny -javaagent that only hands out the Instrumentation: testAgentJar, as
// in the kafka module), so that the advice runs inside the real grpc-java classes against the real
// tracer. Library versions (03 §3.1, boundary versions):
// - test: JDK 8, grpc-java 1.36.0 (grpc-api, grpc-context, grpc-core with the in-process
//   transport, grpc-stub), non-transitive, on the guava and perfmark versions the agent uses;
// - testLatest: JDK 8, grpc-java 1.85.1 (the agent's own line: grpc-netty on Netty 4.1.139,
//   grpc-inprocess, grpc-stub), in-process and a real Netty transport over loopback.
// grpc-java 1.85.1 on JDK 21 with Netty 4.2 runs end to end in agent-testing (grpc suite,
// shop-grpc).

import org.gradle.api.artifacts.component.ProjectComponentIdentifier

plugins { id("argos.java-agent") }

description = "Argos agent instrumentation: grpc."

dependencies {
  compileOnly(project(":agent:agent-bootstrap"))
  implementation(project(":agent:agent-instrumentation:api"))
  // The helpers use the public grpc-api types only (interceptors, forwarding calls and listeners,
  // Metadata, Status, Contexts); grpc-core's builders appear in matchers by name.
  compileOnly(libs.agent.grpc.api) { isTransitive = false }
  compileOnly(libs.agent.grpc.context) { isTransitive = false }

  testImplementation(project(":agent:agent-bootstrap"))
  testImplementation(project(":agent:agent-core"))
  testImplementation(libs.agent.grpc.api) { isTransitive = false }
  testImplementation(libs.agent.grpc.context) { isTransitive = false }
  testImplementation(libs.agent.grpc.core) { isTransitive = false }
  testImplementation(libs.agent.grpc.stub) { isTransitive = false }
  testImplementation(libs.grpc.guava.android)
  testImplementation(libs.agent.grpc.perfmark)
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
      include("io/argos/agent/instrumentation/grpc/testagent/**")
    }
    manifest {
      attributes(
        "Premain-Class" to
          "io.argos.agent.instrumentation.grpc.testagent.InstrumentationHolderAgent",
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
  // The fixtures of com.example.grpc name library types: JUnit discovery must not load them
  // before the module is installed (it reads the methods of every class it is handed).
  exclude("com/example/**")
}

// The agent's own grpc line: grpc-netty, grpc-stub and grpc-inprocess 1.85.1 win the version
// conflicts; Netty 4.1.139 (Java 8 class files) as in agent-core's tests.
val latestLibraries = configurations.dependencyScope("latestLibraries")

dependencies {
  latestLibraries(enforcedPlatform(libs.agent.netty.bom))
  latestLibraries(libs.grpc.netty)
  latestLibraries(libs.grpc.stub)
  latestLibraries(libs.grpc.inprocess)
}

val testRuntimeLatest =
  configurations.resolvable("testRuntimeLatest") {
    extendsFrom(
      configurations.testImplementation.get(),
      configurations.testRuntimeOnly.get(),
      latestLibraries.get(),
    )
    attributes {
      attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
      attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
      attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
      attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL))
    }
  }

val testLatest =
  tasks.register<Test>("testLatest") {
    description = "Runs the module tests on JDK 8 against grpc-java 1.85.1 (in-process and Netty)."
    group = "verification"
    useJUnitPlatform()
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().output + sourceSets.main.get().output + testRuntimeLatest.get()
    systemProperty("argos.test.grpc.line", "latest")
    shouldRunAfter(tasks.named("test"))
  }

tasks.named<Test>("test") { systemProperty("argos.test.grpc.line", "lower") }

tasks.named("check") { dependsOn(testLatest) }
