/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.device;

import io.argos.server.integrations.spi.snmp.AddressRange;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Address and identity rules of network devices (docs/24 sections 3.5, 5.6, SEC-122): IP literals
 * only (never a DNS lookup), no loopback, link-local, unspecified, multicast, broadcast or reserved
 * address, and the device identity {@code <namespace>/<address>[:port]} with IPv6 in RFC 5952 form.
 * Loopback is allowed only with the development-build key {@code argos.testing.ndm-allow-loopback}
 * (tests use in-JVM fake agents on 127.0.0.1).
 */
public final class AddressRules {

  /** Namespaces. */
  public static final Pattern NAMESPACE = Pattern.compile("[a-z0-9][a-z0-9_.-]{0,63}");

  /** The default namespace. */
  public static final String DEFAULT_NAMESPACE = "default";

  private static final List<AddressRange> BLOCKED =
      List.of(
          AddressRange.parse("0.0.0.0/8"),
          AddressRange.parse("169.254.0.0/16"),
          AddressRange.parse("224.0.0.0/4"),
          AddressRange.parse("240.0.0.0/4"),
          AddressRange.parse("::/128"),
          AddressRange.parse("fe80::/10"),
          AddressRange.parse("ff00::/8"));

  private static final List<AddressRange> LOOPBACK =
      List.of(AddressRange.parse("127.0.0.0/8"), AddressRange.parse("::1/128"));

  private AddressRules() {}

  /**
   * Parses a device address (an IP literal, IPv4-mapped IPv6 is read as IPv4).
   *
   * @throws IllegalArgumentException for a host name or anything else
   */
  public static InetAddress parse(String text) {
    InetAddress a = AddressRange.literal(text);
    if (a instanceof Inet6Address v6) {
      byte[] b = v6.getAddress();
      boolean mapped = true;
      for (int i = 0; i < 10; i++) {
        mapped &= b[i] == 0;
      }
      mapped &= (b[10] & 0xFF) == 0xFF && (b[11] & 0xFF) == 0xFF;
      if (mapped) {
        try {
          return InetAddress.getByAddress(new byte[] {b[12], b[13], b[14], b[15]});
        } catch (java.net.UnknownHostException e) {
          throw new IllegalArgumentException("invalid address", e);
        }
      }
    }
    return a;
  }

  /**
   * Why {@code address} may not be polled ({@code address_blocked}), or null when it may.
   *
   * @param allowLoopback the development-build key is set
   */
  public static @Nullable String blockedReason(InetAddress address, boolean allowLoopback) {
    for (AddressRange r : LOOPBACK) {
      if (r.contains(address)) {
        return allowLoopback ? null : "loopback";
      }
    }
    if (address instanceof Inet4Address && "255.255.255.255".equals(address.getHostAddress())) {
      return "broadcast";
    }
    for (AddressRange r : BLOCKED) {
      if (r.contains(address)) {
        return address.isMulticastAddress() ? "multicast" : "reserved";
      }
    }
    return null;
  }

  /** The namespace, lower case, validated; {@code default} for a blank one. */
  public static String namespace(String text) {
    if (text == null || text.isBlank()) {
      return DEFAULT_NAMESPACE;
    }
    String ns = text.strip().toLowerCase(Locale.ROOT);
    if (!NAMESPACE.matcher(ns).matches()) {
      throw new IllegalArgumentException("namespace must match [a-z0-9][a-z0-9_.-]{0,63}");
    }
    return ns;
  }

  /** RFC 5952 text of an address (IPv4 dotted, IPv6 lower case with the longest zero run as ::). */
  public static String text(InetAddress address) {
    if (address instanceof Inet4Address) {
      return address.getHostAddress();
    }
    byte[] b = address.getAddress();
    int[] groups = new int[8];
    for (int i = 0; i < 8; i++) {
      groups[i] = ((b[2 * i] & 0xFF) << 8) | (b[2 * i + 1] & 0xFF);
    }
    int bestStart = -1;
    int bestLen = 0;
    for (int i = 0; i < 8; ) {
      if (groups[i] != 0) {
        i++;
        continue;
      }
      int j = i;
      while (j < 8 && groups[j] == 0) {
        j++;
      }
      if (j - i > bestLen) {
        bestStart = i;
        bestLen = j - i;
      }
      i = j;
    }
    if (bestLen < 2) {
      bestStart = -1;
    }
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < 8; i++) {
      if (i == bestStart) {
        sb.append("::");
        i += bestLen - 1;
        continue;
      }
      if (sb.length() > 0 && sb.charAt(sb.length() - 1) != ':') {
        sb.append(':');
      }
      sb.append(Integer.toHexString(groups[i]));
    }
    return sb.toString();
  }

  /**
   * The identity key of a device (docs/24 section 5.6): {@code <namespace>/<address>} plus {@code
   * :<port>} when the port is not 161; IPv6 in brackets when a port follows.
   */
  public static String identity(String namespace, InetAddress address, int port) {
    String a = text(address);
    if (port == 161) {
      return namespace + "/" + a;
    }
    return namespace + "/" + (address instanceof Inet6Address ? "[" + a + "]" : a) + ":" + port;
  }

  /** The identity of an interface: {@code <device identity>#<basis>}. */
  public static String interfaceIdentity(String deviceIdentity, String basis) {
    return deviceIdentity + "#" + basis;
  }
}
