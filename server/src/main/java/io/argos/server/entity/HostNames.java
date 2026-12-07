/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.entity;

import java.util.Locale;
import org.jspecify.annotations.Nullable;

/**
 * Host name rules of the entity catalog (ADR-0011 C-295 (1)): the identity of a {@code host} entity
 * is the host name the agent sent, lower case, without trailing dots. A name that is blank, longer
 * than {@value #MAX_CHARS} characters or holds a character outside a host name, an IPv4 or a
 * bracketed IPv6 address gives no host entity.
 */
public final class HostNames {

  /** Longest host name kept (DNS: 253; the {@code instances.host} column holds 255). */
  public static final int MAX_CHARS = 255;

  private HostNames() {}

  /** The identity of a host entity, or null when {@code host} gives none. */
  public static @Nullable String normalize(@Nullable String host) {
    if (host == null) {
      return null;
    }
    String h = host.strip().toLowerCase(Locale.ROOT);
    while (h.endsWith(".")) {
      h = h.substring(0, h.length() - 1);
    }
    if (h.isEmpty() || h.length() > MAX_CHARS || h.equals("unknown")) {
      return null;
    }
    for (int i = 0; i < h.length(); i++) {
      char c = h.charAt(i);
      boolean ok =
          (c >= 'a' && c <= 'z')
              || (c >= '0' && c <= '9')
              || c == '.'
              || c == '-'
              || c == '_'
              || c == ':'
              || c == '['
              || c == ']';
      if (!ok) {
        return null;
      }
    }
    return h;
  }

  /**
   * Whether a (normalised) host is the machine itself: {@code localhost} (and names under it),
   * {@code 127.0.0.0/8}, {@code ::1} and {@code 0.0.0.0}. A database at such an address runs on the
   * agent's machine, not on one shared server.
   */
  public static boolean isLoopback(String host) {
    String h =
        host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
    return h.equals("localhost")
        || h.endsWith(".localhost")
        || h.equals("localhost.localdomain")
        || h.startsWith("127.")
        || h.equals("::1")
        || h.equals("0:0:0:0:0:0:0:1")
        || h.equals("0.0.0.0");
  }
}
