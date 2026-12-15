/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.web;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.auth.Role;
import io.argos.server.config.IntegrationLogs;
import io.argos.server.config.ServerBuild;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.TestUsers;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.jar.JarInputStream;
import java.util.jar.Manifest;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The agent download of a real server (ADR-0010 C-273) with the tarball this build staged on the
 * class path ({@code agentDownloads}, server/build.gradle.kts), through the real filter chain and
 * without a session: {@code /downloads/argos-agent.tar.gz} holds the agent jar of the server's own
 * version, install.sh (0755, its version written in), argos-agent.yml.example and README; {@code
 * /downloads/argos-agent.jar} is that jar; every other path below {@code /downloads} is not served,
 * and the API stays closed to anonymous requests.
 */
@Tag("integration")
@Tag("req:F-A27")
@Tag("req:O-R02")
@Tag("req:SEC-49")
class AgentDownloadIT {

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static final HttpClient HTTP =
      HttpClient.newBuilder()
          .connectTimeout(Duration.ofSeconds(10))
          .followRedirects(HttpClient.Redirect.NEVER)
          .build();

  @BeforeAll
  static void start() {
    IntegrationLogs.ensureLogPath();
    env = ServerTestEnvironment.start();
    server = ArgosTestServer.start(env, Map.of());
  }

  @AfterAll
  static void stop() {
    if (server != null) {
      server.close();
    }
    if (env != null) {
      env.close();
    }
  }

  private static HttpResponse<byte[]> request(String method, String path, String... headers)
      throws Exception {
    HttpRequest.Builder b =
        HttpRequest.newBuilder(URI.create(server.baseUrl() + path))
            .timeout(Duration.ofSeconds(30))
            .method(method, HttpRequest.BodyPublishers.noBody());
    if (headers.length > 0) {
      b.headers(headers);
    }
    return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
  }

  private static String header(HttpResponse<?> r, String name) {
    return r.headers().firstValue(name).orElse(null);
  }

  private static String sha256(byte[] b) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
  }

  /** A tar entry: its POSIX mode and bytes. */
  private static final class Entry {
    private final int mode;
    private final byte[] data;

    Entry(int mode, byte[] data) {
      this.mode = mode;
      this.data = data;
    }

    int mode() {
      return mode;
    }

    byte[] data() {
      return data;
    }
  }

  /** The regular files of a gzip ustar archive (an independent reader, not the server's). */
  private static Map<String, Entry> untar(byte[] tgz) throws IOException {
    Map<String, Entry> entries = new LinkedHashMap<>();
    try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(tgz))) {
      byte[] h = new byte[512];
      while (in.readNBytes(h, 0, 512) == 512) {
        boolean zero = true;
        for (byte x : h) {
          zero &= x == 0;
        }
        if (zero) {
          break;
        }
        String name = text(h, 0, 100);
        String prefix = text(h, 345, 155);
        if (!prefix.isEmpty()) {
          name = prefix + "/" + name;
        }
        int mode = (int) Long.parseLong(text(h, 100, 8).trim(), 8);
        long size = Long.parseLong(text(h, 124, 12).trim(), 8);
        byte[] data = in.readNBytes((int) size);
        in.skipNBytes((512 - size % 512) % 512);
        if (h[156] == '0' || h[156] == 0) {
          entries.put(name, new Entry(mode & 07777, data));
        }
      }
    }
    return entries;
  }

  private static String text(byte[] b, int offset, int length) {
    int end = offset;
    while (end < offset + length && b[end] != 0) {
      end++;
    }
    return new String(b, offset, end - offset, StandardCharsets.UTF_8);
  }

  @Test
  @DisplayName(
      "T-SV-054f anonymous GET /downloads/argos-agent.tar.gz: 200 application/gzip; argos-agent/"
          + " holds argos-agent-<server version>.jar (Implementation-Version = the server's),"
          + " install.sh 0755 with the version written in, argos-agent.yml.example and README;"
          + " security headers and no-cache")
  void tarball() throws Exception {
    String version = server.bean(ServerBuild.class).version();
    HttpResponse<byte[]> r = request("GET", AgentDownloadController.TARBALL_PATH);
    assertThat(r.statusCode()).as(new String(r.body(), StandardCharsets.UTF_8)).isEqualTo(200);
    assertThat(header(r, "Content-Type")).isEqualTo("application/gzip");
    assertThat(header(r, "Content-Disposition"))
        .isEqualTo("attachment; filename=\"argos-agent.tar.gz\"");
    assertThat(header(r, "Content-Length")).isEqualTo(Integer.toString(r.body().length));
    assertThat(header(r, "Cache-Control")).isEqualTo("no-cache");
    assertThat(header(r, "ETag")).isEqualTo("\"sha256-" + sha256(r.body()) + "\"");
    assertThat(header(r, "X-Content-Type-Options")).isEqualTo("nosniff");
    assertThat(header(r, AgentDownloadController.VERSION_HEADER)).isEqualTo(version);
    assertThat(r.headers().allValues("Set-Cookie")).as("no session for a download").isEmpty();

    Map<String, Entry> entries = untar(r.body());
    String jarName = "argos-agent/argos-agent-" + version + ".jar";
    assertThat(entries.keySet())
        .containsExactlyInAnyOrder(
            jarName,
            "argos-agent/install.sh",
            "argos-agent/argos-agent.yml.example",
            "argos-agent/README");
    assertThat(entries.get("argos-agent/install.sh").mode()).isEqualTo(0755);
    assertThat(entries.get(jarName).mode()).isEqualTo(0644);
    String install =
        new String(entries.get("argos-agent/install.sh").data(), StandardCharsets.UTF_8);
    assertThat(install)
        .startsWith("#!/bin/sh")
        .contains("AGENT_VERSION='" + version + "'")
        .doesNotContain("@ARGOS_AGENT_VERSION@");
    try (JarInputStream jar =
        new JarInputStream(new ByteArrayInputStream(entries.get(jarName).data()))) {
      Manifest manifest = jar.getManifest();
      assertThat(manifest).isNotNull();
      assertThat(manifest.getMainAttributes().getValue("Implementation-Version"))
          .isEqualTo(version);
      assertThat(manifest.getMainAttributes().getValue("Premain-Class")).isNotBlank();
    }
  }

  @Test
  @Tag("req:C-339")
  @DisplayName(
      "T-SV-742 GET /api/v1/about publishes agent_download (C-339 (7)): the version and the SHA-256"
          + " of the tarball and of the jar equal the files the anonymous downloads serve, so an"
          + " operator checks a download against a value that did not come with it")
  void publishedChecksums() throws Exception {
    TestUsers.TestUser user =
        new TestUsers(env).create(Role.VIEWER, o -> o.mustChangePassword(false));
    ApiTestClient client = server.client();
    ApiResponse login = client.login(user.username(), user.password());
    assertThat(login.status()).as(login.toString()).isEqualTo(200);
    ApiResponse about = client.get("/api/v1/about");
    assertThat(about.status()).as(about.toString()).isEqualTo(200);
    var published = about.json().path("data").path("agent_download");
    String version = server.bean(ServerBuild.class).version();
    assertThat(published.path("version").asString()).isEqualTo(version);
    byte[] tgz = request("GET", AgentDownloadController.TARBALL_PATH).body();
    byte[] jar = request("GET", AgentDownloadController.JAR_PATH).body();
    assertThat(published.path("tarball_sha256").asString()).isEqualTo(sha256(tgz));
    assertThat(published.path("jar_sha256").asString()).isEqualTo(sha256(jar));
  }

  @Test
  @DisplayName(
      "T-SV-054g anonymous GET /downloads/argos-agent.jar: the jar of the tarball byte for byte"
          + " (application/java-archive); If-None-Match with its ETag 304; HEAD without a body")
  void jar() throws Exception {
    String version = server.bean(ServerBuild.class).version();
    byte[] tgz = request("GET", AgentDownloadController.TARBALL_PATH).body();
    byte[] expected = untar(tgz).get("argos-agent/argos-agent-" + version + ".jar").data();
    HttpResponse<byte[]> r = request("GET", AgentDownloadController.JAR_PATH);
    assertThat(r.statusCode()).isEqualTo(200);
    assertThat(header(r, "Content-Type")).isEqualTo("application/java-archive");
    assertThat(header(r, "Content-Disposition"))
        .isEqualTo("attachment; filename=\"argos-agent.jar\"");
    assertThat(r.body()).isEqualTo(expected);
    String etag = header(r, "ETag");
    assertThat(etag).isEqualTo("\"sha256-" + sha256(expected) + "\"");

    HttpResponse<byte[]> notModified =
        request("GET", AgentDownloadController.JAR_PATH, "If-None-Match", etag);
    assertThat(notModified.statusCode()).isEqualTo(304);
    assertThat(notModified.body()).isEmpty();
    HttpResponse<byte[]> head = request("HEAD", AgentDownloadController.JAR_PATH);
    assertThat(head.statusCode()).isEqualTo(200);
    assertThat(header(head, "Content-Length")).isEqualTo(Integer.toString(expected.length));
    assertThat(head.body()).isEmpty();
  }

  @Test
  @DisplayName(
      "T-SV-054h only the two download paths are public: other paths below /downloads are not"
          + " served (404, not the UI page), other methods are refused, and the API still needs a"
          + " session (401)")
  void onlyTheseTwo() throws Exception {
    for (String path :
        new String[] {
          "/downloads",
          "/downloads/",
          "/downloads/argos-agent",
          "/downloads/install.sh",
          "/downloads/argos-agent-0.0.0.tar.gz",
          "/downloads/argos-agent.tar.gz.sha256",
          "/downloads/argos-agent/argos-agent.jar"
        }) {
      HttpResponse<byte[]> r = request("GET", path);
      assertThat(r.statusCode()).as(path).isEqualTo(404);
      assertThat(header(r, "Content-Type"))
          .as(path + " is not the UI page")
          .doesNotStartWith("text/html");
    }
    for (String path :
        new String[] {"/downloads/%2e%2e/api/v1/apps", "/downloads/..%2Fapi%2Fv1%2Fapps"}) {
      assertThat(request("GET", path).statusCode()).as(path).isIn(400, 404);
    }
    for (String method : new String[] {"POST", "PUT", "DELETE"}) {
      assertThat(request(method, AgentDownloadController.TARBALL_PATH).statusCode())
          .as(method)
          .isIn(403, 405);
    }
    for (String path : new String[] {"/api/v1/apps", "/api/v1/about", "/api/v1/auth/me"}) {
      assertThat(request("GET", path).statusCode()).as(path + " without a session").isEqualTo(401);
    }
  }
}
