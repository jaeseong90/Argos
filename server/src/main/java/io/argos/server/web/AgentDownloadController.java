/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.web;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.OutputStream;
import java.util.concurrent.Semaphore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.ServletWebRequest;

/**
 * Serves the Java agent of this server's own build without sign-in (ADR-0010 C-273, 17 §6.2, 16
 * §7.10), so that an application host installs it with {@code wget} and {@code install.sh}:
 *
 * <ul>
 *   <li>{@value #TARBALL_PATH}: {@code argos-agent/} with {@code argos-agent-<version>.jar}, {@code
 *       install.sh}, {@code argos-agent.yml.example} and {@code README} ({@code application/gzip});
 *   <li>{@value #JAR_PATH}: the jar of that tarball ({@code application/java-archive}).
 * </ul>
 *
 * These two GET (and HEAD) paths are the only downloads; any other path below {@code /downloads} is
 * 404 ({@link IndexHtmlController} reserves the segment). They are public like the UI's static
 * files: the agent jar is open source, carries no configuration and no secret, and the agent token
 * stays the authentication of every agent. Each answer names the file ({@code Content-Disposition:
 * attachment}), its length and an {@code ETag} of its SHA-256; {@code Cache-Control: no-cache}
 * makes caches revalidate, because the same URL serves a new version after a server upgrade (a
 * matching {@code If-None-Match} is 304). The same SHA-256 values are published to signed-in users
 * by {@code GET /api/v1/about} ({@link AgentDownloads}, ADR-0011 C-339 (7)), so an operator checks
 * the file against a value that did not come with the file. At most {@value #MAX_CONCURRENT}
 * downloads run at the same time; more are 429 {@code rate_limited} with {@code Retry-After}. A
 * server built without the tarball (started from its classes) answers 404 {@code not_found}.
 */
@RestController
@RequiresRole(Role.PUBLIC)
public class AgentDownloadController {

  /** The agent tarball. */
  public static final String TARBALL_PATH = "/downloads/argos-agent.tar.gz";

  /** The agent jar alone. */
  public static final String JAR_PATH = "/downloads/argos-agent.jar";

  /** Where the build stages the tarball on the class path ({@code agentDownloads}). */
  static final String RESOURCE = "argos/downloads/argos-agent.tar.gz";

  /** Downloads served at the same time; more are refused with 429. */
  static final int MAX_CONCURRENT = 8;

  /** Seconds of {@code Retry-After} on a refusal. */
  static final int RETRY_AFTER_S = 10;

  /** The header that names the agent version of the file. */
  public static final String VERSION_HEADER = "X-Argos-Agent-Version";

  static final String TARBALL_TYPE = "application/gzip";
  static final String JAR_TYPE = "application/java-archive";

  private final AgentTarball tarball;
  private final Semaphore slots;

  @Autowired
  public AgentDownloadController(AgentDownloads downloads) {
    this(downloads.tarball(), MAX_CONCURRENT);
  }

  /** A controller of the tarball in {@code tarball} (tests). */
  AgentDownloadController(AgentTarball tarball, int maxConcurrent) {
    this.tarball = tarball;
    this.slots = new Semaphore(maxConcurrent);
  }

  /** {@value #TARBALL_PATH}. */
  @GetMapping(TARBALL_PATH)
  public void agentTarball(HttpServletRequest request, HttpServletResponse response)
      throws IOException {
    AgentTarball.Contents c = contents();
    send(
        request,
        response,
        TARBALL_TYPE,
        "argos-agent.tar.gz",
        c.tarballSize(),
        c.tarballSha256(),
        c.version(),
        tarball::copyTarball);
  }

  /** {@value #JAR_PATH}. */
  @GetMapping(JAR_PATH)
  public void agentJar(HttpServletRequest request, HttpServletResponse response)
      throws IOException {
    AgentTarball.Contents c = contents();
    send(
        request,
        response,
        JAR_TYPE,
        "argos-agent.jar",
        c.jarSize(),
        c.jarSha256(),
        c.version(),
        out -> tarball.copyJar(c, out));
  }

  private AgentTarball.Contents contents() {
    return tarball
        .contents()
        .orElseThrow(
            () -> new ApiException(ErrorCode.NOT_FOUND, "This server build has no agent download"));
  }

  @FunctionalInterface
  private interface Body {
    void writeTo(OutputStream out) throws IOException;
  }

  private void send(
      HttpServletRequest request,
      HttpServletResponse response,
      String type,
      String fileName,
      long size,
      String sha256,
      String version,
      Body body)
      throws IOException {
    String etag = "\"sha256-" + sha256 + "\"";
    if (new ServletWebRequest(request, response).checkNotModified(etag)) {
      response.setHeader(HttpHeaders.CACHE_CONTROL, CacheControl.noCache().getHeaderValue());
      return;
    }
    if (!slots.tryAcquire()) {
      throw new ApiException(
              ErrorCode.RATE_LIMITED,
              "Too many agent downloads at the same time; try again shortly")
          .header(HttpHeaders.RETRY_AFTER, Integer.toString(RETRY_AFTER_S));
    }
    try {
      response.setStatus(HttpServletResponse.SC_OK);
      response.setContentType(type);
      response.setContentLengthLong(size);
      response.setHeader(
          HttpHeaders.CONTENT_DISPOSITION,
          ContentDisposition.attachment().filename(fileName).build().toString());
      response.setHeader(HttpHeaders.CACHE_CONTROL, CacheControl.noCache().getHeaderValue());
      response.setHeader(HttpHeaders.ETAG, etag);
      response.setHeader(HttpHeaders.ACCEPT_RANGES, "none");
      response.setHeader(VERSION_HEADER, version);
      if (!"HEAD".equalsIgnoreCase(request.getMethod())) {
        OutputStream out = response.getOutputStream();
        body.writeTo(out);
        out.flush();
      }
    } finally {
      slots.release();
    }
  }
}
