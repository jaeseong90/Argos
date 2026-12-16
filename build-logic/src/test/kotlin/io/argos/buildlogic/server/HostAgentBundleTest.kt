// SPDX-License-Identifier: Apache-2.0
package io.argos.buildlogic.server

import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.GZIPInputStream
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * The host agent bundle and the pinned collector packages of the one-command installation (docs/27
 * section 3.3.14 (4), ADR-0011 C-346): a reproducible tar.gz and one source for the package list.
 */
@Tag("req:C-346")
class HostAgentBundleTest {

  private data class Entry(val name: String, val mode: Int, val uid: Long, val gid: Long, val mtime: Long, val type: Char, val content: ByteArray)

  private fun read(tgz: ByteArray): List<Entry> {
    val tar = GZIPInputStream(ByteArrayInputStream(tgz)).readBytes()
    val out = mutableListOf<Entry>()
    var pos = 0
    while (pos + 512 <= tar.size) {
      val h = tar.copyOfRange(pos, pos + 512)
      if (h.all { it.toInt() == 0 }) break
      fun str(o: Int, n: Int) = String(h, o, n, Charsets.US_ASCII).trimEnd('\u0000', ' ')
      fun oct(o: Int, n: Int) = str(o, n).trim().toLong(8)
      val size = oct(124, 12)
      val sum = h.mapIndexed { i, b -> if (i in 148 until 156) 32 else b.toInt() and 0xff }.sum()
      assertThat(oct(148, 8)).`as`("checksum").isEqualTo(sum.toLong())
      assertThat(str(257, 6)).isEqualTo("ustar")
      assertThat(str(265, 32)).`as`("no owner name").isEmpty()
      assertThat(str(297, 32)).`as`("no group name").isEmpty()
      val content = tar.copyOfRange(pos + 512, pos + 512 + size.toInt())
      out += Entry(str(0, 100), oct(100, 8).toInt(), oct(108, 8), oct(116, 8), oct(136, 12), h[156].toInt().toChar(), content)
      pos += 512 + ((size + 511) / 512 * 512).toInt()
    }
    return out
  }

  private fun repoFile(path: String): File {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null && !File(dir, "deploy/host-agent/install.sh").isFile) dir = dir.parentFile
    return File(requireNotNull(dir) { "repository root not found" }, path)
  }

  @Test
  @DisplayName(
    "T-SV-917 the bundle: argos-host-agent/ then the members in order, executables 0755 and the" +
      " rest 0644, owner 0, every time the source date, no names; the same input gives the same bytes"
  )
  fun reproducibleTar() {
    val members =
      listOf(
        HostAgentBundle.Member("install.sh", 0b111_101_101, "#!/bin/sh\n".toByteArray()),
        HostAgentBundle.Member("lib.sh", 0b111_101_101, "x=1\n".toByteArray()),
        HostAgentBundle.Member("config.yaml.tmpl", 0b110_100_100, ByteArray(700) { 'a'.code.toByte() }),
      )
    val mtime = 318_211_200L // 1980-02-01T00:00:00Z
    val a = HostAgentBundle.tarGz(members, mtime)
    val b = HostAgentBundle.tarGz(members, mtime)
    assertThat(a).isEqualTo(b)
    val entries = read(a)
    assertThat(entries.map { it.name })
      .containsExactly("argos-host-agent/", "argos-host-agent/install.sh", "argos-host-agent/lib.sh", "argos-host-agent/config.yaml.tmpl")
    assertThat(entries[0].type).isEqualTo('5')
    assertThat(entries.map { it.mode }).containsExactly(0b111_101_101, 0b111_101_101, 0b111_101_101, 0b110_100_100)
    assertThat(entries).allSatisfy {
      assertThat(it.uid).isZero()
      assertThat(it.gid).isZero()
      assertThat(it.mtime).isEqualTo(mtime)
    }
    assertThat(entries[3].content).hasSize(700)
    assertThat(HostAgentBundle.tarGz(members, mtime + 1)).isNotEqualTo(a)
    // the member list of the real bundle: the git modes of deploy/host-agent
    assertThat(HostAgentBundle.MEMBERS.toMap())
      .containsEntry("install.sh", 0b111_101_101)
      .containsEntry("argos-host-agent-sync", 0b111_101_101)
      .containsEntry("config.yaml.tmpl", 0b110_100_100)
      .containsEntry("README.md", 0b110_100_100)
  }

  @Test
  @DisplayName(
    "T-SV-918 the pinned packages come from deploy/host-agent/install.sh (COLLECTOR_VERSION and the" +
      " four SHA256_<ARCH>_<FORMAT>), and a missing or repeated constant fails the build"
  )
  fun pinnedPackages() {
    val installSh = repoFile("deploy/host-agent/install.sh").readText()
    val p = HostAgentBundle.pinnedPackages(installSh)
    val version = Regex("(?m)^COLLECTOR_VERSION=(\\S+)").find(installSh)!!.groupValues[1]
    assertThat(p.version).isEqualTo(version)
    assertThat(p.files.map { it.file })
      .containsExactly(
        "otelcol-contrib_${version}_linux_amd64.rpm",
        "otelcol-contrib_${version}_linux_amd64.tar.gz",
        "otelcol-contrib_${version}_linux_arm64.rpm",
        "otelcol-contrib_${version}_linux_arm64.tar.gz",
      )
    val amd64Rpm = Regex("(?m)^SHA256_AMD64_RPM=([0-9a-f]{64})").find(installSh)!!.groupValues[1]
    assertThat(p.files[0].sha256).isEqualTo(amd64Rpm)
    assertThat(p.render()).startsWith("version $version\n").contains("$amd64Rpm  otelcol-contrib_${version}_linux_amd64.rpm\n")

    val missing = installSh.replace(Regex("(?m)^SHA256_ARM64_TAR=.*$"), "")
    assertThatThrownBy { HostAgentBundle.pinnedPackages(missing) }.hasMessageContaining("SHA256_ARM64_TAR")
    val twice = installSh + "\nCOLLECTOR_VERSION=9.9.9\n"
    assertThatThrownBy { HostAgentBundle.pinnedPackages(twice) }.hasMessageContaining("COLLECTOR_VERSION")
  }
}
