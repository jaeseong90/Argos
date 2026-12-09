/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.dbm.text;

import java.util.Locale;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * The operational identifiers of Database Monitoring (docs/21 section 6, 02 data classification):
 * the client address of a session follows the server's IP collection mode ({@code off}: not kept,
 * {@code masked}: the last octet of IPv4 and the last 80 bits of IPv6 zeroed, a host name kept
 * without its port, {@code full}: kept without its port); a setting whose name says it holds a
 * secret keeps {@link #SECRET} instead of its value. Names, users and programs are bounded in
 * length and stripped of control characters.
 */
public final class Identifiers {

  /** The stored value of a secret setting. */
  public static final String SECRET = "****";

  /** The longest identifier kept (user, program, database, wait event). */
  public static final int MAX_IDENTIFIER = 256;

  private static final Set<String> SECRET_WORDS =
      Set.of(
          "password",
          "passwd",
          "pwd",
          "pass",
          "secret",
          "secrets",
          "token",
          "credential",
          "credentials",
          "passphrase",
          "apikey");

  private Identifiers() {}

  /**
   * The client address as kept under {@code ipMode} ({@code off}, {@code masked}, {@code full}).
   *
   * @param raw the address as the database reports it (an IP, {@code host:port}, {@code [v6]:port},
   *     a host name), or null
   */
  public static String clientAddress(@Nullable String raw, String ipMode) {
    if (raw == null || raw.isBlank() || "off".equals(ipMode)) {
      return "";
    }
    String address = withoutPort(raw.strip());
    if (address.length() > MAX_IDENTIFIER) {
      address = address.substring(0, MAX_IDENTIFIER);
    }
    if ("full".equals(ipMode)) {
      return clean(address);
    }
    int[] v4 = ipv4(address);
    if (v4 != null) {
      return v4[0] + "." + v4[1] + "." + v4[2] + ".0";
    }
    if (address.indexOf(':') >= 0) {
      String masked = maskIpv6(address);
      return masked == null ? "" : masked;
    }
    return clean(address);
  }

  private static String withoutPort(String a) {
    if (a.startsWith("[")) {
      int close = a.indexOf(']');
      return close > 0 ? a.substring(1, close) : a;
    }
    int colon = a.indexOf(':');
    if (colon > 0 && colon == a.lastIndexOf(':')) {
      // host:port or a.b.c.d:port (an IPv6 address has more than one colon).
      return a.substring(0, colon);
    }
    return a;
  }

  private static int @Nullable [] ipv4(String a) {
    String[] parts = a.split("\\.", -1);
    if (parts.length != 4) {
      return null;
    }
    int[] out = new int[4];
    for (int i = 0; i < 4; i++) {
      String p = parts[i];
      if (p.isEmpty() || p.length() > 3) {
        return null;
      }
      for (int j = 0; j < p.length(); j++) {
        if (p.charAt(j) < '0' || p.charAt(j) > '9') {
          return null;
        }
      }
      out[i] = Integer.parseInt(p);
      if (out[i] > 255) {
        return null;
      }
    }
    return out;
  }

  /** The first 48 bits of an IPv6 address, the rest zero, in compressed form; null if not one. */
  static @Nullable String maskIpv6(String a) {
    int percent = a.indexOf('%');
    String address = percent >= 0 ? a.substring(0, percent) : a;
    int[] groups = new int[8];
    String[] halves = address.split("::", -1);
    if (halves.length > 2) {
      return null;
    }
    String[] head = halves[0].isEmpty() ? new String[0] : halves[0].split(":", -1);
    String[] tail =
        halves.length == 2 && !halves[1].isEmpty() ? halves[1].split(":", -1) : new String[0];
    if (halves.length == 1 && head.length != 8) {
      // An embedded IPv4 tail or a malformed address: keep the first three groups if readable.
      if (head.length < 3) {
        return null;
      }
    }
    if (head.length + tail.length > 8) {
      return null;
    }
    try {
      for (int i = 0; i < head.length && i < 8; i++) {
        groups[i] = parseGroup(head[i]);
      }
      for (int i = 0; i < tail.length; i++) {
        groups[8 - tail.length + i] = parseGroup(tail[i]);
      }
    } catch (NumberFormatException e) {
      return null;
    }
    return String.format(Locale.ROOT, "%x:%x:%x::", groups[0], groups[1], groups[2]);
  }

  private static int parseGroup(String g) {
    if (g.isEmpty() || g.length() > 4) {
      if (g.indexOf('.') >= 0) {
        return 0;
      }
      throw new NumberFormatException("group");
    }
    return Integer.parseInt(g, 16);
  }

  /**
   * An identifier (user, program, database, wait event) as kept: control characters removed, at
   * most {@link #MAX_IDENTIFIER} characters; empty for null.
   */
  public static String clean(@Nullable String value) {
    if (value == null) {
      return "";
    }
    StringBuilder out = new StringBuilder(Math.min(value.length(), MAX_IDENTIFIER));
    for (int i = 0; i < value.length() && out.length() < MAX_IDENTIFIER; i++) {
      char c = value.charAt(i);
      if (!Character.isISOControl(c)) {
        out.append(c);
      }
    }
    return out.toString().strip();
  }

  /** Whether a setting's name says that it holds a secret. */
  public static boolean secretSetting(String name) {
    String lower = name.toLowerCase(Locale.ROOT);
    int start = -1;
    for (int i = 0; i <= lower.length(); i++) {
      char c = i < lower.length() ? lower.charAt(i) : ' ';
      boolean word = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9');
      if (word && start < 0) {
        start = i;
      } else if (!word && start >= 0) {
        if (SECRET_WORDS.contains(lower.substring(start, i))) {
          return true;
        }
        start = -1;
      }
    }
    return lower.endsWith("_key")
        || lower.endsWith(".key")
        || lower.contains("private_key")
        || lower.contains("password")
        || lower.contains("secret");
  }
}
