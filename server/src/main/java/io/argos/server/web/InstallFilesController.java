/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.web;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.concurrent.Semaphore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.ServletWebRequest;

/**
 * Serves the files of the one-command installation without sign-in (docs/27 section 3.3.14,
 * ADR-0011 C-346, SEC-147), GET and HEAD only:
 *
 * <ul>
 *   <li>{@value #HOST_SCRIPT_PATH} and {@value #JAVA_SCRIPT_PATH}: the bootstrap scripts piped into
 *       {@code sh} ({@code text/plain}); static, no secret;
 *   <li>{@value #BUNDLE_PATH}: the host agent script bundle ({@code application/gzip}), whose
 *       SHA-256 the enrollment response and {@code GET /api/v1/about} publish;
 *   <li>{@value #PACKAGE_PATH}: a collector package of {@code argos.downloads.host-agent-dir}, only
 *       when its name and SHA-256 are the ones pinned in {@code install.sh}.
 * </ul>
 *
 * Any other path below {@code /install} or {@code /downloads} is 404 ({@link IndexHtmlController}
 * reserves both segments). Answers carry {@code Cache-Control: no-cache}, an {@code ETag} of the
 * SHA-256 (a matching {@code If-None-Match} is 304) and the security headers of every response; at
 * most {@value #MAX_CONCURRENT} downloads of the bundle and packages run at the same time (more are
 * 429 with {@code Retry-After}).
 */
@RestController
@RequiresRole(Role.PUBLIC)
public class InstallFilesController {

  /** The host bootstrap. */
  public static final String HOST_SCRIPT_PATH = "/install/host.sh";

  /** The Java bootstrap. */
  public static final String JAVA_SCRIPT_PATH = "/install/java.sh";

  /** The host agent script bundle. */
  public static final String BUNDLE_PATH = "/downloads/argos-host-agent.tar.gz";

  /** A collector package. */
  public static final String PACKAGE_PATH = "/downloads/host-agent/{file}";

  /** Downloads served at the same time; more are refused with 429. */
  static final int MAX_CONCURRENT = 8;

  static final int RETRY_AFTER_S = 10;

  private final HostAgentDownloads downloads;
  private final Semaphore slots;

  @Autowired
  public InstallFilesController(HostAgentDownloads downloads) {
    this(downloads, MAX_CONCURRENT);
  }

  /** A controller with {@code maxConcurrent} download slots (tests). */
  InstallFilesController(HostAgentDownloads downloads, int maxConcurrent) {
    this.downloads = downloads;
    this.slots = new Semaphore(maxConcurrent);
  }

  /** {@value #HOST_SCRIPT_PATH}. */
  @GetMapping(HOST_SCRIPT_PATH)
  public void hostScript(HttpServletRequest request, HttpServletResponse response)
      throws IOException {
    HostAgentDownloads.Blob b = downloads.hostScript().orElseThrow(InstallFilesController::absent);
    sendScript(request, response, b);
  }

  /** {@value #JAVA_SCRIPT_PATH}. */
  @GetMapping(JAVA_SCRIPT_PATH)
  public void javaScript(HttpServletRequest request, HttpServletResponse response)
      throws IOException {
    HostAgentDownloads.Blob b = downloads.javaScript().orElseThrow(InstallFilesController::absent);
    sendScript(request, response, b);
  }

  /** {@value #BUNDLE_PATH}. */
  @GetMapping(BUNDLE_PATH)
  public void bundle(HttpServletRequest request, HttpServletResponse response) throws IOException {
    HostAgentDownloads.Blob b = downloads.bundle().orElseThrow(InstallFilesController::absent);
    send(
        request,
        response,
        "application/gzip",
        "argos-host-agent.tar.gz",
        b.size(),
        b.sha256(),
        b::writeTo);
  }

  /** {@value #PACKAGE_PATH}. */
  @GetMapping(PACKAGE_PATH)
  public void collectorPackage(
      @PathVariable("file") String file, HttpServletRequest request, HttpServletResponse response)
      throws IOException {
    HostAgentDownloads.PackageFile p =
        downloads.packageFile(file).orElseThrow(InstallFilesController::absent);
    String name = p.path().getFileName().toString();
    send(
        request,
        response,
        name.endsWith(".rpm") ? "application/x-rpm" : "application/gzip",
        name,
        p.size(),
        p.sha256(),
        out -> {
          try (InputStream in = Files.newInputStream(p.path())) {
            in.transferTo(out);
          }
        });
  }

  private static ApiException absent() {
    return new ApiException(ErrorCode.NOT_FOUND, "This server has no such installation file");
  }

  private static void sendScript(
      HttpServletRequest request, HttpServletResponse response, HostAgentDownloads.Blob b)
      throws IOException {
    String etag = "\"sha256-" + b.sha256() + "\"";
    response.setHeader(HttpHeaders.CACHE_CONTROL, CacheControl.noCache().getHeaderValue());
    if (new ServletWebRequest(request, response).checkNotModified(etag)) {
      return;
    }
    response.setStatus(HttpServletResponse.SC_OK);
    response.setContentType("text/plain;charset=UTF-8");
    response.setContentLength(b.size());
    response.setHeader(HttpHeaders.ETAG, etag);
    if (!"HEAD".equalsIgnoreCase(request.getMethod())) {
      OutputStream out = response.getOutputStream();
      b.writeTo(out);
      out.flush();
    }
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
      Body body)
      throws IOException {
    String etag = "\"sha256-" + sha256 + "\"";
    if (new ServletWebRequest(request, response).checkNotModified(etag)) {
      response.setHeader(HttpHeaders.CACHE_CONTROL, CacheControl.noCache().getHeaderValue());
      return;
    }
    if (!slots.tryAcquire()) {
      throw new ApiException(
              ErrorCode.RATE_LIMITED, "Too many downloads at the same time; try again shortly")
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
