/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.ops.diagnostics.TarGzWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Random;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * {@link AgentDownloadController} and {@link AgentTarball} without a server (ADR-0010 C-273): the
 * two downloads with their type, name, length, ETag and cache rule, the jar read out of the tarball
 * byte for byte, 304 and HEAD, 404 without a tarball or without a jar in it, and the limit of
 * concurrent downloads. The anonymous access through the real filter chain and the tarball of the
 * build are checked by {@code AgentDownloadIT}.
 */
@Tag("req:F-A27")
class AgentDownloadControllerTest {

  private static final byte[] JAR = randomBytes(200_000);
  private static final byte[] INSTALL =
      "#!/bin/sh\necho install\n".getBytes(StandardCharsets.UTF_8);

  private static byte[] randomBytes(int n) {
    byte[] b = new byte[n];
    new Random(42).nextBytes(b);
    return b;
  }

  private static byte[] tarball(boolean withJar) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (TarGzWriter tar = new TarGzWriter(out, Instant.parse("2026-12-03T00:00:00Z"))) {
      tar.add("argos-agent/install.sh", INSTALL);
      tar.add("argos-agent/README", "readme".getBytes(StandardCharsets.UTF_8));
      if (withJar) {
        tar.add("argos-agent/argos-agent-1.2.3.jar", JAR);
      }
      tar.add("argos-agent/argos-agent.yml.example", "server:\n".getBytes(StandardCharsets.UTF_8));
    }
    return out.toByteArray();
  }

  private static String sha256(byte[] b) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
  }

  private static AgentDownloadController controller(byte[] tarball, int max) {
    return new AgentDownloadController(new AgentTarball(new ByteArrayResource(tarball)), max);
  }

  private static MockHttpServletRequest get(String path) {
    return new MockHttpServletRequest("GET", path);
  }

  @Test
  @DisplayName(
      "T-SV-054a GET /downloads/argos-agent.tar.gz: 200 application/gzip, the file, attachment"
          + " argos-agent.tar.gz, Content-Length, ETag of its SHA-256, Cache-Control no-cache,"
          + " the agent version")
  void tarballDownload() throws Exception {
    byte[] tgz = tarball(true);
    MockHttpServletResponse response = new MockHttpServletResponse();
    controller(tgz, 8).agentTarball(get(AgentDownloadController.TARBALL_PATH), response);
    assertThat(response.getStatus()).isEqualTo(200);
    assertThat(response.getContentType()).isEqualTo("application/gzip");
    assertThat(response.getContentAsByteArray()).isEqualTo(tgz);
    assertThat(response.getContentLengthLong()).isEqualTo(tgz.length);
    assertThat(response.getHeader("Content-Disposition"))
        .isEqualTo("attachment; filename=\"argos-agent.tar.gz\"");
    assertThat(response.getHeader("ETag")).isEqualTo("\"sha256-" + sha256(tgz) + "\"");
    assertThat(response.getHeader("Cache-Control")).isEqualTo("no-cache");
    assertThat(response.getHeader("Accept-Ranges")).isEqualTo("none");
    assertThat(response.getHeader(AgentDownloadController.VERSION_HEADER)).isEqualTo("1.2.3");
  }

  @Test
  @DisplayName(
      "T-SV-054b GET /downloads/argos-agent.jar: 200 application/java-archive, the jar of the"
          + " tarball byte for byte, attachment argos-agent.jar, ETag of the jar's SHA-256")
  void jarDownload() throws Exception {
    MockHttpServletResponse response = new MockHttpServletResponse();
    controller(tarball(true), 8).agentJar(get(AgentDownloadController.JAR_PATH), response);
    assertThat(response.getStatus()).isEqualTo(200);
    assertThat(response.getContentType()).isEqualTo("application/java-archive");
    assertThat(response.getContentAsByteArray()).isEqualTo(JAR);
    assertThat(response.getContentLengthLong()).isEqualTo(JAR.length);
    assertThat(response.getHeader("Content-Disposition"))
        .isEqualTo("attachment; filename=\"argos-agent.jar\"");
    assertThat(response.getHeader("ETag")).isEqualTo("\"sha256-" + sha256(JAR) + "\"");
    assertThat(response.getHeader("Cache-Control")).isEqualTo("no-cache");
  }

  @Test
  @DisplayName(
      "T-SV-054c a matching If-None-Match is 304 without a body; HEAD has the headers and no body")
  void conditionalAndHead() throws Exception {
    byte[] tgz = tarball(true);
    AgentDownloadController controller = controller(tgz, 8);
    MockHttpServletRequest conditional = get(AgentDownloadController.TARBALL_PATH);
    conditional.addHeader("If-None-Match", "\"sha256-" + sha256(tgz) + "\"");
    MockHttpServletResponse notModified = new MockHttpServletResponse();
    controller.agentTarball(conditional, notModified);
    assertThat(notModified.getStatus()).isEqualTo(304);
    assertThat(notModified.getContentAsByteArray()).isEmpty();

    MockHttpServletRequest stale = get(AgentDownloadController.JAR_PATH);
    stale.addHeader("If-None-Match", "\"sha256-" + sha256(tgz) + "\"");
    MockHttpServletResponse full = new MockHttpServletResponse();
    controller.agentJar(stale, full);
    assertThat(full.getStatus()).as("another file's ETag does not match").isEqualTo(200);
    assertThat(full.getContentAsByteArray()).isEqualTo(JAR);

    MockHttpServletResponse head = new MockHttpServletResponse();
    controller.agentJar(new MockHttpServletRequest("HEAD", AgentDownloadController.JAR_PATH), head);
    assertThat(head.getStatus()).isEqualTo(200);
    assertThat(head.getContentLengthLong()).isEqualTo(JAR.length);
    assertThat(head.getContentAsByteArray()).isEmpty();
  }

  @Test
  @DisplayName(
      "T-SV-054d a build without the tarball, or a tarball without the jar, answers 404"
          + " not_found on both paths")
  void notBuilt() throws Exception {
    AgentDownloadController none =
        new AgentDownloadController(
            new AgentTarball(new ClassPathResource("argos/downloads/no-such.tar.gz")), 8);
    AgentDownloadController noJar = controller(tarball(false), 8);
    AgentDownloadController broken =
        controller("not a gzip file".getBytes(StandardCharsets.UTF_8), 8);
    for (AgentDownloadController c : new AgentDownloadController[] {none, noJar, broken}) {
      assertThatThrownBy(
              () ->
                  c.agentTarball(
                      get(AgentDownloadController.TARBALL_PATH), new MockHttpServletResponse()))
          .isInstanceOfSatisfying(
              ApiException.class, e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.NOT_FOUND));
      assertThatThrownBy(
              () ->
                  c.agentJar(get(AgentDownloadController.JAR_PATH), new MockHttpServletResponse()))
          .isInstanceOfSatisfying(
              ApiException.class, e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.NOT_FOUND));
    }
  }

  @Test
  @DisplayName(
      "T-SV-054e beyond the concurrent downloads: 429 rate_limited with Retry-After; a finished"
          + " download frees its slot")
  void concurrencyLimit() throws Exception {
    AgentDownloadController none = controller(tarball(true), 0);
    assertThatThrownBy(
            () ->
                none.agentJar(get(AgentDownloadController.JAR_PATH), new MockHttpServletResponse()))
        .isInstanceOfSatisfying(
            ApiException.class,
            e -> {
              assertThat(e.errorCode()).isEqualTo(ErrorCode.RATE_LIMITED);
              assertThat(e.headers()).containsEntry("Retry-After", "10");
            });
    AgentDownloadController one = controller(tarball(true), 1);
    for (int i = 0; i < 3; i++) {
      MockHttpServletResponse response = new MockHttpServletResponse();
      one.agentTarball(get(AgentDownloadController.TARBALL_PATH), response);
      assertThat(response.getStatus()).as("download " + i).isEqualTo(200);
    }
  }

  @Test
  @Tag("req:C-339")
  @DisplayName(
      "T-SV-741 the published checksums (C-339 (7)): AgentDownloads states the version and the"
          + " SHA-256 of the tarball and of the jar the controller serves (the ETag values);"
          + " nothing without a usable tarball")
  void publishedChecksums() throws Exception {
    byte[] tgz = tarball(true);
    AgentDownloads downloads = new AgentDownloads(new AgentTarball(new ByteArrayResource(tgz)));
    AgentDownloads.Published p = downloads.published().orElseThrow();
    assertThat(p.version()).isEqualTo("1.2.3");
    assertThat(p.tarballSha256()).isEqualTo(sha256(tgz)).hasSize(64);
    assertThat(p.jarSha256()).isEqualTo(sha256(JAR)).hasSize(64);
    MockHttpServletResponse jar = new MockHttpServletResponse();
    new AgentDownloadController(downloads).agentJar(get(AgentDownloadController.JAR_PATH), jar);
    assertThat(sha256(jar.getContentAsByteArray())).isEqualTo(p.jarSha256());
    assertThat(jar.getHeader("ETag")).isEqualTo("\"sha256-" + p.jarSha256() + "\"");
    assertThat(
            new AgentDownloads(new AgentTarball(new ByteArrayResource(tarball(false)))).published())
        .isEmpty();
    assertThat(
            new AgentDownloads(
                    new AgentTarball(new ClassPathResource("argos/downloads/none.tar.gz")))
                .published())
        .isEmpty();
  }
}
