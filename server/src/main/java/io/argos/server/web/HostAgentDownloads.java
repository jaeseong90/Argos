/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.web;

import io.argos.server.config.ArgosProperties;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;

/**
 * The files of the one-command installation that this server build carries (docs/27 section 3.3.14,
 * ADR-0011 C-346), staged on the class path by the build ({@code :server:installDownloads}):
 *
 * <ul>
 *   <li>the bootstrap scripts {@value #HOST_SCRIPT} and {@value #JAVA_SCRIPT} ({@code
 *       deploy/host-agent/enroll.sh}, {@code deploy/agent/enroll.sh});
 *   <li>the host agent script bundle {@value #BUNDLE} (reproducible, a few kilobytes, kept in
 *       memory with its SHA-256);
 *   <li>the collector packages pinned in {@code deploy/host-agent/install.sh} ({@value #PACKAGES}:
 *       {@code version <v>} then {@code <sha256> <file>} lines).
 * </ul>
 *
 * A collector package is served from {@code argos.downloads.host-agent-dir} only when its name is
 * one of the pinned names and its content has the pinned SHA-256 (hashed once per size and
 * modification time); anything else is absent. A build without these files (started from its
 * classes) has none of them.
 */
@Component
public class HostAgentDownloads {

  private static final Logger LOG = LoggerFactory.getLogger(HostAgentDownloads.class);

  static final String HOST_SCRIPT = "argos/install/host.sh";
  static final String JAVA_SCRIPT = "argos/install/java.sh";
  static final String BUNDLE = "argos/downloads/argos-host-agent.tar.gz";
  static final String PACKAGES = "argos/downloads/host-agent-packages.txt";

  private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
  private static final Pattern FILE =
      Pattern.compile(
          "otelcol-contrib_[0-9]+\\.[0-9]+\\.[0-9]+_linux_(amd64|arm64)\\.(rpm|tar\\.gz)");
  private static final Pattern VERSION = Pattern.compile("[0-9]+\\.[0-9]+\\.[0-9]+");
  private static final Pattern PACKAGE_LINE = Pattern.compile("(\\S+)\\s+(\\S+)");

  /** A file of the build: its bytes and SHA-256. */
  public static final class Blob {
    private final byte[] bytes;
    private final String sha256;

    Blob(byte[] bytes, String sha256) {
      this.bytes = bytes.clone();
      this.sha256 = sha256;
    }

    /** A copy of the content. */
    public byte[] bytes() {
      return bytes.clone();
    }

    /** The content length. */
    public int size() {
      return bytes.length;
    }

    /** The SHA-256, 64 lower-case hex digits. */
    public String sha256() {
      return sha256;
    }

    /** Writes the content to {@code out}. */
    public void writeTo(java.io.OutputStream out) throws IOException {
      out.write(bytes);
    }
  }

  /** A pinned collector package. */
  public record Pinned(String file, String sha256) {}

  /**
   * The collector version and the packages pinned in {@code install.sh}.
   *
   * @param version the collector version
   * @param files the four packages (amd64, arm64; rpm, tar.gz)
   */
  public record Packages(String version, List<Pinned> files) {

    public Packages {
      files = List.copyOf(files);
    }

    /** The package of {@code arch} ({@code amd64}, {@code arm64}) and {@code format}. */
    public Optional<Pinned> of(String arch, String format) {
      String name = "_linux_" + arch + "." + format;
      return files.stream().filter(f -> f.file().endsWith(name)).findFirst();
    }
  }

  /** A served collector package file. */
  public record PackageFile(Path path, long size, String sha256) {}

  private record Hashed(long size, long modified, String sha256) {}

  private final ClassLoader loader;
  private final @Nullable Path packageDir;
  private final Map<String, Optional<Blob>> blobs = new ConcurrentHashMap<>();
  private final Map<String, Hashed> hashed = new ConcurrentHashMap<>();
  private final Map<String, Optional<Packages>> parsed = new ConcurrentHashMap<>();

  @Autowired
  public HostAgentDownloads(ArgosProperties properties) {
    this(
        HostAgentDownloads.class.getClassLoader(),
        properties.downloads().hostAgentDir() == null
            ? null
            : Path.of(properties.downloads().hostAgentDir()));
  }

  /** The files of {@code loader}'s class path and the packages of {@code packageDir} (tests). */
  public HostAgentDownloads(ClassLoader loader, @Nullable Path packageDir) {
    this.loader = loader;
    this.packageDir = packageDir;
  }

  /** The host bootstrap script ({@code /install/host.sh}). */
  public Optional<Blob> hostScript() {
    return blob(HOST_SCRIPT);
  }

  /** The Java bootstrap script ({@code /install/java.sh}). */
  public Optional<Blob> javaScript() {
    return blob(JAVA_SCRIPT);
  }

  /** The host agent script bundle ({@code /downloads/argos-host-agent.tar.gz}). */
  public Optional<Blob> bundle() {
    return blob(BUNDLE);
  }

  /** The pinned collector packages. */
  public Optional<Packages> packages() {
    return parsed.computeIfAbsent(
        PACKAGES, k -> blob(k).flatMap(b -> parse(new String(b.bytes(), StandardCharsets.UTF_8))));
  }

  /**
   * The collector package {@code name} of the download directory: present only when the name is
   * pinned and the content has the pinned SHA-256.
   */
  public Optional<PackageFile> packageFile(String name) {
    Path dir = packageDir;
    if (dir == null || name == null) {
      return Optional.empty();
    }
    Optional<Pinned> pinned =
        packages().flatMap(p -> p.files().stream().filter(f -> f.file().equals(name)).findFirst());
    if (pinned.isEmpty()) {
      return Optional.empty();
    }
    Path file = dir.resolve(pinned.get().file());
    try {
      if (!Files.isRegularFile(file)) {
        return Optional.empty();
      }
      BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class);
      long size = attributes.size();
      long modified = attributes.lastModifiedTime().toMillis();
      Hashed h = hashed.get(name);
      if (h == null || h.size() != size || h.modified() != modified) {
        h = new Hashed(size, modified, sha256(file));
        hashed.put(name, h);
        if (!h.sha256().equals(pinned.get().sha256())) {
          LOG.warn(
              "The collector package {} in the download directory does not have the SHA-256 pinned"
                  + " in install.sh; it is not served",
              name);
        }
      }
      if (!h.sha256().equals(pinned.get().sha256())) {
        return Optional.empty();
      }
      return Optional.of(new PackageFile(file, size, h.sha256()));
    } catch (IOException | UncheckedIOException e) {
      LOG.warn("The collector package {} cannot be read: {}", name, e.getClass().getSimpleName());
      return Optional.empty();
    }
  }

  private Optional<Blob> blob(String resource) {
    return blobs.computeIfAbsent(resource, this::load);
  }

  private Optional<Blob> load(String resource) {
    Resource r = new ClassPathResource(resource, loader);
    if (!r.exists()) {
      LOG.debug("No {} in this server build", resource);
      return Optional.empty();
    }
    try (InputStream in = r.getInputStream()) {
      byte[] bytes = in.readAllBytes();
      return Optional.of(new Blob(bytes, HexFormat.of().formatHex(digest().digest(bytes))));
    } catch (IOException e) {
      LOG.warn("{} of this server build cannot be read", resource);
      return Optional.empty();
    }
  }

  /** The {@code host-agent-packages.txt} lines, or empty when they are not valid. */
  static Optional<Packages> parse(String text) {
    String version = null;
    List<Pinned> files = new ArrayList<>();
    for (String raw : text.lines().toList()) {
      String line = raw.strip();
      if (line.isEmpty()) {
        continue;
      }
      if (line.startsWith("version ")) {
        version = line.substring("version ".length()).strip();
        continue;
      }
      Matcher m = PACKAGE_LINE.matcher(line);
      if (!m.matches()
          || !SHA256.matcher(m.group(1)).matches()
          || !FILE.matcher(m.group(2)).matches()) {
        return Optional.empty();
      }
      files.add(new Pinned(m.group(2), m.group(1).toLowerCase(Locale.ROOT)));
    }
    if (version == null || !VERSION.matcher(version).matches() || files.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(new Packages(version, files));
  }

  private static String sha256(Path file) throws IOException {
    MessageDigest d = digest();
    byte[] buffer = new byte[64 * 1024];
    try (InputStream in = Files.newInputStream(file)) {
      int n;
      while ((n = in.read(buffer)) > 0) {
        d.update(buffer, 0, n);
      }
    }
    return HexFormat.of().formatHex(d.digest());
  }

  private static MessageDigest digest() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
