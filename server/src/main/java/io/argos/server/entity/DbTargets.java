/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.entity;

import io.argos.server.entity.api.DatabaseIdentity;
import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Reads an agent's {@code DB_TARGET} text ({@code vendor://host:port/name}, 10 §6.3, the agent's
 * {@code JdbcUrlParser}) as the identity of a database entity (ADR-0011 C-295 (1), {@link
 * DatabaseIdentity#key}).
 *
 * <ul>
 *   <li>The vendor is the last part of the scheme ({@code jdbc:} prefixes and sub-protocols
 *       dropped, as {@code SqlStatsService}); only the four vendors of {@link Vendor} give an
 *       entity ({@code mariadb} counts as {@code mysql}). Embedded and other vendors (H2, Tibero,
 *       Altibase, CUBRID, DB2) give none.
 *   <li>The authority is {@code host[:port]}; an IPv6 host is bracketed; a SQL Server named
 *       instance stays in the host ({@code ms2\sqlexpress}). A missing port is the vendor default;
 *       a port outside 1 to 65535, an empty host, a host longer than {@value #MAX_HOST_CHARS}
 *       characters or one with a character outside host names (credentials, spaces) gives none.
 *   <li>A loopback host ({@link HostNames#isLoopback}) is the agent's own machine: it is replaced
 *       by that machine's host name when known, otherwise the text gives no entity (one shared
 *       "localhost" database would merge unrelated servers).
 *   <li>For Oracle the path is the service name or SID (part of the identity); for the other
 *       vendors it is the logical database, kept as {@link Target#database} only.
 * </ul>
 */
public final class DbTargets {

  /** Longest text read (the agent cuts each part at 256 characters). */
  public static final int MAX_TEXT_CHARS = 1_024;

  /** Longest host kept. */
  public static final int MAX_HOST_CHARS = 255;

  /** Longest Oracle service name kept in the identity. */
  public static final int MAX_SERVICE_CHARS = 128;

  private static final Pattern TARGET =
      Pattern.compile("([A-Za-z][A-Za-z0-9+.:-]*)://([^/?#]*)/?([^?#]*).*", Pattern.DOTALL);

  private static final Pattern HOST = Pattern.compile("[a-z0-9._\\-\\\\]+|\\[[0-9a-f:.]+\\]");

  private static final Pattern SERVICE = Pattern.compile("[A-Za-z0-9_.$#-]+");

  private DbTargets() {}

  /**
   * A database target.
   *
   * @param vendor the vendor
   * @param host the normalised host (loopback already replaced)
   * @param port the port (the vendor default when the text had none)
   * @param oracleService the Oracle service name or SID, or null
   * @param database the logical database of the text (not part of the identity), or null
   * @param identityKey {@link DatabaseIdentity#key} of the parts
   */
  public record Target(
      Vendor vendor,
      String host,
      int port,
      @Nullable String oracleService,
      @Nullable String database,
      String identityKey) {}

  /**
   * The target of {@code text}; empty when it names no database server the catalog keeps.
   *
   * @param machineHost the normalised host name of the sending agent's machine, used for a loopback
   *     host (may return null: such a text then gives no entity)
   */
  public static Optional<Target> parse(
      @Nullable String text, Supplier<@Nullable String> machineHost) {
    if (text == null || text.isEmpty() || text.length() > MAX_TEXT_CHARS) {
      return Optional.empty();
    }
    Matcher m = TARGET.matcher(text.strip());
    if (!m.matches()) {
      return Optional.empty();
    }
    String scheme = m.group(1);
    int colon = scheme.lastIndexOf(':');
    Vendor vendor = Vendor.parse(colon >= 0 ? scheme.substring(colon + 1) : scheme);
    if (vendor == null) {
      return Optional.empty();
    }
    String authority = m.group(2).strip().toLowerCase(Locale.ROOT);
    String host;
    int port = 0;
    if (authority.startsWith("[")) {
      int close = authority.indexOf(']');
      if (close < 0) {
        return Optional.empty();
      }
      host = authority.substring(0, close + 1);
      String rest = authority.substring(close + 1);
      if (!rest.isEmpty()) {
        if (!rest.startsWith(":")) {
          return Optional.empty();
        }
        port = port(rest.substring(1));
      }
    } else {
      int c = authority.lastIndexOf(':');
      if (c >= 0) {
        host = authority.substring(0, c);
        port = port(authority.substring(c + 1));
      } else {
        host = authority;
      }
    }
    if (port < 0) {
      return Optional.empty();
    }
    while (host.endsWith(".")) {
      host = host.substring(0, host.length() - 1);
    }
    if (host.isEmpty() || host.length() > MAX_HOST_CHARS || !HOST.matcher(host).matches()) {
      return Optional.empty();
    }
    if (HostNames.isLoopback(host)) {
      String machine = machineHost.get();
      if (machine == null || machine.isEmpty()) {
        return Optional.empty();
      }
      host = machine;
    }
    String path = m.group(3).strip();
    String oracleService = null;
    String database = path.isEmpty() ? null : path;
    if (vendor == Vendor.ORACLE) {
      database = null;
      if (!path.isEmpty()
          && path.length() <= MAX_SERVICE_CHARS
          && SERVICE.matcher(path).matches()) {
        oracleService = path;
      }
    } else if (database != null && database.length() > MAX_SERVICE_CHARS) {
      database = database.substring(0, MAX_SERVICE_CHARS);
    }
    String key = DatabaseIdentity.key(vendor, host, port, oracleService);
    return Optional.of(
        new Target(
            vendor,
            host,
            port > 0 ? port : vendor.defaultPort(),
            oracleService == null ? null : oracleService.toUpperCase(Locale.ROOT),
            database,
            key));
  }

  /**
   * The parts of a stored identity key ({@code vendor://host:port[/SERVICE]}), or empty when it is
   * not one.
   */
  public static Optional<Target> ofIdentity(String identityKey) {
    return parse(identityKey, () -> null).filter(t -> t.identityKey().equals(identityKey));
  }

  /** {@code 0} for none, the port for 1 to 65535, -1 for anything else. */
  private static int port(String text) {
    if (text.isEmpty()) {
      return 0;
    }
    if (text.length() > 5) {
      return -1;
    }
    int value = 0;
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c < '0' || c > '9') {
        return -1;
      }
      value = value * 10 + (c - '0');
    }
    return value >= 1 && value <= 65_535 ? value : -1;
  }
}
