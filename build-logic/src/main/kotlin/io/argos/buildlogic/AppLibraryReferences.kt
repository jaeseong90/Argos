// SPDX-License-Identifier: Apache-2.0
package io.argos.buildlogic

import java.io.File
import java.util.zip.ZipFile
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

/**
 * References of an instrumentation module to an application library that the agent also ships
 * relocated (ADR-0010 C-281 (3), [AgentShading.APP_LIBRARY_REFERENCES]). Shadow relocates every
 * reference of every class in stage 1, the agent's own and the module's alike; for the module's
 * classes that is wrong (they are injected into the application's class loader and must link
 * against the application's library), so the relocated names are put back after stage 1.
 */
object AppLibraryReferences {

  /**
   * [value] (a CONSTANT_Utf8 text) with every relocated form of [libraries] below [prefix] put back:
   * the internal form (`io/argos/agent/shaded/io/grpc/X`, also inside descriptors and signatures)
   * and the binary form (`io.argos.agent.shaded.io.grpc.X`, string literals), wherever the name is
   * not continued by an identifier character: Shadow relocates any string that starts with the
   * package name, also `io.grpc:grpc-core 1.36` (a Maven coordinate in a version-range text).
   */
  fun restore(value: String, prefix: String, libraries: List<String>): String {
    var result = value
    for (library in libraries) {
      for ((relocated, original) in forms(prefix, library)) {
        if (result.contains(relocated)) {
          result = Regex(Regex.escape(relocated) + "(?![A-Za-z0-9_])").replace(result, Regex.escapeReplacement(original))
        }
      }
    }
    return result
  }

  /** True when [value] still names a relocated form of one of [libraries] (at a package boundary). */
  fun isRelocated(value: String, prefix: String, libraries: List<String>): Boolean =
    restore(value, prefix, libraries) != value

  /**
   * True when [value] names one of [libraries] in its original internal form (`io/grpc/...`), not
   * as part of the relocated form below [prefix].
   */
  fun namesLibrary(value: String, prefix: String, libraries: List<String>): Boolean =
    libraries.any { library ->
      val relocatedPrefix = Regex.escape(prefix.replace('.', '/') + "/")
      Regex("(?<!$relocatedPrefix)" + Regex.escape(library.replace('.', '/') + "/")).containsMatchIn(value)
    }

  /** Relocated and original form of [library], internal (slashes) and binary (dots). */
  private fun forms(prefix: String, library: String): List<Pair<String, String>> {
    val internal = library.replace('.', '/')
    return listOf(
      "${prefix.replace('.', '/')}/$internal" to internal,
      "$prefix.$library" to library,
    )
  }

  /** Jar entry prefix (`io/argos/agent/instrumentation/grpc/`) of a module package. */
  fun entryPrefix(packageName: String): String = packageName.replace('.', '/') + "/"
}

/**
 * Stage 1b of the agent jar (ADR-0010 C-281 (3)): reads the stage 1 jar and writes every entry of
 * the [packages] below [outputDir] at its path, class files with the relocated references of their
 * libraries restored ([AppLibraryReferences.restore]); other entries unchanged. classdataJar takes
 * these entries from here instead of from the stage 1 jar.
 */
abstract class RestoreAppLibraryReferences : DefaultTask() {

  @get:InputFile
  @get:PathSensitive(PathSensitivity.NONE)
  abstract val jar: RegularFileProperty

  /** Relocation prefix (AgentShading.PREFIX). */
  @get:Input abstract val prefix: Property<String>

  /** Module package -> libraries it uses ([AgentShading.APP_LIBRARY_REFERENCES]). */
  @get:Input abstract val packages: MapProperty<String, List<String>>

  @get:OutputDirectory abstract val outputDir: DirectoryProperty

  init {
    group = "build"
    description = "Restores the application-library references of the modules that use one (ADR-0010 C-281 (3))."
  }

  @TaskAction
  fun restore() {
    val target = outputDir.get().asFile
    target.deleteRecursively()
    target.mkdirs()
    val byPrefix = packages.get().mapKeys { AppLibraryReferences.entryPrefix(it.key) }
    val relocatedPrefix = prefix.get()
    var written = 0
    ZipFile(jar.get().asFile).use { zip ->
      for (entry in zip.entries()) {
        if (entry.isDirectory) continue
        val libraries = byPrefix.entries.firstOrNull { entry.name.startsWith(it.key) }?.value ?: continue
        val bytes = zip.getInputStream(entry).use { it.readBytes() }
        val restored =
          if (entry.name.endsWith(".class")) {
            ClassFiles.mapUtf8Constants(bytes) { AppLibraryReferences.restore(it, relocatedPrefix, libraries) }
          } else {
            bytes
          }
        File(target, entry.name).apply { parentFile.mkdirs() }.writeBytes(restored)
        written++
      }
    }
    if (written == 0) {
      throw GradleException("restoreAppLibraryReferences: no entry of ${byPrefix.keys} in ${jar.get().asFile.name}")
    }
  }
}

/**
 * checkAppLibraryReferences (ADR-0010 C-281 (3), C-23 side effect): in the agent jar, the classes of
 * every package of [packages] exist, name their library in its original form at least once, and
 * hold no relocated form of it in any CONSTANT_Utf8 entry (class names, descriptors, string
 * constants). Fails when the restoration of stage 1b is missing or incomplete, which would leave
 * the module linked against the agent's own shaded copy.
 */
abstract class CheckAppLibraryReferences : DefaultTask() {

  @get:InputFile
  @get:PathSensitive(PathSensitivity.NONE)
  abstract val jar: RegularFileProperty

  @get:Input abstract val prefix: Property<String>

  @get:Input abstract val packages: MapProperty<String, List<String>>

  @get:OutputFile abstract val reportFile: RegularFileProperty

  init {
    group = "verification"
    description = "Checks that the modules of AgentShading.APP_LIBRARY_REFERENCES use the application's library, not the relocated copy."
  }

  @TaskAction
  fun check() {
    val file = jar.get().asFile
    val relocatedPrefix = prefix.get()
    val problems = mutableListOf<String>()
    val report = StringBuilder("# application-library references of ${file.name}\n")
    for ((packageName, libraries) in packages.get().toSortedMap()) {
      val entryPrefix = "inst/" + AppLibraryReferences.entryPrefix(packageName)
      var classes = 0
      var naming = 0
      for ((entry, bytes) in ClassFiles.classEntries(file)) {
        if (!entry.startsWith(entryPrefix) || ClassFiles.majorVersion(bytes) == null) continue
        classes++
        val constants = ClassFiles.utf8Constants(bytes)
        if (constants.any { AppLibraryReferences.namesLibrary(it, relocatedPrefix, libraries) }) naming++
        constants
          .filter { AppLibraryReferences.isRelocated(it, relocatedPrefix, libraries) }
          .forEach { problems += "$entry: relocated reference $it" }
      }
      report.append("$packageName -> $libraries: $classes classes, $naming name the library\n")
      if (classes == 0) problems += "$packageName: no class in ${file.name}"
      if (classes > 0 && naming == 0) problems += "$packageName: no class names $libraries (references not restored?)"
    }
    problems.forEach { report.append("REJECTED ").append(it).append('\n') }
    reportFile.get().asFile.apply { parentFile.mkdirs() }.writeText(report.toString(), Charsets.UTF_8)
    if (problems.isNotEmpty()) {
      throw GradleException(
        "checkAppLibraryReferences: ${problems.size} problem(s); the module must use the application's " +
          "library, never the agent's relocated copy (ADR-0010 C-281 (3)):\n  " + problems.joinToString("\n  ")
      )
    }
  }
}
