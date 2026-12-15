/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.logs;

import io.argos.server.session.api.IpMode;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Text helpers of the host log parsers (ADR-0011 C-340): address masking by the server's IP mode
 * (IPv4 and IPv6, which the log component's IPv4 rule does not cover), query value masking of
 * request targets and bounded, control-character-free attribute values. Linear patterns only;
 * nothing here resolves a name (no network). Stateless.
 */
final class LogText {

  /** The replacement of a masked query value (the log component's secret mask). */
  static final String MASK = "****";

  /** The text of an address under {@link IpMode#OFF}. */
  static final String NO_IP = "<ip>";

  private static final Pattern IPV4 =
      Pattern.compile("(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})");

  private static final Pattern IPV6 = Pattern.compile("[0-9A-Fa-f:.]{2,45}");

  private static final Pattern PORT = Pattern.compile("[0-9]{1,5}");

  private LogText() {}

  /**
   * One address as the IP mode allows: {@code full} unchanged, {@code masked} the last IPv4 octet
   * zeroed or the IPv6 address cut to its first 48 bits, {@code off} {@value #NO_IP}. A {@code
   * host:port} or {@code [v6]:port} keeps its port; text that is no address stays as it is.
   */
  static String ip(String raw, IpMode mode) {
    String s = raw.strip();
    if (s.isEmpty() || "-".equals(s)) {
      return s;
    }
    String address = s;
    String suffix = "";
    boolean bracket = false;
    if (s.startsWith("[")) {
      int close = s.indexOf(']');
      if (close > 0) {
        address = s.substring(1, close);
        suffix = s.substring(close + 1);
        bracket = true;
      }
    } else {
      int colon = s.indexOf(':');
      if (colon > 0
          && colon == s.lastIndexOf(':')
          && PORT.matcher(s.substring(colon + 1)).matches()) {
        address = s.substring(0, colon);
        suffix = s.substring(colon);
      }
    }
    String masked = maskAddress(address, mode);
    if (masked == null) {
      return s;
    }
    return (bracket ? "[" + masked + "]" : masked) + suffix;
  }

  /**
   * A list of addresses ({@code X-Forwarded-For}, {@code $upstream_addr} with {@code ,} and {@code
   * :} separators) with each address masked by {@link #ip}.
   */
  static String ipList(String raw, IpMode mode) {
    if (mode == IpMode.FULL) {
      return raw;
    }
    StringBuilder out = new StringBuilder(raw.length());
    int i = 0;
    while (i < raw.length()) {
      char c = raw.charAt(i);
      if (c == ',' || c == ' ') {
        out.append(c);
        i++;
        continue;
      }
      if (c == ':' && (i + 1 >= raw.length() || raw.charAt(i + 1) == ' ')) {
        // the " : " separator of an internal redirect in $upstream_addr
        out.append(c);
        i++;
        continue;
      }
      int end = i;
      while (end < raw.length() && raw.charAt(end) != ',' && raw.charAt(end) != ' ') {
        end++;
      }
      out.append(ip(raw.substring(i, end), mode));
      i = end;
    }
    return out.toString();
  }

  private static @Nullable String maskAddress(String address, IpMode mode) {
    Matcher v4 = IPV4.matcher(address);
    if (v4.matches()) {
      return switch (mode) {
        case FULL -> address;
        case MASKED -> v4.group(1) + "." + v4.group(2) + "." + v4.group(3) + ".0";
        case OFF -> NO_IP;
      };
    }
    if (address.indexOf(':') >= 0 && IPV6.matcher(address).matches()) {
      return switch (mode) {
        case FULL -> address;
        case MASKED -> maskIpv6(address);
        case OFF -> NO_IP;
      };
    }
    return null;
  }

  /** The first 48 bits of an IPv6 address ({@code 2001:db8:1::}), a mapped IPv4 as IPv4. */
  static String maskIpv6(String address) {
    String a = address.toLowerCase(Locale.ROOT);
    int lastColon = a.lastIndexOf(':');
    String tail = a.substring(lastColon + 1);
    if (tail.indexOf('.') >= 0) {
      Matcher v4 = IPV4.matcher(tail);
      return v4.matches() ? v4.group(1) + "." + v4.group(2) + "." + v4.group(3) + ".0" : NO_IP;
    }
    String[] groups = new String[8];
    String[] halves = a.split("::", -1);
    if (halves.length > 2) {
      return NO_IP;
    }
    String[] head = halves[0].isEmpty() ? new String[0] : halves[0].split(":", -1);
    String[] rest =
        halves.length == 2 && !halves[1].isEmpty() ? halves[1].split(":", -1) : new String[0];
    if (head.length + rest.length > 8 || (halves.length == 1 && head.length != 8)) {
      return NO_IP;
    }
    for (int i = 0; i < 8; i++) {
      groups[i] = "0";
    }
    for (int i = 0; i < head.length; i++) {
      groups[i] = head[i];
    }
    for (int i = 0; i < rest.length; i++) {
      groups[8 - rest.length + i] = rest[i];
    }
    StringBuilder out = new StringBuilder();
    for (int i = 0; i < 3; i++) {
      String g = groups[i].replaceFirst("^0+(?=.)", "");
      if (g.isEmpty() || g.length() > 4) {
        return NO_IP;
      }
      out.append(g).append(':');
    }
    return out.append(':').toString();
  }

  /** A request target without its query and fragment. */
  static String path(String target) {
    int cut = target.length();
    int q = target.indexOf('?');
    int h = target.indexOf('#');
    if (q >= 0) {
      cut = q;
    }
    if (h >= 0 && h < cut) {
      cut = h;
    }
    return target.substring(0, cut);
  }

  /**
   * A request target with every query value replaced by {@value #MASK} (the keys stay, so the
   * request is still recognisable); the fragment is dropped.
   */
  static String maskQuery(String target) {
    int q = target.indexOf('?');
    if (q < 0) {
      return path(target);
    }
    String query = target.substring(q + 1);
    int h = query.indexOf('#');
    if (h >= 0) {
      query = query.substring(0, h);
    }
    StringBuilder out = new StringBuilder(target.length()).append(target, 0, q).append('?');
    String[] pairs = query.split("&", -1);
    for (int i = 0; i < pairs.length; i++) {
      if (i > 0) {
        out.append('&');
      }
      String pair = pairs[i];
      int eq = pair.indexOf('=');
      if (eq >= 0) {
        out.append(pair, 0, eq + 1).append(MASK);
      } else if (!pair.isEmpty()) {
        out.append(MASK);
      }
    }
    return out.toString();
  }

  /**
   * A URL ({@code $http_referer}, an nginx upstream) without its query and fragment, with a user
   * part dropped and an address host masked.
   */
  static String url(String url, IpMode mode) {
    String u = path(url);
    int scheme = u.indexOf("://");
    if (scheme < 0) {
      return u;
    }
    int hostStart = scheme + 3;
    int slash = u.indexOf('/', hostStart);
    String authority = slash < 0 ? u.substring(hostStart) : u.substring(hostStart, slash);
    int at = authority.lastIndexOf('@');
    if (at >= 0) {
      authority = authority.substring(at + 1);
    }
    return u.substring(0, hostStart) + ip(authority, mode) + (slash < 0 ? "" : u.substring(slash));
  }

  /**
   * {@code s} without control characters (a line break or tab becomes a space), cut to {@code max}.
   */
  static String value(@Nullable String s, int max) {
    if (s == null) {
      return "";
    }
    int n = Math.min(s.length(), max);
    StringBuilder out = new StringBuilder(n);
    for (int i = 0; i < n; i++) {
      char c = s.charAt(i);
      out.append(Character.isISOControl(c) ? ' ' : c);
    }
    return out.toString().strip();
  }
}
