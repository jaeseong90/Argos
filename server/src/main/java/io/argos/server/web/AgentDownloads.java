/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.web;

import java.util.Optional;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

/**
 * The agent download of this server's build (ADR-0010 C-273) shared by {@link
 * AgentDownloadController}, which serves the files, and the signed-in API, which publishes their
 * SHA-256 so that an operator checks a downloaded file against the value the server states
 * (ADR-0011 C-339 (7): {@code GET /about} {@code agent_download}, the install guide's {@code
 * sha256sum -c} line and {@code install.sh --jar-sha256}).
 */
@Component
public class AgentDownloads {

  /**
   * What the server publishes about its agent download.
   *
   * @param version the agent version of the files
   * @param tarballSha256 SHA-256 of {@value AgentDownloadController#TARBALL_PATH}, lower-case hex
   * @param jarSha256 SHA-256 of {@value AgentDownloadController#JAR_PATH} (also the jar inside the
   *     tarball), lower-case hex
   */
  public record Published(String version, String tarballSha256, String jarSha256) {}

  private final AgentTarball tarball;

  /** The tarball staged on the class path by the build. */
  public AgentDownloads() {
    this(new AgentTarball(new ClassPathResource(AgentDownloadController.RESOURCE)));
  }

  /** The downloads of {@code tarball} (tests). */
  AgentDownloads(AgentTarball tarball) {
    this.tarball = tarball;
  }

  AgentTarball tarball() {
    return tarball;
  }

  /** The published checksums, empty for a build without the tarball. */
  public Optional<Published> published() {
    return tarball
        .contents()
        .map(c -> new Published(c.version(), c.tarballSha256(), c.jarSha256()));
  }
}
