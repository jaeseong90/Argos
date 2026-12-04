// SPDX-License-Identifier: Apache-2.0
package io.argos.buildlogic

import java.io.File
import org.assertj.core.api.Assertions.assertThat
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * T-AG-084m (ADR-0010 C-281 (3), C-23): the gRPC module's references to the application's `io.grpc`
 * survive the agent jar's relocation. Stage 1b (`restoreAppLibraryReferences`) puts the original
 * names back into the module's class files, `checkAppLibraryReferences` fails a jar whose module
 * still names the relocated copy.
 */
class AppLibraryReferencesTest {
  @TempDir lateinit var dir: File

  private val prefix = "io.argos.agent.shaded"
  private val grpc = listOf("io.grpc")

  @Test
  @Tag("req:F-A37")
  @DisplayName(
    "T-AG-084m restore: internal names, descriptors and literals of io.grpc lose the relocation prefix;" +
      " other relocated packages and look-alike names stay"
  )
  fun restoresOnlyTheLibrary() {
    fun r(value: String) = AppLibraryReferences.restore(value, prefix, grpc)
    assertThat(r("io/argos/agent/shaded/io/grpc/ClientInterceptor")).isEqualTo("io/grpc/ClientInterceptor")
    assertThat(r("(Lio/argos/agent/shaded/io/grpc/Metadata;Lio/argos/agent/shaded/io/grpc/Status;)V"))
      .isEqualTo("(Lio/grpc/Metadata;Lio/grpc/Status;)V")
    assertThat(r("Lio/argos/agent/shaded/io/grpc/ServerCall<TReqT;TRespT;>;")).isEqualTo("Lio/grpc/ServerCall<TReqT;TRespT;>;")
    assertThat(r("io.argos.agent.shaded.io.grpc.internal.ServerImplBuilder"))
      .isEqualTo("io.grpc.internal.ServerImplBuilder")
    assertThat(r("io.argos.agent.shaded.io.grpc")).isEqualTo("io.grpc")
    // Shadow relocates any literal that starts with the package, a Maven coordinate as well.
    assertThat(r("io.argos.agent.shaded.io.grpc:grpc-core 1.36-1.85")).isEqualTo("io.grpc:grpc-core 1.36-1.85")
    assertThat(r("io/argos/agent/shaded/net/bytebuddy/asm/Advice")).isEqualTo("io/argos/agent/shaded/net/bytebuddy/asm/Advice")
    assertThat(r("io.argos.agent.shaded.io.grpcx.Other")).isEqualTo("io.argos.agent.shaded.io.grpcx.Other")
    assertThat(r("io.grpc.Metadata")).isEqualTo("io.grpc.Metadata")
    assertThat(AppLibraryReferences.isRelocated("Lio/argos/agent/shaded/io/grpc/Status;", prefix, grpc)).isTrue()
    assertThat(AppLibraryReferences.isRelocated("Lio/grpc/Status;", prefix, grpc)).isFalse()
    assertThat(AppLibraryReferences.namesLibrary("Lio/grpc/Status;", prefix, grpc)).isTrue()
    assertThat(AppLibraryReferences.namesLibrary("Lio/argos/agent/shaded/io/grpc/Status;", prefix, grpc)).isFalse()
  }

  @Test
  @Tag("req:F-A37")
  @DisplayName(
    "T-AG-084m constant pool rewrite: entries change length, the class file stays readable; an" +
      " unchanged class is returned as it is"
  )
  fun rewritesTheConstantPool() {
    val original =
      classFile(
        "io/argos/agent/instrumentation/grpc/GrpcClientHelper",
        strings = listOf("io.argos.agent.shaded.io.grpc.internal.ManagedChannelImplBuilder", "traceparent"),
        classRefs = listOf("io/argos/agent/shaded/io/grpc/ClientInterceptor", "io/argos/agent/shaded/net/bytebuddy/Foo"),
      )
    val restored = ClassFiles.mapUtf8Constants(original) { AppLibraryReferences.restore(it, prefix, grpc) }
    assertThat(restored.size).isEqualTo(original.size - 2 * "io/argos/agent/shaded/".length)
    assertThat(ClassFiles.stringConstants(restored))
      .containsExactly("io.grpc.internal.ManagedChannelImplBuilder", "traceparent")
    assertThat(ClassFiles.utf8Constants(restored))
      .contains("io/grpc/ClientInterceptor", "io/argos/agent/shaded/net/bytebuddy/Foo")
      .noneMatch { AppLibraryReferences.isRelocated(it, prefix, grpc) }
    assertThat(ClassFiles.majorVersion(restored)).isEqualTo(52)

    val plain = classFile("io/argos/agent/core/X", strings = listOf("io.grpc.Status"))
    assertThat(ClassFiles.mapUtf8Constants(plain) { AppLibraryReferences.restore(it, prefix, grpc) }).isSameAs(plain)
  }

  private fun project(jar: File) {
    File(dir, "settings.gradle").writeText("rootProject.name = 'app-library-references'\n")
    File(dir, "build.gradle")
      .writeText(
        """
        import io.argos.buildlogic.CheckAppLibraryReferences
        import io.argos.buildlogic.RestoreAppLibraryReferences

        plugins { id 'argos.license-check' }

        def packages = ['io.argos.agent.instrumentation.grpc': ['io.grpc']]
        tasks.register('restoreAppLibraryReferences', RestoreAppLibraryReferences) {
          jar = file('${jar.name}')
          prefix = 'io.argos.agent.shaded'
          it.packages = packages
          outputDir = layout.buildDirectory.dir('restored')
        }
        tasks.register('checkAppLibraryReferences', CheckAppLibraryReferences) {
          jar = file(providers.gradleProperty('checked').getOrElse('${jar.name}'))
          prefix = 'io.argos.agent.shaded'
          it.packages = packages
          reportFile = layout.buildDirectory.file('app-library-references.txt')
        }
        """
          .trimIndent()
      )
  }

  private fun runner(vararg arguments: String): GradleRunner =
    GradleRunner.create().withProjectDir(dir).withPluginClasspath().withArguments(arguments.toList())

  @Test
  @Tag("req:F-A37")
  @DisplayName(
    "T-AG-084m restoreAppLibraryReferences writes the module's classes with io.grpc restored (other" +
      " entries untouched); checkAppLibraryReferences fails while a relocated reference is left and" +
      " passes the restored jar"
  )
  fun restoreAndCheckTasks() {
    val helper = "io/argos/agent/instrumentation/grpc/GrpcClientHelper"
    val stage1 =
      writeJar(
        File(dir, "agent-inst.jar"),
        null,
        linkedMapOf(
          "$helper.class" to classFile(helper, classRefs = listOf("io/argos/agent/shaded/io/grpc/ClientInterceptor")),
          "io/argos/agent/core/transport/Session.class" to
            classFile("io/argos/agent/core/transport/Session", classRefs = listOf("io/argos/agent/shaded/io/grpc/Channel")),
        ),
      )
    project(stage1)
    val restored = runner("restoreAppLibraryReferences").build()
    assertThat(restored.task(":restoreAppLibraryReferences")?.outcome).isEqualTo(TaskOutcome.SUCCESS)
    val out = File(dir, "build/restored/$helper.class")
    assertThat(ClassFiles.utf8Constants(out.readBytes())).contains("io/grpc/ClientInterceptor")
    assertThat(File(dir, "build/restored/io/argos/agent/core")).doesNotExist()

    // The jar as stage 2 would assemble it without stage 1b: rejected.
    writeJar(
      File(dir, "relocated.jar"),
      null,
      linkedMapOf(
        "inst/$helper.classdata" to classFile(helper, classRefs = listOf("io/argos/agent/shaded/io/grpc/ClientInterceptor"))
      ),
    )
    val failed = runner("checkAppLibraryReferences", "-Pchecked=relocated.jar").buildAndFail()
    assertThat(failed.output)
      .contains("checkAppLibraryReferences: 2 problem(s)")
      .contains("inst/$helper.classdata: relocated reference io/argos/agent/shaded/io/grpc/ClientInterceptor")
      .contains("io.argos.agent.instrumentation.grpc: no class names [io.grpc]")

    writeJar(File(dir, "empty.jar"), null, linkedMapOf("inst/io/argos/agent/core/X.classdata" to classFile("io/argos/agent/core/X")))
    assertThat(runner("checkAppLibraryReferences", "-Pchecked=empty.jar").buildAndFail().output)
      .contains("io.argos.agent.instrumentation.grpc: no class in empty.jar")

    writeJar(File(dir, "good.jar"), null, linkedMapOf("inst/$helper.classdata" to out.readBytes()))
    val passed = runner("checkAppLibraryReferences", "-Pchecked=good.jar").build()
    assertThat(passed.task(":checkAppLibraryReferences")?.outcome).isEqualTo(TaskOutcome.SUCCESS)
    assertThat(File(dir, "build/app-library-references.txt").readText())
      .contains("io.argos.agent.instrumentation.grpc -> [io.grpc]: 1 classes, 1 name the library")
  }
}
