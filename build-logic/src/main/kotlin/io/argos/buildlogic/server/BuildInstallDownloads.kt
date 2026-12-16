// SPDX-License-Identifier: Apache-2.0
package io.argos.buildlogic.server

import java.time.Instant
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

/**
 * Stages the files of the one-command installation for the server's class path (docs/27 section
 * 3.3.14, ADR-0011 C-346): `argos/install/host.sh` and `argos/install/java.sh` (the bootstrap
 * scripts `deploy/host-agent/enroll.sh` and `deploy/agent/enroll.sh`),
 * `argos/downloads/argos-host-agent.tar.gz` ([HostAgentBundle.tarGz] of `deploy/host-agent`, every
 * time the source date: `SOURCE_DATE_EPOCH` or 1980-02-01) and
 * `argos/downloads/host-agent-packages.txt` ([HostAgentBundle.pinnedPackages] of `install.sh`).
 */
@CacheableTask
abstract class BuildInstallDownloads : DefaultTask() {

  /** `deploy/host-agent`. */
  @get:Internal abstract val hostAgentDirectory: DirectoryProperty

  /** The bundle members that exist (input fingerprint). */
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.RELATIVE)
  val bundleFiles
    get() =
      hostAgentDirectory.asFileTree.matching { include(HostAgentBundle.MEMBERS.map { it.first } + "enroll.sh") }

  /** `deploy/agent/enroll.sh`. */
  @get:InputFile
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val javaBootstrap: RegularFileProperty

  /** The source date, an ISO instant (`argosSourceDateInstant`). */
  @get:Input abstract val sourceDate: Property<String>

  @get:OutputDirectory abstract val outputDirectory: DirectoryProperty

  init {
    group = "build"
    description = "Stages the install scripts, the host agent bundle and the pinned collector packages (C-346)."
  }

  @TaskAction
  fun stage() {
    val src = hostAgentDirectory.get().asFile
    val out = outputDirectory.get().asFile
    out.deleteRecursively()
    val install = out.resolve("argos/install").apply { mkdirs() }
    val downloads = out.resolve("argos/downloads").apply { mkdirs() }
    val hostBootstrap = src.resolve("enroll.sh")
    if (!hostBootstrap.isFile) throw GradleException("missing ${hostBootstrap.path}")
    hostBootstrap.copyTo(install.resolve("host.sh"))
    javaBootstrap.get().asFile.copyTo(install.resolve("java.sh"))
    val members =
      HostAgentBundle.MEMBERS.mapNotNull { (name, mode) ->
        val f = src.resolve(name)
        if (f.isFile) HostAgentBundle.Member(name, mode, f.readBytes()) else null
      }
    if (members.none { it.name == "install.sh" }) throw GradleException("missing ${src.resolve("install.sh").path}")
    val mtime = Instant.parse(sourceDate.get()).epochSecond
    downloads.resolve("argos-host-agent.tar.gz").outputStream().use { HostAgentBundle.tarGz(members, mtime, it) }
    val packages =
      try {
        HostAgentBundle.pinnedPackages(src.resolve("install.sh").readText())
      } catch (e: IllegalArgumentException) {
        throw GradleException(e.message ?: "install.sh: pinned packages", e)
      }
    downloads.resolve("host-agent-packages.txt").writeText(packages.render())
  }
}
