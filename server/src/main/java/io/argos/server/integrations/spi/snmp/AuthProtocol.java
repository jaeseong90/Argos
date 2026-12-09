/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.snmp;

import java.util.Locale;

/**
 * SNMPv3 USM authentication protocols (docs/24 section 3.2). The configuration names are fixed; an
 * empty or other name is rejected (no silent fall-back to MD5).
 */
public enum AuthProtocol {
  /** HMAC-MD5-96 (RFC 3414), weak. */
  MD5("md5", true),
  /** HMAC-SHA-96 (RFC 3414), weak. */
  SHA1("sha1", true),
  /** HMAC-SHA-224 (RFC 7860). */
  SHA224("sha224", false),
  /** HMAC-SHA-256 (RFC 7860), the default. */
  SHA256("sha256", false),
  /** HMAC-SHA-384 (RFC 7860). */
  SHA384("sha384", false),
  /** HMAC-SHA-512 (RFC 7860). */
  SHA512("sha512", false);

  /** The protocol of a new credential. */
  public static final AuthProtocol DEFAULT = SHA256;

  private final String key;
  private final boolean weak;

  AuthProtocol(String key, boolean weak) {
    this.key = key;
    this.weak = weak;
  }

  /** The configuration and API name. */
  public String key() {
    return key;
  }

  /** Whether the UI warns about it. */
  public boolean weak() {
    return weak;
  }

  /** The protocol of a configuration name; IllegalArgumentException for an unknown one. */
  public static AuthProtocol of(String key) {
    String k = key == null ? "" : key.strip().toLowerCase(Locale.ROOT);
    for (AuthProtocol p : values()) {
      if (p.key.equals(k)) {
        return p;
      }
    }
    throw new IllegalArgumentException("unknown authentication protocol");
  }
}
