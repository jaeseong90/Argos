/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.web;

import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.Resource;

/**
 * The agent tarball of this server's build (ADR-0010 C-273): {@code argos-agent.tar.gz} with {@code
 * argos-agent/argos-agent-<version>.jar}, {@code install.sh}, {@code argos-agent.yml.example} and
 * {@code README}, built by {@code :agent:agent-dist:agentTarball} and staged on the class path by
 * {@code server/build.gradle.kts} ({@code agentDownloads}).
 *
 * <p>The first use reads the tarball once: its size and SHA-256, and the position, size, SHA-256
 * and version of the jar inside it, so that {@link AgentDownloadController} can serve the jar on
 * its own without a second copy in the server. The archive is a POSIX ustar file (GNU long names
 * are understood); nothing is extracted to disk. A build without the tarball, or a tarball without
 * the jar, has no {@link Contents} (the download paths answer 404).
 */
final class AgentTarball {

  /** The jar entry of the tarball: {@code argos-agent/argos-agent-<version>.jar}. */
  private static final Pattern JAR_ENTRY =
      Pattern.compile("argos-agent/argos-agent-([0-9A-Za-z][0-9A-Za-z.+_-]*)\\.jar");

  private static final int BLOCK = 512;
  private static final Logger LOG = LoggerFactory.getLogger(AgentTarball.class);

  /**
   * What the tarball holds.
   *
   * @param version the agent version (from the jar's name)
   * @param tarballSize bytes of the gzip file
   * @param tarballSha256 its SHA-256, lower-case hex
   * @param jarOffset position of the jar's first byte in the uncompressed tar stream
   * @param jarSize bytes of the jar
   * @param jarSha256 the jar's SHA-256, lower-case hex
   */
  record Contents(
      String version,
      long tarballSize,
      String tarballSha256,
      long jarOffset,
      long jarSize,
      String jarSha256) {}

  private final Resource resource;
  private volatile Optional<Contents> contents;

  AgentTarball(Resource resource) {
    this.resource = resource;
  }

  /** The contents, read at the first call; empty without a usable tarball. */
  Optional<Contents> contents() {
    Optional<Contents> c = contents;
    if (c == null) {
      synchronized (this) {
        c = contents;
        if (c == null) {
          c = read();
          contents = c;
        }
      }
    }
    return c;
  }

  /** Writes the gzip file. */
  void copyTarball(OutputStream out) throws IOException {
    try (InputStream in = resource.getInputStream()) {
      in.transferTo(out);
    }
  }

  /** Writes the jar of the tarball. */
  void copyJar(Contents c, OutputStream out) throws IOException {
    try (InputStream in = new GZIPInputStream(resource.getInputStream(), 64 * 1024)) {
      in.skipNBytes(c.jarOffset());
      long left = c.jarSize();
      byte[] buffer = new byte[64 * 1024];
      while (left > 0) {
        int n = in.read(buffer, 0, (int) Math.min(buffer.length, left));
        if (n < 0) {
          throw new EOFException("The agent tarball ends inside its jar");
        }
        out.write(buffer, 0, n);
        left -= n;
      }
    }
  }

  private Optional<Contents> read() {
    if (!resource.exists()) {
      LOG.info(
          "No agent tarball in this server build: /downloads/argos-agent.tar.gz answers 404"
              + " (a boot jar or image built by Gradle carries it)");
      return Optional.empty();
    }
    MessageDigest tarballDigest = sha256();
    try (CountingInputStream counted =
            new CountingInputStream(
                new DigestInputStream(resource.getInputStream(), tarballDigest));
        InputStream tar = new GZIPInputStream(counted, 64 * 1024)) {
      Jar jar = scan(tar);
      // The rest of the tar stream, then of the gzip file (its trailer): both count for the size
      // and the digest of the file.
      tar.transferTo(OutputStream.nullOutputStream());
      counted.transferTo(OutputStream.nullOutputStream());
      if (jar == null) {
        LOG.warn(
            "The agent tarball holds no argos-agent/argos-agent-<version>.jar: no agent download");
        return Optional.empty();
      }
      return Optional.of(
          new Contents(
              jar.version(),
              counted.count(),
              HexFormat.of().formatHex(tarballDigest.digest()),
              jar.offset(),
              jar.size(),
              jar.sha256()));
    } catch (IOException e) {
      LOG.warn(
          "The agent tarball cannot be read ({}): no agent download", e.getClass().getSimpleName());
      return Optional.empty();
    }
  }

  private record Jar(String version, long offset, long size, String sha256) {}

  /** Reads tar headers up to the jar entry, whose bytes it hashes; null when there is none. */
  private static Jar scan(InputStream tar) throws IOException {
    byte[] header = new byte[BLOCK];
    long position = 0;
    String longName = null;
    while (true) {
      if (!readBlock(tar, header)) {
        return null;
      }
      position += BLOCK;
      if (allZero(header)) {
        return null;
      }
      String name = longName != null ? longName : name(header);
      longName = null;
      long size = octal(header, 124, 12);
      byte type = header[156];
      long padded = (size + BLOCK - 1) / BLOCK * BLOCK;
      if (type == 'L') {
        byte[] data = tar.readNBytes((int) Math.min(size, 4096));
        if (data.length < Math.min(size, 4096)) {
          throw new EOFException("The agent tarball ends inside a long name");
        }
        tar.skipNBytes(padded - data.length);
        position += padded;
        longName = cString(data, 0, data.length);
        continue;
      }
      Matcher m = JAR_ENTRY.matcher(name);
      if ((type == '0' || type == 0) && m.matches()) {
        MessageDigest digest = sha256();
        long left = size;
        byte[] buffer = new byte[64 * 1024];
        while (left > 0) {
          int n = tar.read(buffer, 0, (int) Math.min(buffer.length, left));
          if (n < 0) {
            throw new EOFException("The agent tarball ends inside its jar");
          }
          digest.update(buffer, 0, n);
          left -= n;
        }
        tar.skipNBytes(padded - size);
        return new Jar(m.group(1), position, size, HexFormat.of().formatHex(digest.digest()));
      }
      tar.skipNBytes(padded);
      position += padded;
    }
  }

  private static boolean readBlock(InputStream in, byte[] block) throws IOException {
    int n = in.readNBytes(block, 0, BLOCK);
    if (n == 0) {
      return false;
    }
    if (n < BLOCK) {
      throw new EOFException("The agent tarball ends inside a header");
    }
    return true;
  }

  private static boolean allZero(byte[] block) {
    for (byte b : block) {
      if (b != 0) {
        return false;
      }
    }
    return true;
  }

  /** The entry name: the ustar prefix (when there is one) and the name field. */
  private static String name(byte[] header) {
    String name = cString(header, 0, 100);
    String magic = new String(header, 257, 5, StandardCharsets.US_ASCII);
    if ("ustar".equals(magic)) {
      String prefix = cString(header, 345, 155);
      if (!prefix.isEmpty()) {
        return prefix + "/" + name;
      }
    }
    return name;
  }

  private static String cString(byte[] b, int offset, int length) {
    int end = offset;
    while (end < offset + length && b[end] != 0) {
      end++;
    }
    return new String(b, offset, end - offset, StandardCharsets.UTF_8);
  }

  private static long octal(byte[] b, int offset, int length) throws IOException {
    long value = 0;
    int i = offset;
    int end = offset + length;
    while (i < end && (b[i] == ' ' || b[i] == 0)) {
      i++;
    }
    for (; i < end && b[i] != 0 && b[i] != ' '; i++) {
      if (b[i] < '0' || b[i] > '7') {
        throw new IOException("The agent tarball has a header that is not ustar");
      }
      value = value * 8 + (b[i] - '0');
    }
    return value;
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is missing from this JDK", e);
    }
  }

  /** Counts the bytes read through it. */
  private static final class CountingInputStream extends FilterInputStream {

    private long count;

    CountingInputStream(InputStream in) {
      super(in);
    }

    long count() {
      return count;
    }

    @Override
    public int read() throws IOException {
      int b = super.read();
      if (b >= 0) {
        count++;
      }
      return b;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      int n = super.read(b, off, len);
      if (n > 0) {
        count += n;
      }
      return n;
    }

    @Override
    public long skip(long n) throws IOException {
      long skipped = super.skip(n);
      count += skipped;
      return skipped;
    }
  }
}
