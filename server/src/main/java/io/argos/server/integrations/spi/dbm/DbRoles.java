/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.dbm;

import java.util.Locale;
import org.jspecify.annotations.Nullable;

/**
 * The replication role of a monitored database instance (ADR-0011 C-323, docs/21 §5.4): the raw
 * {@code db_role} fact of each engine's metrics item mapped to one vocabulary.
 *
 * <ul>
 *   <li>{@code primary}: PostgreSQL not in recovery, MySQL without replica status, Oracle PRIMARY,
 *       SQL Server whose local availability replicas are all primary.
 *   <li>{@code replica}: PostgreSQL standby, MySQL replica, Oracle physical, logical or snapshot
 *       standby, SQL Server whose local availability replicas are all secondary.
 *   <li>{@code writer}, {@code reader}: Aurora (PostgreSQL and MySQL) cluster members.
 *   <li>{@code mixed}: SQL Server primary of some availability groups and secondary of others.
 * </ul>
 *
 * Anything else (unknown, resolving, empty) is no role: never a role change.
 */
public final class DbRoles {

  /** The roles, in display order. */
  public static final java.util.List<String> ROLES =
      java.util.List.of("primary", "replica", "writer", "reader", "mixed");

  private DbRoles() {}

  /** The role of a raw fact value, or null when it names none. */
  public static @Nullable String normalize(@Nullable String raw) {
    if (raw == null) {
      return null;
    }
    return switch (raw.strip().toLowerCase(Locale.ROOT).replace(' ', '_')) {
      case "primary", "master", "source" -> "primary";
      case "standby",
          "replica",
          "secondary",
          "slave",
          "physical_standby",
          "logical_standby",
          "snapshot_standby" ->
          "replica";
      case "writer" -> "writer";
      case "reader" -> "reader";
      case "mixed" -> "mixed";
      default -> null;
    };
  }
}
