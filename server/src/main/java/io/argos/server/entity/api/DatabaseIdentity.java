/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.entity.api;

import java.util.Locale;

/**
 * The identity key of a {@link EntityKind#DATABASE} entity (ADR-0011 C-288). The agent's {@code
 * db_target} ({@code vendor://host:port/name}) and an operator's monitoring target must give the
 * same key for the same server, so both go through {@link #key}. A database server instance is
 * identified by vendor, host and port; Oracle adds the service name (one listener serves several
 * databases). The logical database (PostgreSQL or MySQL schema, SQL Server database) is not part of
 * the identity: it is a tag of the series.
 */
public final class DatabaseIdentity {
  private DatabaseIdentity() {}

  /** The four vendors of stage 2 (ADR-0011 C-286). */
  public enum Vendor {
    POSTGRESQL("postgresql", 5432),
    MYSQL("mysql", 3306),
    SQLSERVER("sqlserver", 1433),
    ORACLE("oracle", 1521);

    private final String key;
    private final int defaultPort;

    Vendor(String key, int defaultPort) {
      this.key = key;
      this.defaultPort = defaultPort;
    }

    /** The stored and API name. */
    public String key() {
      return key;
    }

    /** The vendor's default listener port. */
    public int defaultPort() {
      return defaultPort;
    }

    /**
     * The vendor of a name as the agent or an operator writes it (aliases: postgres, pgsql; mariadb
     * for mysql; mssql, jtds for sqlserver); null for a vendor outside the four.
     */
    public static Vendor parse(String name) {
      String n = name == null ? "" : name.strip().toLowerCase(Locale.ROOT);
      return switch (n) {
        case "postgresql", "postgres", "pgsql" -> POSTGRESQL;
        case "mysql", "mariadb" -> MYSQL;
        case "sqlserver", "mssql", "jtds" -> SQLSERVER;
        case "oracle" -> ORACLE;
        default -> null;
      };
    }
  }

  /**
   * The identity key: {@code vendor://host:port} or, for Oracle, {@code
   * oracle://host:port/SERVICE}. The host is lower-cased and stripped of trailing dots; a port of 0
   * or less becomes the vendor default; the Oracle service name is upper-cased (Oracle names are
   * case-insensitive).
   */
  public static String key(Vendor vendor, String host, int port, String oracleService) {
    if (vendor == null) {
      throw new IllegalArgumentException("vendor");
    }
    String h = host == null ? "" : host.strip().toLowerCase(Locale.ROOT);
    while (h.endsWith(".")) {
      h = h.substring(0, h.length() - 1);
    }
    if (h.isEmpty()) {
      throw new IllegalArgumentException("host");
    }
    int p = port > 0 ? port : vendor.defaultPort();
    String base = vendor.key() + "://" + h + ':' + p;
    if (vendor == Vendor.ORACLE) {
      String s = oracleService == null ? "" : oracleService.strip().toUpperCase(Locale.ROOT);
      return s.isEmpty() ? base : base + '/' + s;
    }
    return base;
  }
}
