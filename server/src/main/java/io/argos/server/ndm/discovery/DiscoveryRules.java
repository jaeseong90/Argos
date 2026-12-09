/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.discovery;

import io.argos.server.integrations.spi.snmp.AddressRange;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;

/**
 * The range rules of network discovery (docs/24 section 7, SEC-122): IPv4 only, each range a /20 or
 * narrower, at most 50 ranges and 65,536 addresses in all, at most 1,000 exclusions, public ranges
 * only with an explicit confirmation; network and broadcast addresses are never probed.
 */
public final class DiscoveryRules {

  /** The widest range: /20 (4,096 addresses). */
  public static final int MIN_PREFIX = 20;

  /** Ranges of one range set at most. */
  public static final int MAX_RANGES = 50;

  /** Addresses of all ranges at most. */
  public static final long MAX_ADDRESSES = 65_536;

  /** Exclusions at most. */
  public static final int MAX_EXCLUDES = 1000;

  /** Probes per second by default. */
  public static final int DEFAULT_PPS = 50;

  /** Probes per second at most. */
  public static final int MAX_PPS = 500;

  private static final List<AddressRange> PRIVATE =
      List.of(
          AddressRange.parse("10.0.0.0/8"),
          AddressRange.parse("172.16.0.0/12"),
          AddressRange.parse("192.168.0.0/16"),
          AddressRange.parse("100.64.0.0/10"));

  private static final List<AddressRange> FORBIDDEN =
      List.of(
          AddressRange.parse("0.0.0.0/8"),
          AddressRange.parse("127.0.0.0/8"),
          AddressRange.parse("169.254.0.0/16"),
          AddressRange.parse("224.0.0.0/4"),
          AddressRange.parse("240.0.0.0/4"));

  private static final AddressRange LOOPBACK = AddressRange.parse("127.0.0.0/8");

  private DiscoveryRules() {}

  /**
   * Why the ranges are not acceptable ({@code field:reason}), or null.
   *
   * @param publicConfirmed the administrator confirmed public ranges
   */
  public static @Nullable String problem(
      List<AddressRange> ranges, List<AddressRange> excludes, boolean publicConfirmed) {
    return problem(ranges, excludes, publicConfirmed, false);
  }

  /**
   * Why the ranges are not acceptable, or null; {@code allowLoopback} (the development-build key
   * {@code argos.testing.ndm-allow-loopback}, release builds never set it) accepts ranges inside
   * 127.0.0.0/8 so that tests discover in-JVM agents on loopback addresses.
   */
  public static @Nullable String problem(
      List<AddressRange> ranges,
      List<AddressRange> excludes,
      boolean publicConfirmed,
      boolean allowLoopback) {
    if (ranges.isEmpty()) {
      return "cidrs:required";
    }
    if (ranges.size() > MAX_RANGES) {
      return "cidrs:max_" + MAX_RANGES;
    }
    if (excludes.size() > MAX_EXCLUDES) {
      return "excludes:max_" + MAX_EXCLUDES;
    }
    long total = 0;
    for (AddressRange r : ranges) {
      if (!r.isIpv4()) {
        return "cidrs:ipv4_only";
      }
      if (r.prefixLength() < MIN_PREFIX) {
        return "cidrs:prefix_at_least_" + MIN_PREFIX;
      }
      boolean loopback = allowLoopback && LOOPBACK.covers(r);
      for (AddressRange f : FORBIDDEN) {
        if (!loopback && (f.covers(r) || r.covers(f))) {
          return "cidrs:address_blocked";
        }
      }
      if (!loopback && !publicConfirmed && PRIVATE.stream().noneMatch(p -> p.covers(r))) {
        return "cidrs:public_needs_confirmation";
      }
      total += r.size();
    }
    if (total > MAX_ADDRESSES) {
      return "cidrs:max_addresses_" + MAX_ADDRESSES;
    }
    return null;
  }

  /** The number of addresses that would be probed. */
  public static long count(List<AddressRange> ranges, List<AddressRange> excludes) {
    long[] n = {0};
    forEach(ranges, excludes, a -> n[0]++);
    return n[0];
  }

  /**
   * Every address to probe in range order: hosts only (the network and broadcast addresses of a
   * range shorter than /31 are skipped), excluded ones left out.
   */
  public static void forEach(
      List<AddressRange> ranges, List<AddressRange> excludes, Consumer<InetAddress> action) {
    for (AddressRange r : ranges) {
      long base = toLong(r.network());
      long size = r.size();
      long first = r.prefixLength() >= 31 ? 0 : 1;
      long last = r.prefixLength() >= 31 ? size - 1 : size - 2;
      for (long i = first; i <= last; i++) {
        InetAddress a = fromLong(base + i);
        boolean excluded = false;
        for (AddressRange e : excludes) {
          if (e.contains(a)) {
            excluded = true;
            break;
          }
        }
        if (!excluded) {
          action.accept(a);
        }
      }
    }
  }

  /** The addresses as a list (tests). */
  static List<InetAddress> list(List<AddressRange> ranges, List<AddressRange> excludes) {
    List<InetAddress> out = new ArrayList<>();
    forEach(ranges, excludes, out::add);
    return out;
  }

  private static long toLong(InetAddress a) {
    byte[] b = a.getAddress();
    return ((b[0] & 0xFFL) << 24) | ((b[1] & 0xFFL) << 16) | ((b[2] & 0xFFL) << 8) | (b[3] & 0xFFL);
  }

  private static InetAddress fromLong(long v) {
    try {
      return Inet4Address.getByAddress(
          new byte[] {(byte) (v >>> 24), (byte) (v >>> 16), (byte) (v >>> 8), (byte) v});
    } catch (UnknownHostException e) {
      throw new IllegalStateException(e);
    }
  }
}
