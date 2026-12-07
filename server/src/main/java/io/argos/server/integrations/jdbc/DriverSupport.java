/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.jdbc;

import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Which server versions a JDBC driver version supports (ADR-0011 C-295 (4) as updated by the PM on
 * 2026-12-07: old and new versions of every engine). The table follows the vendors' published
 * interoperability matrices as of 2026-12:
 *
 * <table>
 *   <caption>Driver lines and server versions (major.minor)</caption>
 *   <tr><th>Vendor</th><th>Driver line</th><th>Supported</th><th>Unverified</th></tr>
 *   <tr><td>PostgreSQL</td><td>pgjdbc 42.x</td><td>8.4 and later</td><td></td></tr>
 *   <tr><td>MySQL</td><td>Connector/J 9.x</td><td>8.0 and later</td><td>5.7</td></tr>
 *   <tr><td>MySQL</td><td>Connector/J 8.x</td><td>5.7 and later</td><td>5.6</td></tr>
 *   <tr><td>SQL Server</td><td>mssql-jdbc 12.x, 13.x</td><td>13 (2016) and later</td>
 *       <td>11 (2012), 12 (2014): out of Microsoft's support, usually work over TDS 7.4 with the
 *       server's TLS 1.2 update</td></tr>
 *   <tr><td>SQL Server</td><td>mssql-jdbc 10.2, 11.2</td><td>11 (2012) and later</td><td></td></tr>
 *   <tr><td>Oracle</td><td>ojdbc 23.x</td><td>19 and later</td><td></td></tr>
 *   <tr><td>Oracle</td><td>ojdbc 21.x</td><td>12.1 and later</td><td></td></tr>
 *   <tr><td>Oracle</td><td>ojdbc 12.2 to 19.x</td><td>11.2 and later</td><td></td></tr>
 * </table>
 *
 * <p>Versions below the supported (and unverified) range are {@link Support#UNSUPPORTED}; a driver
 * line not in the table, or an unknown server version, is {@link Support#UNKNOWN}.
 */
public final class DriverSupport {
  private DriverSupport() {}

  /** Whether a driver supports a server version. */
  public enum Support {
    /** In the vendor's matrix. */
    SUPPORTED,
    /** Outside the vendor's matrix, known to work in practice. */
    UNVERIFIED,
    /** Below the driver's range: the connection fails or misbehaves. */
    UNSUPPORTED,
    /** The server version or the driver line is not known. */
    UNKNOWN;

    /** The API name. */
    public String key() {
      return name().toLowerCase(Locale.ROOT);
    }

    /** Preference for automatic selection (lower is better). */
    int rank() {
      return switch (this) {
        case SUPPORTED -> 0;
        case UNVERIFIED -> 1;
        case UNKNOWN -> 2;
        case UNSUPPORTED -> 3;
      };
    }
  }

  private static final Pattern MAJOR_MINOR = Pattern.compile("(\\d{1,4})(?:\\.(\\d{1,4}))?");

  /**
   * A supported range: {@code [supportedFrom, ∞)} supported, {@code [unverifiedFrom,
   * supportedFrom)} unverified.
   */
  private record Range(V supportedFrom, @Nullable V unverifiedFrom) {}

  /** A major.minor version. */
  private record V(int major, int minor) implements Comparable<V> {
    @Override
    public int compareTo(V o) {
      return major != o.major ? Integer.compare(major, o.major) : Integer.compare(minor, o.minor);
    }

    @Override
    public String toString() {
      return major + "." + minor;
    }
  }

  /** The support of {@code serverVersion} (major.minor) by a driver of {@code driverVersion}. */
  public static Support support(
      Vendor vendor, @Nullable String driverVersion, @Nullable String serverVersion) {
    Range range = range(vendor, driverVersion);
    int[] parsed = parse(serverVersion);
    if (range == null || parsed == null) {
      return Support.UNKNOWN;
    }
    V server = new V(parsed[0], parsed[1]);
    if (server.compareTo(range.supportedFrom()) >= 0) {
      return Support.SUPPORTED;
    }
    V unverified = range.unverifiedFrom();
    if (unverified != null && server.compareTo(unverified) >= 0) {
      return Support.UNVERIFIED;
    }
    return Support.UNSUPPORTED;
  }

  /**
   * The supported server versions of a driver as text ({@code "19+"}, {@code "5.7+ (5.6
   * unverified)"}), or null when the driver line is not in the table.
   */
  public static @Nullable String describe(Vendor vendor, @Nullable String driverVersion) {
    Range range = range(vendor, driverVersion);
    if (range == null) {
      return null;
    }
    String text = range.supportedFrom() + "+";
    V unverified = range.unverifiedFrom();
    return unverified == null ? text : text + " (" + unverified + " unverified)";
  }

  private static @Nullable Range range(Vendor vendor, @Nullable String driverVersion) {
    int[] d = parse(driverVersion);
    if (d == null) {
      return null;
    }
    int major = d[0];
    int minor = d[1];
    return switch (vendor) {
      case POSTGRESQL -> major >= 42 ? new Range(v(8, 4), null) : null;
      case MYSQL -> {
        if (major >= 9) {
          yield new Range(v(8, 0), v(5, 7));
        }
        yield major == 8 ? new Range(v(5, 7), v(5, 6)) : null;
      }
      case SQLSERVER -> {
        if (major >= 12) {
          yield new Range(v(13, 0), v(11, 0));
        }
        yield major >= 10 ? new Range(v(11, 0), null) : null;
      }
      case ORACLE -> {
        if (major >= 23) {
          yield new Range(v(19, 0), null);
        }
        if (major == 21) {
          yield new Range(v(12, 1), null);
        }
        yield (major == 12 && minor >= 2) || (major >= 18 && major <= 19)
            ? new Range(v(11, 2), null)
            : null;
      }
    };
  }

  /** {@code [major, minor]} of a version text ("19.21.0.0", "8.0.33", "13.4.0.jre11"). */
  static int @Nullable [] parse(@Nullable String version) {
    if (version == null) {
      return null;
    }
    Matcher m = MAJOR_MINOR.matcher(version.strip());
    if (!m.lookingAt()) {
      return null;
    }
    int major = Integer.parseInt(m.group(1));
    int minor = m.group(2) == null ? 0 : Integer.parseInt(m.group(2));
    return new int[] {major, minor};
  }

  private static V v(int major, int minor) {
    return new V(major, minor);
  }
}
