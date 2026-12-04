// SPDX-License-Identifier: Apache-2.0
//
// System.out / System.err capture of log collection (ADR-0010 C-280 (11), 10 §6.9.3):
// java.io.PrintStream.write(byte[], int, int) and write(int). The target is a JDK class, so the
// module has no compileOnly library and no helper (bootstrap API only). Tests inline the real
// advice with ByteBuddy into a PrintStream subclass and check the lines against the real tracer.
// - test (JDK 8), testJdk17, testJdk21, testJdk25: the PrintStream internals changed in JDK 14
//   (write(byte[]), writeBytes) and JDK 19 (internal lock, stdout.encoding); check runs them all.

plugins { id("argos.java-agent") }

description = "Argos agent instrumentation: console."

dependencies {
  compileOnly(project(":agent:agent-bootstrap"))
  implementation(project(":agent:agent-instrumentation:api"))

  testImplementation(project(":agent:agent-bootstrap"))
  testImplementation(project(":agent:agent-core"))
}

fun registerJdkTest(jdk: Int) =
  tasks.register<Test>("testJdk$jdk") {
    description = "Runs the module tests on JDK $jdk (the PrintStream of that JDK)."
    group = "verification"
    useJUnitPlatform()
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    javaLauncher = javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(jdk) }
    // HelloTest pins the Java 8 launcher of the default test task.
    exclude("**/HelloTest*")
    shouldRunAfter(tasks.named("test"))
  }

val jdkTests = listOf(17, 21, 25).map { registerJdkTest(it) }

tasks.named("check") { dependsOn(jdkTests) }
