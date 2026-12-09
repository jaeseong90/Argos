/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.oracle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import io.argos.server.integrations.Variant;
import io.argos.server.integrations.items.ItemCatalog;
import io.argos.server.integrations.spi.CollectionItem;
import io.argos.server.integrations.spi.dbm.InstallScript;
import io.argos.server.integrations.spi.dbm.ServerSetting;
import io.argos.server.integrations.spi.dbm.SessionState;
import io.argos.server.integrations.spi.dbm.WaitGroup;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SV-254 to T-SV-257 and T-SEC-114b: the Oracle collector's fixed tables and texts without a
 * database (ADR-0011 C-298 and C-306): wait groups, session states, row keys, metric helpers, the
 * plan JSON, settings, the setup SQL per release and variant (least privilege: only the views of
 * the allow list) and the item catalog.
 */
@Tag("req:C-306")
class OracleCollectorUnitTest {

  @Test
  @DisplayName(
      "T-SV-254a wait groups: log file and LGWR events = COMMIT_LOG, resmgr:cpu = CPU, row and"
          + " table enqueues = LOCK, User and System I/O = IO, Commit = COMMIT_LOG, Application"
          + " and Concurrency = LOCK, Network = NETWORK, Scheduler = CPU, the rest = OTHER; Idle"
          + " is idle")
  void waitGroups() {
    Map<String, WaitGroup> table = new LinkedHashMap<>();
    table.put("User I/O|db file sequential read", WaitGroup.IO);
    table.put("User I/O|direct path read", WaitGroup.IO);
    table.put("System I/O|control file parallel write", WaitGroup.IO);
    table.put("Commit|log file sync", WaitGroup.COMMIT_LOG);
    table.put("System I/O|log file parallel write", WaitGroup.COMMIT_LOG);
    table.put("Configuration|log buffer space", WaitGroup.COMMIT_LOG);
    table.put("Configuration|log file switch completion", WaitGroup.COMMIT_LOG);
    table.put("Application|enq: TX - row lock contention", WaitGroup.LOCK);
    table.put("Application|enq: TM - contention", WaitGroup.LOCK);
    table.put("Concurrency|library cache lock", WaitGroup.LOCK);
    table.put("Concurrency|latch: cache buffers chains", WaitGroup.LOCK);
    table.put("Network|SQL*Net message to client", WaitGroup.NETWORK);
    table.put("Scheduler|resmgr:cpu quantum", WaitGroup.CPU);
    table.put("Configuration|enq: TX - allocate ITL entry", WaitGroup.LOCK);
    table.put("Other|enq: CF - contention", WaitGroup.OTHER);
    table.put("Cluster|gc cr request", WaitGroup.OTHER);
    table.put("Administrative|switch logfile command", WaitGroup.OTHER);
    table.forEach(
        (k, v) -> {
          String[] p = k.split("\\|", -1);
          assertThat(OracleWaitGroups.of(p[0], p[1])).as(k).isEqualTo(v);
        });
    assertThat(OracleWaitGroups.of(null, null)).isEqualTo(WaitGroup.OTHER);
    assertThat(OracleWaitGroups.idle("Idle")).isTrue();
    assertThat(OracleWaitGroups.idle("User I/O")).isFalse();
  }

  @Test
  @DisplayName(
      "T-SV-254b session states and keys: ACTIVE = active, INACTIVE with a transaction = idle in"
          + " transaction, without = idle, others (KILLED, SNIPED) = other; statement key"
          + " sql_id:plan_hash[:con_id]; text cut")
  void statesAndKeys() {
    assertThat(OracleActivityItem.state("ACTIVE", false)).isEqualTo(SessionState.ACTIVE);
    assertThat(OracleActivityItem.state("INACTIVE", true))
        .isEqualTo(SessionState.IDLE_IN_TRANSACTION);
    assertThat(OracleActivityItem.state("INACTIVE", false)).isEqualTo(SessionState.IDLE);
    assertThat(OracleActivityItem.state("KILLED", true)).isEqualTo(SessionState.OTHER);
    assertThat(OracleItem.sourceId("8n2x9cpv3bq1f", 1234567L, null))
        .isEqualTo("8n2x9cpv3bq1f:1234567");
    assertThat(OracleItem.sourceId("8n2x9cpv3bq1f", 1234567L, 3))
        .isEqualTo("8n2x9cpv3bq1f:1234567:3");
    assertThat(OracleItem.sourceId("8n2x9cpv3bq1f", null, null)).isEqualTo("8n2x9cpv3bq1f:0");
    assertThat(OracleItem.sourceId(null, 1L, null)).isNull();
    assertThat(OracleItem.cut("abcdef", 3)).isEqualTo("abc");
    assertThat(OracleItem.wasCut("abcdef", 3)).isTrue();
    Instant now = Instant.parse("2026-12-08T10:00:00Z");
    assertThat(OracleQueryMetricsItem.lookback(null, now)).isEqualTo(Duration.ofMinutes(5));
    assertThat(OracleQueryMetricsItem.lookback(now.minus(Duration.ofMinutes(4)), now))
        .isEqualTo(Duration.ofMinutes(8));
    assertThat(OracleQueryMetricsItem.lookback(now.minus(Duration.ofDays(2)), now))
        .isEqualTo(Duration.ofHours(6));
  }

  @Test
  @DisplayName(
      "T-SV-255a metric helpers: Data Guard lag intervals (+DD HH:MI:SS[.f]) in seconds, resource"
          + " limits (UNLIMITED = none), buffer cache hit ratio of an interval")
  void metricHelpers() {
    assertThat(OracleMetricsItem.intervalSeconds("+00 00:00:05")).isEqualTo(5.0);
    assertThat(OracleMetricsItem.intervalSeconds("+01 02:03:04")).isEqualTo(93_784.0);
    assertThat(OracleMetricsItem.intervalSeconds("+00 00:00:01.5")).isEqualTo(1.5);
    assertThat(OracleMetricsItem.intervalSeconds("-00 00:00:02")).isEqualTo(-2.0);
    assertThat(OracleMetricsItem.intervalSeconds("")).isNull();
    assertThat(OracleMetricsItem.intervalSeconds(null)).isNull();
    assertThat(OracleMetricsItem.limit(" 472")).isEqualTo(472L);
    assertThat(OracleMetricsItem.limit("  UNLIMITED")).isNull();
    assertThat(OracleMetricsItem.limit(null)).isNull();
    assertThat(OracleMetricsItem.hitRatio(10.0, 900.0, 100.0)).isEqualTo(99.0);
    assertThat(OracleMetricsItem.hitRatio(0.0, 0.0, 0.0)).isNull();
    assertThat(OracleMetricsItem.hitRatio(2_000.0, 900.0, 100.0)).isEqualTo(0.0);
    assertThat(OracleMetricsItem.hitRatio(null, 1.0, 1.0)).isNull();
  }

  @Test
  @DisplayName(
      "T-SV-255b plan JSON: V$SQL_PLAN rows as an array of objects with upper-case column keys,"
          + " numbers as numbers, texts escaped (quotes, backslashes, control characters); cost"
          + " and row estimate from the first line that has them")
  void planJson() {
    Map<String, Object> root = new LinkedHashMap<>();
    root.put("ID", 0L);
    root.put("OPERATION", "SELECT STATEMENT");
    root.put("COST", 3L);
    Map<String, Object> child = new LinkedHashMap<>();
    child.put("ID", 1L);
    child.put("PARENT_ID", 0L);
    child.put("OPERATION", "TABLE ACCESS");
    child.put("OPTIONS", "FULL");
    child.put("OBJECT_NAME", "ORD\"ERS\\x");
    child.put("FILTER_PREDICATES", "\"STATUS\"='NEW'\n\t");
    child.put("CARDINALITY", 12.5);
    assertThat(OraclePlansItem.json(List.of(root, child)))
        .isEqualTo(
            "[{\"ID\":0,\"OPERATION\":\"SELECT STATEMENT\",\"COST\":3},"
                + "{\"ID\":1,\"PARENT_ID\":0,\"OPERATION\":\"TABLE ACCESS\",\"OPTIONS\":\"FULL\","
                + "\"OBJECT_NAME\":\"ORD\\\"ERS\\\\x\","
                + "\"FILTER_PREDICATES\":\"\\\"STATUS\\\"='NEW'\\n\\t\",\"CARDINALITY\":12.5}]");
    assertThat(OraclePlansItem.json(List.of())).isEqualTo("[]");
    // the root line has the cost, not the cardinality (as V$SQL_PLAN shows it): the first that has
    assertThat(OraclePlansItem.first(List.of(root, child), "COST")).isEqualTo(3.0);
    assertThat(OraclePlansItem.first(List.of(root, child), "CARDINALITY")).isEqualTo(12.5);
    assertThat(OraclePlansItem.first(List.of(root), "CARDINALITY")).isNull();
  }

  @Test
  @DisplayName(
      "T-SV-255c settings: value in use, source default, alter_system (changed in memory) or"
          + " parameter_file, default value (12.2 column, else the value when default), pending"
          + " restart for a static parameter whose server parameter file value differs")
  void settings() {
    ServerSetting byDefault =
        OracleSettingsItem.setting("open_cursors", "300", "TRUE", "IMMEDIATE", "FALSE", null, null);
    assertThat(byDefault.source()).isEqualTo("default");
    assertThat(byDefault.defaultValue()).isEqualTo("300");
    assertThat(byDefault.pendingRestart()).isFalse();
    ServerSetting altered =
        OracleSettingsItem.setting(
            "open_cursors", "1000", "FALSE", "IMMEDIATE", "SYSTEM_MOD", "300", "1000");
    assertThat(altered.source()).isEqualTo("alter_system");
    assertThat(altered.defaultValue()).isEqualTo("300");
    assertThat(altered.pendingRestart()).isFalse();
    ServerSetting staticPending =
        OracleSettingsItem.setting("processes", "300", "FALSE", "FALSE", "FALSE", "100", "600");
    assertThat(staticPending.source()).isEqualTo("parameter_file");
    assertThat(staticPending.pendingRestart()).isTrue();
    ServerSetting staticSame =
        OracleSettingsItem.setting("processes", "300", "FALSE", "FALSE", "FALSE", null, "300");
    assertThat(staticSame.pendingRestart()).isFalse();
    assertThat(staticSame.defaultValue()).isNull();
  }

  @Test
  @DisplayName(
      "T-SV-256a setup SQL by release: a profile with sessions, CPU and reads per call, an"
          + " account that may only log in, SELECT on each allowed view one by one (V$CONTAINERS"
          + " from 12c), DBA_* metadata views; a C## name makes a common user with CONTAINER = ALL"
          + " and CONTAINER_DATA = ALL; local PDB users per listed PDB; RDS grants through"
          + " rdsadmin_util.grant_sys_object; run as SYS AS SYSDBA (RDS: the master user); 11g"
          + " RESOURCE_LIMIT note; invalid names refused")
  void installSqlReleases() {
    OracleInstallSql provider = new OracleInstallSql();
    assertThat(provider.vendor()).isEqualTo(Vendor.ORACLE);

    InstallScript v19 = provider.script(Variant.SELF_HOSTED, "19.0", "argos", List.of());
    String s19 = sql(v19);
    assertThat(s19)
        .contains("CREATE PROFILE ARGOS_MONITOR LIMIT")
        .contains("SESSIONS_PER_USER 5")
        .contains("CPU_PER_CALL 3000")
        .contains("LOGICAL_READS_PER_CALL 10000000")
        .contains("CREATE USER ARGOS IDENTIFIED BY \"<password>\" PROFILE ARGOS_MONITOR;")
        .contains("GRANT CREATE SESSION TO ARGOS;")
        .contains("GRANT SELECT ON SYS.V_$SQLSTATS TO ARGOS;")
        .contains("GRANT SELECT ON SYS.V_$CONTAINERS TO ARGOS;")
        .contains("GRANT SELECT ON SYS.DBA_INDEXES TO ARGOS;")
        .doesNotContain("CONTAINER = ALL")
        .doesNotContain("rdsadmin");
    assertThat(String.join("\n", v19.notes()))
        .contains("C##")
        .contains("SELECT_CATALOG_ROLE")
        .contains("ORA-01031")
        .doesNotContain("RESOURCE_LIMIT = TRUE");
    // only SYS can grant its views (a DBA gets ORA-01031, seen on Oracle Free 23ai)
    assertThat(v19.steps())
        .allSatisfy(step -> assertThat(step.connectAs()).startsWith("SYS AS SYSDBA"));
    assertThat(provider.script(Variant.AWS_RDS, "19.0", "argos", List.of()).steps())
        .allSatisfy(step -> assertThat(step.connectAs()).isEqualTo("the RDS master user"));

    String s11 = sql(provider.script(Variant.SELF_HOSTED, "11.2", "argos", List.of()));
    assertThat(s11).doesNotContain("V_$CONTAINERS").contains("GRANT SELECT ON SYS.V_$SQLSTATS");
    assertThat(
            String.join(
                "\n", provider.script(Variant.SELF_HOSTED, "11.2", "argos", List.of()).notes()))
        .contains("RESOURCE_LIMIT = TRUE");

    InstallScript common = provider.script(Variant.SELF_HOSTED, "23.4", "c##argos", List.of());
    String sc = sql(common);
    assertThat(sc)
        .contains("CREATE PROFILE C##ARGOS_MONITOR LIMIT")
        .contains(
            "CREATE USER C##ARGOS IDENTIFIED BY \"<password>\" PROFILE C##ARGOS_MONITOR"
                + " CONTAINER = ALL;")
        .contains("GRANT SELECT ON SYS.V_$SESSION TO C##ARGOS CONTAINER = ALL;")
        .contains("ALTER USER C##ARGOS SET CONTAINER_DATA = ALL CONTAINER = CURRENT;");
    assertThat(common.steps())
        .last()
        .satisfies(s -> assertThat(s.database()).isEqualTo("CDB$ROOT"));

    InstallScript pdbs =
        provider.script(Variant.SELF_HOSTED, "19.0", "argos", List.of("SALES", "HR"));
    assertThat(pdbs.steps()).hasSize(6);
    assertThat(pdbs.steps())
        .filteredOn(s -> "HR".equals(s.database()))
        .hasSize(3)
        .allSatisfy(s -> assertThat(s.sql()).startsWith("ALTER SESSION SET CONTAINER = HR;\n"));

    InstallScript rds = provider.script(Variant.AWS_RDS, "19.0", "argos", List.of("IGNORED"));
    String sr = sql(rds);
    assertThat(sr)
        .contains("EXEC rdsadmin.rdsadmin_util.grant_sys_object('V_$SQLSTATS', 'ARGOS', 'SELECT');")
        .contains("EXEC rdsadmin.rdsadmin_util.grant_sys_object('DBA_INDEXES', 'ARGOS', 'SELECT');")
        .doesNotContain("GRANT SELECT ON SYS.")
        .doesNotContain("ALTER SESSION SET CONTAINER");
    assertThat(rds.steps()).allSatisfy(s -> assertThat(s.connectAs()).contains("RDS master user"));
    // RDS has no common users.
    assertThat(sql(provider.script(Variant.AWS_RDS, "19.0", "c##argos", List.of())))
        .doesNotContain("CONTAINER = ALL");

    InstallScript unknown = provider.script(Variant.SELF_HOSTED, null, "argos", List.of());
    assertThat(sql(unknown)).contains("V_$CONTAINERS");
    assertThat(String.join("\n", unknown.notes())).contains("Oracle 11g");

    for (String bad : List.of("argos;drop", "\"argos\"", "1argos", "arg os", "", "a'b")) {
      assertThatThrownBy(() -> provider.script(Variant.SELF_HOSTED, "19.0", bad, List.of()))
          .as(bad)
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  @Tag("req:C-298")
  @Tag("req:SEC-100")
  @DisplayName(
      "T-SEC-114b Oracle setup SQL is least privilege: SELECT only on views of the allow list,"
          + " never a role (SELECT_CATALOG_ROLE, DBA), an ANY privilege, EXECUTE, or a write;"
          + " every view an item needs is granted")
  void installSqlLeastPrivilege() {
    Pattern grant = Pattern.compile("GRANT SELECT ON SYS\\.([A-Z_$]+) TO");
    Pattern rds = Pattern.compile("grant_sys_object\\('([A-Z_$]+)'");
    for (String version :
        new String[] {null, "11.2", "12.1", "12.2", "18.0", "19.0", "21.0", "23.4"}) {
      for (Variant v : List.of(Variant.SELF_HOSTED, Variant.AWS_RDS)) {
        for (String user : List.of("argos", "c##argos")) {
          String s = sql(new OracleInstallSql().script(v, version, user, List.of()));
          String upper = s.toUpperCase(Locale.ROOT);
          String what = version + " " + v + " " + user;
          assertThat(upper)
              .as(what)
              .doesNotContain("SELECT_CATALOG_ROLE")
              .doesNotContain(" ANY ")
              .doesNotContain("GRANT DBA")
              .doesNotContain("GRANT RESOURCE")
              .doesNotContain("GRANT CONNECT ")
              .doesNotContain("GRANT EXECUTE")
              .doesNotContain("GRANT INSERT")
              .doesNotContain("GRANT UPDATE")
              .doesNotContain("GRANT DELETE")
              .doesNotContain("GRANT ALTER")
              .doesNotContain("DBA_HIST")
              .doesNotContain("ACTIVE_SESSION_HISTORY")
              .doesNotContain("SQL_MONITOR")
              .doesNotContain("SYSDBA")
              .contains("\"<PASSWORD>\"");
          Set<String> granted = new TreeSet<>();
          Matcher m = (v == Variant.AWS_RDS ? rds : grant).matcher(s);
          while (m.find()) {
            String object = m.group(1);
            granted.add(object.startsWith("V_$") ? "V$" + object.substring(3) : object);
          }
          assertThat(OracleViews.ALLOWED).as(what).containsAll(granted);
          List<String> needed = new ArrayList<>();
          for (CollectionItem i : OracleItems.all()) {
            needed.addAll(((OracleItem) i).views());
          }
          assertThat(granted).as(what).containsAll(needed);
          if (!"11.2".equals(version)) {
            assertThat(granted).as(what).contains("V$CONTAINERS");
          }
        }
      }
    }
  }

  @Test
  @DisplayName(
      "T-SV-257a version numbers and grants: major and second number of a dotted version,"
          + " 0 when missing; V$x is granted as SYS.V_$x, dictionary views by their name")
  void versionsAndGrantNames() {
    assertThat(OracleProbe.number("19.0.0.0.0", 1)).isEqualTo(19);
    assertThat(OracleProbe.number("19.24.0.0.0", 2)).isEqualTo(24);
    assertThat(OracleProbe.number("11.2.0.2.0", 2)).isEqualTo(2);
    assertThat(OracleProbe.number("Oracle Database 23ai", 1)).isZero();
    assertThat(OracleProbe.number(null, 1)).isZero();
    assertThat(OracleViews.grantName("V$SQLSTATS")).isEqualTo("V_$SQLSTATS");
    assertThat(OracleViews.grantName("DBA_INDEXES")).isEqualTo("DBA_INDEXES");
    assertThat(OracleInstallSql.views(11)).doesNotContain("V$CONTAINERS");
    assertThat(OracleInstallSql.views(19)).contains("V$CONTAINERS", "DBA_TABLESPACE_USAGE_METRICS");
  }

  @Test
  @DisplayName(
      "T-SV-257b catalog: six Oracle items with ids oracle_*, Oracle only, intervals (query"
          + " metrics and plans 60 s, activity 10 s down to 5 s, metrics 15 s, settings 10 min,"
          + " indexes 1 h), all on by default")
  void catalog() {
    List<CollectionItem> items =
        ItemCatalog.builtIn().stream()
            .filter(i -> i.vendors().equals(Set.of(Vendor.ORACLE)))
            .toList();
    assertThat(items)
        .extracting(CollectionItem::id)
        .containsExactly(
            "oracle_query_metrics",
            "oracle_activity",
            "oracle_plans",
            "oracle_metrics",
            "oracle_settings",
            "oracle_indexes");
    Map<String, CollectionItem> byId =
        items.stream().collect(Collectors.toMap(CollectionItem::id, i -> i));
    assertThat(byId.get("oracle_query_metrics").defaultInterval())
        .isEqualTo(Duration.ofSeconds(60));
    assertThat(byId.get("oracle_activity").defaultInterval()).isEqualTo(Duration.ofSeconds(10));
    assertThat(byId.get("oracle_activity").minimumInterval()).isEqualTo(Duration.ofSeconds(5));
    assertThat(byId.get("oracle_metrics").defaultInterval()).isEqualTo(Duration.ofSeconds(15));
    assertThat(byId.get("oracle_settings").defaultInterval()).isEqualTo(Duration.ofMinutes(10));
    assertThat(byId.get("oracle_indexes").defaultInterval()).isEqualTo(Duration.ofHours(1));
    assertThat(items)
        .allSatisfy(
            i -> {
              assertThat(CollectionItem.ID.matcher(i.id()).matches()).isTrue();
              assertThat(i.enabledByDefault()).isTrue();
              assertThat(i.minimumInterval()).isLessThanOrEqualTo(i.defaultInterval());
            });
  }

  @Test
  @DisplayName(
      "T-SEC-113b (Oracle) statement texts lose the passwords of IDENTIFIED BY (and the old one"
          + " of REPLACE) before they leave the collector (texts, session texts, plan texts)")
  void passwordsRedacted() {
    assertThat(OracleItem.cut("CREATE USER ARGOS_MON IDENTIFIED BY \"Ar9x\" PROFILE P", 4000))
        .isEqualTo("CREATE USER ARGOS_MON IDENTIFIED BY **** PROFILE P");
    assertThat(OracleItem.redact("alter user scott identified by tiger replace lion"))
        .isEqualTo("alter user scott identified by **** replace ****");
    assertThat(
            OracleItem.redact(
                "CREATE DATABASE LINK l CONNECT TO u IDENTIFIED BY s3cr3t USING 'svc'"))
        .doesNotContain("s3cr3t")
        .contains("USING 'svc'");
    assertThat(OracleItem.cut("ALTER USER a IDENTIFIED BY \"cut-off", 4000))
        .doesNotContain("cut-off");
    String plain = "SELECT r.name FROM shop.orders r WHERE r.status = :1";
    assertThat(OracleItem.cut(plain, 4000)).isEqualTo(plain);
    String replace = "CREATE OR REPLACE VIEW v AS SELECT 'identified' AS x FROM dual";
    assertThat(OracleItem.redact(replace)).isEqualTo(replace);
  }

  @Test
  @Tag("req:C-321")
  @DisplayName(
      "T-SV-432b Oracle db_role = V$DATABASE.DATABASE_ROLE in lower case with underscores"
          + " (PRIMARY, PHYSICAL STANDBY, SNAPSHOT STANDBY, LOGICAL STANDBY, FAR SYNC); none"
          + " when unknown")
  void dbRole() {
    assertThat(OracleMetricsItem.dbRole("PRIMARY")).isEqualTo("primary");
    assertThat(OracleMetricsItem.dbRole("PHYSICAL STANDBY")).isEqualTo("physical_standby");
    assertThat(OracleMetricsItem.dbRole("SNAPSHOT STANDBY")).isEqualTo("snapshot_standby");
    assertThat(OracleMetricsItem.dbRole("LOGICAL STANDBY")).isEqualTo("logical_standby");
    assertThat(OracleMetricsItem.dbRole(" FAR  SYNC ")).isEqualTo("far_sync");
    assertThat(OracleMetricsItem.dbRole(null)).isNull();
    assertThat(OracleMetricsItem.dbRole(" ")).isNull();
  }

  @Test
  @Tag("req:C-298")
  @Tag("req:C-306")
  @DisplayName(
      "T-SV-434a Oracle index usage tracking: DBA_INDEX_USAGE and V$INDEX_USAGE_INFO are on the"
          + " allow list (no pack) and granted from 12.2 (SYSDBA and RDS paths), not on 11.2 or"
          + " 12.1; the statements pass the allow list; an index without a use row is 0 only"
          + " when tracking is on and the instance ran 7 days, else unknown; no MONITORING USAGE")
  void indexUsageTracking() {
    assertThat(OracleViews.ALLOWED).contains("DBA_INDEX_USAGE", "V$INDEX_USAGE_INFO");
    assertThat(OracleViews.DICTIONARY_VIEWS.get("DBA_INDEX_USAGE")).contains("no pack");
    assertThat(OracleInstallSql.views(11, 2)).doesNotContain("DBA_INDEX_USAGE");
    assertThat(OracleInstallSql.views(12, 1))
        .doesNotContain("DBA_INDEX_USAGE", "V$INDEX_USAGE_INFO")
        .contains("V$CONTAINERS");
    assertThat(OracleInstallSql.views(12, 2)).contains("DBA_INDEX_USAGE", "V$INDEX_USAGE_INFO");
    assertThat(OracleInstallSql.views(19)).contains("DBA_INDEX_USAGE", "V$INDEX_USAGE_INFO");
    OracleInstallSql provider = new OracleInstallSql();
    assertThat(sql(provider.script(Variant.SELF_HOSTED, "19.0", "argos", List.of())))
        .contains("GRANT SELECT ON SYS.DBA_INDEX_USAGE TO ARGOS;")
        .contains("GRANT SELECT ON SYS.V_$INDEX_USAGE_INFO TO ARGOS;");
    assertThat(sql(provider.script(Variant.AWS_RDS, "19.0", "argos", List.of())))
        .contains("grant_sys_object('DBA_INDEX_USAGE', 'ARGOS', 'SELECT')")
        .contains("grant_sys_object('V_$INDEX_USAGE_INFO', 'ARGOS', 'SELECT')");
    assertThat(sql(provider.script(Variant.SELF_HOSTED, "12.1.0.2", "argos", List.of())))
        .doesNotContain("INDEX_USAGE");
    assertThat(sql(provider.script(Variant.SELF_HOSTED, "11.2", "argos", List.of())))
        .doesNotContain("INDEX_USAGE");
    for (var statement :
        List.of(OracleSql.INDEX_USAGE, OracleSql.INDEX_USAGE_INFO, OracleSql.INSTANCE_AGE)) {
      assertThat(OracleViews.violations(statement.text())).as(statement.text()).isEmpty();
      assertThat(statement.text().toUpperCase(Locale.ROOT))
          .doesNotContain("MONITORING")
          .doesNotContain("ALTER ");
    }
    assertThat(OracleSql.INDEX_USAGE.text()).contains("total_access_count");

    long week = Duration.ofDays(7).toSeconds();
    assertThat(OracleIndexesItem.usageState(1L, week)).isEqualTo("tracked");
    assertThat(OracleIndexesItem.usageState(null, week + 1)).isEqualTo("tracked");
    assertThat(OracleIndexesItem.usageState(1L, week - 1)).isEqualTo("tracking_too_short");
    assertThat(OracleIndexesItem.usageState(1L, null)).isEqualTo("tracking_too_short");
    assertThat(OracleIndexesItem.usageState(0L, week * 4)).isEqualTo("tracking_off");

    OracleIndexesItem.Usage tracked =
        new OracleIndexesItem.Usage(Map.of("APP.IX_USED", 42L, "APP.IX_ZERO", 0L), true);
    assertThat(tracked.scans("APP.IX_USED")).isEqualTo(42L);
    assertThat(tracked.scans("APP.IX_ZERO")).isZero();
    assertThat(tracked.scans("APP.IX_NEVER")).as("no row after a week = unused").isZero();
    OracleIndexesItem.Usage young = new OracleIndexesItem.Usage(Map.of("APP.IX_USED", 3L), false);
    assertThat(young.scans("APP.IX_USED")).isEqualTo(3L);
    assertThat(young.scans("APP.IX_NEVER")).as("too early to call it unused").isNull();
  }

  private static String sql(InstallScript s) {
    return s.steps().stream().map(InstallScript.Step::sql).collect(Collectors.joining("\n"));
  }
}
