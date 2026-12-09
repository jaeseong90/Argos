/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.snmp;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;

/**
 * A decrypted community or v3 passphrase in memory (SEC-120): {@link #toString()} prints {@code
 * ****}, {@link #destroy()} overwrites it. Holders copy out with {@link #bytes()} only to hand the
 * value to the SNMP engine and then clear their copy.
 */
public final class SecretBytes {

  private final byte[] value;
  private volatile boolean destroyed;

  private SecretBytes(byte[] value) {
    this.value = value;
  }

  /** Wraps a copy of {@code value}. */
  public static SecretBytes of(byte[] value) {
    return new SecretBytes(value.clone());
  }

  /** Wraps the UTF-8 bytes of {@code value}. */
  public static SecretBytes ofUtf8(String value) {
    return new SecretBytes(value.getBytes(StandardCharsets.UTF_8));
  }

  /**
   * A copy of the value (the caller clears it).
   *
   * @throws IllegalStateException after {@link #destroy()}
   */
  public byte[] bytes() {
    if (destroyed) {
      throw new IllegalStateException("secret destroyed");
    }
    return value.clone();
  }

  /** Length in bytes. */
  public int length() {
    return value.length;
  }

  /** Constant-time comparison with {@code other} (trap community check). */
  public boolean matches(byte[] other) {
    return !destroyed && MessageDigest.isEqual(value, other);
  }

  /** Overwrites the value. */
  public void destroy() {
    destroyed = true;
    Arrays.fill(value, (byte) 0);
  }

  /** Whether {@link #destroy()} ran. */
  public boolean isDestroyed() {
    return destroyed;
  }

  /** Never the value. */
  @Override
  public String toString() {
    return "****";
  }
}
