/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.sqlserver;

import io.argos.server.integrations.spi.Capability;
import io.argos.server.integrations.spi.CollectionContext;
import io.argos.server.integrations.spi.ItemResult;
import io.argos.server.integrations.spi.SqlSession;
import io.argos.server.integrations.spi.dbm.ServerSetting;
import io.argos.server.integrations.spi.dbm.SettingsSnapshot;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The SQL Server item {@value #ID} (docs/21 sections 2 and 3.1, "설정"): the server configuration
 * options ({@code sys.configurations}) and the options of each database ({@code sys.databases},
 * named {@code database.<name>.<option>}) every 10 minutes, for the settings page and its change
 * history. Both catalog views are visible to every login: no permission is needed.
 *
 * <ul>
 *   <li>The value is {@code value_in_use}; a configured value that differs is pending ({@code
 *       RECONFIGURE}, or a restart for a static option: the source says which).
 *   <li>SQL Server does not say an option's default; the documented defaults of the options a DBA
 *       usually reviews are in {@link #DEFAULTS} (others: null).
 * </ul>
 */
public final class SqlServerSettingsItem extends SqlServerItem {

  /** The item id. */
  public static final String ID = "sqlserver_settings";

  /**
   * The documented defaults of server configuration options (the same on 2012 to 2025 unless noted;
   * {@code clr strict security} exists from 2017).
   */
  static final Map<String, String> DEFAULTS =
      Map.ofEntries(
          Map.entry("access check cache bucket count", "0"),
          Map.entry("access check cache quota", "0"),
          Map.entry("Ad Hoc Distributed Queries", "0"),
          Map.entry("affinity I/O mask", "0"),
          Map.entry("affinity mask", "0"),
          Map.entry("allow updates", "0"),
          Map.entry("backup checksum default", "0"),
          Map.entry("backup compression default", "0"),
          Map.entry("blocked process threshold (s)", "0"),
          Map.entry("c2 audit mode", "0"),
          Map.entry("clr enabled", "0"),
          Map.entry("clr strict security", "1"),
          Map.entry("common criteria compliance enabled", "0"),
          Map.entry("contained database authentication", "0"),
          Map.entry("cost threshold for parallelism", "5"),
          Map.entry("cross db ownership chaining", "0"),
          Map.entry("cursor threshold", "-1"),
          Map.entry("Database Mail XPs", "0"),
          Map.entry("default full-text language", "1033"),
          Map.entry("default language", "0"),
          Map.entry("default trace enabled", "1"),
          Map.entry("disallow results from triggers", "0"),
          Map.entry("fill factor (%)", "0"),
          Map.entry("index create memory (KB)", "0"),
          Map.entry("lightweight pooling", "0"),
          Map.entry("locks", "0"),
          Map.entry("max degree of parallelism", "0"),
          Map.entry("max server memory (MB)", "2147483647"),
          Map.entry("max text repl size (B)", "65536"),
          Map.entry("max worker threads", "0"),
          Map.entry("media retention", "0"),
          Map.entry("min memory per query (KB)", "1024"),
          Map.entry("min server memory (MB)", "0"),
          Map.entry("nested triggers", "1"),
          Map.entry("network packet size (B)", "4096"),
          Map.entry("Ole Automation Procedures", "0"),
          Map.entry("optimize for ad hoc workloads", "0"),
          Map.entry("priority boost", "0"),
          Map.entry("query governor cost limit", "0"),
          Map.entry("query wait (s)", "-1"),
          Map.entry("recovery interval (min)", "0"),
          Map.entry("remote access", "1"),
          Map.entry("remote admin connections", "0"),
          Map.entry("remote login timeout (s)", "10"),
          Map.entry("remote proc trans", "0"),
          Map.entry("remote query timeout (s)", "600"),
          Map.entry("scan for startup procs", "0"),
          Map.entry("show advanced options", "0"),
          Map.entry("user connections", "0"),
          Map.entry("user options", "0"),
          Map.entry("xp_cmdshell", "0"));

  /** The documented defaults of a new database's options (model database defaults). */
  static final Map<String, String> DATABASE_DEFAULTS =
      Map.ofEntries(
          Map.entry("read_committed_snapshot", "0"),
          Map.entry("snapshot_isolation", "OFF"),
          Map.entry("auto_close", "0"),
          Map.entry("auto_shrink", "0"),
          Map.entry("page_verify", "CHECKSUM"),
          Map.entry("auto_create_stats", "1"),
          Map.entry("auto_update_stats", "1"),
          Map.entry("auto_update_stats_async", "0"),
          Map.entry("delayed_durability", "DISABLED"));

  private static final String[] DATABASE_OPTIONS = {
    "compatibility_level",
    "recovery_model",
    "read_committed_snapshot",
    "snapshot_isolation",
    "auto_close",
    "auto_shrink",
    "page_verify",
    "auto_create_stats",
    "auto_update_stats",
    "auto_update_stats_async",
    "target_recovery_time_seconds",
    "delayed_durability",
    "query_store"
  };

  /** A new item on {@code shared}. */
  public SqlServerSettingsItem(SqlServerShared shared) {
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
  Capability capability(SqlServerProbe probe) {
    return Capability.available();
  }

  @Override
  public ItemResult collect(CollectionContext context) throws SQLException {
    SqlServerProbe probe = probe(context);
    ItemResult skipped = throttled(context);
    if (skipped != null) {
      return skipped;
    }
    SqlSession sql = metered(context);
    List<ServerSetting> settings =
        new ArrayList<>(
            sql.query(
                SqlServerSql.CONFIGURATIONS,
                2_000,
                r -> setting(r.getString(1), r.getString(2), r.getString(3), r.getBoolean(4))));
    settings.removeIf(s -> s == null);
    int servers = settings.size();
    List<List<String>> databases =
        sql.query(
            probe.major() >= SqlServerProbe.V2016
                ? SqlServerSql.DATABASE_OPTIONS_2016
                : SqlServerSql.DATABASE_OPTIONS_2012,
            200,
            r -> {
              List<String> row = new ArrayList<>(DATABASE_OPTIONS.length + 1);
              for (int i = 1; i <= DATABASE_OPTIONS.length + 1; i++) {
                row.add(r.getString(i));
              }
              return row;
            });
    for (List<String> row : databases) {
      String db = row.get(0);
      if (db == null) {
        continue;
      }
      for (int i = 0; i < DATABASE_OPTIONS.length; i++) {
        String option = DATABASE_OPTIONS[i];
        settings.add(
            new ServerSetting(
                "database." + db + "." + option,
                row.get(i + 1),
                option.endsWith("_seconds") ? "s" : null,
                DATABASE_DEFAULTS.get(option),
                "database",
                false));
      }
    }
    context
        .dbm()
        .settings(context.target(), new SettingsSnapshot(context.clock().instant(), settings));
    return ItemResult.ok(
        Map.of(
            "server_options",
            Integer.toString(servers),
            "databases",
            Integer.toString(databases.size())));
  }

  /**
   * One configuration option: the value in use, pending when the configured value differs (a
   * dynamic option waits for {@code RECONFIGURE}, a static one for a restart).
   */
  static @Nullable ServerSetting setting(
      @Nullable String name, @Nullable String value, @Nullable String inUse, boolean dynamic) {
    if (name == null) {
      return null;
    }
    boolean pending = value != null && inUse != null && !value.equals(inUse);
    String source =
        pending ? (dynamic ? "pending_reconfigure" : "pending_restart") : "configuration";
    return new ServerSetting(name, inUse, unit(name), DEFAULTS.get(name), source, pending);
  }

  /** The unit of an option, from the suffix of its name ({@code (MB)}, {@code (s)} ...). */
  static @Nullable String unit(String name) {
    if (name.endsWith("(MB)")) {
      return "MB";
    }
    if (name.endsWith("(KB)")) {
      return "kB";
    }
    if (name.endsWith("(B)")) {
      return "B";
    }
    if (name.endsWith("(s)")) {
      return "s";
    }
    if (name.endsWith("(min)")) {
      return "min";
    }
    if (name.endsWith("(%)")) {
      return "percent";
    }
    return null;
  }
}
