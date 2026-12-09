/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.snmp;

import java.util.Locale;

/**
 * SNMPv3 USM privacy protocols (docs/24 section 3.2). AES-192 and AES-256 have two incompatible key
 * extensions, so each has two names; {@code aes192}, {@code aes256} and 3DES are rejected.
 */
public enum PrivProtocol {
  /** DES-CBC (RFC 3414), weak. */
  DES("des", true, 8),
  /** AES-128-CFB (RFC 3826), the default. */
  AES128("aes128", false, 16),
  /** AES-192 with the Blumenthal key extension (draft-blumenthal-aes-usm). */
  AES192_BLUMENTHAL("aes192-blumenthal", false, 24),
  /** AES-256 with the Blumenthal key extension. */
  AES256_BLUMENTHAL("aes256-blumenthal", false, 32),
  /** AES-192 with the Reeder (Cisco, 3DES-style) key extension. */
  AES192_CISCO("aes192-cisco", false, 24),
  /** AES-256 with the Reeder (Cisco, 3DES-style) key extension. */
  AES256_CISCO("aes256-cisco", false, 32);

  /** The protocol of a new credential. */
  public static final PrivProtocol DEFAULT = AES128;

  private final String key;
  private final boolean weak;
  private final int keyBytes;

  PrivProtocol(String key, boolean weak, int keyBytes) {
    this.key = key;
    this.weak = weak;
    this.keyBytes = keyBytes;
  }

  /** The configuration and API name. */
  public String key() {
    return key;
  }

  /** Whether the UI warns about it. */
  public boolean weak() {
    return weak;
  }

  /** The cipher key length in bytes. */
  public int keyBytes() {
    return keyBytes;
  }

  /**
   * The other key extension of the same key length ({@code aes192-cisco} for {@code
   * aes192-blumenthal}), or this one when there is none (connection test, docs/24 section 3.2).
   */
  public PrivProtocol otherExtension() {
    return switch (this) {
      case AES192_BLUMENTHAL -> AES192_CISCO;
      case AES192_CISCO -> AES192_BLUMENTHAL;
      case AES256_BLUMENTHAL -> AES256_CISCO;
      case AES256_CISCO -> AES256_BLUMENTHAL;
      case DES, AES128 -> this;
    };
  }

  /** The protocol of a configuration name; IllegalArgumentException for an unknown one. */
  public static PrivProtocol of(String key) {
    String k = key == null ? "" : key.strip().toLowerCase(Locale.ROOT);
    for (PrivProtocol p : values()) {
      if (p.key.equals(k)) {
        return p;
      }
    }
    throw new IllegalArgumentException("unknown privacy protocol");
  }
}
