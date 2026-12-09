/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.snmp;

import java.util.Arrays;

/**
 * A numeric object identifier (docs/24 section 4.1: profiles and trap definitions use numeric OIDs
 * only). Sub-identifiers are unsigned 32-bit values, kept as {@code int} bits; ordering is the SNMP
 * lexicographic order (unsigned). Immutable.
 */
public final class Oid implements Comparable<Oid> {

  /** Most sub-identifiers (RFC 2578 allows 128). */
  public static final int MAX_LENGTH = 128;

  private static final long MAX_SUB_ID = 0xFFFF_FFFFL;

  private final int[] parts;

  private Oid(int[] parts) {
    this.parts = parts;
  }

  /**
   * Parses a dotted numeric OID ({@code 1.3.6.1.2.1.1.3.0}; one leading dot is accepted).
   *
   * @throws IllegalArgumentException for an empty, non-numeric, too long or out-of-range text
   */
  public static Oid parse(String text) {
    if (text == null) {
      throw new IllegalArgumentException("empty OID");
    }
    String t = text.strip();
    if (t.startsWith(".")) {
      t = t.substring(1);
    }
    if (t.isEmpty() || t.length() > MAX_LENGTH * 11) {
      throw new IllegalArgumentException("invalid OID length");
    }
    int[] out = new int[MAX_LENGTH];
    int n = 0;
    long current = -1;
    for (int i = 0; i < t.length(); i++) {
      char c = t.charAt(i);
      if (c >= '0' && c <= '9') {
        current = (current < 0 ? 0 : current * 10) + (c - '0');
        if (current > MAX_SUB_ID) {
          throw new IllegalArgumentException("OID sub-identifier out of range");
        }
      } else if (c == '.') {
        if (current < 0 || n >= MAX_LENGTH) {
          throw new IllegalArgumentException("invalid OID");
        }
        out[n++] = (int) current;
        current = -1;
      } else {
        throw new IllegalArgumentException("OID must be numeric");
      }
    }
    if (current < 0 || n >= MAX_LENGTH) {
      throw new IllegalArgumentException("invalid OID");
    }
    out[n++] = (int) current;
    return new Oid(Arrays.copyOf(out, n));
  }

  /** Whether {@code text} is a valid numeric OID. */
  public static boolean isValid(String text) {
    try {
      parse(text);
      return true;
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  /** An OID of unsigned 32-bit sub-identifiers given as {@code int} bits. */
  public static Oid of(int... parts) {
    if (parts == null || parts.length == 0 || parts.length > MAX_LENGTH) {
      throw new IllegalArgumentException("invalid OID length");
    }
    return new Oid(parts.clone());
  }

  /** Number of sub-identifiers. */
  public int size() {
    return parts.length;
  }

  /** The sub-identifier at {@code index} as an unsigned value. */
  public long get(int index) {
    return Integer.toUnsignedLong(parts[index]);
  }

  /** A copy of the sub-identifiers ({@code int} bits). */
  public int[] toIntArray() {
    return parts.clone();
  }

  /** This OID followed by {@code more}. */
  public Oid append(int... more) {
    if (more.length == 0) {
      return this;
    }
    if (parts.length + more.length > MAX_LENGTH) {
      throw new IllegalArgumentException("OID too long");
    }
    int[] out = Arrays.copyOf(parts, parts.length + more.length);
    System.arraycopy(more, 0, out, parts.length, more.length);
    return new Oid(out);
  }

  /** This OID followed by the sub-identifiers of {@code suffix}. */
  public Oid append(Oid suffix) {
    return append(suffix.parts);
  }

  /** Whether this OID starts with {@code prefix} (an OID starts with itself). */
  public boolean startsWith(Oid prefix) {
    if (prefix.parts.length > parts.length) {
      return false;
    }
    for (int i = 0; i < prefix.parts.length; i++) {
      if (parts[i] != prefix.parts[i]) {
        return false;
      }
    }
    return true;
  }

  /**
   * The part after {@code prefix} (a table row index after its column OID).
   *
   * @throws IllegalArgumentException when this OID does not extend {@code prefix}
   */
  public Oid suffixAfter(Oid prefix) {
    if (!startsWith(prefix) || prefix.parts.length == parts.length) {
      throw new IllegalArgumentException("not a strict prefix");
    }
    return new Oid(Arrays.copyOfRange(parts, prefix.parts.length, parts.length));
  }

  /** The first {@code length} sub-identifiers. */
  public Oid prefix(int length) {
    if (length <= 0 || length > parts.length) {
      throw new IllegalArgumentException("invalid prefix length");
    }
    return length == parts.length ? this : new Oid(Arrays.copyOf(parts, length));
  }

  /** The last sub-identifier as an unsigned value. */
  public long last() {
    return get(parts.length - 1);
  }

  @Override
  public int compareTo(Oid other) {
    int n = Math.min(parts.length, other.parts.length);
    for (int i = 0; i < n; i++) {
      int c = Integer.compareUnsigned(parts[i], other.parts[i]);
      if (c != 0) {
        return c;
      }
    }
    return Integer.compare(parts.length, other.parts.length);
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof Oid other && Arrays.equals(parts, other.parts);
  }

  @Override
  public int hashCode() {
    return Arrays.hashCode(parts);
  }

  /** The dotted form without a leading dot. */
  @Override
  public String toString() {
    StringBuilder sb = new StringBuilder(parts.length * 4);
    for (int i = 0; i < parts.length; i++) {
      if (i > 0) {
        sb.append('.');
      }
      sb.append(Integer.toUnsignedString(parts[i]));
    }
    return sb.toString();
  }
}
