/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.mysql;

import io.argos.server.integrations.spi.Capability;
import io.argos.server.integrations.spi.CollectionContext;
import io.argos.server.integrations.spi.FixedSql;
import io.argos.server.integrations.spi.ItemResult;
import io.argos.server.integrations.spi.SqlSession;
import io.argos.server.integrations.spi.dbm.ServerSetting;
import io.argos.server.integrations.spi.dbm.SettingsSnapshot;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * {@code mysql_settings} (docs/21 section 3.1, "설정"): the global variables every 10 minutes ({@code
 * SHOW GLOBAL VARIABLES}: every version, no privilege), for the change history of the core. On
 * MySQL 8.0+ each value's source ({@code performance_schema.variables_info}: {@code compiled} is
 * the built-in default) and whether a persisted value waits for a restart ({@code
 * performance_schema.persisted_variables}, {@code SET PERSIST_ONLY}).
 *
 * <p>Values that can hold SQL or a secret are never read out: {@code init_connect}, {@code
 * init_file}, {@code init_slave}, {@code init_replica} and every variable whose name contains
 * {@code password}, {@code passwd}, {@code pwd}, {@code secret}, {@code token} or {@code
 * credential} are passed with a null value (their source and restart flag stay). MySQL exposes no
 * built-in default or unit: both are null.
 */
final class MysqlSettingsItem extends MysqlItem {

  /** The item id. */
  static final String ID = "mysql_settings";

  /** Most variables read (8.4 has about 650). */
  static final int MAX_VARIABLES = 4_000;

  static final FixedSql VARIABLES = FixedSql.of("SHOW GLOBAL VARIABLES");

  static final FixedSql SOURCES =
      FixedSql.of("SELECT VARIABLE_NAME, VARIABLE_SOURCE FROM performance_schema.variables_info");

  static final FixedSql PERSISTED =
      FixedSql.of(
          "SELECT VARIABLE_NAME, VARIABLE_VALUE FROM performance_schema.persisted_variables");

  /** Variables whose value is never read out (SQL run for other sessions, startup files). */
  static final Set<String> HIDDEN =
      Set.of("init_connect", "init_file", "init_slave", "init_replica");

  /**
   * Secret-looking names: a password at the end ({@code report_password}, {@code
   * authentication_ldap_simple_bind_root_pwd}) or a secret, token or credential anywhere. Password
   * policies ({@code default_password_lifetime}, {@code password_history}, {@code
   * validate_password.length}) stay readable.
   */
  private static final Pattern SECRET =
      Pattern.compile("(?i).*(secret|token|credential).*|.*(password|passwd|pwd)");

  /** Switches whose names end in a password word but hold none. */
  private static final Set<String> NOT_SECRET =
      Set.of("disconnect_on_expired_password", "log_builtin_as_identified_by_password");

  MysqlSettingsItem(MysqlTargets targets) {
    super(targets);
  }

  @Override
  public String id() {
    return ID;
  }

  @Override
  public Duration defaultInterval() {
    return Duration.ofMinutes(10);
  }

  @Override
  public Duration minimumInterval() {
    return Duration.ofMinutes(1);
  }

  @Override
  public boolean enabledByDefault() {
    return true;
  }

  @Override
  Capability capability(MysqlProbe probe) {
    return Capability.available();
  }

  /** Whether a variable's value is withheld. */
  static boolean hidden(String name) {
    String n = name.toLowerCase(Locale.ROOT);
    return HIDDEN.contains(n) || (SECRET.matcher(n).matches() && !NOT_SECRET.contains(n));
  }

  @Override
  ItemResult run(
      CollectionContext context, SqlSession sql, MysqlProbe probe, MysqlTargets.State state)
      throws SQLException {
    Instant at = context.clock().instant();
    List<String[]> vars =
        sql.query(VARIABLES, MAX_VARIABLES, r -> new String[] {r.getString(1), r.getString(2)});
    Map<String, String> sources = new HashMap<>();
    Map<String, String> persisted = new HashMap<>();
    boolean extras = probe.version().mysql80() && probe.performanceSchemaUsable();
    if (extras) {
      try {
        for (String[] r :
            sql.query(SOURCES, MAX_VARIABLES, r -> new String[] {r.getString(1), r.getString(2)})) {
          if (r[0] != null && r[1] != null) {
            sources.put(r[0].toLowerCase(Locale.ROOT), r[1].toLowerCase(Locale.ROOT));
          }
        }
        for (String[] r :
            sql.query(
                PERSISTED, MAX_VARIABLES, r -> new String[] {r.getString(1), r.getString(2)})) {
          if (r[0] != null) {
            persisted.put(r[0].toLowerCase(Locale.ROOT), r[1]);
          }
        }
      } catch (SQLException e) {
        MysqlProbe.rethrowBroken(e);
        if (!MysqlProbe.refusedOrMissing(e)) {
          throw e;
        }
        extras = false;
      }
    }
    List<ServerSetting> settings = new ArrayList<>(vars.size());
    int hidden = 0;
    int pending = 0;
    for (String[] v : vars) {
      if (v[0] == null) {
        continue;
      }
      String name = v[0].toLowerCase(Locale.ROOT);
      boolean secret = hidden(name);
      if (secret) {
        hidden++;
      }
      boolean waiting = pendingRestart(v[1], persisted.get(name), persisted.containsKey(name));
      if (waiting) {
        pending++;
      }
      settings.add(
          new ServerSetting(
              name, secret ? null : v[1], null, null, sources.get(name), waiting && !secret));
    }
    context.dbm().settings(context.target(), new SettingsSnapshot(at, settings));
    Map<String, String> facts = new LinkedHashMap<>();
    facts.put("settings", Integer.toString(settings.size()));
    facts.put("withheld", Integer.toString(hidden));
    facts.put("pending_restart", Integer.toString(pending));
    facts.put("sources", extras ? "variables_info" : "none");
    return ItemResult.ok(facts);
  }

  /**
   * Whether a persisted value differs from the running one (a {@code SET PERSIST_ONLY} of a
   * read-only variable waits for the next start).
   */
  static boolean pendingRestart(
      @Nullable String current, @Nullable String persistedValue, boolean isPersisted) {
    if (!isPersisted) {
      return false;
    }
    String a = current == null ? "" : current.strip();
    String b = persistedValue == null ? "" : persistedValue.strip();
    if (a.equalsIgnoreCase(b)) {
      return false;
    }
    // ON/OFF against 1/0 as persisted
    Boolean x = bool(a);
    return x == null || !x.equals(bool(b));
  }

  private static @Nullable Boolean bool(String s) {
    return switch (s.toUpperCase(Locale.ROOT)) {
      case "ON", "1", "TRUE", "YES" -> Boolean.TRUE;
      case "OFF", "0", "FALSE", "NO" -> Boolean.FALSE;
      default -> null;
    };
  }
}
