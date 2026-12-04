// SPDX-License-Identifier: Apache-2.0
//
// Agent test harness (18 §5, WO-05): AppLauncher, FakeCollector, assertion DSL, transform
// baselines, fail-safe/leak probes, log and Unsafe checks, matrix runner (README.md). It is never
// shipped, so it runs on the JDK 21 test-harness toolchain
// (DSN-19-02) and launches sample apps on other JDKs as separate processes.
//
// ArchUnit rules over all agent modules (19 §5.3, 10 §2 B-1..B-4, 10 §5.3) live in src/archTest:
// - the rules run against the classes of every agent module (project dependencies below);
// - src/archFixtures holds compliant and violating agent-like classes, compiled exactly like agent
//   code (--release 8), so that every rule is shown to fail on a violation (T-AG-001..004).
//   Fixtures are test-only and never packaged.

import io.argos.buildlogic.AgentShading
import io.argos.buildlogic.ArgosProject
import io.argos.buildlogic.argosArchivesName
import io.argos.buildlogic.argosGitCommit
import io.argos.buildlogic.testing.MatrixCatalog
import io.argos.buildlogic.testing.MatrixDefinitionException
import io.argos.buildlogic.testing.MatrixGate
import io.argos.buildlogic.testing.MatrixReportTask
import io.argos.buildlogic.testing.MatrixResultTask
import io.argos.buildlogic.testing.MatrixSelection
import io.argos.buildlogic.testing.MatrixStatus
import io.argos.buildlogic.testing.TestLayers
import java.util.zip.ZipFile

plugins {
  id("argos.java-common")
  id("argos.integration-test")
}

description = "Argos agent test harness (launcher, fake collector, assertions, matrix)."

// --- FakeCollector wire contract (18 §5.3, 11 §16) ----------------------------------------------
// The FakeCollector speaks argos.v1 from :proto, the single generated source of the protocol
// (ADR-0010 C-104, proto/README.md "consumers"): agent-testing uses the unrelocated
// io.argos.proto.v1 classes on JDK 21, the same artifact the server consumes (WO-21). Only
// io.argos.agent.testing.collector.v1.V1Protocol touches generated types (CollectorProtocol is the
// seam). The WO-02 transport PoC keeps its own snapshot (test/agent/transport-poc).
dependencies {
  // FakeCollector API (io.grpc.Status, protobuf Message) and the argos.v1 stubs for tests.
  api(project(":proto"))
  api(libs.protobuf.java)
  api(libs.grpc.api)
  api(libs.grpc.stub)
  implementation(libs.grpc.protobuf)
  // The fake collector's server transport: the server-side Netty of the catalog, never the agent's
  // relocated Netty 4.1 entry (ADR-0009 C-73 is for the agent jar only).
  implementation(platform(libs.netty.bom))
  implementation(libs.grpc.netty)
  // AppLauncher container mode (18 §5.2): Testcontainers GenericContainer.
  implementation(platform(libs.testcontainers.bom))
  implementation(libs.testcontainers.core)
}

val archFixtures = sourceSets.create("archFixtures")

tasks.named<JavaCompile>(archFixtures.compileJavaTaskName) {
  options.release = ArgosProject.AGENT_JAVA_RELEASE
  // JDK 21 javac warns that release 8 is obsolete (see argos.java-agent).
  options.compilerArgs.add("-Xlint:-options")
}

// ByteBuddy's class files carry SpotBugs annotations whose (LGPL) jar is not on the classpath;
// javac's classfile lint reports each of them when it reads advice annotations, so that lint
// category is off for the code that compiles against the fixtures.
listOf(archFixtures.compileJavaTaskName, "compileArchTestJava").forEach {
  tasks.named<JavaCompile>(it) { options.compilerArgs.add("-Xlint:-classfile") }
}

// Every agent module whose classes the rules scan (single list: settings.gradle.kts).
val agentModulePaths =
  listOf(ArgosProject.AGENT_BOOTSTRAP_PATH, ":agent:agent-core") +
    rootProject.project(":agent:agent-instrumentation").childProjects.values.map { it.path }.sorted()

dependencies {
  // Advice annotations for the fixtures (provided by the agent jar at runtime; test-only here).
  "archFixturesCompileOnly"(libs.bytebuddy)

  "archTestImplementation"(archFixtures.output)
  "archTestImplementation"(libs.asm)
  "archTestImplementation"(libs.asm.tree)
  // Lets ArchUnit resolve Advice annotation types (default attribute values).
  "archTestRuntimeOnly"(libs.bytebuddy)
  agentModulePaths.forEach { "archTestImplementation"(project(it)) }
}

tasks.named<Test>("archTest") {
  val modules = agentModulePaths.map { rootProject.project(it).argosArchivesName() }
  systemProperty("argos.archunit.agentModules", modules.joinToString(","))
  systemProperty("argos.archunit.relocatedPackages", AgentShading.RELOCATED_PACKAGES.joinToString(","))
  // B-4 exception (ADR-0010 C-281 (3)): module package key -> application libraries it may use.
  systemProperty(
    "argos.archunit.appLibraries",
    AgentShading.APP_LIBRARY_REFERENCES.entries.joinToString(";") { (pkg, libraries) ->
      pkg.removePrefix("io.argos.agent.instrumentation.") + "=" + libraries.joinToString(",")
    },
  )
  // Gradle names of the instrumentation modules: the module column of the allow-list.
  val instrumentation = rootProject.project(":agent:agent-instrumentation")
  systemProperty("argos.archunit.instrumentationModules", instrumentation.childProjects.keys.sorted().joinToString(","))
  // Read by the test that checks each module name against the package of its sources.
  systemProperty("argos.archunit.instrumentationDir", instrumentation.projectDir.absolutePath)
  // 10 §5.3 A-5: readOnly=false / AssignReturned allow-list.
  val allowlist =
    layout.settingsDirectory.file("agent/agent-instrumentation/src/main/resources/argos-advice-allowlist.txt")
  inputs.file(allowlist).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("adviceAllowlist")
  systemProperty("argos.archunit.adviceAllowlist", allowlist.asFile.absolutePath)
}

// --- Agent attach tests (WO-02: T-BLD-006, T-AG-060, T-AG-040/043 PoC, 10 §4.2 isolation) ---------
// integrationTest launches example.trivial.TrivialApp (src/trivialApp, Java 8 bytecode) with
// -javaagent on several JDKs, once with the release agent jar and once with a probe agent jar: the
// release jar plus the test-only modules of src/probeModule (never shipped). The probe module is
// compiled against agent-dist's stage 1 jar (relocated ByteBuddy names), so the probe jar needs no
// relocation of its own. JDKs: -Pagent.attach.jdks=8,11,17,21,25 (default 8,21, Gradle toolchains).

val trivialApp = sourceSets.create("trivialApp")
// A test-only Java agent run before Argos: loads ThreadPoolExecutor and HttpURLConnection before
// the Argos premain, so the attach test sees them retransformed (P-6, 10 §4.3 P6).
val preloadAgent = sourceSets.create("preloadAgent")
val probeModule = sourceSets.create("probeModule")

listOf(trivialApp.compileJavaTaskName, probeModule.compileJavaTaskName, preloadAgent.compileJavaTaskName).forEach {
  tasks.named<JavaCompile>(it) {
    options.release = ArgosProject.AGENT_JAVA_RELEASE
    options.compilerArgs.addAll(listOf("-Xlint:-options", "-Xlint:-classfile"))
  }
}

val agentJarScope = configurations.dependencyScope("agentJarScope")
val releaseAgentJar =
  configurations.resolvable("releaseAgentJar") {
    extendsFrom(agentJarScope.get())
    attributes { attribute(Category.CATEGORY_ATTRIBUTE, objects.named("argos-agent-jar")) }
  }
val agentInstScope = configurations.dependencyScope("agentInstScope")
val agentInstJar =
  configurations.resolvable("agentInstJar") {
    extendsFrom(agentInstScope.get())
    attributes { attribute(Category.CATEGORY_ATTRIBUTE, objects.named("argos-agent-inst-jar")) }
  }

dependencies {
  agentJarScope(project(":agent:agent-dist"))
  agentInstScope(project(":agent:agent-dist"))
  "probeModuleCompileOnly"(project(ArgosProject.AGENT_BOOTSTRAP_PATH))
  "probeModuleCompileOnly"(files(agentInstJar))
}

/**
 * Writes the merged module index of the probe agent jar: the release jar's entries (if any) plus the
 * probe module's own service file (ADR-0003 C-25).
 */
abstract class MergeModuleIndex : DefaultTask() {
  @get:InputFiles @get:PathSensitive(PathSensitivity.NONE) abstract val releaseJar: ConfigurableFileCollection

  @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) abstract val probeIndex: ConfigurableFileCollection

  @get:OutputDirectory abstract val outputDirectory: DirectoryProperty

  @TaskAction
  fun merge() {
    val name = "io.argos.agent.instrumentation.api.InstrumentationModule"
    val lines = mutableListOf("# merged by agent-testing mergeProbeModuleIndex")
    ZipFile(releaseJar.singleFile).use { zip ->
      zip.getEntry("inst/META-INF/services/$name")?.let { entry ->
        lines += zip.getInputStream(entry).use { it.readBytes().toString(Charsets.UTF_8) }.lines()
      }
    }
    probeIndex.files.filter { it.isFile }.forEach { lines += it.readText(Charsets.UTF_8).lines() }
    val out = outputDirectory.get().asFile.apply { deleteRecursively(); mkdirs() }
    File(out, name).writeText(lines.filter { it.isNotBlank() }.joinToString("\n", postfix = "\n"))
  }
}

val mergeProbeModuleIndex =
  tasks.register<MergeModuleIndex>("mergeProbeModuleIndex") {
    releaseJar.from(releaseAgentJar)
    probeIndex.from(
      layout.projectDirectory.file(
        "src/probeModule/resources/META-INF/services/io.argos.agent.instrumentation.api.InstrumentationModule"
      )
    )
    outputDirectory = layout.buildDirectory.dir("probe-agent/services")
  }

val probeAgentJar =
  tasks.register<Zip>("probeAgentJar") {
    description = "Release agent jar plus the test-only probe modules (attach tests, never shipped)."
    archiveFileName = "argos-agent-probe.jar"
    destinationDirectory = layout.buildDirectory.dir("probe-agent")
    from(zipTree(releaseAgentJar.map { it.singleFile })) {
      exclude("inst/META-INF/services/io.argos.agent.instrumentation.api.InstrumentationModule")
    }
    from(probeModule.output.classesDirs) {
      include("**/*.class")
      rename("""^(.*)\.class$""", "\$1.classdata")
      into("inst")
    }
    from(mergeProbeModuleIndex) { into("inst/META-INF/services") }
  }

val preloadAgentJar =
  tasks.register<Jar>("preloadAgentJar") {
    description = "Test-only Java agent that loads two JDK classes before the Argos premain (attach tests)."
    archiveFileName = "preload-agent.jar"
    destinationDirectory = layout.buildDirectory.dir("preload-agent")
    from(preloadAgent.output)
    manifest { attributes("Premain-Class" to "example.preload.PreloadAgent") }
  }

val attachJdks =
  providers.gradleProperty("agent.attach.jdks").getOrElse("8,21").split(',').map { it.trim().toInt() }

// WO-16 GcLabelsTest (T-ACC-25, 10 U-14): the JDKs whose collectors are started under the agent,
// -Pagent.gc.jdks=8,11,17,21,25 (default: the attach JDKs). Each one is a Gradle toolchain.
val gcJdks =
  providers.gradleProperty("agent.gc.jdks").map { list -> list.split(',').map { it.trim().toInt() } }
    .getOrElse(attachJdks)

// --- Spring-free servlet WAR fixture (WO-12, T-AG-020 "Spring 없는 앱 HttpServletMapping 폴백") ----
// Two tiny web applications without Spring: src/servletFixtureJakarta (jakarta.servlet 5.0 API,
// deployed next to shop-war-jakarta on Tomcat 10.1/11) and src/servletFixtureJavax (javax.servlet
// 3.1 API, next to shop-war-javax on Tomcat 9). Each maps one servlet under a prefix (/items/*), an
// exact (/plain/exact) and an extension (*.do) pattern plus an async streaming and a forwarding
// servlet (WEB-INF/web.xml). The servlet APIs are compileOnly (the container provides them; the same
// dev-only rows as the agent's servlet modules, docs/licenses/dev-only.md). Java 8 bytecode, so the
// javax fixture runs on JDK 8. Test-only, never shipped: AppLauncher.webapp(context, war) copies
// them into the staged CATALINA_BASE (README, WAR apps).
val servletFixtures = mapOf("Jakarta" to libs.agent.servlet.jakarta.api, "Javax" to libs.agent.servlet.javax.api)
val servletFixtureWars =
  servletFixtures.mapValues { (flavor, api) ->
    val sourceSet = sourceSets.create("servletFixture$flavor")
    dependencies { add(sourceSet.compileOnlyConfigurationName, api) }
    tasks.named<JavaCompile>(sourceSet.compileJavaTaskName) {
      options.release = ArgosProject.AGENT_JAVA_RELEASE
      options.compilerArgs.addAll(listOf("-Xlint:-options", "-Xlint:-classfile"))
    }
    tasks.register<Jar>("servletFixture${flavor}War") {
      description = "Spring-free servlet fixture WAR (${flavor.lowercase()}.servlet, test-only, never shipped)."
      archiveFileName = "servlet-fixture-${flavor.lowercase()}.war"
      destinationDirectory = layout.buildDirectory.dir("servlet-fixture")
      from(sourceSet.output.classesDirs) { into("WEB-INF/classes") }
      from(layout.projectDirectory.dir("src/servletFixture$flavor/webapp"))
    }
  }

// --- Spring-free logging fixture (WO-18, T-AG-065, 10 §6.9) ----------------------------------------
// src/loggingFixture: a plain main with an embedded Tomcat 11 (jakarta) and one servlet that logs
// through Log4j 2, Log4j 1.2 or reload4j (example.logging.LoggingFixtureApp). One executable jar per
// framework, each with its own run time class path in lib/ (Manifest Class-Path) and a launch
// descriptor next to it (kind=jar, catalog=none), so that AppLauncher starts it like a sample app:
// build/logging-fixture/<flavor>/logging-fixture-<flavor>.jar. Versions from the Boot 4.1 BOM
// (Tomcat 11.0, Log4j 2.25), Log4j 1.2.17 and reload4j 1.2.26: all already verified. Test-only,
// never shipped (Java 17 bytecode, run on the e2e JDK 21).
val loggingFixture = sourceSets.create("loggingFixture")

tasks.named<JavaCompile>(loggingFixture.compileJavaTaskName) {
  options.release = 17
  options.compilerArgs.addAll(listOf("-Xlint:-options", "-Xlint:-classfile"))
}

dependencies {
  add(loggingFixture.compileOnlyConfigurationName, platform(libs.sample.boot4.bom))
  add(loggingFixture.compileOnlyConfigurationName, libs.sample.tomcat.embed.core)
  add(loggingFixture.compileOnlyConfigurationName, libs.sample.log4j.core)
  add(loggingFixture.compileOnlyConfigurationName, libs.sample.log4j1)
}

/** Flavor -> the framework library of its class path ("log4j1" and "reload4j" share the code). */
val loggingFixtureFlavors =
  mapOf("log4j2" to libs.sample.log4j.core, "log4j1" to libs.sample.log4j1, "reload4j" to libs.sample.reload4j)

val loggingFixtureJars =
  loggingFixtureFlavors.mapValues { (flavor, library) ->
    val suffix = flavor.replaceFirstChar(Char::uppercaseChar)
    val scope = configurations.dependencyScope("loggingFixture${suffix}Libraries")
    dependencies {
      add(scope.name, platform(libs.sample.boot4.bom))
      add(scope.name, libs.sample.tomcat.embed.core)
      add(scope.name, library)
    }
    val runtime =
      configurations.resolvable("loggingFixture${suffix}Runtime") {
        extendsFrom(scope.get())
        attributes {
          attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
          attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
          attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
          attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL))
        }
      }
    val dir = layout.buildDirectory.dir("logging-fixture/$flavor")
    val libraries =
      tasks.register<Sync>("loggingFixture${suffix}Libs") {
        description = "Run time libraries of the $flavor logging fixture (test-only)."
        from(runtime)
        into(dir.map { it.dir("lib") })
      }
    val descriptor =
      tasks.register<WriteProperties>("loggingFixture${suffix}Descriptor") {
        description = "Launch descriptor of the $flavor logging fixture (test-only)."
        destinationFile = dir.map { it.file("logging-fixture-$flavor.properties") }
        property("app", "logging-fixture-$flavor")
        property("kind", "jar")
        property("catalog", "none")
        property("runJdk", "21")
      }
    tasks.register<Jar>("loggingFixture${suffix}Jar") {
      description = "Spring-free $flavor logging fixture (WO-18, test-only, never shipped)."
      dependsOn(libraries, descriptor)
      archiveFileName = "logging-fixture-$flavor.jar"
      destinationDirectory = dir
      from(loggingFixture.output)
      val files: FileCollection = runtime.get()
      inputs.files(files).withPropertyName("loggingFixtureRuntime").withNormalizer(ClasspathNormalizer::class.java)
      manifest { attributes("Main-Class" to "example.logging.LoggingFixtureApp") }
      doFirst { manifest.attributes("Class-Path" to files.files.joinToString(" ") { "lib/" + it.name }) }
    }
  }

// --- Harness library (src/main, 18 §5.1, WO-05) and sample apps with the agent --------------------
// src/main: launcher, collector, export, assertion, baseline, leak, log, jvm (README). The
// integrationTest's e2e classes start WO-01 sample apps with the release agent jar through
// AppLauncher: -Pagent.e2e=<app>@<jdk>,... (default shop-boot3@21, the PR budget; "none" skips
// them). Apps come from their sampleAppElements variant (WO-01 report D-1); the launch descriptor
// (build/sample-app/<app>.properties) is produced next to the jar or WAR. WAR apps also stage their
// Tomcat distributions (CATALINA_HOME, passed as argos.test.tomcatHome.<app>.<key>).

dependencies {
  implementation(libs.assertj.core)
  // In-process target of the sample apps' outgoing calls (WO-02 P-6: HttpURLConnection, F-A32).
  "integrationTestImplementation"(project(":sample-apps:ext-stub"))
  // The shop endpoint catalog and the PII seeds of 18 §4.2/§4.3 (ShopCatalog, Seeds; WO-12 seed
  // traffic for T-SEC-26). Framework-neutral, no runtime dependencies of its own.
  "integrationTestImplementation"(project(":sample-apps:common"))
  // FakeCollectorTest and the contract suite: a real gRPC client (grpc-netty) against the fake
  // collector.
  "integrationTestImplementation"(platform(libs.netty.bom))
  "integrationTestImplementation"(libs.grpc.netty)
  // JDBC suite (package jdbc, WO-13): the database containers (GenericContainer, the same
  // Testcontainers as the launcher's container mode).
  "integrationTestImplementation"(platform(libs.testcontainers.bom))
  "integrationTestImplementation"(libs.testcontainers.core)
  // Messaging suite (package messaging, ADR-0010 C-279 A): the Kafka broker of shop-messaging
  // (apache/kafka, digest pinned in MessagingRuns); Redis runs as a GenericContainer.
  "integrationTestImplementation"(libs.testcontainers.kafka)
}

// --- Standalone fake collector (bench, development-only, never shipped) --------------------------
// build/fake-collector/fake-collector.jar runs io.argos.agent.testing.collector.FakeCollectorMain
// (README "Standalone collector"); its manifest Class-Path names the runtime libraries copied to
// build/fake-collector/lib, so the jar works with that directory next to it.
val fakeCollectorDir = layout.buildDirectory.dir("fake-collector")
val fakeCollectorRuntime: FileCollection = configurations.runtimeClasspath.get()
val fakeCollectorLibs =
  tasks.register<Sync>("fakeCollectorLibs") {
    description = "Runtime libraries of the standalone fake collector (development-only)."
    from(fakeCollectorRuntime)
    into(fakeCollectorDir.map { it.dir("lib") })
  }
val fakeCollectorJar =
  tasks.register<Jar>("fakeCollectorJar") {
    description = "Standalone FakeCollector for the bench: build/fake-collector/fake-collector.jar (development-only)."
    group = "build"
    dependsOn(fakeCollectorLibs)
    archiveFileName = "fake-collector.jar"
    destinationDirectory = fakeCollectorDir
    from(sourceSets.main.get().output)
    val runtime = fakeCollectorRuntime
    inputs.files(runtime).withPropertyName("fakeCollectorRuntime").withNormalizer(ClasspathNormalizer::class.java)
    manifest { attributes("Main-Class" to "io.argos.agent.testing.collector.FakeCollectorMain") }
    doFirst { manifest.attributes("Class-Path" to runtime.files.joinToString(" ") { "lib/" + it.name }) }
  }

// -Pagent.container=true: ContainerModeTest runs the first -Pagent.e2e app in Docker (18 §5.2).
val containerMode = providers.gradleProperty("agent.container").map(String::toBoolean).getOrElse(false)

// JDBC suite (package jdbc, WO-13, 18 §6.3, ADR-0010 C-149): H2 always; the database containers
// (MySQL 8.4, MariaDB 11.4, PostgreSQL 16, SQL Server 2022, digests pinned in JdbcDatabase) only
// with -Pagent.jdbc.containers=true or a list such as -Pagent.jdbc.containers=postgres,mysql
// (nightly or by hand, one container at a time); gvenzl/oracle-free only with
// -Pagent.jdbc.oracle=true. In-house databases come from ARGOS_TEST_<DB>_URL/USER/PASSWORD.
val jdbcContainers = providers.gradleProperty("agent.jdbc.containers").getOrElse("false")
val jdbcOracle = providers.gradleProperty("agent.jdbc.oracle").map(String::toBoolean).getOrElse(false)

// -Pagent.container.image.<jdk>=<image@sha256:digest> overrides the pinned JDK image (ContainerApp).
val containerImages: Map<String, String> =
  providers.gradlePropertiesPrefixedBy("agent.container.image.").get().mapKeys {
    "argos.test.container.image." + it.key.removePrefix("agent.container.image.")
  }

// Old JREs below and at the 8u252 TLS line (OldJreTransportTest, docs/poc/agent-poc.md 9.8): not
// Gradle toolchains, so their homes come in as -Pagent.jdk8u252=<JRE home> and
// -Pagent.jdk8u242=<JRE home>; without them the tests skip and say so.
val oldJreHomes: Map<String, String> =
  listOf("jdk8u252", "jdk8u242").mapNotNull { jre -> providers.gradleProperty("agent.$jre").orNull?.let { jre to it } }.toMap()

/**
 * Standalone Tomcat distributions of the WAR apps (their `tomcat(...)` keys, 18 §4.1): AppLauncher
 * stages a CATALINA_BASE over `sample-apps/<app>/build/tomcat/<key>` (README, WAR apps).
 */
val warTomcats = mapOf("shop-war-javax" to listOf("tomcat9"), "shop-war-jakarta" to listOf("tomcat10", "tomcat11"))

/** Apps the launcher can start: jar apps directly, WAR apps in a staged standalone Tomcat. */
val e2eApps =
  listOf("shop-boot2", "shop-boot3", "shop-boot4", "shop-heavy", "shop-batch", "shop-messaging", "shop-grpc") +
    warTomcats.keys

/** `<app>@<jdk>,...` of -Pagent.e2e (or a matrix row); "none" and blanks are dropped. */
fun parseE2eCombos(value: String, source: String): List<String> =
  value.split(',')
    .map { it.trim() }
    .filter { it.isNotEmpty() && it != "none" }
    .onEach {
      val app = it.substringBefore('@')
      if (app !in e2eApps || it.substringAfter('@', "").toIntOrNull() == null) {
        throw GradleException("$source: expected <app>@<jdk> with app in $e2eApps, got '$it'")
      }
    }

val e2eCombos = parseE2eCombos(providers.gradleProperty("agent.e2e").getOrElse("shop-boot3@21"), "-Pagent.e2e")

/** One resolvable configuration per app, so that only the requested apps are built. */
val sampleAppJars =
  e2eApps.associateWith { app ->
    val name = "sampleApp" + app.split('-').joinToString("") { it.replaceFirstChar(Char::uppercaseChar) }
    val scope = configurations.dependencyScope("${name}Scope")
    dependencies { add(scope.name, project(":sample-apps:$app")) }
    configurations.resolvable(name) {
      extendsFrom(scope.get())
      attributes { attribute(Category.CATEGORY_ATTRIBUTE, objects.named("argos-sample-app")) }
    }
  }

// --- Harness fixtures of every test task (18 §5.6, §5.10) -----------------------------------------
// Transform baselines (T-AG-005): agent-testing/baselines/transformed-classes/<app>-<jdk>[-vt].txt;
// -Pagent.baseline.record=true writes them instead of comparing (review the diff in the PR).
// Agent log allow-list (T-AG-060): fixtures/log-allowlist/agent-info.txt. Unsafe allow-list
// (T-BLD-004): one file for check-shading.sh and UnsafeScanner, test/agent/unsafe-allowlist.txt.
val baselineDir = layout.projectDirectory.dir("baselines/transformed-classes")
// Premain class budgets (ADR-0009 C-79): baselines/premain-classes/<run>-<jdk>.txt, recorded with
// the same -Pagent.baseline.record=true (PremainClassBudget, PremainBudgetAttachTest).
val premainBudgetDir = layout.projectDirectory.dir("baselines/premain-classes")
val logAllowlist = layout.projectDirectory.file("fixtures/log-allowlist/agent-info.txt")
val unsafeAllowlist = layout.settingsDirectory.file("test/agent/unsafe-allowlist.txt")
val recordBaselines = providers.gradleProperty("agent.baseline.record").map(String::toBoolean).getOrElse(false)

tasks.withType<Test>().configureEach {
  inputs.files(baselineDir.asFileTree).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("baselines")
  inputs.files(premainBudgetDir.asFileTree)
    .withPathSensitivity(PathSensitivity.RELATIVE)
    .withPropertyName("premainBudgets")
  inputs.file(logAllowlist).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("logAllowlist")
  inputs.file(unsafeAllowlist).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("unsafeAllowlist")
  inputs.property("recordBaselines", recordBaselines)
  systemProperty("argos.test.baselineDir", baselineDir.asFile.absolutePath)
  systemProperty("argos.test.logAllowlist", logAllowlist.asFile.absolutePath)
  systemProperty("argos.test.unsafeAllowlist", unsafeAllowlist.asFile.absolutePath)
  systemProperty("argos.test.baseline.record", recordBaselines.toString())
  if (recordBaselines) outputs.upToDateWhen { false }
}

// Module README lint (WO-19, readme.ModuleReadmeLintTest): it reads settings.gradle.kts, every
// instrumentation module's README, build script and sources, and the test classes the READMEs
// name, so a README-only change runs it again.
tasks.named<Test>("test") {
  inputs.file(layout.settingsDirectory.file("settings.gradle.kts"))
    .withPathSensitivity(PathSensitivity.RELATIVE)
    .withPropertyName("settingsScript")
  inputs.files(
    fileTree(layout.settingsDirectory.dir("agent/agent-instrumentation")) {
      include("*/README.md", "*/build.gradle.kts", "*/src/**/*.java")
    }
  )
    .withPathSensitivity(PathSensitivity.RELATIVE)
    .withPropertyName("moduleReadmes")
  inputs.files(fileTree(layout.projectDirectory.dir("src/integrationTest/java")) { include("**/*.java") })
    .withPathSensitivity(PathSensitivity.RELATIVE)
    .withPropertyName("readmeTestClasses")
}

/**
 * The harness switches of one test task (matrix-parameters.md "Harness switches"):
 * integrationTest takes them from the -P switches, every matrixTest-<ID> task from its row of
 * test/matrix/matrix.yaml (WO-50). [reportDir] receives the transform lists and per-run logs.
 */
class HarnessSpec(
  val e2eCombos: List<String>,
  val attachJdks: List<Int>,
  val gcJdks: List<Int>,
  val containerMode: Boolean,
  val jdbcContainers: String,
  val jdbcOracle: Boolean,
  val reportDir: Provider<Directory>,
)

/**
 * Wires the harness into a test task: sample app jars and their launch descriptors, staged Tomcat
 * homes, the servlet and logging fixtures, the agent jars, the trivial app, the JDK launchers and
 * the database and container switches, as system properties the harness reads (README). Shared by
 * integrationTest and the matrix combinations so that both run the suites the same way.
 */
fun Test.wireHarness(spec: HarnessSpec) {
  val requestedApps = spec.e2eCombos.map { it.substringBefore('@') }.distinct()
  val requestedJdks = spec.e2eCombos.map { it.substringAfter('@').toInt() }.distinct()
  val launchers =
    (spec.attachJdks + requestedJdks + spec.gcJdks).distinct().associateWith { version ->
      javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(version) }
    }
  val appFiles: Map<String, FileCollection> = requestedApps.associateWith { sampleAppJars.getValue(it).get() }
  appFiles.forEach { (app, files) ->
    inputs.files(files).withPropertyName("sampleApp-$app").withNormalizer(ClasspathNormalizer::class.java)
    // The launch descriptor next to the jar finalizes the jar task; make it an explicit input step.
    dependsOn(":sample-apps:$app:sampleLaunchDescriptor")
  }
  // WAR apps: the unpacked Tomcat distributions (CATALINA_HOME) of the argos.sample-app plugin.
  val tomcatHomes: Map<String, String> =
    requestedApps
      .flatMap { app -> warTomcats[app].orEmpty().map { key -> app to key } }
      .associate { (app, key) ->
        val suffix = key.replaceFirstChar(Char::uppercaseChar)
        dependsOn(":sample-apps:$app:sampleStageTomcat$suffix")
        val home = rootProject.project(":sample-apps:$app").layout.buildDirectory.dir("tomcat/$key").get().asFile
        inputs.dir(home).withPropertyName("tomcat-$app-$key").withPathSensitivity(PathSensitivity.RELATIVE)
        "$app.$key" to home.absolutePath
      }
  jvmArgumentProviders.add(
    CommandLineArgumentProvider { tomcatHomes.map { (key, home) -> "-Dargos.test.tomcatHome.$key=$home" } }
  )
  // The Spring-free servlet fixture WARs (servlet.WarServletMappingTest): built only for runs with a
  // WAR app.
  if (tomcatHomes.isNotEmpty()) {
    val fixtureWars = servletFixtureWars.mapValues { (_, task) -> task.flatMap { it.archiveFile } }
    fixtureWars.forEach { (flavor, war) ->
      inputs.file(war).withPropertyName("servletFixture$flavor").withPathSensitivity(PathSensitivity.NONE)
    }
    jvmArgumentProviders.add(
      CommandLineArgumentProvider {
        fixtureWars.map { (flavor, war) ->
          "-Dargos.test.servletFixtureWar.${flavor.lowercase()}=" + war.get().asFile.absolutePath
        }
      }
    )
  }
  // The Spring-free logging fixtures (package logging, WO-18): small, built for every run.
  val loggingFixtureFiles = loggingFixtureJars.mapValues { (_, task) -> task.flatMap { it.archiveFile } }
  loggingFixtureFiles.forEach { (flavor, jar) ->
    inputs.file(jar).withPropertyName("loggingFixture-$flavor").withPathSensitivity(PathSensitivity.NONE)
  }
  jvmArgumentProviders.add(
    CommandLineArgumentProvider {
      loggingFixtureFiles.map { (flavor, jar) -> "-Dargos.test.loggingFixture.$flavor=" + jar.get().asFile.absolutePath }
    }
  )
  // Locals only inside the providers below (the configuration cache cannot keep script objects).
  val combos = spec.e2eCombos.joinToString(",")
  // Transformed-class lists and JSONL of the e2e runs (T-AG-005 baseline input, PoC run table).
  val e2eReportDir = spec.reportDir
  outputs.dir(e2eReportDir).withPropertyName("e2eReports")
  val attachJdkList = spec.attachJdks.joinToString(",")
  val gcJdkList = spec.gcJdks.joinToString(",")
  inputs.property("gcJdks", gcJdkList)
  inputs.property("e2eCombos", combos)
  inputs.property("containerMode", spec.containerMode)
  systemProperty("argos.test.container", spec.containerMode.toString())
  inputs.property("jdbcContainers", spec.jdbcContainers)
  inputs.property("jdbcOracle", spec.jdbcOracle)
  systemProperty("argos.test.jdbc.containers", spec.jdbcContainers)
  systemProperty("argos.test.jdbc.oracle", spec.jdbcOracle.toString())
  // The in-house databases of a trusted host (human check): their variables change the inputs.
  listOf("ORACLE", "TIBERO", "ALTIBASE", "CUBRID", "DB2").forEach {
    inputs.property("jdbc$it", providers.environmentVariable("ARGOS_TEST_${it}_URL").orElse(""))
  }
  inputs.property("containerImages", containerImages)
  containerImages.forEach { (name, image) -> systemProperty(name, image) }
  oldJreHomes.forEach { (jre, home) -> systemProperty("argos.test.$jre", home) }
  jvmArgumentProviders.add(
    CommandLineArgumentProvider {
      listOf("-Dargos.test.e2e=" + combos, "-Dargos.test.reportDir=" + e2eReportDir.get().asFile.absolutePath) +
        appFiles.map { (app, files) -> "-Dargos.test.sampleApp.$app=" + files.singleFile.absolutePath }
    }
  )
  val releaseJarFiles: FileCollection = releaseAgentJar.get()
  val probeJar = probeAgentJar.flatMap { it.archiveFile }
  val appClasses = trivialApp.output.classesDirs
  val preloadJar = preloadAgentJar.flatMap { it.archiveFile }
  inputs.file(preloadJar).withPropertyName("preloadAgentJar").withPathSensitivity(PathSensitivity.NONE)
  // FakeCollectorMainTest runs the standalone collector jar as its own process.
  val collectorJar = fakeCollectorJar.flatMap { it.archiveFile }
  inputs.file(collectorJar).withPropertyName("fakeCollectorJar").withPathSensitivity(PathSensitivity.NONE)
  jvmArgumentProviders.add(
    CommandLineArgumentProvider { listOf("-Dargos.test.fakeCollectorJar=" + collectorJar.get().asFile.absolutePath) }
  )
  inputs.files(releaseJarFiles).withPropertyName("releaseAgentJar").withNormalizer(ClasspathNormalizer::class.java)
  inputs.file(probeJar).withPropertyName("probeAgentJar").withPathSensitivity(PathSensitivity.NONE)
  inputs.files(appClasses).withPropertyName("trivialApp").withNormalizer(ClasspathNormalizer::class.java)
  jvmArgumentProviders.add(
    CommandLineArgumentProvider {
      listOf(
        "-Dargos.test.releaseAgentJar=" + releaseJarFiles.singleFile.absolutePath,
        "-Dargos.test.probeAgentJar=" + probeJar.get().asFile.absolutePath,
        "-Dargos.test.trivialAppClasses=" + appClasses.files.joinToString(File.pathSeparator) { it.absolutePath },
        "-Dargos.test.preloadAgentJar=" + preloadJar.get().asFile.absolutePath,
        "-Dargos.test.jdks=" + attachJdkList,
        "-Dargos.test.gc.jdks=" + gcJdkList,
      ) +
        launchers.map { (version, launcher) ->
          "-Dargos.test.java$version=" + launcher.get().executablePath.asFile.absolutePath
        }
    }
  )
}

tasks.named<Test>("integrationTest") {
  wireHarness(
    HarnessSpec(
      e2eCombos = e2eCombos,
      attachJdks = attachJdks,
      gcJdks = gcJdks,
      containerMode = containerMode,
      jdbcContainers = jdbcContainers,
      jdbcOracle = jdbcOracle,
      reportDir = layout.buildDirectory.dir("reports/agent-e2e"),
    )
  )
}

// --- Compatibility matrix runner (18 §6, DSN-18-11, WO-50; test/matrix/README.md) ------------------
// test/matrix/matrix.yaml is the single definition of the combinations. Every row becomes one Test
// task matrixTest-<ID> that runs the listed suites of src/matrixTest and src/integrationTest with
// the row's app@jdk and switches (the same wiring as integrationTest), then its finalizer
// matrixResult-<ID> writes build/matrix/<ID>.json (repository root). `matrixTest` runs the rows
// that -Pmatrix.combo=<id|alias>[,...] and -Pmatrix.group=<group>[,...] select, or all of them on
// the self-hosted runner (ARGOS_RUNNER_LABELS contains argos-matrix); a combination task named on
// the command line runs too. Rows run one after another (one sample app at a time). `matrixReport`
// writes docs/compatibility-matrix.md from build/matrix (or -Pmatrix.results=<dir>, the downloaded
// nightly artifacts) and test/matrix/community-reports.yaml. None of these tasks is part of check.

// src/matrixTest reuses the integrationTest helpers (E2eRuns, ServletRuns, TransportRuns, ...).
configurations.named("matrixTestImplementation") { extendsFrom(configurations["integrationTestImplementation"]) }
configurations.named("matrixTestRuntimeOnly") { extendsFrom(configurations["integrationTestRuntimeOnly"]) }
dependencies { "matrixTestImplementation"(sourceSets["integrationTest"].output) }

val matrixCatalogFile = layout.settingsDirectory.file("test/matrix/matrix.yaml")
val matrixCatalog: MatrixCatalog =
  try {
    MatrixCatalog.parse(providers.fileContents(matrixCatalogFile).asText.get(), "test/matrix/matrix.yaml")
  } catch (e: MatrixDefinitionException) {
    throw GradleException(e.message ?: "invalid test/matrix/matrix.yaml", e)
  }
val matrixSelection: Set<String> =
  try {
    MatrixSelection.select(
        matrixCatalog,
        providers.gradleProperty("matrix.combo").orNull,
        providers.gradleProperty("matrix.group").orNull,
        all = TestLayers.MATRIX_RUNNER_LABEL in MatrixGate.labels(providers.environmentVariable(TestLayers.RUNNER_LABELS_ENV).orNull),
      )
      .map { it.id }
      .toSet()
  } catch (e: MatrixDefinitionException) {
    throw GradleException(e.message ?: "invalid matrix selection", e)
  }
val requestedTaskNames: Set<String> = gradle.startParameter.taskNames.map { it.substringAfterLast(':') }.toSet()
// build/matrix at the repository root: <ID>.json per combination and <ID>/, the files its tests
// write (argos.test.matrix.resultDir: [mx-...] lines, *.properties with startup_ms,
// transformed_classes, transactions).
val matrixResultsDir: File = layout.settingsDirectory.dir("build/matrix").asFile
// The agents of the coexistence rows (test/matrix/fetch-coexist-agents.sh).
val matrixAgentsDir: File = layout.buildDirectory.dir("matrix-agents").get().asFile
val matrixCommit = argosGitCommit()
val matrixSourceSet = sourceSets["matrixTest"]
val integrationSourceSet = sourceSets["integrationTest"]

val matrixComboTasks =
  matrixCatalog.rows.mapIndexed { index, row ->
    val taskName = MatrixSelection.taskName(row)
    val selected = row.id in matrixSelection || taskName in requestedTaskNames
    val resultDir = File(matrixResultsDir, row.id)
    val resultTask =
      tasks.register<MatrixResultTask>(MatrixSelection.resultTaskName(row)) {
        description = "Writes build/matrix/${row.id}.json from the results of $taskName (WO-50)."
        combination = row.id
        testTaskPath = "${project.path}:$taskName"
        requirements = row.requires
        gradleProperties =
          row.requires.filter { it.startsWith("prop:") }.map { it.removePrefix("prop:") }.associateWith { key ->
            row.props[key] ?: providers.gradleProperty(key).orNull.orEmpty()
          }
        commit = matrixCommit
        junitXmlDirectory = layout.buildDirectory.dir("test-results/$taskName")
        resultDirectory = resultDir
        outputFile = File(matrixResultsDir, "${row.id}.json")
        onlyIf("${row.id} is selected") { selected }
      }
    val earlier = matrixCatalog.rows.take(index).map { MatrixSelection.taskName(it) }
    tasks.register<Test>(taskName) {
      description = "Compatibility matrix ${row.id}: ${row.app} on JDK ${row.jdk} (test/matrix/matrix.yaml line ${row.line})."
      group = "verification"
      testClassesDirs = matrixSourceSet.output.classesDirs + integrationSourceSet.output.classesDirs
      classpath = matrixSourceSet.runtimeClasspath + integrationSourceSet.runtimeClasspath
      useJUnitPlatform()
      jvmArgs("-XX:+UnlockDiagnosticVMOptions", "-XX:+BytecodeVerificationLocal")
      filter {
        row.suites.forEach { includeTestsMatching(it) }
        // A combination whose suites do not exist yet is reported (△ "did not run"), not a build error.
        isFailOnNoMatchingTests = false
      }
      // Unverified rows run but never gate (18 §6.2): their failures are results, not build failures.
      ignoreFailures = row.status == MatrixStatus.UNVERIFIED
      outputs.upToDateWhen { false }
      mustRunAfter(earlier)
      val attach = row.props["agent.attach.jdks"]?.split(',')?.map { it.trim().toInt() } ?: listOf(row.jdk)
      wireHarness(
        HarnessSpec(
          e2eCombos = parseE2eCombos(row.e2eCombo ?: "none", "test/matrix/matrix.yaml ${row.id}"),
          attachJdks = attach,
          gcJdks = row.props["agent.gc.jdks"]?.split(',')?.map { it.trim().toInt() } ?: attach,
          containerMode = row.props["agent.container"]?.toBoolean() ?: false,
          jdbcContainers = row.props["agent.jdbc.containers"] ?: "false",
          jdbcOracle = row.props["agent.jdbc.oracle"]?.toBoolean() ?: false,
          reportDir = layout.buildDirectory.dir("reports/agent-e2e-matrix/${row.id}"),
        )
      )
      // The contract of the matrix tests (src/matrixTest, package io.argos.agent.testing.matrix).
      systemProperty("argos.matrix.combo", row.id)
      systemProperty("argos.test.matrix.vt", row.vt.toString())
      if (row.appEnv.isNotEmpty()) systemProperty("argos.test.matrix.appEnv", row.appEnvProperty)
      row.tomcat?.let { systemProperty("argos.test.matrix.tomcat", it) }
      row.coexist?.let { systemProperty("argos.test.matrix.coexist", it) }
      systemProperty("argos.test.matrix.agentsDir", matrixAgentsDir.absolutePath)
      systemProperty("argos.test.matrix.resultDir", resultDir.absolutePath)
      if (row.coexist == "devtools") {
        // Built by the shop-boot3 sample app (devtools on the class path; the default jar has none).
        dependsOn(":sample-apps:shop-boot3:sampleAppDevtoolsJar")
        val devtoolsJar =
          rootProject.project(":sample-apps:shop-boot3").layout.buildDirectory.file("sample-app/shop-boot3-devtools.jar").get().asFile
        systemProperty("argos.test.sampleApp.shop-boot3-devtools", devtoolsJar.absolutePath)
      }
      doFirst {
        // Results of an earlier run of this combination must not leak into this one.
        resultDir.deleteRecursively()
        resultDir.mkdirs()
      }
      onlyIf("${row.id} selected by -Pmatrix.combo, -Pmatrix.group or the '${TestLayers.MATRIX_RUNNER_LABEL}' runner") { selected }
      finalizedBy(resultTask)
    }
  }

tasks.named<Test>("matrixTest") {
  // The aggregate: the selected combinations, then (cheap) its own JVM flag check. The other tests
  // of src/matrixTest need a combination's properties and run only in matrixTest-<ID>.
  dependsOn(matrixCatalog.rows.filter { it.id in matrixSelection }.map { MatrixSelection.taskName(it) })
  filter { includeTestsMatching("io.argos.agent.testing.BytecodeVerificationFlagMatrixTest") }
}

tasks.register<MatrixReportTask>("matrixReport") {
  description = "Generates docs/compatibility-matrix.md from build/matrix or -Pmatrix.results=<dir> (WO-50)."
  group = "documentation"
  catalogFile = matrixCatalogFile
  communityFile = layout.settingsDirectory.file("test/matrix/community-reports.yaml")
  val override = providers.gradleProperty("matrix.results").orNull
  resultsDirectory =
    override?.let { path -> File(path).let { if (it.isAbsolute) it else layout.settingsDirectory.file(path).asFile } }
      ?: matrixResultsDir
  reportFile = layout.settingsDirectory.file("docs/compatibility-matrix.md")
  gateFailuresFile = layout.buildDirectory.file("matrix-report/gate-failures.txt")
  mustRunAfter(matrixCatalog.rows.map { MatrixSelection.resultTaskName(it) })
}
