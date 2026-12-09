/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.postgres;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.Variant;
import io.argos.server.integrations.items.ItemCatalog;
import io.argos.server.integrations.spi.CollectionItem;
import io.argos.server.integrations.spi.dbm.InstallScript;
import io.argos.server.integrations.spi.dbm.WaitGroup;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * T-SV-191 to T-SV-195: the PostgreSQL collector's fixed tables and texts without a database
 * (ADR-0011 C-306): wait groups, the collector's EXPLAIN pre-check, the setup SQL per variant and
 * version, setting masks, the item catalog and the reason codes with their hints and UI names.
 */
class PostgresCollectorUnitTest {

  @Test
  @DisplayName(
      "T-SV-191 wait groups: no wait (and Performance Insights CPU) = CPU, Lock and BufferPin ="
          + " LOCK, LWLock = LOCK except WAL insert/write and SyncRep = COMMIT_LOG, IO = IO"
          + " except WAL and commit sync (Aurora XactSync, AuroraStorageLogAllocate) ="
          + " COMMIT_LOG, Client = NETWORK, the rest (Timeout, Activity, Extension, IPC) = OTHER;"
          + " 9.6 type names (LWLockNamed, LWLockTranche)")
  void waitGroups() {
    Map<String, WaitGroup> table = new java.util.LinkedHashMap<>();
    table.put("|", WaitGroup.CPU);
    table.put("CPU|", WaitGroup.CPU);
    table.put("Lock|transactionid", WaitGroup.LOCK);
    table.put("Lock|relation", WaitGroup.LOCK);
    table.put("BufferPin|BufferPin", WaitGroup.LOCK);
    table.put("LWLock|BufferMapping", WaitGroup.LOCK);
    table.put("LWLock|buffer_content", WaitGroup.LOCK);
    table.put("LWLock|WALWrite", WaitGroup.COMMIT_LOG);
    table.put("LWLock|WALInsert", WaitGroup.COMMIT_LOG);
    table.put("LWLock|SyncRep", WaitGroup.COMMIT_LOG);
    table.put("LWLockNamed|WALWriteLock", WaitGroup.COMMIT_LOG);
    table.put("LWLockTranche|wal_insert", WaitGroup.COMMIT_LOG);
    table.put("LWLockTranche|buffer_mapping", WaitGroup.LOCK);
    table.put("IO|DataFileRead", WaitGroup.IO);
    table.put("IO|BufFileWrite", WaitGroup.IO);
    table.put("IO|WALSync", WaitGroup.COMMIT_LOG);
    table.put("IO|WALWrite", WaitGroup.COMMIT_LOG);
    table.put("IO|XactSync", WaitGroup.COMMIT_LOG);
    table.put("IO|AuroraStorageLogAllocate", WaitGroup.COMMIT_LOG);
    table.put("IPC|SyncRep", WaitGroup.COMMIT_LOG);
    table.put("IPC|BgWorkerShutdown", WaitGroup.OTHER);
    table.put("Client|ClientRead", WaitGroup.NETWORK);
    table.put("Client|ClientWrite", WaitGroup.NETWORK);
    table.put("Timeout|PgSleep", WaitGroup.OTHER);
    table.put("Activity|WalWriterMain", WaitGroup.OTHER);
    table.put("Extension|Extension", WaitGroup.OTHER);
    table.forEach(
        (k, v) -> {
          String[] p = k.split("\\|", -1);
          assertThat(PostgresWaitGroups.of(p[0].isEmpty() ? null : p[0], p[1])).as(k).isEqualTo(v);
        });
    assertThat(PostgresWaitGroups.of(null, null)).isEqualTo(WaitGroup.CPU);
  }

  @Test
  @DisplayName(
      "T-SV-192 EXPLAIN pre-check: one plain SELECT/WITH/VALUES (FOR UPDATE allowed), keywords"
          + " in literals, comments, dollar quotes and quoted names ignored, DML, INTO, several"
          + " statements, unterminated and over-long texts refused, $n only from 16")
  void explainGuard() {
    int v16 = 160_004;
    int v15 = 150_008;
    assertThat(PostgresExplainGuard.refusal("SELECT * FROM orders WHERE id = 1", v15)).isNull();
    assertThat(PostgresExplainGuard.refusal("  with x AS (select 1) SELECT * FROM x;", v15))
        .isNull();
    assertThat(PostgresExplainGuard.refusal("(SELECT 1) UNION (SELECT 2)", v15)).isNull();
    assertThat(PostgresExplainGuard.refusal("VALUES (1), (2)", v15)).isNull();
    assertThat(PostgresExplainGuard.refusal("SELECT * FROM t WHERE id = 1 FOR UPDATE", v15))
        .isNull();
    assertThat(PostgresExplainGuard.refusal("SELECT * FROM t FOR NO KEY UPDATE SKIP LOCKED", v15))
        .isNull();
    assertThat(PostgresExplainGuard.refusal("SELECT 'delete from t; update' AS x", v15)).isNull();
    assertThat(PostgresExplainGuard.refusal("SELECT E'it\\'s; delete' AS x", v15)).isNull();
    assertThat(PostgresExplainGuard.refusal("SELECT $$ insert; $$, $a$ drop $a$", v15)).isNull();
    assertThat(PostgresExplainGuard.refusal("SELECT \"update\" FROM t", v15))
        .as("a quoted identifier named update is still a word")
        .isEqualTo("not_select");
    assertThat(PostgresExplainGuard.refusal("SELECT 1 /* delete /* nested */ ; */ -- x;\n", v15))
        .isNull();

    assertThat(PostgresExplainGuard.refusal("DELETE FROM orders", v15)).isEqualTo("not_select");
    assertThat(PostgresExplainGuard.refusal("UPDATE orders SET a = 1", v15))
        .isEqualTo("not_select");
    assertThat(PostgresExplainGuard.refusal("EXPLAIN ANALYZE SELECT 1", v15))
        .isEqualTo("not_select");
    assertThat(
            PostgresExplainGuard.refusal(
                "WITH d AS (DELETE FROM orders RETURNING *) SELECT * FROM d", v15))
        .isEqualTo("not_select");
    assertThat(PostgresExplainGuard.refusal("SELECT * INTO copy FROM orders", v15))
        .isEqualTo("not_select");
    assertThat(PostgresExplainGuard.refusal("SELECT 1; DELETE FROM orders", v15))
        .isEqualTo("multiple_statements");
    assertThat(PostgresExplainGuard.refusal("SELECT 1;;  ", v15)).isNull();
    assertThat(PostgresExplainGuard.refusal("SELECT 'unterminated", v15)).isEqualTo("unterminated");
    assertThat(PostgresExplainGuard.refusal("SELECT 1 /* open", v15)).isEqualTo("unterminated");
    assertThat(PostgresExplainGuard.refusal("  -- only a comment", v15)).isEqualTo("empty");
    assertThat(PostgresExplainGuard.refusal("SELECT " + "1,".repeat(20_000) + "1", v15))
        .isEqualTo("too_long");
    assertThat(PostgresExplainGuard.refusal("SELECT * FROM t WHERE id = $1", v15))
        .isEqualTo("parameters");
    assertThat(PostgresExplainGuard.refusal("SELECT * FROM t WHERE id = $1", v16)).isNull();
    assertThat(PostgresExplainGuard.tokens("SELECT a$b, $1, \"Mixed\"\"Q\" FROM s.t"))
        .containsExactly("select", "a$b", "Mixed\"Q", "from", "s", "t");
  }

  @Test
  @DisplayName(
      "T-SV-193a setup SQL, self-hosted 17: account with server-side limits and CONNECTION"
          + " LIMIT 5, pg_monitor, track_activity_query_size, extension and EXPLAIN function per"
          + " database, argos_explain NOLOGIN with pg_read_all_data, SECURITY DEFINER with fixed"
          + " search_path and no PUBLIC execute; the password only as <password>")
  void installSelfHosted() {
    InstallScript s =
        new PostgresInstallSql().script(Variant.SELF_HOSTED, "17.2", "argos", List.of("shop"));
    String all = sql(s);
    assertThat(all)
        .contains("CREATE ROLE argos WITH LOGIN PASSWORD '<password>'")
        .contains("CONNECTION LIMIT 5")
        .contains("ALTER ROLE argos SET statement_timeout = '5s';")
        .contains("ALTER ROLE argos SET lock_timeout = '100ms';")
        .contains("ALTER ROLE argos SET idle_in_transaction_session_timeout = '30s';")
        .contains("ALTER ROLE argos SET default_transaction_read_only = on;")
        .contains("GRANT pg_monitor TO argos;")
        .contains("ALTER SYSTEM SET track_activity_query_size = 4096;")
        .contains("GRANT CONNECT ON DATABASE shop TO argos;")
        .contains("CREATE EXTENSION IF NOT EXISTS pg_stat_statements;")
        .contains("NOLOGIN")
        .contains("GRANT pg_read_all_data TO argos_explain;")
        .contains("SECURITY DEFINER")
        .contains("SET search_path = public, pg_temp")
        .contains("SET lock_timeout = '100ms'")
        .contains("ALTER FUNCTION argos.explain_statement(text) OWNER TO argos_explain;")
        .contains("REVOKE ALL ON FUNCTION argos.explain_statement(text) FROM PUBLIC;")
        .contains("GRANT EXECUTE ON FUNCTION argos.explain_statement(text) TO argos;")
        .contains("EXPLAIN (GENERIC_PLAN, FORMAT JSON)")
        .doesNotContain("argos.pg_stat_activity()")
        .doesNotContain("rds_superuser")
        .doesNotContain("CURRENT_USER");
    assertThat(s.steps()).allSatisfy(st -> assertThat(st.connectAs()).contains("superuser"));
    assertThat(s.steps())
        .filteredOn(st -> st.sql().contains("CREATE EXTENSION"))
        .singleElement()
        .satisfies(st -> assertThat(st.database()).isEqualTo("shop"));
    assertThat(s.steps())
        .filteredOn(st -> st.sql().contains("explain_statement(query_text text)"))
        .singleElement()
        .satisfies(
            st -> {
              assertThat(st.database()).isEqualTo("shop");
              assertThat(st.requiredFor()).containsExactly(PostgresPlansItem.ID);
            });
    assertThat(s.steps().get(0).requiredFor())
        .contains("connection", PostgresQueryMetricsItem.ID, PostgresIndexesItem.ID);
    Matcher pw = Pattern.compile("'<password>'").matcher(all);
    int count = 0;
    while (pw.find()) {
      count++;
    }
    assertThat(count).as("the account step and its ALTER variant only").isEqualTo(2);
    assertThat(String.join("\n", s.notes()))
        .contains("shared_preload_libraries")
        .contains("restart")
        .contains("pg_stat_statements.max");
  }

  @Test
  @DisplayName(
      "T-SV-193b setup SQL, AWS RDS and Aurora: master user (rds_superuser), parameter groups"
          + " instead of ALTER SYSTEM, ownership hand-over through GRANT/REVOKE argos_explain TO"
          + " CURRENT_USER, Aurora: instance endpoint and aurora_replica_status")
  void installAws() {
    InstallScript rds =
        new PostgresInstallSql().script(Variant.AWS_RDS, "16.3", "argos", List.of());
    String sql = sql(rds);
    assertThat(sql)
        .doesNotContain("ALTER SYSTEM")
        .contains("GRANT argos_explain TO CURRENT_USER;")
        .contains("REVOKE argos_explain FROM CURRENT_USER;")
        .contains("current_database()");
    assertThat(rds.steps()).allSatisfy(st -> assertThat(st.connectAs()).contains("rds_superuser"));
    assertThat(String.join("\n", rds.notes()))
        .contains("DB parameter group")
        .doesNotContain("cluster");
    InstallScript aurora =
        new PostgresInstallSql().script(Variant.AWS_AURORA, "15.6", "argos", List.of("app"));
    assertThat(String.join("\n", aurora.notes()))
        .contains("DB cluster parameter group")
        .contains("instance endpoint")
        .contains("aurora_replica_status()");
  }

  @Test
  @DisplayName(
      "T-SV-193c setup SQL by version: 9.6 has no pg_monitor (SECURITY DEFINER wrappers"
          + " argos.pg_stat_activity() and argos.pg_stat_statements(boolean) per database, EXECUTE"
          + " only for the account), before 14 SELECT grants per schema for argos_explain, before 16"
          + " no GENERIC_PLAN note; unknown version = newest; quoted names")
  void installByVersion() {
    InstallScript v96 =
        new PostgresInstallSql().script(Variant.SELF_HOSTED, "9.6.24", "argos", List.of("a", "b"));
    String sql = sql(v96);
    assertThat(sql)
        .doesNotContain("pg_monitor")
        .doesNotContain("pg_read_all_data")
        .contains("CREATE OR REPLACE FUNCTION argos.pg_stat_activity()")
        .contains("CREATE OR REPLACE FUNCTION argos.pg_stat_statements(showtext boolean)")
        .contains("REVOKE ALL ON FUNCTION argos.pg_stat_activity() FROM PUBLIC;")
        .contains("GRANT SELECT ON ALL TABLES IN SCHEMA public TO argos_explain;");
    assertThat(v96.steps())
        .filteredOn(st -> st.sql().contains("argos.pg_stat_activity()"))
        .extracting(InstallScript.Step::database)
        .containsExactly("a", "b");
    assertThat(String.join("\n", v96.notes()))
        .contains("GENERIC_PLAN")
        .contains("pg_read_all_data")
        .contains("9.6");
    String v13 =
        sql(new PostgresInstallSql().script(Variant.SELF_HOSTED, "13", "argos", List.of()));
    assertThat(v13).contains("GRANT pg_monitor TO argos;").doesNotContain("pg_read_all_data");
    InstallScript unknown =
        new PostgresInstallSql().script(Variant.SELF_HOSTED, null, "Mon User", List.of());
    assertThat(sql(unknown))
        .contains("CREATE ROLE \"Mon User\" WITH LOGIN")
        .contains("GRANT pg_read_all_data TO argos_explain;");
    assertThat(String.join("\n", unknown.notes())).contains("Written for PostgreSQL 18");
    assertThat(PostgresInstallSql.major("9.6")).isEqualTo(9);
    assertThat(PostgresInstallSql.major("18beta1")).isEqualTo(PostgresInstallSql.NEWEST);
    assertThat(PostgresInstallSql.major(" 12.4 ")).isEqualTo(12);
  }

  @Test
  @DisplayName(
      "T-SV-194a settings masks: whole value of passphrase, secret, token and *password settings,"
          + " password=/secret=/token=/*_key= assignments in conninfo and commands; other values"
          + " as they are")
  void settingMasks() {
    assertThat(
            PostgresSettingsItem.mask(
                "primary_conninfo", "host=db1 port=5432 user=rep password='s3 cr3t' sslmode=x"))
        .isEqualTo("host=db1 port=5432 user=rep password=**** sslmode=x");
    assertThat(
            PostgresSettingsItem.mask(
                "archive_command", "AWS_SECRET_ACCESS_KEY=abc123 PGPASSWORD=x wal-g push %p"))
        .isEqualTo("AWS_SECRET_ACCESS_KEY=**** PGPASSWORD=**** wal-g push %p");
    assertThat(PostgresSettingsItem.mask("ssl_passphrase_command", "echo hunter2"))
        .isEqualTo("****");
    assertThat(PostgresSettingsItem.mask("password_encryption", "scram-sha-256"))
        .isEqualTo("scram-sha-256");
    assertThat(PostgresSettingsItem.mask("ssl_passphrase_command_supports_reload", "off"))
        .isEqualTo("off");
    assertThat(PostgresSettingsItem.mask("myext.api_token", "t0k")).isEqualTo("****");
    assertThat(PostgresSettingsItem.mask("shared_buffers", "16384")).isEqualTo("16384");
    assertThat(PostgresSettingsItem.mask("x", null)).isNull();
    assertThat(PostgresSettingsItem.mask("x", "")).isEmpty();
  }

  @Test
  @DisplayName(
      "T-SV-194b statement texts: the literal after PASSWORD (CREATE/ALTER ROLE, also E''"
          + " and doubled quotes) and password=/pwd= values of connection strings become ****;"
          + " placeholders and other texts stay as they are")
  void textRedaction() {
    assertThat(PostgresShared.redact("ALTER ROLE app PASSWORD 'hunter2'"))
        .isEqualTo("ALTER ROLE app PASSWORD '****'");
    assertThat(
            PostgresShared.redact(
                "CREATE ROLE x LOGIN ENCRYPTED password 'it''s \\ secret' VALID UNTIL 'infinity'"))
        .isEqualTo("CREATE ROLE x LOGIN ENCRYPTED password '****' VALID UNTIL 'infinity'");
    assertThat(PostgresShared.redact("ALTER USER x WITH PASSWORD E'a\\'b'"))
        .isEqualTo("ALTER USER x WITH PASSWORD '****'");
    assertThat(
            PostgresShared.redact(
                "SELECT dblink_connect('host=h user=u password=s3cr3t dbname=d')"))
        .isEqualTo("SELECT dblink_connect('host=h user=u password=**** dbname=d')");
    assertThat(PostgresShared.redact("SELECT * FROM users WHERE pwd = $1 AND password=?"))
        .isEqualTo("SELECT * FROM users WHERE pwd = $1 AND password=?");
    assertThat(PostgresShared.redact("ALTER ROLE app PASSWORD $1"))
        .isEqualTo("ALTER ROLE app PASSWORD $1");
    assertThat(PostgresShared.redact("SELECT 1")).isEqualTo("SELECT 1");
    assertThat(PostgresShared.redact(null)).isNull();
  }

  @Test
  @DisplayName(
      "T-SV-195a catalog: six PostgreSQL items with ids pg_*, PostgreSQL only, intervals"
          + " (query metrics and activity 10 s, activity down to 5 s, plans 30 s down to 10 s,"
          + " metrics 15 s, settings 10 min, indexes 1 h), all on by default and optional; the"
          + " plans item's reserve for one more plan fits the budget of its shortest interval")
  void catalog() {
    List<CollectionItem> pg =
        ItemCatalog.builtIn().stream()
            .filter(i -> i.vendors().equals(java.util.Set.of(Vendor.POSTGRESQL)))
            .toList();
    assertThat(pg)
        .extracting(CollectionItem::id)
        .containsExactly(
            "pg_query_metrics",
            "pg_activity",
            "pg_plans",
            "pg_metrics",
            "pg_settings",
            "pg_indexes");
    Map<String, CollectionItem> byId =
        pg.stream().collect(Collectors.toMap(CollectionItem::id, i -> i));
    assertThat(byId.get("pg_query_metrics").defaultInterval()).isEqualTo(Duration.ofSeconds(10));
    assertThat(byId.get("pg_activity").minimumInterval()).isEqualTo(Duration.ofSeconds(5));
    assertThat(byId.get("pg_plans").defaultInterval()).isEqualTo(Duration.ofSeconds(30));
    assertThat(byId.get("pg_plans").minimumInterval()).isEqualTo(Duration.ofSeconds(10));
    // A run's budget is half its interval (IntegrationRunner): with a reserve as long as the
    // budget of the shortest interval, a target polled every 10 seconds got no plan at all.
    assertThat(PostgresPlansItem.RESERVE)
        .isLessThan(byId.get("pg_plans").minimumInterval().dividedBy(2));
    assertThat(byId.get("pg_metrics").defaultInterval()).isEqualTo(Duration.ofSeconds(15));
    assertThat(byId.get("pg_metrics").minimumInterval()).isEqualTo(Duration.ofSeconds(10));
    assertThat(byId.get("pg_settings").defaultInterval()).isEqualTo(Duration.ofMinutes(10));
    assertThat(byId.get("pg_indexes").defaultInterval()).isEqualTo(Duration.ofHours(1));
    assertThat(pg)
        .allSatisfy(
            i -> {
              assertThat(CollectionItem.ID.matcher(i.id()).matches()).isTrue();
              assertThat(i.enabledByDefault()).isTrue();
              assertThat(i.optional()).isTrue();
            });
  }

  @Test
  @DisplayName(
      "T-SV-195b reason codes: every PostgreSQL and shared collector reason has an English hint"
          + " and a name in the en and ko UI messages")
  void reasons() throws IOException {
    List<String> codes =
        List.of(
            Reasons.COLLECTION_THROTTLED,
            Reasons.QUERY_STATS_TRUNCATED,
            Reasons.METRICS_PARTIAL,
            Reasons.PG_STAT_STATEMENTS_MISSING,
            Reasons.PG_STAT_STATEMENTS_NOT_LOADED,
            Reasons.PG_STAT_STATEMENTS_NOT_IN_PATH,
            Reasons.PG_STAT_STATEMENTS_UNTRUSTED,
            Reasons.PG_STAT_STATEMENTS_EVICTING,
            Reasons.PG_MONITOR_MISSING,
            Reasons.PG_QUERY_SIZE_SMALL,
            Reasons.PG_EXPLAIN_FUNCTION_MISSING,
            Reasons.PG_EXPLAIN_FUNCTION_UNSAFE);
    String unknown = Reasons.hint(Reasons.UNKNOWN_ERROR);
    Path root = Path.of(System.getProperty("argos.repositoryRoot", "."));
    String en =
        Files.readString(
            root.resolve("ui/src/locales/en/integrations.json"), StandardCharsets.UTF_8);
    String ko =
        Files.readString(
            root.resolve("ui/src/locales/ko/integrations.json"), StandardCharsets.UTF_8);
    List<String> missing = new ArrayList<>();
    for (String c : codes) {
      assertThat(Reasons.hint(c)).as(c).isNotBlank().isNotEqualTo(unknown);
      if (!en.contains("\"" + c + "\":") || !ko.contains("\"" + c + "\":")) {
        missing.add(c);
      }
    }
    assertThat(missing).as("reason names missing in the UI messages").isEmpty();
  }

  private static String sql(InstallScript s) {
    return s.steps().stream().map(InstallScript.Step::sql).collect(Collectors.joining("\n"));
  }
}
