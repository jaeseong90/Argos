/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.oracle;

import io.argos.server.integrations.spi.CollectionContext;
import io.argos.server.integrations.spi.FixedSql;
import io.argos.server.integrations.spi.ItemResult;
import io.argos.server.integrations.spi.SqlSession;
import io.argos.server.integrations.spi.dbm.ServerSetting;
import io.argos.server.integrations.spi.dbm.SettingsSnapshot;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The Oracle item {@value #ID} (docs/21 sections 2 and 3.1, "설정"): the initialization parameters
 * ({@code V$PARAMETER}; in a pluggable database its own values) every 10 minutes, for the settings
 * page and its change history.
 *
 * <ul>
 *   <li>The value is {@code DISPLAY_VALUE}; the default is {@code DEFAULT_VALUE} on 12.2 and later
 *       (before: the value itself when {@code ISDEFAULT}, else unknown).
 *   <li>Source: {@code default}, {@code alter_system} (changed in memory since the start) or {@code
 *       parameter_file}.
 *   <li>Pending restart: a static parameter ({@code ISSYS_MODIFIABLE = FALSE}) whose value in the
 *       server parameter file ({@code V$SPPARAMETER}, when granted) differs from the value in use.
 * </ul>
 */
public final class OracleSettingsItem extends OracleItem {

  /** The item id. */
  public static final String ID = "oracle_settings";

  /** A new item on {@code shared}. */
  public OracleSettingsItem(OracleShared shared) {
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
    return Duration.ofSeconds(60);
  }

  @Override
  List<String> views() {
    return List.of("V$PARAMETER");
  }

  @Override
  public ItemResult collect(CollectionContext context) throws SQLException {
    OracleProbe probe = probe(context);
    ItemResult skipped = throttled(context);
    if (skipped != null) {
      return skipped;
    }
    SqlSession sql = metered(context);
    boolean spfile = probe.canRead("V$SPPARAMETER");
    FixedSql statement =
        probe.parameterDefaults()
            ? (spfile ? OracleSql.SETTINGS_DEFAULTS_SPFILE : OracleSql.SETTINGS_DEFAULTS)
            : (spfile ? OracleSql.SETTINGS_SPFILE : OracleSql.SETTINGS);
    List<ServerSetting> settings =
        sql.query(
            statement,
            5_000,
            r ->
                setting(
                    r.getString(1),
                    r.getString(2),
                    r.getString(3),
                    r.getString(4),
                    r.getString(5),
                    r.getString(6),
                    r.getString(7)));
    context
        .dbm()
        .settings(context.target(), new SettingsSnapshot(context.clock().instant(), settings));
    long pending = settings.stream().filter(ServerSetting::pendingRestart).count();
    return ItemResult.ok(
        Map.of(
            "parameters",
            Integer.toString(settings.size()),
            "pending_restart",
            Long.toString(pending),
            "spfile",
            Boolean.toString(spfile)));
  }

  /** One parameter. */
  static ServerSetting setting(
      String name,
      @Nullable String value,
      @Nullable String isDefault,
      @Nullable String sysModifiable,
      @Nullable String modified,
      @Nullable String defaultValue,
      @Nullable String spfileValue) {
    boolean byDefault = "TRUE".equals(isDefault);
    String source =
        byDefault ? "default" : "SYSTEM_MOD".equals(modified) ? "alter_system" : "parameter_file";
    String def = defaultValue != null ? defaultValue : (byDefault ? value : null);
    boolean pending =
        "FALSE".equals(sysModifiable)
            && spfileValue != null
            && !spfileValue.equalsIgnoreCase(value == null ? "" : value);
    return new ServerSetting(name == null ? "?" : name, value, null, def, source, pending);
  }
}
