/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.items;

import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.spi.CollectionContext;
import io.argos.server.integrations.spi.CollectionItem;
import io.argos.server.integrations.spi.FixedSql;
import io.argos.server.integrations.spi.ItemResult;
import java.sql.SQLException;
import java.time.Duration;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The stage 1 collection item {@value #ID} (ADR-0011 C-295 (4)) for all four vendors: the
 * connection is open (the runner opened it) and the server answers a version query. Its health is
 * the target's health; it cannot be turned off.
 *
 * <ul>
 *   <li>ok: the version query answered; facts {@code server_version} (as the server prints it) and
 *       {@code version} (major.minor).
 *   <li>warning {@code version_unsupported}: older than PostgreSQL 9.6, MySQL 5.6, SQL Server 2012
 *       (11) or Oracle 11g (11.2), the supported range of docs/21 section 0 (C-300).
 *   <li>warning {@code version_query_failed}: connected, the query failed (a missing grant); the
 *       driver's product version is shown instead.
 * </ul>
 */
public final class ConnectionItem implements CollectionItem {

  /** The item id. */
  public static final String ID = "connection";

  private static final FixedSql POSTGRES =
      FixedSql.of("SELECT current_setting('server_version_num'), version()");
  private static final FixedSql MYSQL = FixedSql.of("SELECT VERSION(), @@version_comment");
  private static final FixedSql SQLSERVER =
      FixedSql.of(
          "SELECT CAST(SERVERPROPERTY('ProductVersion') AS NVARCHAR(128)),"
              + " CAST(SERVERPROPERTY('Edition') AS NVARCHAR(128))");
  // PRODUCT_COMPONENT_VERSION is granted to PUBLIC on every release from 11g on (no SYS-level
  // grant, no X$ table: RDS for Oracle has no SYSDBA); version_full exists only from 18c on.
  private static final FixedSql ORACLE =
      FixedSql.of(
          "SELECT version, product FROM product_component_version"
              + " WHERE product LIKE 'Oracle%' AND ROWNUM = 1");

  private static final Pattern DOTTED = Pattern.compile("(\\d+)\\.(\\d+)");

  @Override
  public String id() {
    return ID;
  }

  @Override
  public Set<Vendor> vendors() {
    return EnumSet.allOf(Vendor.class);
  }

  @Override
  public Duration defaultInterval() {
    return Duration.ofSeconds(60);
  }

  @Override
  public Duration minimumInterval() {
    return Duration.ofSeconds(15);
  }

  @Override
  public boolean enabledByDefault() {
    return true;
  }

  @Override
  public boolean optional() {
    return false;
  }

  @Override
  public ItemResult collect(CollectionContext context) throws SQLException {
    Vendor vendor = context.target().vendor();
    Map<String, String> facts = new LinkedHashMap<>();
    List<String[]> rows;
    try {
      rows =
          context
              .sql()
              .query(statement(vendor), 1, r -> new String[] {r.getString(1), r.getString(2)});
    } catch (SQLException e) {
      if (e.getSQLState() != null && e.getSQLState().startsWith("08")) {
        throw e;
      }
      String fallback = context.sql().productVersion();
      facts.put("server_version", fallback);
      putVersion(facts, vendor, fallback, null);
      return ItemResult.warning(
          Reasons.VERSION_QUERY_FAILED,
          Reasons.hint(Reasons.VERSION_QUERY_FAILED),
          e.getClass().getSimpleName() + " " + (e.getSQLState() == null ? "" : e.getSQLState()),
          facts);
    }
    String first = rows.isEmpty() ? null : rows.get(0)[0];
    String second = rows.isEmpty() ? null : rows.get(0)[1];
    String display =
        switch (vendor) {
          case POSTGRESQL -> second;
          case MYSQL -> second == null ? first : first + " (" + second + ")";
          case SQLSERVER -> second == null ? first : first + " " + second;
          case ORACLE -> second == null ? first : second + " " + first;
        };
    if (display == null || display.isBlank()) {
      display = context.sql().productVersion();
    }
    facts.put("server_version", display.strip());
    putVersion(facts, vendor, first, display);
    String major = facts.get("version");
    if (major != null && !supported(vendor, major)) {
      return ItemResult.warning(
          Reasons.VERSION_UNSUPPORTED, Reasons.hint(Reasons.VERSION_UNSUPPORTED), null, facts);
    }
    return ItemResult.ok(facts);
  }

  /** The version query of a vendor. */
  public static FixedSql statement(Vendor vendor) {
    return switch (vendor) {
      case POSTGRESQL -> POSTGRES;
      case MYSQL -> MYSQL;
      case SQLSERVER -> SQLSERVER;
      case ORACLE -> ORACLE;
    };
  }

  /** {@code version} = major.minor of the server ({@code server_version_num} for PostgreSQL). */
  public static void putVersion(
      Map<String, String> facts, Vendor vendor, @Nullable String first, @Nullable String display) {
    if (vendor == Vendor.POSTGRESQL && first != null && first.matches("\\d{5,7}")) {
      // server_version_num: 90624 is 9.6.24 (major.minor 9.6), 160004 is 16.4.
      int num = Integer.parseInt(first);
      int minor = num < 100_000 ? num / 100 % 100 : num % 100;
      facts.put("version", (num / 10_000) + "." + minor);
      return;
    }
    for (String text : new String[] {first, display}) {
      if (text == null) {
        continue;
      }
      Matcher m = DOTTED.matcher(text);
      if (m.find()) {
        facts.put("version", Integer.parseInt(m.group(1)) + "." + Integer.parseInt(m.group(2)));
        return;
      }
    }
  }

  /** Whether major.minor is at or above the vendor's supported minimum. */
  public static boolean supported(Vendor vendor, String majorMinor) {
    String[] parts = majorMinor.split("\\.", -1);
    int major = Integer.parseInt(parts[0]);
    int minor = parts.length > 1 ? Integer.parseInt(parts[1]) : 0;
    return switch (vendor) {
      case POSTGRESQL -> major > 9 || (major == 9 && minor >= 6);
      case MYSQL -> major > 5 || (major == 5 && minor >= 6);
      case SQLSERVER -> major >= 11;
      case ORACLE -> major > 11 || (major == 11 && minor >= 2);
    };
  }
}
