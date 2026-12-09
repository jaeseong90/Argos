/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.trap;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import org.jspecify.annotations.Nullable;

/**
 * The container's default IPv4 gateway (docs/24 section 8.4): Docker rewrites the source of a trap
 * to it for IPv6 publishing, Docker Desktop and senders on the same host. Read once at start from
 * Linux {@code /proc/net/route} (the line with destination 0 and the gateway flag); unknown on
 * other systems.
 */
public final class ContainerGateway {

  /** The route table of Linux. */
  public static final Path PROC_NET_ROUTE = Path.of("/proc/net/route");

  private static final int RTF_GATEWAY = 0x2;

  private ContainerGateway() {}

  /** The gateway in {@code routeFile}, or null when there is none or the file is unreadable. */
  public static @Nullable InetAddress read(Path routeFile) {
    try {
      if (!Files.isRegularFile(routeFile)) {
        return null;
      }
      return parse(Files.readAllLines(routeFile, StandardCharsets.US_ASCII));
    } catch (IOException | RuntimeException e) {
      return null;
    }
  }

  /**
   * The default gateway of {@code /proc/net/route} lines: {@code Iface Destination Gateway Flags
   * ...}, addresses as little-endian hex.
   */
  public static @Nullable InetAddress parse(List<String> lines) {
    for (String line : lines) {
      String[] f = line.trim().split("\\s+", -1);
      if (f.length < 4 || f[0].equals("Iface")) {
        continue;
      }
      try {
        long destination = Long.parseLong(f[1], 16);
        long gateway = Long.parseLong(f[2], 16);
        int flags = Integer.parseInt(f[3].toLowerCase(Locale.ROOT), 16);
        if (destination == 0 && gateway != 0 && (flags & RTF_GATEWAY) != 0) {
          byte[] a = {
            (byte) gateway, (byte) (gateway >>> 8), (byte) (gateway >>> 16), (byte) (gateway >>> 24)
          };
          return InetAddress.getByAddress(a);
        }
      } catch (NumberFormatException | UnknownHostException e) {
        // not a route line
      }
    }
    return null;
  }
}
