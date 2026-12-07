/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations;

import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import java.util.Locale;
import java.util.Optional;

/**
 * How the connection to a monitored database is protected (SEC-100 (4)): {@link #VERIFY_FULL} by
 * default (with the JVM trust store, or the target's uploaded CA bundle such as the AWS RDS
 * bundle). The weaker modes exist for servers with a self-signed certificate, Oracle native network
 * encryption, or no encryption, and show as a warning in the UI.
 */
public enum TlsMode {
  /**
   * TLS; the certificate chain (JVM trust store, or the target's CA bundle) and the host name are
   * verified. The default. For Oracle: the TCPS listener (RDS SSL option, usually port 2484).
   */
  VERIFY_FULL("verify_full", 0),
  /** TLS without certificate verification (encrypted, not authenticated). Not for Oracle. */
  REQUIRE("require", 1),
  /**
   * Oracle native network encryption (Oracle only): no TLS on the JDBC side; the driver requires
   * the server to encrypt and checksum the session (encrypted by the server, not authenticated).
   */
  NATIVE_ENCRYPTION("native_encryption", 1),
  /** No encryption: the login and every result travel in clear text. */
  DISABLE("disable", 2);

  private final String key;
  private final int weakness;

  TlsMode(String key, int weakness) {
    this.key = key;
    this.weakness = weakness;
  }

  /** The stored and API name. */
  public String key() {
    return key;
  }

  /** The mode of a stored or API name. */
  public static Optional<TlsMode> of(String key) {
    String k = key == null ? "" : key.strip().toLowerCase(Locale.ROOT);
    for (TlsMode mode : values()) {
      if (mode.key.equals(k)) {
        return Optional.of(mode);
      }
    }
    return Optional.empty();
  }

  /**
   * Whether the vendor's driver supports the mode: Oracle thin has no "encrypt without
   * verification" switch for TCPS (it would need a trust-all trust store), and native encryption is
   * Oracle's own.
   */
  public boolean supportedBy(Vendor vendor) {
    return switch (this) {
      case VERIFY_FULL, DISABLE -> true;
      case REQUIRE -> vendor != Vendor.ORACLE;
      case NATIVE_ENCRYPTION -> vendor == Vendor.ORACLE;
    };
  }

  /** Whether the connection uses TLS on the JDBC side (a CA bundle applies). */
  public boolean tls() {
    return this == VERIFY_FULL || this == REQUIRE;
  }

  /** Whether this mode protects less than {@code other} (a stored password must be re-entered). */
  public boolean weakerThan(TlsMode other) {
    return weakness > other.weakness
        || (weakness == other.weakness && this != other && weakness > 0);
  }
}
