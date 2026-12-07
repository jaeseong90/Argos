/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * A CA bundle an operator uploads for a target (PM update of C-295 (4); the AWS RDS bundle {@code
 * global-bundle.pem} is the usual one): PEM {@code CERTIFICATE} blocks only, 1 to {@value
 * #MAX_CERTIFICATES} certificates, at most {@value #MAX_BYTES} bytes. With a bundle, verification
 * trusts only its certificates (not the JVM trust store). Certificates are public: the bundle is
 * stored as text, not encrypted; a change of it still counts as a change of destination (SEC-100
 * (2)), because a different CA can vouch for a different server.
 *
 * @param pem the normalised PEM (one block per certificate, LF line ends)
 * @param certificates the parsed certificates in bundle order
 * @param sha256 the SHA-256 of {@link #pem} (lower-case hex)
 */
public record CaBundle(String pem, List<X509Certificate> certificates, String sha256) {

  /** Largest bundle (the AWS global bundle is about 170 KB). */
  public static final int MAX_BYTES = 1024 * 1024;

  /** Most certificates. */
  public static final int MAX_CERTIFICATES = 500;

  private static final Pattern BLOCK =
      Pattern.compile("-----BEGIN ([A-Z0-9 ]+)-----([^-]*)-----END \\1-----");

  /** Copies the list. */
  public CaBundle {
    certificates = List.copyOf(certificates);
  }

  /**
   * Parses a bundle.
   *
   * @throws TargetRules.Invalid ({@code ca_bundle}) for anything but 1 to 500 valid certificates
   */
  public static CaBundle parse(String text) {
    if (text.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
      throw new TargetRules.Invalid("ca_bundle", "too_large");
    }
    CertificateFactory factory;
    try {
      factory = CertificateFactory.getInstance("X.509");
    } catch (CertificateException e) {
      throw new IllegalStateException(e);
    }
    Matcher m = BLOCK.matcher(text);
    List<X509Certificate> certs = new ArrayList<>();
    StringBuilder pem = new StringBuilder();
    while (m.find()) {
      if (!"CERTIFICATE".equals(m.group(1))) {
        // A private key or anything else has no place in a trust bundle.
        throw new TargetRules.Invalid("ca_bundle", "not_certificates");
      }
      if (certs.size() >= MAX_CERTIFICATES) {
        throw new TargetRules.Invalid("ca_bundle", "too_many_certificates");
      }
      String base64 = m.group(2).replaceAll("\\s", "");
      byte[] der;
      try {
        der = Base64.getDecoder().decode(base64);
        certs.add((X509Certificate) factory.generateCertificate(new ByteArrayInputStream(der)));
      } catch (IllegalArgumentException | CertificateException | ClassCastException e) {
        throw new TargetRules.Invalid("ca_bundle", "invalid_certificate");
      }
      pem.append("-----BEGIN CERTIFICATE-----\n")
          .append(Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(der))
          .append("\n-----END CERTIFICATE-----\n");
    }
    if (certs.isEmpty()) {
      throw new TargetRules.Invalid("ca_bundle", "no_certificates");
    }
    String normalised = pem.toString();
    return new CaBundle(normalised, certs, sha256(normalised));
  }

  /** The bundle of a stored text, or null for null or blank. */
  public static @Nullable CaBundle ofStored(@Nullable String text) {
    return text == null || text.isBlank() ? null : parse(text);
  }

  /** The earliest end of validity among the certificates. */
  public Instant earliestExpiry() {
    return certificates.stream()
        .map(c -> c.getNotAfter().toInstant())
        .min(Instant::compareTo)
        .orElseThrow();
  }

  /** The subjects of the first {@code n} certificates (RFC 2253, text only). */
  public List<String> subjects(int n) {
    return certificates.stream().limit(n).map(c -> c.getSubjectX500Principal().getName()).toList();
  }

  private static String sha256(String text) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  @Override
  public String toString() {
    return "CaBundle[" + certificates.size() + " certificates, sha256=" + sha256 + "]";
  }
}
