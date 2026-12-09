/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.postgres;

import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.collectors.postgres.PostgresShared.PostgresTargetState;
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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * {@code pg_settings} (docs/21 section 3.1, "설정"): every server setting of {@code pg_settings}
 * (value, unit, compiled default, source, pending restart), for the core's change history. A value
 * that changed only for this session ({@code source = session}) is shown as its session-start
 * value. Secrets are masked before they leave the item: the whole value of settings named like a
 * password or passphrase, and {@code password=}, {@code secret=}, {@code token=}, {@code *_key=}
 * assignments inside connection strings and commands ({@code primary_conninfo}, {@code
 * archive_command} ...). Settings only superusers see need pg_read_all_settings (pg_monitor);
 * without it they are missing and the item is degraded. Values overridden for the monitoring role
 * itself (its timeouts) show the role's value with source {@code user}: the server-wide value is
 * not readable without superuser.
 */
public final class PostgresSettingsItem extends PostgresItem {

  /** The item id. */
  public static final String ID = "pg_settings";

  /** The mask of a secret. */
  public static final String MASK = "****";

  /** Most settings read (PostgreSQL 18 has about 380). */
  static final int MAX_SETTINGS = 2_000;

  private static final FixedSql SETTINGS =
      FixedSql.of(
          "SELECT name, CASE WHEN source = 'session' THEN reset_val ELSE setting END, unit,"
              + " boot_val, source, pending_restart FROM pg_settings ORDER BY name");

  private static final Pattern SECRET_NAME =
      Pattern.compile("(?i).*(secret|token).*|.*(passphrase|password)(_command)?");

  private static final Pattern SECRET_ASSIGNMENT =
      Pattern.compile(
          "(?i)((?:password|passwd|pwd|secret|token|[a-z0-9_]*_key)\\s*=\\s*)"
              + "('(?:[^'\\\\]|\\\\.)*'|\"(?:[^\"\\\\]|\\\\.)*\"|[^\\s'\"]+)");

  /** Creates the item. */
  public PostgresSettingsItem(PostgresShared shared) {
    super(shared);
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
  Capability capability(PostgresProbe p) {
    if (!p.readAllSettings()) {
      return Capability.degraded(Reasons.PG_MONITOR_MISSING, PostgresHints.monitor(p));
    }
    return Capability.available();
  }

  @Override
  ItemResult run(
      CollectionContext context, SqlSession sql, PostgresProbe probe, PostgresTargetState state)
      throws SQLException {
    Instant at = context.clock().instant();
    List<ServerSetting> settings =
        sql.query(
            SETTINGS,
            MAX_SETTINGS,
            r -> {
              String name = r.getString(1);
              return new ServerSetting(
                  name,
                  mask(name, r.getString(2)),
                  r.getString(3),
                  mask(name, r.getString(4)),
                  r.getString(5),
                  r.getBoolean(6));
            });
    context.dbm().settings(context.target(), new SettingsSnapshot(at, settings));
    long pending = settings.stream().filter(ServerSetting::pendingRestart).count();
    return ItemResult.ok(
        Map.of(
            "settings", Integer.toString(settings.size()),
            "pending_restart", Long.toString(pending)));
  }

  /** The value with its secrets masked. */
  public static @Nullable String mask(String name, @Nullable String value) {
    if (value == null || value.isEmpty()) {
      return value;
    }
    if (SECRET_NAME.matcher(name.toLowerCase(Locale.ROOT)).matches()) {
      return MASK;
    }
    return SECRET_ASSIGNMENT.matcher(value).replaceAll("$1" + MASK);
  }
}
