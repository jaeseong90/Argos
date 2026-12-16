/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.enrollment;

import io.argos.server.auth.Sensitive;
import io.argos.server.collector.api.TokenHash;
import java.security.SecureRandom;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The enrollment code format (docs/27 section 3.3.14, ADR-0011 C-346, SEC-147): {@value #PREFIX}
 * followed by {@value #RANDOM_CHARS} characters of the RFC 4648 base32 alphabet ({@code A-Z},
 * {@code 2-7}), 160 random bits from {@link SecureRandom}. Only the SHA-256 hex and the first
 * {@value #DISPLAY_PREFIX_LENGTH} characters are stored.
 */
public final class EnrollmentCodes {

  /** The marker of an enrollment code. */
  public static final String PREFIX = "argos_e_";

  /** Base32 characters after the marker (160 bits). */
  public static final int RANDOM_CHARS = 32;

  /** The length of a code. */
  public static final int LENGTH = PREFIX.length() + RANDOM_CHARS;

  /** The stored, displayed prefix: the marker and 4 characters. */
  public static final int DISPLAY_PREFIX_LENGTH = 12;

  /** What output shows instead of a code. */
  public static final String MASKED = "argos_e_****";

  private static final char[] ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567".toCharArray();
  private static final Pattern FORMAT = Pattern.compile("argos_e_[A-Z2-7]{32}");
  private static final SecureRandom RANDOM = new SecureRandom();

  private EnrollmentCodes() {}

  /** A new random code. */
  public static String generate() {
    byte[] bytes = new byte[RANDOM_CHARS * 5 / 8];
    RANDOM.nextBytes(bytes);
    StringBuilder b = new StringBuilder(LENGTH).append(PREFIX);
    int buffer = 0;
    int bits = 0;
    for (byte value : bytes) {
      buffer = (buffer << 8) | (value & 0xff);
      bits += 8;
      while (bits >= 5) {
        b.append(ALPHABET[(buffer >> (bits - 5)) & 31]);
        bits -= 5;
      }
    }
    return b.toString();
  }

  /** Whether {@code code} has the format of an enrollment code; null does not. */
  public static boolean isWellFormed(@Sensitive @Nullable String code) {
    return code != null && code.length() == LENGTH && FORMAT.matcher(code).matches();
  }

  /** The SHA-256 of a code. */
  public static TokenHash hash(@Sensitive String code) {
    return TokenHash.of(code);
  }

  /** The display prefix of a well-formed code, else {@value #MASKED}. */
  public static String displayPrefix(@Sensitive @Nullable String code) {
    return isWellFormed(code) ? code.substring(0, DISPLAY_PREFIX_LENGTH) : MASKED;
  }
}
