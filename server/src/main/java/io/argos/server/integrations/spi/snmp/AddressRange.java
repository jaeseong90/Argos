/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.snmp;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Objects;

/**
 * An IPv4 or IPv6 prefix ({@code 10.1.0.0/16}, {@code 2001:db8::/48}): credential scopes and
 * discovery ranges (docs/24 sections 3.3 and 7). Parses address literals only, never a host name.
 *
 * @param network the network address (host bits cleared)
 * @param prefixLength 0 to 32 (IPv4) or 128 (IPv6)
 */
public record AddressRange(InetAddress network, int prefixLength) {

  /** Clears the host bits and checks the prefix length. */
  public AddressRange {
    Objects.requireNonNull(network, "network");
    int bits = network.getAddress().length * 8;
    if (prefixLength < 0 || prefixLength > bits) {
      throw new IllegalArgumentException("invalid prefix length");
    }
    network = mask(network, prefixLength);
  }

  /**
   * Parses {@code a.b.c.d/n}, {@code x:y::/n} or a single address (a /32 or /128).
   *
   * @throws IllegalArgumentException for a host name or an invalid text
   */
  public static AddressRange parse(String text) {
    if (text == null || text.isBlank() || text.length() > 64) {
      throw new IllegalArgumentException("invalid address range");
    }
    String t = text.strip();
    int slash = t.indexOf('/');
    String address = slash < 0 ? t : t.substring(0, slash);
    InetAddress a = literal(address);
    int bits = a.getAddress().length * 8;
    int prefix = bits;
    if (slash >= 0) {
      String p = t.substring(slash + 1);
      if (p.isEmpty() || p.length() > 3 || !p.chars().allMatch(Character::isDigit)) {
        throw new IllegalArgumentException("invalid prefix length");
      }
      prefix = Integer.parseInt(p);
    }
    return new AddressRange(a, prefix);
  }

  /**
   * An IP address literal (dotted IPv4 or IPv6, an IPv6 zone is rejected); never a DNS lookup.
   *
   * @throws IllegalArgumentException for anything else
   */
  public static InetAddress literal(String text) {
    if (text == null) {
      throw new IllegalArgumentException("invalid address");
    }
    String t = text.strip();
    if (t.startsWith("[") && t.endsWith("]")) {
      t = t.substring(1, t.length() - 1);
    }
    boolean v4 = isDottedQuad(t);
    boolean v6 = !v4 && t.indexOf(':') >= 0 && t.chars().allMatch(AddressRange::isV6Char);
    if (!v4 && !v6) {
      throw new IllegalArgumentException("not an IP address literal");
    }
    try {
      // A literal of these characters never triggers a lookup.
      return InetAddress.getByName(t);
    } catch (UnknownHostException e) {
      throw new IllegalArgumentException("not an IP address literal", e);
    }
  }

  private static boolean isDottedQuad(String t) {
    String[] parts = t.split("\\.", -1);
    if (parts.length != 4) {
      return false;
    }
    for (String p : parts) {
      if (p.isEmpty() || p.length() > 3 || !p.chars().allMatch(Character::isDigit)) {
        return false;
      }
      if (Integer.parseInt(p) > 255 || (p.length() > 1 && p.charAt(0) == '0')) {
        return false;
      }
    }
    return true;
  }

  private static boolean isV6Char(int c) {
    return (c >= '0' && c <= '9')
        || (c >= 'a' && c <= 'f')
        || (c >= 'A' && c <= 'F')
        || c == ':'
        || c == '.';
  }

  /** Whether {@code address} is in this range (an IPv4 address is never in an IPv6 range). */
  public boolean contains(InetAddress address) {
    byte[] a = address.getAddress();
    byte[] n = network.getAddress();
    if (a.length != n.length) {
      return false;
    }
    return mask(address, prefixLength).equals(network);
  }

  /** Whether every address of {@code other} is in this range. */
  public boolean covers(AddressRange other) {
    return other.prefixLength >= prefixLength && contains(other.network);
  }

  /** Number of addresses (saturates at {@link Long#MAX_VALUE}). */
  public long size() {
    int hostBits = network.getAddress().length * 8 - prefixLength;
    return hostBits >= 63 ? Long.MAX_VALUE : 1L << hostBits;
  }

  /** Whether this is an IPv4 range. */
  public boolean isIpv4() {
    return network.getAddress().length == 4;
  }

  private static InetAddress mask(InetAddress address, int prefix) {
    byte[] b = address.getAddress();
    for (int i = 0; i < b.length; i++) {
      int keep = Math.max(0, Math.min(8, prefix - i * 8));
      b[i] = (byte) (b[i] & (keep == 0 ? 0 : (0xFF << (8 - keep)) & 0xFF));
    }
    try {
      return InetAddress.getByAddress(b);
    } catch (UnknownHostException e) {
      throw new IllegalArgumentException("invalid address", e);
    }
  }

  @Override
  public String toString() {
    return network.getHostAddress() + "/" + prefixLength;
  }
}
