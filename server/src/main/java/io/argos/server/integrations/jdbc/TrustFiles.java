/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.jdbc;

import io.argos.server.integrations.CaBundle;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * The files of the uploaded CA bundles (PM update of C-295 (4)): JDBC drivers read a trust store
 * from a file (pgjdbc {@code sslrootcert} as PEM; mssql-jdbc, Connector/J and ojdbc as a key
 * store), so each target's bundle is written to {@code <work-dir>/trust/<target id>-<digest>.pem}
 * and {@code .p12} before a connection that uses it. The directory is 0700 and the files 0600 on
 * POSIX; the PKCS#12 password protects nothing secret (the certificates are public) and is the
 * constant {@value #STORE_PASSWORD}. Files of deleted targets and of replaced bundles are removed
 * by {@link #retain}.
 */
public final class TrustFiles {

  /** The password of the PKCS#12 trust stores (public certificates only). */
  public static final String STORE_PASSWORD = "argos-trust";

  /**
   * The trust store of one bundle.
   *
   * @param pem the PEM file
   * @param pkcs12 the PKCS#12 file
   * @param password its password
   */
  public record Trust(Path pem, Path pkcs12, String password) {}

  private final Path directory;

  /** The trust files under {@code workDir/trust}. */
  public TrustFiles(Path workDir) {
    this.directory = Objects.requireNonNull(workDir, "workDir").resolve("trust");
  }

  /** The directory of the files. */
  public Path directory() {
    return directory;
  }

  /**
   * The files of a target's bundle, written when they do not exist yet.
   *
   * @throws IOException when the directory or a file cannot be written
   */
  public synchronized Trust materialize(UUID targetId, CaBundle bundle) throws IOException {
    ensureDirectory();
    String base = base(targetId, bundle);
    Path pem = directory.resolve(base + ".pem");
    Path p12 = directory.resolve(base + ".p12");
    if (!Files.isRegularFile(pem)) {
      write(pem, bundle.pem().getBytes(StandardCharsets.US_ASCII));
    }
    if (!Files.isRegularFile(p12)) {
      write(p12, pkcs12(bundle.certificates()));
    }
    return new Trust(pem, p12, STORE_PASSWORD);
  }

  /**
   * Deletes every file whose base name ({@link #base}) is not in {@code currentBases}: deleted
   * targets, replaced or removed bundles.
   */
  public synchronized void retain(Set<String> currentBases) {
    if (!Files.isDirectory(directory)) {
      return;
    }
    try (DirectoryStream<Path> files = Files.newDirectoryStream(directory)) {
      for (Path f : files) {
        String name = f.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String base = dot < 0 ? name : name.substring(0, dot);
        if (!currentBases.contains(base)) {
          Files.deleteIfExists(f);
        }
      }
    } catch (IOException e) {
      // the next retain tries again
    }
  }

  /** Deletes the files of one base name (the transient bundle of a dry connection test). */
  public synchronized void delete(String base) {
    try {
      Files.deleteIfExists(directory.resolve(base + ".pem"));
      Files.deleteIfExists(directory.resolve(base + ".p12"));
    } catch (IOException e) {
      // the next retain removes them
    }
  }

  /** The base name of a target's bundle files ({@link #retain}). */
  public static String base(UUID targetId, CaBundle bundle) {
    return targetId + "-" + bundle.sha256().substring(0, 16);
  }

  private void ensureDirectory() throws IOException {
    if (!Files.isDirectory(directory)) {
      Files.createDirectories(directory);
    }
    PosixFileAttributeView view =
        Files.getFileAttributeView(directory, PosixFileAttributeView.class);
    if (view != null) {
      view.setPermissions(PosixFilePermissions.fromString("rwx------"));
    }
  }

  private void write(Path target, byte[] content) throws IOException {
    Path tmp = Files.createTempFile(directory, ".trust", ".tmp");
    try {
      PosixFileAttributeView view = Files.getFileAttributeView(tmp, PosixFileAttributeView.class);
      if (view != null) {
        view.setPermissions(PosixFilePermissions.fromString("rw-------"));
      }
      try (OutputStream out = Files.newOutputStream(tmp)) {
        out.write(content);
      }
      Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    } finally {
      Files.deleteIfExists(tmp);
    }
  }

  private static byte[] pkcs12(List<X509Certificate> certificates) throws IOException {
    try {
      KeyStore store = KeyStore.getInstance("PKCS12");
      store.load(null, null);
      int i = 0;
      for (X509Certificate c : certificates) {
        store.setCertificateEntry("ca-" + i++, c);
      }
      java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
      store.store(out, STORE_PASSWORD.toCharArray());
      return out.toByteArray();
    } catch (GeneralSecurityException e) {
      throw new IOException("cannot build the trust store: " + e.getClass().getSimpleName(), e);
    }
  }
}
