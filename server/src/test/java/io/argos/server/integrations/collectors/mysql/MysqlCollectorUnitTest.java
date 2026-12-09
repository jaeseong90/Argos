/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.mysql;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.Variant;
import io.argos.server.integrations.items.ItemCatalog;
import io.argos.server.integrations.spi.CollectionItem;
import io.argos.server.integrations.spi.ItemResult;
import io.argos.server.integrations.spi.ItemStatus;
import io.argos.server.integrations.spi.dbm.InstallScript;
import io.argos.server.integrations.spi.dbm.WaitGroup;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SV-220 to T-SV-228 and T-SEC-110a: the MySQL collector's fixed tables and texts without a
 * database (ADR-0011 C-306): versions, wait groups, the EXPLAIN pre-check, the setup SQL per
 * variant and version, the item catalog, statement texts, setting masks, error mapping, hints and
 * the reason codes with their UI names. The behavior against real servers is {@code
 * MysqlCollectorIT}.
 */
@Tag("req:C-306")
class MysqlCollectorUnitTest {

  private static final String SENTINEL = "ARGOS_SEED_mysql_unit";

  private static MysqlProbe probe(String version, boolean aws, String account) {
    MysqlVersion v = MysqlVersion.parse(version, null, null);
    return new MysqlProbe(
        Instant.EPOCH,
        v,
        account,
        aws,
        true,
        true,
        Set.copyOf(MysqlInstallSql.CONSUMERS),
        Set.of(),
        true,
        true,
        false,
        1024,
        1024,
        10_000,
        Set.of(),
        Set.of(),
        false,
        true,
        false);
  }

  private static String sql(InstallScript s) {
    return s.steps().stream().map(InstallScript.Step::sql).collect(Collectors.joining("\n"));
  }

  @Test
  @DisplayName(
      "T-SV-220 versions: VERSION() of MySQL, MariaDB (also behind a 5.5.5- prefix) and Aurora,"
          + " comparisons, 8.0 features only for MySQL 8+, SHOW REPLICA STATUS from 8.0.22 and"
          + " MariaDB 10.5.1, setting texts (major.minor = newest patch, 10+ = MariaDB, unknown ="
          + " 8.4)")
  void versions() {
    MysqlVersion v = MysqlVersion.parse("8.4.3", "MySQL Community Server - GPL", null);
    assertThat(v).isEqualTo(new MysqlVersion(8, 4, 3, false, null));
    assertThat(v.mysql80()).isTrue();
    assertThat(v.replicaStatus()).isTrue();
    assertThat(MysqlVersion.parse("5.7.44-log", null, null))
        .isEqualTo(new MysqlVersion(5, 7, 44, false, null));
    assertThat(MysqlVersion.parse("8.0.21", null, null).replicaStatus()).isFalse();
    assertThat(MysqlVersion.parse("8.0.22", null, null).replicaStatus()).isTrue();
    MysqlVersion maria = MysqlVersion.parse("11.4.4-MariaDB-ubu2404", "mariadb.org", null);
    assertThat(maria).isEqualTo(new MysqlVersion(11, 4, 4, true, null));
    assertThat(maria.mysql80()).isFalse();
    assertThat(maria.replicaStatus()).isTrue();
    assertThat(MysqlVersion.parse("5.5.5-10.6.5-MariaDB", null, null))
        .isEqualTo(new MysqlVersion(10, 6, 5, true, null));
    assertThat(MysqlVersion.parse("10.4.30-MariaDB", null, null).replicaStatus()).isFalse();
    MysqlVersion aurora = MysqlVersion.parse("8.0.39", "Source distribution", "3.08.0");
    assertThat(aurora.isAurora()).isTrue();
    assertThat(aurora.aurora()).isEqualTo("3.08.0");
    assertThat(MysqlVersion.parse("8.0.39", null, " ").isAurora()).isFalse();
    assertThat(MysqlVersion.parse("garbage", null, null).major()).isZero();
    assertThat(MysqlVersion.parse(null, null, null).major()).isZero();

    assertThat(v.atLeast(8, 4, 3)).isTrue();
    assertThat(v.atLeast(8, 4, 4)).isFalse();
    assertThat(v.atLeast(8, 0, 99)).isTrue();
    assertThat(v.atLeast(9, 0, 0)).isFalse();
    assertThat(v.majorMinor()).isEqualTo("8.4");

    assertThat(MysqlVersion.ofSetting(null)).isEqualTo(MysqlVersion.NEWEST);
    assertThat(MysqlVersion.ofSetting(" ")).isEqualTo(MysqlVersion.NEWEST);
    assertThat(MysqlVersion.ofSetting("not a version")).isEqualTo(MysqlVersion.NEWEST);
    assertThat(MysqlVersion.ofSetting("5.7")).isEqualTo(new MysqlVersion(5, 7, 999, false, null));
    assertThat(MysqlVersion.ofSetting("5.7.5")).isEqualTo(new MysqlVersion(5, 7, 5, false, null));
    assertThat(MysqlVersion.ofSetting("10.11").mariadb()).isTrue();
    assertThat(MysqlVersion.ofSetting("10.11.6").mariadb()).isTrue();
    assertThat(MysqlVersion.ofMajorMinor("8.0").atLeast(8, 0, 28)).isTrue();
  }

  @Test
  @DisplayName(
      "T-SV-221 wait groups: no wait = CPU; InnoDB row lock, metadata and table locks, mutexes"
          + " and rw-locks = LOCK except redo log, binlog and commit order synch = COMMIT_LOG; redo"
          + " and binlog files = COMMIT_LOG, other files and table I/O = IO; sockets = NETWORK;"
          + " sleep and waits not instrumented = OTHER; Aurora waits; thread states when no event"
          + " is known")
  void waitGroups() {
    Map<String, WaitGroup> table = new LinkedHashMap<>();
    table.put("", WaitGroup.CPU);
    table.put(MysqlWaitGroups.ROW_LOCK_WAIT, WaitGroup.LOCK);
    table.put("wait/lock/metadata/sql/mdl", WaitGroup.LOCK);
    table.put("wait/lock/table/sql/handler", WaitGroup.LOCK);
    table.put("wait/synch/mutex/innodb/trx_sys_mutex", WaitGroup.LOCK);
    table.put("wait/synch/sxlock/innodb/hash_table_locks", WaitGroup.LOCK);
    table.put("wait/synch/cond/sql/MYSQL_BIN_LOG::COND_done", WaitGroup.COMMIT_LOG);
    table.put("wait/synch/mutex/innodb/log_sys_mutex", WaitGroup.COMMIT_LOG);
    table.put("wait/synch/cond/innodb/log_flusher_event", WaitGroup.COMMIT_LOG);
    table.put("wait/synch/cond/sql/Commit_order_manager::m_workers.cond", WaitGroup.COMMIT_LOG);
    table.put("wait/io/file/innodb/innodb_log_file", WaitGroup.COMMIT_LOG);
    table.put("wait/io/file/sql/binlog", WaitGroup.COMMIT_LOG);
    table.put("wait/io/file/innodb/innodb_data_file", WaitGroup.IO);
    table.put("wait/io/file/sql/io_cache", WaitGroup.IO);
    table.put("wait/io/table/sql/handler", WaitGroup.IO);
    table.put("wait/io/socket/sql/client_connection", WaitGroup.NETWORK);
    table.put("wait/io/aurora_respond_to_client", WaitGroup.NETWORK);
    table.put("wait/io/aurora_redo_log_flush", WaitGroup.COMMIT_LOG);
    table.put("wait/io/aurora_aurora_storage", WaitGroup.IO);
    table.put(MysqlWaitGroups.USER_SLEEP, WaitGroup.OTHER);
    table.put("wait/synch/cond/sql/Item_func_sleep::cond", WaitGroup.OTHER);
    table.put(MysqlWaitGroups.NOT_INSTRUMENTED, WaitGroup.OTHER);
    table.put("idle", WaitGroup.OTHER);
    table.forEach(
        (k, v) -> assertThat(MysqlWaitGroups.of(k.isEmpty() ? null : k)).as(k).isEqualTo(v));

    assertThat(MysqlWaitGroups.ofState("Waiting for table metadata lock"))
        .isEqualTo(WaitGroup.LOCK);
    assertThat(MysqlWaitGroups.ofState("Waiting for global read lock")).isEqualTo(WaitGroup.LOCK);
    assertThat(MysqlWaitGroups.ofState("waiting for handler commit"))
        .isEqualTo(WaitGroup.COMMIT_LOG);
    assertThat(MysqlWaitGroups.ofState("Waiting for its turn to commit"))
        .isEqualTo(WaitGroup.COMMIT_LOG);
    assertThat(MysqlWaitGroups.ofState("Sending to client")).isEqualTo(WaitGroup.NETWORK);
    assertThat(MysqlWaitGroups.ofState("User sleep")).isEqualTo(WaitGroup.OTHER);
    assertThat(MysqlWaitGroups.ofState("executing")).isNull();
    assertThat(MysqlWaitGroups.ofState(null)).isNull();
  }

  @Test
  @Tag("req:SEC-100")
  @DisplayName(
      "T-SEC-110a EXPLAIN pre-check: one SELECT (also in parentheses and after leading comments,"
          + " FOR UPDATE allowed) only; DML, DDL, CALL, WITH, SET, several statements, INTO (also"
          + " OUTFILE and variables), any comment or versioned comment in the body, NUL, functions"
          + " with side effects (SLEEP, GET_LOCK, LOAD_FILE, NEXTVAL, ...) and texts over 16,384"
          + " characters refused")
  void explainGuard() {
    assertThat(MysqlExplainGuard.explainable("SELECT * FROM orders WHERE id = 1")).isTrue();
    assertThat(MysqlExplainGuard.explainable("select\n  a.id from a join b on a.id = b.id"))
        .isTrue();
    assertThat(MysqlExplainGuard.explainable("(SELECT 1) UNION (SELECT 2)")).isTrue();
    assertThat(MysqlExplainGuard.explainable("SELECT * FROM t WHERE id = 1 FOR UPDATE")).isTrue();
    assertThat(MysqlExplainGuard.explainable("SELECT sleep_minutes FROM t")).isTrue();
    assertThat(MysqlExplainGuard.explainable("SELECT t.sleep (1) FROM t"))
        .as("a qualified name is no built-in function")
        .isTrue();
    assertThat(MysqlExplainGuard.explainable("SELECT into_date FROM t")).isTrue();

    List<String> refused =
        List.of(
            "DELETE FROM orders",
            "UPDATE orders SET a = 1",
            "INSERT INTO t SELECT * FROM u",
            "REPLACE INTO t VALUES (1)",
            "DROP TABLE orders",
            "CALL p()",
            "SET @a = 1",
            "WITH x AS (SELECT 1) SELECT * FROM x",
            "EXPLAIN SELECT 1",
            "SELECT 1; DELETE FROM orders",
            "SELECT 1;",
            "SELECT * INTO @x FROM t",
            "SELECT * FROM t INTO OUTFILE '/tmp/x'",
            "SELECT a FROM t INTO DUMPFILE '/tmp/x'",
            "SELECT 1 /* x */",
            "SELECT /*!50000 1 */",
            "SELECT 1 -- x",
            "SELECT 1 # x",
            "SELECT 'a" + (char) 0 + "'",
            "SELECT SLEEP(10)",
            "SELECT sleep (10) FROM t",
            "SELECT BENCHMARK(1000000, MD5('x'))",
            "SELECT GET_LOCK('x', 10)",
            "SELECT RELEASE_ALL_LOCKS()",
            "SELECT LOAD_FILE('/etc/passwd')",
            "SELECT MASTER_POS_WAIT('f', 4)",
            "SELECT WAIT_FOR_EXECUTED_GTID_SET('x')",
            "SELECT LAST_INSERT_ID(5)",
            "SELECT NEXTVAL(s)",
            "SELECT",
            "SELECTX FROM t",
            "",
            "SELECT " + "x".repeat(MysqlExplainGuard.MAX_LENGTH));
    for (String s : refused) {
      assertThat(MysqlExplainGuard.explainable(s)).as(s).isFalse();
    }
    assertThat(MysqlExplainGuard.explainable(null)).isFalse();

    assertThat(MysqlExplainGuard.withoutLeadingComments("  /* app=shop */ -- trace\n SELECT 1"))
        .isEqualTo("SELECT 1");
    assertThat(MysqlExplainGuard.withoutLeadingComments("# c\nSELECT 1")).isEqualTo("SELECT 1");
    assertThat(MysqlExplainGuard.withoutLeadingComments("/*!40001 SQL_NO_CACHE */ SELECT 1"))
        .as("a versioned comment is code")
        .startsWith("/*!");
    assertThat(MysqlExplainGuard.withoutLeadingComments("/* unterminated SELECT 1")).isEmpty();
    assertThat(MysqlExplainGuard.withoutLeadingComments("-- no newline")).isEmpty();
    assertThat(MysqlExplainGuard.withoutLeadingComments("--x SELECT")).isEqualTo("--x SELECT");
  }

  @Test
  @Tag("req:SEC-100")
  @DisplayName(
      "T-SEC-110b the procedures check what the pre-check checks: one SELECT by REGEXP, length,"
          + " ';', comments, INTO and the same side-effect functions, in the router and each"
          + " schema procedure; the schema procedure also refuses stored functions and plans with a"
          + " 1-second metadata lock timeout in plan JSON version 1 (a prepared SET that servers"
          + " without explain_json_format_version skip)")
  void procedureChecks() {
    String router = MysqlInstallSql.router("'argos'@'%'");
    String schema = MysqlInstallSql.schemaProcedure("shop", "'argos'@'%'", false);
    for (String body : List.of(router, schema)) {
      assertThat(body)
          .contains("CHAR_LENGTH(p_statement) > 16384")
          .contains("NOT REGEXP '^[[:space:](]*select[[:space:]]'")
          .contains("LOCATE(';', p_statement) > 0")
          .contains("LOCATE('/*', p_statement) > 0")
          .contains("LOCATE('#', p_statement) > 0")
          .contains("LOCATE('--', p_statement) > 0")
          .contains("into([^a-z0-9_$]|$)")
          .contains(MysqlExplainGuard.SIDE_EFFECT_FUNCTIONS)
          .contains("SIGNAL SQLSTATE '45000'");
    }
    assertThat(router)
        .contains("SQL SECURITY INVOKER")
        .contains("GRANT EXECUTE ON PROCEDURE argos.explain_statement TO 'argos'@'%';")
        .doesNotContain("DEFINER =");
    assertThat(schema)
        .contains("CREATE DEFINER = 'argos_explain'@'localhost' PROCEDURE `shop`.explain_statement")
        .contains("SQL SECURITY DEFINER")
        .contains("ROUTINE_TYPE = 'FUNCTION'")
        .contains("WHERE TABLE_TYPE = 'VIEW'")
        .contains("'argos: statements that read views are not explained'")
        .contains("SET SESSION lock_wait_timeout = 1;")
        .contains("CONCAT('EXPLAIN FORMAT=JSON ', p_statement)")
        .contains("GRANT SELECT, SHOW VIEW ON `shop`.* TO 'argos_explain'@'localhost';")
        .contains(
            "GRANT EXECUTE ON PROCEDURE `shop`.explain_statement TO 'argos_explain'@'localhost';")
        .contains("GRANT EXECUTE ON PROCEDURE `shop`.explain_statement TO 'argos'@'%';")
        .doesNotContain("GRANT SELECT ON `shop`.* TO 'argos'");
    assertThat(schema)
        .contains("DECLARE CONTINUE HANDLER FOR 1193, 1243 BEGIN END;")
        .contains(
            "PREPARE argos_explain_format FROM 'SET SESSION explain_json_format_version = 1';");
    assertThat(schema.indexOf("explain_json_format_version"))
        .as("the format is set before the EXPLAIN")
        .isLessThan(schema.indexOf("CONCAT('EXPLAIN FORMAT=JSON '"));
    assertThat(MysqlInstallSql.schemaProcedure("shop", "'argos'@'%'", false, false))
        .as("MariaDB has no plan format variable")
        .doesNotContain("explain_json_format_version")
        .contains("CONCAT('EXPLAIN FORMAT=JSON ', p_statement)");
    String aws = MysqlInstallSql.schemaProcedure("my`app", "'argos'@'%'", true);
    assertThat(aws)
        .contains("CREATE DEFINER = CURRENT_USER PROCEDURE `my``app`.explain_statement")
        .doesNotContain("'argos_explain'");
  }

  @Test
  @DisplayName(
      "T-SV-223a setup SQL, self-hosted MySQL 8.4: account with 3 connections, PROCESS,"
          + " REPLICATION CLIENT and SELECT on performance_schema only, consumers, a locked EXPLAIN"
          + " owner with a random password, router and one procedure per schema, REFERENCES per"
          + " schema, my.cnf and caching_sha2 notes; steps say who runs them and which items need"
          + " them; no password but the placeholder")
  void installSelfHosted84() {
    InstallScript s =
        new MysqlInstallSql().script(Variant.SELF_HOSTED, "8.4", "argos", List.of("shop", "crm"));
    String sql = sql(s);
    assertThat(sql)
        .contains("CREATE USER 'argos'@'%' IDENTIFIED BY '<password>' WITH MAX_USER_CONNECTIONS 3;")
        .contains("GRANT PROCESS, REPLICATION CLIENT ON *.* TO 'argos'@'%';")
        .contains("GRANT SELECT ON performance_schema.* TO 'argos'@'%';")
        .contains("UPDATE performance_schema.setup_consumers SET ENABLED = 'YES'")
        .contains("'events_statements_history'")
        .contains("'events_waits_current'")
        .contains(
            "CREATE USER IF NOT EXISTS 'argos_explain'@'localhost' IDENTIFIED BY RANDOM PASSWORD"
                + " ACCOUNT LOCK;")
        .contains("PROCEDURE `shop`.explain_statement")
        .contains("PROCEDURE `crm`.explain_statement")
        .contains("GRANT REFERENCES ON `shop`.* TO 'argos'@'%';")
        .contains("GRANT REFERENCES ON `crm`.* TO 'argos'@'%';")
        .contains("GRANT SELECT ON mysql.innodb_index_stats TO 'argos'@'%';")
        .doesNotContain("wait/lock/metadata/sql/mdl")
        .doesNotContain("SUPER")
        .doesNotContain("GRANT ALL")
        .doesNotContain("SELECT ON *.*")
        .doesNotContain("argos.enable_consumers");
    Matcher identified = Pattern.compile("IDENTIFIED BY '([^']*)'").matcher(sql);
    int placeholders = 0;
    while (identified.find()) {
      assertThat(identified.group(1)).isEqualTo("<password>");
      placeholders++;
    }
    assertThat(placeholders).isEqualTo(2);
    assertThat(s.steps())
        .allSatisfy(
            st -> {
              assertThat(st.purpose()).isNotBlank();
              assertThat(st.connectAs()).contains("administrator");
              assertThat(st.database()).isNull();
              assertThat(st.requiredFor()).isNotEmpty();
            });
    assertThat(s.steps().get(0).requiredFor())
        .contains("connection", "mysql_query_metrics", "mysql_indexes");
    assertThat(s.steps())
        .filteredOn(st -> st.sql().contains("explain_statement"))
        .allSatisfy(st -> assertThat(st.requiredFor()).containsExactly("mysql_plans"))
        .hasSize(3);
    assertThat(s.steps())
        .filteredOn(st -> st.sql().contains("GRANT REFERENCES"))
        .singleElement()
        .satisfies(st -> assertThat(st.requiredFor()).containsExactly("mysql_indexes"));
    String notes = String.join("\n", s.notes());
    assertThat(notes)
        .contains("[mysqld]")
        .contains("performance-schema-consumer-statements-digest = ON")
        .contains("max_digest_length = 4096")
        .contains("caching_sha2_password")
        .contains("DELIMITER")
        .doesNotContain("<schema>")
        .doesNotContain("parameter group");
  }

  @Test
  @DisplayName(
      "T-SV-223b setup SQL by version: 5.7 locks the EXPLAIN owner with an unusable hash and turns"
          + " on the metadata lock instrument; 5.6 grants the connection limit separately, has no"
          + " ACCOUNT LOCK and notes the missing max_execution_time; MariaDB 11 uses BINLOG MONITOR"
          + " and REPLICA MONITOR; unknown version = 8.4; <schema> placeholder without schemas")
  void installByVersion() {
    String v57 =
        sql(new MysqlInstallSql().script(Variant.SELF_HOSTED, "5.7.44", "argos", List.of("a")));
    assertThat(v57)
        .contains("IDENTIFIED BY '<password>' WITH MAX_USER_CONNECTIONS 3;")
        .contains(
            "IDENTIFIED WITH mysql_native_password AS '*THISISNOTAVALIDPASSWORDTHATCANBEUSEDHERE'"
                + " ACCOUNT LOCK;")
        .contains("WHERE NAME = 'wait/lock/metadata/sql/mdl';")
        .doesNotContain("RANDOM PASSWORD");
    InstallScript s56 =
        new MysqlInstallSql().script(Variant.SELF_HOSTED, "5.6", "argos", List.of("a"));
    assertThat(sql(s56))
        .contains("CREATE USER 'argos'@'%' IDENTIFIED BY '<password>';")
        .contains("GRANT USAGE ON *.* TO 'argos'@'%' WITH MAX_USER_CONNECTIONS 3;")
        .contains(
            "CREATE USER 'argos_explain'@'localhost' IDENTIFIED BY PASSWORD"
                + " '*THISISNOTAVALIDPASSWORDTHATCANBEUSEDHERE';")
        .doesNotContain("ACCOUNT LOCK")
        .doesNotContain("IF NOT EXISTS 'argos_explain'");
    assertThat(String.join("\n", s56.notes()))
        .contains("max_execution_time")
        .doesNotContain("caching_sha2");
    InstallScript maria =
        new MysqlInstallSql().script(Variant.SELF_HOSTED, "11.4", "argos", List.of("a"));
    assertThat(sql(s56))
        .as("a 5.6 procedure skips the format step on 5.6 and keeps working after upgrades")
        .contains("explain_json_format_version = 1");
    assertThat(sql(maria))
        .doesNotContain("explain_json_format_version")
        .contains("GRANT PROCESS, BINLOG MONITOR, REPLICA MONITOR ON *.* TO 'argos'@'%';")
        .contains("IDENTIFIED VIA unix_socket ACCOUNT LOCK;")
        .doesNotContain("REPLICATION CLIENT");
    assertThat(String.join("\n", maria.notes())).contains("MariaDB is outside the formal support");
    InstallScript unknown =
        new MysqlInstallSql().script(Variant.SELF_HOSTED, null, "mon'it", List.of());
    assertThat(sql(unknown))
        .contains("CREATE USER 'mon''it'@'%'")
        .contains("RANDOM PASSWORD")
        .contains("PROCEDURE `<schema>`.explain_statement")
        .contains("GRANT REFERENCES ON `<schema>`.* TO 'mon''it'@'%';");
    assertThat(String.join("\n", unknown.notes())).contains("Replace <schema>");
  }

  @Test
  @DisplayName(
      "T-SV-223c setup SQL for RDS and Aurora: the master user runs it, no EXPLAIN owner (the"
          + " schema procedures are the master user's), an optional event keeps the consumers on,"
          + " parameter group notes (cluster parameter group on Aurora) instead of my.cnf, instance"
          + " endpoints")
  void installAws() {
    InstallScript rds =
        new MysqlInstallSql().script(Variant.AWS_RDS, "8.0.39", "argos", List.of("shop"));
    String sql = sql(rds);
    assertThat(sql)
        .doesNotContain("'argos_explain'")
        .contains("CREATE DEFINER = CURRENT_USER PROCEDURE `shop`.explain_statement")
        .contains("CREATE EVENT IF NOT EXISTS argos.enable_consumers");
    assertThat(rds.steps())
        .allSatisfy(st -> assertThat(st.connectAs()).isEqualTo("the master user"));
    String notes = String.join("\n", rds.notes());
    assertThat(notes)
        .contains("DB parameter group")
        .contains("performance_schema = 1")
        .contains("instance endpoint")
        .doesNotContain("[mysqld]")
        .doesNotContain("cluster parameter group");
    InstallScript aurora =
        new MysqlInstallSql().script(Variant.AWS_AURORA, "8.0", "argos", List.of("shop"));
    assertThat(String.join("\n", aurora.notes())).contains("DB cluster parameter group");
  }

  @Test
  @DisplayName(
      "T-SV-224a catalog: six MySQL items with ids mysql_*, MySQL only, intervals (query metrics"
          + " and activity 10 s, activity down to 5 s, plans 1 min, metrics 15 s, settings 10 min,"
          + " indexes 1 h), all on by default and optional")
  void catalog() {
    List<CollectionItem> my =
        ItemCatalog.builtIn().stream()
            .filter(i -> i.vendors().equals(Set.of(Vendor.MYSQL)))
            .toList();
    assertThat(my)
        .extracting(CollectionItem::id)
        .containsExactly(
            "mysql_query_metrics",
            "mysql_activity",
            "mysql_plans",
            "mysql_metrics",
            "mysql_settings",
            "mysql_indexes");
    Map<String, CollectionItem> byId =
        my.stream().collect(Collectors.toMap(CollectionItem::id, i -> i));
    assertThat(byId.get("mysql_query_metrics").defaultInterval()).isEqualTo(Duration.ofSeconds(10));
    assertThat(byId.get("mysql_query_metrics").minimumInterval()).isEqualTo(Duration.ofSeconds(10));
    assertThat(byId.get("mysql_activity").defaultInterval()).isEqualTo(Duration.ofSeconds(10));
    assertThat(byId.get("mysql_activity").minimumInterval()).isEqualTo(Duration.ofSeconds(5));
    assertThat(byId.get("mysql_plans").defaultInterval()).isEqualTo(Duration.ofMinutes(1));
    assertThat(byId.get("mysql_metrics").defaultInterval()).isEqualTo(Duration.ofSeconds(15));
    assertThat(byId.get("mysql_metrics").minimumInterval()).isEqualTo(Duration.ofSeconds(10));
    assertThat(byId.get("mysql_settings").defaultInterval()).isEqualTo(Duration.ofMinutes(10));
    assertThat(byId.get("mysql_indexes").defaultInterval()).isEqualTo(Duration.ofHours(1));
    assertThat(my)
        .allSatisfy(
            i -> {
              assertThat(CollectionItem.ID.matcher(i.id()).matches()).isTrue();
              assertThat(i.enabledByDefault()).isTrue();
              assertThat(i.optional()).isTrue();
            });
    assertThat(new MysqlInstallSql().vendor()).isEqualTo(Vendor.MYSQL);
  }

  @Test
  @DisplayName(
      "T-SV-224b reason codes: every MySQL and shared collector reason has an English hint and a"
          + " name in the en and ko UI messages")
  void reasons() throws IOException {
    List<String> codes =
        List.of(
            Reasons.COLLECTION_THROTTLED,
            Reasons.QUERY_STATS_TRUNCATED,
            Reasons.METRICS_PARTIAL,
            Reasons.PRIVILEGE_MISSING,
            Reasons.QUERY_TIMEOUT,
            Reasons.MYSQL_PERFORMANCE_SCHEMA_OFF,
            Reasons.MYSQL_CONSUMER_DISABLED,
            Reasons.MYSQL_PROCESS_MISSING,
            Reasons.MYSQL_DIGEST_TABLE_FULL,
            Reasons.MYSQL_EXPLAIN_PROCEDURE_MISSING,
            Reasons.MYSQL_TEXT_LENGTH_SHORT,
            Reasons.MYSQL_METADATA_HIDDEN);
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

  @Test
  @DisplayName(
      "T-SV-225 statement texts: the sample statement when whole, else the digest text (cut when"
          + " it ends in '...' at the digest length), else the cut sample; at most 16,384"
          + " characters; row key schema:digest")
  void statementTexts() {
    MysqlProbe p = probe("8.4.3", false, "argos@%");
    assertThat(
            MysqlQueryMetricsItem.text(
                "SELECT * FROM t WHERE id = ?", "SELECT * FROM t WHERE id = 5", p))
        .isEqualTo(new MysqlQueryMetricsItem.Text("SELECT * FROM t WHERE id = 5", false));
    String longSample = "SELECT " + "a".repeat(1100);
    assertThat(MysqlQueryMetricsItem.text("SELECT `a` ...", longSample, p))
        .as("a sample at the text length is cut: the digest text")
        .isEqualTo(new MysqlQueryMetricsItem.Text("SELECT `a` ...", false));
    String longDigest = "SELECT " + "`b` , ".repeat(200) + "...";
    assertThat(MysqlQueryMetricsItem.text(longDigest, null, p))
        .isEqualTo(new MysqlQueryMetricsItem.Text(longDigest, true));
    assertThat(MysqlQueryMetricsItem.text(null, longSample, p))
        .isEqualTo(new MysqlQueryMetricsItem.Text(longSample, true));
    assertThat(MysqlQueryMetricsItem.text(null, " ", p)).isNull();
    MysqlQueryMetricsItem.Text huge =
        MysqlQueryMetricsItem.Text.of("SELECT " + "c".repeat(20_000), false);
    assertThat(huge.text()).hasSize(MysqlQueryMetricsItem.MAX_TEXT);
    assertThat(huge.truncated()).isTrue();
    assertThat(MysqlQueryMetricsItem.cut("x".repeat(1020), 1024)).isTrue();
    assertThat(MysqlQueryMetricsItem.cut("x".repeat(1019), 1024)).isFalse();
    assertThat(MysqlQueryMetricsItem.cut("x".repeat(5000), 0)).isFalse();
    assertThat(MysqlQueryMetricsItem.key("shop", "abc")).isEqualTo("shop:abc");
    assertThat(MysqlQueryMetricsItem.key(null, "abc")).isEqualTo(":abc");
  }

  @Test
  @DisplayName(
      "T-SV-226 settings: values of init_connect, init_file, init_replica, of names ending in a"
          + " password word and of names with secret, token or credential are withheld, password"
          + " policies are not; a persisted value is pending only when it differs from the running"
          + " one (ON = 1, OFF = 0)")
  void settings() {
    for (String name :
        List.of(
            "init_connect",
            "INIT_FILE",
            "init_slave",
            "init_replica",
            "report_password",
            "group_replication_recovery_password",
            "keyring_vault_token",
            "aws_secret_key",
            "authentication_ldap_simple_bind_root_pwd",
            "Authentication_LDAP_SASL_bind_root_pwd",
            "my_credential_file")) {
      assertThat(MysqlSettingsItem.hidden(name)).as(name).isTrue();
    }
    for (String name :
        List.of(
            "default_password_lifetime",
            "password_history",
            "validate_password.length",
            "validate_password_policy",
            "caching_sha2_password_digest_rounds",
            "disconnect_on_expired_password",
            "log_builtin_as_identified_by_password",
            "max_connections",
            "innodb_buffer_pool_size")) {
      assertThat(MysqlSettingsItem.hidden(name)).as(name).isFalse();
    }
    assertThat(MysqlSettingsItem.pendingRestart("ON", "1", true)).isFalse();
    assertThat(MysqlSettingsItem.pendingRestart("OFF", "ON", true)).isTrue();
    assertThat(MysqlSettingsItem.pendingRestart("134217728", "268435456", true)).isTrue();
    assertThat(MysqlSettingsItem.pendingRestart("134217728", "134217728", true)).isFalse();
    assertThat(MysqlSettingsItem.pendingRestart("134217728", "268435456", false)).isFalse();
    assertThat(MysqlSettingsItem.pendingRestart("utf8mb4", "UTF8MB4", true)).isFalse();
  }

  @Test
  @DisplayName(
      "T-SV-227 errors while collecting: denied table, column, privilege, database or routine ="
          + " privilege_missing with the account, unknown table or column ="
          + " mysql_performance_schema_off, dropped procedure = mysql_explain_procedure_missing,"
          + " timeouts = query_timeout, others to the runner; the detail is code and SQLSTATE,"
          + " never the server's message")
  void errors() {
    MysqlProbe p = probe("8.4.3", false, "argos@10.0.0.%");
    Map<Integer, String> table = new LinkedHashMap<>();
    table.put(1142, Reasons.PRIVILEGE_MISSING);
    table.put(1143, Reasons.PRIVILEGE_MISSING);
    table.put(1227, Reasons.PRIVILEGE_MISSING);
    table.put(1044, Reasons.PRIVILEGE_MISSING);
    table.put(1370, Reasons.PRIVILEGE_MISSING);
    table.put(1146, Reasons.MYSQL_PERFORMANCE_SCHEMA_OFF);
    table.put(1054, Reasons.MYSQL_PERFORMANCE_SCHEMA_OFF);
    table.put(1305, Reasons.MYSQL_EXPLAIN_PROCEDURE_MISSING);
    table.put(3024, Reasons.QUERY_TIMEOUT);
    table.put(1205, Reasons.QUERY_TIMEOUT);
    table.put(1317, Reasons.QUERY_TIMEOUT);
    table.forEach(
        (code, reason) -> {
          SQLException e =
              new SQLException("SELECT * FROM t WHERE x = '" + SENTINEL + "'", "42000", code);
          ItemResult r = MysqlItem.lost(e, p);
          assertThat(r).as("%d", code).isNotNull();
          assertThat(r.status()).isEqualTo(ItemStatus.WARNING);
          assertThat(r.reason()).isEqualTo(reason);
          assertThat(r.detail()).isEqualTo("MySQL error " + code + " (SQLSTATE 42000)");
          assertThat(r.toString()).doesNotContain(SENTINEL);
        });
    assertThat(MysqlItem.lost(new SQLException("x", "42000", 1142), p).hint())
        .contains("'argos'@'10.0.0.%'");
    assertThat(MysqlItem.lost(new SQLException("x", "HY000", 2013), p)).isNull();
    assertThat(MysqlItem.lost(new SQLException("x", "42000", 1064), p)).isNull();
    assertThat(MysqlItem.detail(new SQLException("secret text", null, 1)))
        .isEqualTo("MySQL error 1 (SQLSTATE )");
  }

  @Test
  @DisplayName(
      "T-SV-228 hints: the account as a quoted MySQL account, the fix SQL for consumers with the"
          + " my.cnf lines (self-hosted) or the reboot note (AWS), REPLICATION CLIENT or MariaDB's"
          + " monitor privileges, the digest table size, text length and REFERENCES")
  void hints() {
    assertThat(MysqlHints.account("argos@%")).isEqualTo("'argos'@'%'");
    assertThat(MysqlHints.account("a'b@host")).isEqualTo("'a''b'@'host'");
    assertThat(MysqlHints.account("solo")).isEqualTo("'solo'@'%'");
    assertThat(MysqlHints.account((String) null)).isEqualTo("<monitoring account>");
    MysqlProbe self = probe("8.4.3", false, "argos@%");
    MysqlProbe aws = probe("8.0.39", true, "argos@%");
    String consumers =
        MysqlHints.consumers(self, List.of("events_statements_current", "statements_digest"));
    assertThat(consumers)
        .contains(
            "UPDATE performance_schema.setup_consumers SET ENABLED = 'YES' WHERE NAME IN"
                + " ('events_statements_current', 'statements_digest');")
        .contains("performance-schema-consumer-events-statements-current = ON")
        .contains("performance-schema-consumer-statements-digest = ON");
    assertThat(MysqlHints.consumers(aws, List.of("statements_digest")))
        .contains("reboot")
        .doesNotContain("my.cnf");
    assertThat(MysqlHints.process(self)).contains("GRANT PROCESS ON *.* TO 'argos'@'%';");
    assertThat(MysqlHints.replication(self)).contains("GRANT REPLICATION CLIENT ON *.*");
    assertThat(MysqlHints.replication(probe("11.4.4-MariaDB", false, "argos@%")))
        .contains("GRANT BINLOG MONITOR, REPLICA MONITOR ON *.*");
    assertThat(MysqlHints.performanceSchemaGrant(self))
        .contains("GRANT SELECT ON performance_schema.* TO 'argos'@'%';");
    assertThat(MysqlHints.performanceSchemaOff(aws)).contains("parameter group");
    assertThat(MysqlHints.digestTableFull(self)).contains("10000 rows").contains("my.cnf");
    assertThat(MysqlHints.textLengthShort(aws)).contains("1024 bytes").contains("parameter group");
    assertThat(MysqlHints.metadataHidden(self))
        .contains("GRANT REFERENCES ON `<schema>`.* TO 'argos'@'%';");
  }

  @Test
  @Tag("req:SEC-100")
  @DisplayName(
      "T-SV-229 password literals leave the collector as '****': IDENTIFIED BY / WITH plugin BY"
          + " / AS, BY PASSWORD, PASSWORD(), SET PASSWORD [FOR], MASTER_PASSWORD, SOURCE_PASSWORD"
          + " and PASSWORD = in CHANGE REPLICATION SOURCE, double quotes, escapes and unterminated"
          + " literals; texts without them unchanged; statement texts and session texts redacted")
  void passwords() {
    String s = SENTINEL;
    List<String> texts =
        List.of(
            "CREATE USER 'a'@'%' IDENTIFIED BY '" + s + "'",
            "ALTER USER a IDENTIFIED WITH caching_sha2_password BY '" + s + "' REQUIRE SSL",
            "CREATE USER a IDENTIFIED WITH mysql_native_password AS '*" + s + "'",
            "GRANT ALL ON *.* TO a IDENTIFIED BY PASSWORD '*" + s + "'",
            "SET PASSWORD FOR 'a'@'%' = PASSWORD('" + s + "')",
            "SET PASSWORD = '" + s + "'",
            "set password for a@b='" + s + "'",
            "CHANGE MASTER TO MASTER_USER='r', MASTER_PASSWORD='" + s + "', MASTER_PORT=3306",
            "CHANGE REPLICATION SOURCE TO SOURCE_PASSWORD = \"" + s + "\"",
            "START REPLICA USER='r' PASSWORD='" + s + "'",
            "CREATE USER a IDENTIFIED BY 'it''s " + s + "'",
            "CREATE USER a IDENTIFIED BY 'x\\' " + s + "'",
            "CREATE USER a IDENTIFIED BY '" + s);
    for (String t : texts) {
      String r = MysqlPasswords.redact(t);
      assertThat(r).as(t).doesNotContain(s).contains("'****'");
    }
    assertThat(MysqlPasswords.redact("SELECT password_hash FROM users WHERE id = 1"))
        .isEqualTo("SELECT password_hash FROM users WHERE id = 1");
    assertThat(MysqlPasswords.redact("CREATE USER a IDENTIFIED BY RANDOM PASSWORD"))
        .isEqualTo("CREATE USER a IDENTIFIED BY RANDOM PASSWORD");
    assertThat(MysqlPasswords.redact(null)).isNull();
    MysqlProbe p = probe("5.7.44", false, "argos@%");
    MysqlQueryMetricsItem.Text text =
        MysqlQueryMetricsItem.text(null, "ALTER USER a IDENTIFIED BY '" + s + "'", p);
    assertThat(text).isNotNull();
    assertThat(text.text()).doesNotContain(s);
  }

  @Test
  @DisplayName(
      "T-SV-240 deadlocks of MySQL 5.6 and 5.7: the latest deadlock's time line is all that is"
          + " read of SHOW ENGINE INNODB STATUS; a poll adds the lock_deadlocks increase, or one"
          + " when that is zero but the time line changed; the first poll and a poll that read"
          + " nothing add nothing; a counter reset is no increase; sessions on 5.6 and MariaDB"
          + " before 10.5 are read without NESTING_EVENT_LEVEL")
  void deadlocks57() {
    String status56 =
        """
        =====================================
        2026-12-08 10:11:20 7f6a8e5c3700 INNODB MONITOR OUTPUT
        =====================================
        ------------------------
        LATEST DETECTED DEADLOCK
        ------------------------
        2026-12-08 10:11:12 7f6a8e5c3700
        *** (1) TRANSACTION:
        TRANSACTION 1234, ACTIVE 3 sec starting index read
        UPDATE accounts SET note = '%s' WHERE id = 2
        *** WE ROLL BACK TRANSACTION (2)
        ------------
        TRANSACTIONS
        ------------
        """
            .formatted(SENTINEL);
    assertThat(MysqlMetricsItem.latestDeadlock(status56))
        .isEqualTo("2026-12-08 10:11:12 7f6a8e5c3700");
    String status57 =
        status56.replace("10:11:12 7f6a8e5c3700\n*** (1)", "10:11:13 0x7f6a8e5c3700\n*** (1)");
    assertThat(MysqlMetricsItem.latestDeadlock(status57))
        .isEqualTo("2026-12-08 10:11:13 0x7f6a8e5c3700")
        .doesNotContain(SENTINEL);
    assertThat(MysqlMetricsItem.latestDeadlock("INNODB MONITOR OUTPUT\nTRANSACTIONS\n")).isEmpty();
    assertThat(MysqlMetricsItem.latestDeadlock(null)).isEmpty();

    MysqlMetricsItem.DeadlockCount c = new MysqlMetricsItem.DeadlockCount();
    assertThat(c.add(5.0, true, null)).as("first poll: baselines only").isZero();
    assertThat(c.add(null, false, null)).as("nothing read").isNull();
    assertThat(c.add(5.0, true, "2026-12-08 10:11:12 0x1"))
        .as("the joining transaction was the victim: counter unchanged, new time line")
        .isEqualTo(1L);
    assertThat(c.add(5.0, true, "2026-12-08 10:11:12 0x1")).as("same deadlock").isEqualTo(1L);
    assertThat(c.add(7.0, true, "2026-12-08 10:11:30 0x1"))
        .as("the counter's increase when it is larger")
        .isEqualTo(3L);
    assertThat(c.add(1.0, true, null))
        .as("server restart: counter reset, no deadlock")
        .isEqualTo(3L);
    assertThat(c.add(null, true, "2026-12-08 10:12:00 0x2"))
        .as("counter disabled: the time line alone")
        .isEqualTo(4L);
    assertThat(c.add(2.0, false, null)).as("monitor output not read: counter alone").isEqualTo(5L);
    assertThat(c.add(3.0, true, "2026-12-08 10:12:00 0x2"))
        .as("same time line: the counter's increase")
        .isEqualTo(6L);

    assertThat(MysqlActivityItem.nestingColumn(MysqlVersion.parse("5.6.51", null, null))).isFalse();
    assertThat(MysqlActivityItem.nestingColumn(MysqlVersion.parse("5.7.44", null, null))).isTrue();
    assertThat(MysqlActivityItem.nestingColumn(MysqlVersion.parse("8.4.3", null, null))).isTrue();
    assertThat(MysqlActivityItem.nestingColumn(MysqlVersion.parse("10.4.34-MariaDB", null, null)))
        .isFalse();
    assertThat(MysqlActivityItem.nestingColumn(MysqlVersion.parse("11.4.4-MariaDB", null, null)))
        .isTrue();
    assertThat(MysqlActivityItem.THREADS_TRX_FLAT.text()).doesNotContain("NESTING_EVENT_LEVEL");
    assertThat(MysqlActivityItem.THREADS_FLAT.text()).doesNotContain("NESTING_EVENT_LEVEL");
    assertThat(MysqlActivityItem.THREADS_TRX.text()).contains("s.NESTING_EVENT_LEVEL");
    assertThat(MysqlActivityItem.THREADS_TRX_FLAT.text())
        .isEqualTo(MysqlActivityItem.THREADS_TRX.text().replace("s.NESTING_EVENT_LEVEL", "0"));
  }

  @Test
  @Tag("req:SEC-100")
  @DisplayName(
      "T-SEC-109a the MySQL collector writes no log lines (no logger in the package: statement"
          + " texts, values and passwords cannot reach a log from it) and no error detail quotes the"
          + " server's message")
  void noLogging() throws IOException {
    Path root = Path.of(System.getProperty("argos.repositoryRoot", "."));
    Path dir = root.resolve("server/src/main/java/io/argos/server/integrations/collectors/mysql");
    List<Path> sources;
    try (var files = Files.list(dir)) {
      sources = files.filter(f -> f.toString().endsWith(".java")).toList();
    }
    assertThat(sources).hasSizeGreaterThan(10);
    for (Path f : sources) {
      String src = Files.readString(f, StandardCharsets.UTF_8);
      assertThat(src)
          .as(f.getFileName().toString())
          .doesNotContain("org.slf4j")
          .doesNotContain("System.out")
          .doesNotContain("System.err")
          .doesNotContain("printStackTrace")
          .doesNotContain(".getMessage()");
    }
  }

  @Test
  @DisplayName(
      "T-SV-433b MySQL plan estimates of both JSON formats: version 1 query_cost (no row"
          + " estimate), version 2 estimated_total_cost and estimated_rows of the root operation"
          + " (members of nested inputs skipped), with or without the query_plan wrapper;"
          + " nothing from a document that cannot be read")
  void planEstimates() {
    String v2 =
        "{\"query\": \"select 1\", \"inputs\": [{\"operation\": \"Table scan on orders\","
            + " \"estimated_rows\": 5.0, \"estimated_total_cost\": 0.75, \"inputs\": [{\"x\":"
            + " \"a}]\\\"b\", \"estimated_total_cost\": 99}]}], \"condition\": \"(orders.note ="
            + " 'x')\", \"operation\": \"Filter: (orders.note = 'x')\", \"access_type\":"
            + " \"filter\", \"estimated_rows\": 1.0000000149011612, \"estimated_total_cost\":"
            + " 0.75}";
    MysqlPlanJson.Estimates e = MysqlPlanJson.estimates(v2);
    assertThat(e.cost()).isEqualTo(0.75);
    assertThat(e.rows()).isEqualTo(1.0000000149011612);
    String wrapped =
        "{\"query\": \"select 1\", \"query_plan\": {\"inputs\": [{\"estimated_rows\": 7,"
            + " \"estimated_total_cost\": 3}], \"operation\": \"Nested loop inner join\","
            + " \"estimated_rows\": 12.5, \"estimated_total_cost\": 4.25e1}, \"query_type\":"
            + " \"select\", \"json_schema_version\": \"2.0\"}";
    e = MysqlPlanJson.estimates(wrapped);
    assertThat(e.cost()).isEqualTo(42.5);
    assertThat(e.rows()).isEqualTo(12.5);
    String v1 =
        "{\"query_block\": {\"select_id\": 1, \"cost_info\": {\"query_cost\": \"0.35\"},"
            + " \"table\": {\"table_name\": \"orders\", \"rows_examined_per_scan\": 1}}}";
    e = MysqlPlanJson.estimates(v1);
    assertThat(e.cost()).isEqualTo(0.35);
    assertThat(e.rows()).isNull();
    for (String bad : List.of("", "[1, 2]", "{\"estimated_total_cost\": ", "{\"a\": tru")) {
      e = MysqlPlanJson.estimates(bad);
      assertThat(e.cost()).as(bad).isNull();
      assertThat(e.rows()).as(bad).isNull();
    }
    assertThat(MysqlPlanJson.estimates(null).cost()).isNull();
  }

  @Test
  @Tag("req:C-321")
  @DisplayName(
      "T-SV-432a MySQL db_role: Aurora writer for the MASTER_SESSION_ID row of"
          + " REPLICA_HOST_STATUS, reader for any other session; the Aurora query reads the"
          + " instance's own row (@@aurora_server_id) with its session")
  void auroraRole() {
    assertThat(MysqlMetricsItem.auroraRole("MASTER_SESSION_ID")).isEqualTo("writer");
    assertThat(MysqlMetricsItem.auroraRole(" master_session_id ")).isEqualTo("writer");
    assertThat(MysqlMetricsItem.auroraRole("2a3c1e0f-1d11-4b9e-9f00-55e3b1a0c0de"))
        .isEqualTo("reader");
    assertThat(MysqlMetricsItem.auroraRole(null)).isEqualTo("reader");
    assertThat(MysqlMetricsItem.AURORA_LAG.text())
        .contains("SESSION_ID")
        .contains("REPLICA_LAG_IN_MILLISECONDS")
        .contains("SERVER_ID = @@aurora_server_id");
  }
}
