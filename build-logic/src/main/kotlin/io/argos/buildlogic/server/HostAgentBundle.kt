// SPDX-License-Identifier: Apache-2.0
package io.argos.buildlogic.server

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.GZIPOutputStream

/**
 * The files of the one-command installation that the server serves (docs/27 section 3.3.14,
 * ADR-0011 C-346): the reproducible host agent script bundle `argos-host-agent.tar.gz` and the list
 * of collector packages pinned in `deploy/host-agent/install.sh` (one source for the versions and
 * SHA-256 values; the server serves a package from its download directory only when name and
 * SHA-256 match this list).
 */
object HostAgentBundle {

  /** The top directory of the bundle. */
  const val TOP = "argos-host-agent/"

  /** The bundle members in their order, with their modes (git modes of `deploy/host-agent`). */
  val MEMBERS: List<Pair<String, Int>> =
    listOf(
      "install.sh" to 0b111_101_101,
      "lib.sh" to 0b111_101_101,
      "argos-host-agent-sync" to 0b111_101_101,
      "config.yaml.tmpl" to 0b110_100_100,
      "README.md" to 0b110_100_100,
    )

  /** One member: its name below [TOP], mode and content. */
  data class Member(val name: String, val mode: Int, val content: ByteArray)

  /** A pinned collector package. */
  data class Pinned(val file: String, val sha256: String)

  /** The collector version and its pinned packages. */
  data class Packages(val version: String, val files: List<Pinned>) {
    /** The `host-agent-packages.txt` form: `version <v>` then `<sha256>  <file>` lines. */
    fun render(): String = buildString {
      append("version ").append(version).append('\n')
      files.forEach { append(it.sha256).append("  ").append(it.file).append('\n') }
    }
  }

  private val VERSION = Regex("""(?m)^COLLECTOR_VERSION=([0-9]+\.[0-9]+\.[0-9]+)\s*$""")
  private val SHA = Regex("""(?m)^SHA256_(AMD64|ARM64)_(RPM|TAR)=([0-9a-f]{64})\s*$""")

  /**
   * The pinned packages of `install.sh`: `COLLECTOR_VERSION=` and the four `SHA256_<ARCH>_<FORMAT>=`
   * constants, named `otelcol-contrib_<version>_linux_<arch>.<rpm|tar.gz>`.
   *
   * @throws IllegalArgumentException when a constant is missing or repeated
   */
  fun pinnedPackages(installSh: String): Packages {
    val versions = VERSION.findAll(installSh).map { it.groupValues[1] }.toList()
    require(versions.size == 1) { "install.sh: expected one COLLECTOR_VERSION=x.y.z line, found ${versions.size}" }
    val version = versions.single()
    val files = mutableListOf<Pinned>()
    for (arch in listOf("AMD64", "ARM64")) {
      for (format in listOf("RPM", "TAR")) {
        val found = SHA.findAll(installSh).filter { it.groupValues[1] == arch && it.groupValues[2] == format }.toList()
        require(found.size == 1) { "install.sh: expected one SHA256_${arch}_$format= line of 64 hex digits, found ${found.size}" }
        val ext = if (format == "RPM") "rpm" else "tar.gz"
        files += Pinned("otelcol-contrib_${version}_linux_${arch.lowercase()}.$ext", found.single().groupValues[3])
      }
    }
    return Packages(version, files)
  }

  /**
   * A gzip-compressed ustar archive of [members] below [TOP]: the directory first, then the members
   * in the given order; owner and group 0 without names, every time [mtimeEpochSeconds], no other
   * metadata. The same input gives the same bytes on every machine.
   */
  fun tarGz(members: List<Member>, mtimeEpochSeconds: Long, out: OutputStream) {
    val gzip = GZIPOutputStream(out)
    gzip.write(header(TOP, 0b111_101_101, 0, mtimeEpochSeconds, '5'))
    for (m in members) {
      gzip.write(header(TOP + m.name, m.mode, m.content.size.toLong(), mtimeEpochSeconds, '0'))
      gzip.write(m.content)
      val pad = (512 - m.content.size % 512) % 512
      gzip.write(ByteArray(pad))
    }
    gzip.write(ByteArray(1024))
    gzip.finish()
    gzip.flush()
  }

  /** [tarGz] into a byte array. */
  fun tarGz(members: List<Member>, mtimeEpochSeconds: Long): ByteArray =
    ByteArrayOutputStream().also { tarGz(members, mtimeEpochSeconds, it) }.toByteArray()

  private fun header(name: String, mode: Int, size: Long, mtime: Long, type: Char): ByteArray {
    val nameBytes = name.toByteArray(StandardCharsets.US_ASCII)
    require(nameBytes.size <= 100) { "tar member name longer than 100 bytes: $name" }
    val h = ByteArray(512)
    nameBytes.copyInto(h, 0)
    octal(h, 100, 8, mode.toLong())
    octal(h, 108, 8, 0)
    octal(h, 116, 8, 0)
    octal(h, 124, 12, size)
    octal(h, 136, 12, mtime)
    for (i in 148 until 156) h[i] = ' '.code.toByte()
    h[156] = type.code.toByte()
    "ustar".toByteArray(StandardCharsets.US_ASCII).copyInto(h, 257)
    h[262] = 0
    h[263] = '0'.code.toByte()
    h[264] = '0'.code.toByte()
    val sum = h.sumOf { it.toInt() and 0xff }
    val text = String.format("%06o", sum).toByteArray(StandardCharsets.US_ASCII)
    text.copyInto(h, 148)
    h[154] = 0
    h[155] = ' '.code.toByte()
    return h
  }

  private fun octal(h: ByteArray, offset: Int, width: Int, value: Long) {
    val text = java.lang.Long.toOctalString(value).padStart(width - 1, '0')
    require(text.length == width - 1) { "tar header field overflow" }
    text.toByteArray(StandardCharsets.US_ASCII).copyInto(h, offset)
    h[offset + width - 1] = 0
  }
}
