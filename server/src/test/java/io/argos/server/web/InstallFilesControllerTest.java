/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * The files of the one-command installation (docs/27 section 3.3.14 (4), ADR-0011 C-346, SEC-147):
 * the bootstrap scripts and the host agent bundle of the class path, and the collector packages of
 * the download directory served only when name and SHA-256 are the pinned ones.
 */
@Tag("req:C-346")
@Tag("req:SEC-147")
class InstallFilesControllerTest {

  private static final String PKG = "otelcol-contrib_0.166.0_linux_amd64.rpm";
  private static final String OTHER = "otelcol-contrib_0.166.0_linux_arm64.tar.gz";

  @TempDir Path dir;
  private Path packages;
  private HostAgentDownloads downloads;
  private InstallFilesController controller;
  private byte[] packageContent;

  @BeforeEach
  void setUp() throws Exception {
    Path cp = dir.resolve("cp");
    Files.createDirectories(cp.resolve("argos/install"));
    Files.createDirectories(cp.resolve("argos/downloads"));
    Files.writeString(cp.resolve("argos/install/host.sh"), "#!/bin/sh\necho host\n");
    Files.writeString(cp.resolve("argos/install/java.sh"), "#!/bin/sh\necho java\n");
    Files.write(cp.resolve("argos/downloads/argos-host-agent.tar.gz"), new byte[] {31, -117, 8});
    packageContent = "rpm-bytes".getBytes(StandardCharsets.UTF_8);
    Files.writeString(
        cp.resolve("argos/downloads/host-agent-packages.txt"),
        "version 0.166.0\n"
            + sha(packageContent)
            + "  "
            + PKG
            + "\n"
            + "b".repeat(64)
            + "  "
            + OTHER
            + "\n");
    packages = dir.resolve("packages");
    Files.createDirectories(packages);
    downloads =
        new HostAgentDownloads(new URLClassLoader(new URL[] {cp.toUri().toURL()}, null), packages);
    controller = new InstallFilesController(downloads, 2);
  }

  private static String sha(byte[] b) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
  }

  private static MockHttpServletRequest get(String path) {
    return new MockHttpServletRequest("GET", path);
  }

  @Test
  @DisplayName(
      "T-SV-916 /install/host.sh and /install/java.sh: the staged scripts as text/plain with an"
          + " ETag (304 on a match) and no-cache; HEAD has no body; a build without them is 404")
  void scripts() throws Exception {
    MockHttpServletResponse host = new MockHttpServletResponse();
    controller.hostScript(get(InstallFilesController.HOST_SCRIPT_PATH), host);
    assertThat(host.getStatus()).isEqualTo(200);
    assertThat(host.getContentType()).startsWith("text/plain");
    assertThat(host.getContentAsString()).isEqualTo("#!/bin/sh\necho host\n");
    assertThat(host.getHeader("Cache-Control")).isEqualTo("no-cache");
    String etag = host.getHeader("ETag");
    assertThat(etag).startsWith("\"sha256-");

    MockHttpServletResponse java = new MockHttpServletResponse();
    controller.javaScript(get(InstallFilesController.JAVA_SCRIPT_PATH), java);
    assertThat(java.getContentAsString()).isEqualTo("#!/bin/sh\necho java\n");

    MockHttpServletRequest again = get(InstallFilesController.HOST_SCRIPT_PATH);
    again.addHeader("If-None-Match", etag);
    MockHttpServletResponse notModified = new MockHttpServletResponse();
    controller.hostScript(again, notModified);
    assertThat(notModified.getStatus()).isEqualTo(304);

    MockHttpServletResponse head = new MockHttpServletResponse();
    controller.hostScript(
        new MockHttpServletRequest("HEAD", InstallFilesController.HOST_SCRIPT_PATH), head);
    assertThat(head.getContentLength()).isEqualTo(20);
    assertThat(head.getContentAsByteArray()).isEmpty();

    InstallFilesController empty =
        new InstallFilesController(
            new HostAgentDownloads(new URLClassLoader(new URL[0], null), null), 2);
    assertThatThrownBy(
            () -> empty.hostScript(get("/install/host.sh"), new MockHttpServletResponse()))
        .isInstanceOfSatisfying(
            ApiException.class, e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.NOT_FOUND));
    assertThatThrownBy(
            () ->
                empty.bundle(
                    get("/downloads/argos-host-agent.tar.gz"), new MockHttpServletResponse()))
        .isInstanceOf(ApiException.class);
  }

  @Test
  @DisplayName(
      "T-SV-917 /downloads/argos-host-agent.tar.gz: the staged bundle, application/gzip,"
          + " attachment, the ETag of its SHA-256 (the value of the enrollment answer)")
  void bundle() throws Exception {
    MockHttpServletResponse r = new MockHttpServletResponse();
    controller.bundle(get(InstallFilesController.BUNDLE_PATH), r);
    assertThat(r.getStatus()).isEqualTo(200);
    assertThat(r.getContentType()).isEqualTo("application/gzip");
    assertThat(r.getContentAsByteArray()).containsExactly(31, -117, 8);
    assertThat(r.getHeader("Content-Disposition")).contains("argos-host-agent.tar.gz");
    assertThat(r.getHeader("ETag"))
        .isEqualTo("\"sha256-" + downloads.bundle().orElseThrow().sha256() + "\"");
    assertThat(downloads.bundle().orElseThrow().sha256()).isEqualTo(sha(new byte[] {31, -117, 8}));
  }

  @Test
  @DisplayName(
      "T-SV-919 /downloads/host-agent/<file>: served only when the name is pinned and the content"
          + " has the pinned SHA-256; unknown names, other content, a missing file or no directory"
          + " are 404; a changed file is hashed again")
  void packages() throws Exception {
    assertThat(downloads.packages().orElseThrow().version()).isEqualTo("0.166.0");
    assertThat(downloads.packages().orElseThrow().of("amd64", "rpm").orElseThrow().file())
        .isEqualTo(PKG);
    assertThat(downloads.packageFile(PKG)).as("not in the directory").isEmpty();
    Files.write(packages.resolve(PKG), packageContent);
    MockHttpServletResponse r = new MockHttpServletResponse();
    controller.collectorPackage(PKG, get("/downloads/host-agent/" + PKG), r);
    assertThat(r.getStatus()).isEqualTo(200);
    assertThat(r.getContentType()).isEqualTo("application/x-rpm");
    assertThat(r.getContentAsByteArray()).isEqualTo(packageContent);

    Files.write(packages.resolve(OTHER), "not-the-pinned-bytes".getBytes(StandardCharsets.UTF_8));
    assertThat(downloads.packageFile(OTHER)).as("SHA-256 differs").isEmpty();
    Files.write(packages.resolve("evil.sh"), new byte[] {1});
    for (String name : new String[] {"evil.sh", "../cp/argos/install/host.sh", "", PKG + ".sig"}) {
      assertThatThrownBy(
              () ->
                  controller.collectorPackage(
                      name, get("/downloads/host-agent/x"), new MockHttpServletResponse()))
          .as(name)
          .isInstanceOfSatisfying(
              ApiException.class, e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.NOT_FOUND));
    }
    // the file is replaced by other content: hashed again and no longer served
    Files.write(packages.resolve(PKG), "replaced-content-longer".getBytes(StandardCharsets.UTF_8));
    assertThat(downloads.packageFile(PKG)).isEmpty();

    HostAgentDownloads noDir =
        new HostAgentDownloads(
            new URLClassLoader(new URL[] {dir.resolve("cp").toUri().toURL()}, null), null);
    assertThat(noDir.packageFile(PKG)).isEmpty();
  }

  @Test
  @DisplayName(
      "T-SV-918 the pinned package list: version and <sha256>  <file> lines; any other line or a"
          + " missing version makes the list invalid")
  void packageList() {
    assertThat(HostAgentDownloads.parse("version 0.166.0\n" + "a".repeat(64) + "  " + PKG + "\n"))
        .isPresent();
    assertThat(HostAgentDownloads.parse("a".repeat(64) + "  " + PKG + "\n")).isEmpty();
    assertThat(HostAgentDownloads.parse("version 0.166.0\n" + "a".repeat(64) + "  ../x\n"))
        .isEmpty();
    assertThat(HostAgentDownloads.parse("version 0.166.0\n" + "z".repeat(64) + "  " + PKG))
        .isEmpty();
    assertThat(HostAgentDownloads.parse("version 1;rm\n" + "a".repeat(64) + "  " + PKG)).isEmpty();
  }
}
