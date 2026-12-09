/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.sqlserver;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.Variant;
import io.argos.server.integrations.items.ItemCatalog;
import io.argos.server.integrations.spi.CollectionItem;
import io.argos.server.integrations.spi.dbm.DeadlockReport;
import io.argos.server.integrations.spi.dbm.InstallScript;
import io.argos.server.integrations.spi.dbm.ServerSetting;
import io.argos.server.integrations.spi.dbm.WaitGroup;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SV-250 to T-SV-253 and T-SEC-114a: the SQL Server collector's fixed tables and texts without a
 * database (ADR-0011 C-306): wait groups, row keys, deadlock report assembly, settings, missing
 * index facts, the setup SQL per version and variant (least privilege), the item catalog and the
 * reason codes.
 */
@Tag("req:C-306")
class SqlServerCollectorUnitTest {

  @Test
  @DisplayName(
      "T-SV-250a wait groups: running = CPU, scheduler yield and parallelism = CPU, LCK_M_* and"
          + " page latches = LOCK, PAGEIOLATCH_* and I/O completion = IO, WRITELOG and"
          + " HADR_SYNC_COMMIT = COMMIT_LOG, ASYNC_NETWORK_IO = NETWORK, the rest = OTHER;"
          + " background sleeps are benign")
  void waitGroups() {
    Map<String, WaitGroup> table = new LinkedHashMap<>();
    table.put("", WaitGroup.CPU);
    table.put("SOS_SCHEDULER_YIELD", WaitGroup.CPU);
    table.put("CXPACKET", WaitGroup.CPU);
    table.put("CXSYNC_PORT", WaitGroup.CPU);
    table.put("THREADPOOL", WaitGroup.CPU);
    table.put("LCK_M_X", WaitGroup.LOCK);
    table.put("lck_m_s", WaitGroup.LOCK);
    table.put("PAGELATCH_EX", WaitGroup.LOCK);
    table.put("LATCH_EX", WaitGroup.LOCK);
    table.put("TRANSACTION_MUTEX", WaitGroup.LOCK);
    table.put("PAGEIOLATCH_SH", WaitGroup.IO);
    table.put("IO_COMPLETION", WaitGroup.IO);
    table.put("WRITELOG", WaitGroup.COMMIT_LOG);
    table.put("HADR_SYNC_COMMIT", WaitGroup.COMMIT_LOG);
    table.put("LOG_RATE_GOVERNOR", WaitGroup.COMMIT_LOG);
    table.put("ASYNC_NETWORK_IO", WaitGroup.NETWORK);
    table.put("HADR_TRANSPORT_FLOW_CONTROL", WaitGroup.NETWORK);
    table.put("RESOURCE_SEMAPHORE", WaitGroup.OTHER);
    table.put("WAITFOR", WaitGroup.OTHER);
    table.forEach((k, v) -> assertThat(SqlServerWaitGroups.of(k)).as(k).isEqualTo(v));
    assertThat(SqlServerWaitGroups.of(null)).isEqualTo(WaitGroup.CPU);
    assertThat(SqlServerWaitGroups.benign("LAZYWRITER_SLEEP")).isTrue();
    assertThat(SqlServerWaitGroups.benign("SLEEP_TASK")).isTrue();
    assertThat(SqlServerWaitGroups.benign("WRITELOG")).isFalse();
    assertThat(SqlServerWaitGroups.benign("LCK_M_X")).isFalse();
  }

  @Test
  @DisplayName(
      "T-SV-250b row keys and blockers: query hash hex : FNV-64 of the plan handle : offset; no"
          + " key without a hash; blockers of the request and its waiting tasks, positive, not"
          + " itself, once each")
  void rowKeys() {
    byte[] hash = {0x0a, (byte) 0xff, 0x00, 0x10, 0x01, 0x02, 0x03, 0x04};
    byte[] plan = new byte[64];
    plan[0] = 6;
    assertThat(SqlServerRows.hex(hash)).isEqualTo("0aff001001020304");
    assertThat(SqlServerRows.hash64(plan)).hasSize(16).matches("[0-9a-f]{16}");
    assertThat(SqlServerRows.hash64(new byte[0])).isEqualTo("cbf29ce484222325");
    assertThat(SqlServerRows.sourceId(hash, plan, 120))
        .isEqualTo("0aff001001020304:" + SqlServerRows.hash64(plan) + ":120");
    assertThat(SqlServerRows.sourceId(null, plan, 0)).isNull();
    assertThat(SqlServerRows.cut("abcdef", 4)).isEqualTo("abcd");
    assertThat(SqlServerRows.wasCut("abcdef", 4)).isTrue();
    assertThat(SqlServerRows.wasCut("abcd", 4)).isFalse();
    assertThat(SqlServerActivityItem.blockers("51", 52L, "53, 0,51,,abc,53"))
        .containsExactly("52", "53");
    assertThat(SqlServerActivityItem.blockers("51", 0L, null)).isEmpty();
    assertThat(SqlServerQueryMetricsItem.module("dbo", "usp_orders")).isEqualTo("dbo.usp_orders");
    assertThat(SqlServerQueryMetricsItem.module(null, "usp_orders")).isEqualTo("usp_orders");
    assertThat(SqlServerQueryMetricsItem.module("dbo", null)).isNull();
  }

  @Test
  @DisplayName(
      "T-SV-250c lookback: twice the time since the previous poll, at least 5 minutes, at most 6"
          + " hours; the first poll looks back 5 minutes")
  void lookback() {
    Instant now = Instant.parse("2026-12-08T10:00:00Z");
    assertThat(SqlServerQueryMetricsItem.lookback(null, now)).isEqualTo(Duration.ofMinutes(5));
    assertThat(SqlServerQueryMetricsItem.lookback(now.minusSeconds(60), now))
        .isEqualTo(Duration.ofMinutes(5));
    assertThat(SqlServerQueryMetricsItem.lookback(now.minus(Duration.ofMinutes(10)), now))
        .isEqualTo(Duration.ofMinutes(20));
    assertThat(SqlServerQueryMetricsItem.lookback(now.minus(Duration.ofDays(1)), now))
        .isEqualTo(Duration.ofHours(6));
  }

  @Test
  @DisplayName(
      "T-SV-251 deadlock reports: the rows of one report (same time and document) become one"
          + " report with every process, the victim marked, its session id, the id"
          + " xe:<micros>:<hash of the sorted process ids> whatever the row order; a document over"
          + " 1 MiB is dropped (the processes stay); rows without a time are dropped; the XE time"
          + " text is UTC datetime2 with 7 digits")
  void deadlocks() {
    Instant at = Instant.parse("2026-12-08T01:02:03.123456Z");
    String doc = "<deadlock><victim-list><victimProcess id=\"process1\"/></victim-list></deadlock>";
    SqlServerDeadlocksItem.Row a =
        new SqlServerDeadlocksItem.Row(
            at,
            "process1",
            null,
            doc,
            "process1",
            "53",
            "shop",
            "app",
            "svc",
            "KEY: 5:1",
            "X",
            "UPDATE t SET x = 1");
    SqlServerDeadlocksItem.Row b =
        new SqlServerDeadlocksItem.Row(
            at,
            "process1",
            null,
            doc,
            "process2",
            "54",
            "shop",
            "app",
            "svc",
            "KEY: 5:2",
            "U",
            "UPDATE t SET x = 2");
    List<DeadlockReport> one = SqlServerDeadlocksItem.reports(List.of(a, b));
    assertThat(one).hasSize(1);
    DeadlockReport r = one.get(0);
    assertThat(r.at()).isEqualTo(at);
    assertThat(r.victimSessionId()).isEqualTo("53");
    assertThat(r.processes()).hasSize(2);
    assertThat(r.processes().get(0).victim()).isTrue();
    assertThat(r.processes().get(1).victim()).isFalse();
    assertThat(r.processes().get(1).lockMode()).isEqualTo("U");
    assertThat(r.rawReport()).isEqualTo(doc);
    assertThat(r.id()).startsWith("xe:" + (at.getEpochSecond() * 1_000_000L + 123_456) + ":");
    assertThat(SqlServerDeadlocksItem.reports(List.of(b, a)).get(0).id()).isEqualTo(r.id());
    assertThat(SqlServerDeadlocksItem.reportId(at, List.of("process1", "process2")))
        .isEqualTo(r.id());

    String big = "<deadlock>" + "x".repeat(SqlServerDeadlocksItem.MAX_REPORT_CHARS) + "</deadlock>";
    SqlServerDeadlocksItem.Row c =
        new SqlServerDeadlocksItem.Row(
            at.plusSeconds(1),
            "process9",
            null,
            big,
            "process9",
            "60",
            null,
            null,
            null,
            null,
            null,
            null);
    SqlServerDeadlocksItem.Row noTime =
        new SqlServerDeadlocksItem.Row(
            null, "p", null, doc, "p", "1", null, null, null, null, null, null);
    List<DeadlockReport> two = SqlServerDeadlocksItem.reports(List.of(a, b, c, noTime));
    assertThat(two).hasSize(2);
    assertThat(two.get(1).rawReport()).isNull();
    assertThat(two.get(1).processes())
        .singleElement()
        .satisfies(p -> assertThat(p.victim()).isTrue());

    assertThat(SqlServerDeadlocksItem.xeTime(Instant.parse("2026-12-08T01:02:03.123456789Z")))
        .isEqualTo("2026-12-08T01:02:03.1234560");
  }

  @Test
  @DisplayName(
      "T-SV-252 settings and indexes: the value in use, pending reconfigure or restart when the"
          + " configured value differs, the default of the option and the unit from its name;"
          + " missing index facts; buffer cache hit ratio; plan cost and row estimate from"
          + " Showplan XML")
  void settingsAndIndexes() {
    ServerSetting pending =
        SqlServerSettingsItem.setting("max server memory (MB)", "4096", "2147483647", true);
    assertThat(pending).isNotNull();
    assertThat(pending.value()).isEqualTo("2147483647");
    assertThat(pending.unit()).isEqualTo("MB");
    assertThat(pending.defaultValue()).isEqualTo("2147483647");
    assertThat(pending.source()).isEqualTo("pending_reconfigure");
    assertThat(pending.pendingRestart()).isTrue();
    ServerSetting staticOption =
        SqlServerSettingsItem.setting("user connections", "100", "0", false);
    assertThat(staticOption.source()).isEqualTo("pending_restart");
    ServerSetting same =
        SqlServerSettingsItem.setting("cost threshold for parallelism", "50", "50", true);
    assertThat(same.source()).isEqualTo("configuration");
    assertThat(same.pendingRestart()).isFalse();
    assertThat(same.defaultValue()).isEqualTo("5");
    assertThat(same.unit()).isNull();
    assertThat(SqlServerSettingsItem.setting(null, "1", "1", true)).isNull();
    assertThat(SqlServerSettingsItem.unit("remote login timeout (s)")).isEqualTo("s");
    assertThat(SqlServerSettingsItem.unit("fill factor (%)")).isEqualTo("percent");
    assertThat(SqlServerSettingsItem.unit("network packet size (B)")).isEqualTo("B");

    assertThat(
            SqlServerIndexesItem.missingFact(
                "[shop].[dbo].[orders]", "[customer_id]", null, "[total]", 12, 87.6))
        .isEqualTo("[shop].[dbo].[orders] eq([customer_id]) incl([total]) seeks=12 impact=88%");
    assertThat(SqlServerIndexesItem.missingFact("t", null, "[d]", null, 1, null))
        .isEqualTo("t ineq([d]) seeks=1");

    assertThat(SqlServerMetricsItem.hitRatio(90L, 100L)).isEqualTo(90.0);
    assertThat(SqlServerMetricsItem.hitRatio(120L, 100L)).isEqualTo(100.0);
    assertThat(SqlServerMetricsItem.hitRatio(1L, 0L)).isNull();
    assertThat(SqlServerMetricsItem.hitRatio(null, 10L)).isNull();

    String plan =
        "<ShowPlanXML><BatchSequence><Batch><Statements><StmtSimple StatementEstRows=\"42.5\""
            + " StatementSubTreeCost=\"0.0328\"><QueryPlan><RelOp EstimateRows=\"7\""
            + " EstimatedTotalSubtreeCost=\"0.01\"/></QueryPlan></StmtSimple></Statements>"
            + "</Batch></BatchSequence></ShowPlanXML>";
    assertThat(SqlServerPlansItem.cost(plan)).isEqualTo(0.0328);
    assertThat(SqlServerPlansItem.rows(plan)).isEqualTo(42.5);
    assertThat(SqlServerPlansItem.cost("<ShowPlanXML/>")).isNull();
  }

  @Test
  @DisplayName(
      "T-SV-253a setup SQL by version: 2022 and 2025 grant VIEW SERVER PERFORMANCE STATE, 2014 to"
          + " 2019 VIEW SERVER STATE with CONNECT ANY DATABASE, 2012 a user per database instead;"
          + " an unknown version writes the newest script with notes; msdb backup history and"
          + " the optional deadlock session; RDS notes")
  void installSqlVersions() {
    SqlServerInstallSql provider = new SqlServerInstallSql();
    assertThat(provider.vendor()).isEqualTo(Vendor.SQLSERVER);

    String v2022 = sql(provider.script(Variant.SELF_HOSTED, "16.0", "argos", List.of()));
    assertThat(v2022)
        .contains("CREATE LOGIN [argos] WITH PASSWORD = N'<password>'")
        .contains("GRANT VIEW SERVER PERFORMANCE STATE TO [argos];")
        .doesNotContain("GRANT VIEW SERVER STATE TO")
        .contains("GRANT VIEW ANY DEFINITION TO [argos];")
        .contains("GRANT CONNECT ANY DATABASE TO [argos];")
        .contains("GRANT SELECT ON [dbo].[backupset] TO [argos];")
        .contains("ADD EVENT sqlserver.xml_deadlock_report");
    assertThat(sql(provider.script(Variant.SELF_HOSTED, "17.0", "argos", List.of())))
        .contains("VIEW SERVER PERFORMANCE STATE");

    String v2019 = sql(provider.script(Variant.SELF_HOSTED, "15.0", "argos", List.of()));
    assertThat(v2019)
        .contains("GRANT VIEW SERVER STATE TO [argos];")
        .doesNotContain("PERFORMANCE STATE")
        .contains("GRANT CONNECT ANY DATABASE TO [argos];");

    InstallScript s2012 =
        provider.script(Variant.SELF_HOSTED, "11.0", "argos", List.of("shop", "billing"));
    String v2012 = sql(s2012);
    assertThat(v2012)
        .contains("GRANT VIEW SERVER STATE TO [argos];")
        .doesNotContain("CONNECT ANY DATABASE")
        .contains("USE [shop];\nCREATE USER [argos] FOR LOGIN [argos];")
        .contains("USE [billing];\nCREATE USER [argos] FOR LOGIN [argos];");
    assertThat(s2012.steps())
        .filteredOn(s -> "shop".equals(s.database()))
        .singleElement()
        .satisfies(s -> assertThat(s.requiredFor()).containsExactly(SqlServerIndexesItem.ID));

    InstallScript unknown = provider.script(Variant.SELF_HOSTED, null, "argos", List.of());
    assertThat(sql(unknown)).contains("VIEW SERVER PERFORMANCE STATE");
    assertThat(String.join("\n", unknown.notes()))
        .contains("before 2022 grant VIEW SERVER STATE")
        .contains("SQL Server 2012 has no CONNECT ANY DATABASE");

    InstallScript rds = provider.script(Variant.AWS_RDS, "15.0", "argos", List.of());
    assertThat(rds.steps()).allSatisfy(s -> assertThat(s.connectAs()).contains("RDS master user"));
    assertThat(String.join("\n", rds.notes())).contains("Amazon RDS");

    assertThat(sql(provider.script(Variant.SELF_HOSTED, "16.0", "mon]x", List.of())))
        .contains("CREATE LOGIN [mon]]x]");
    // Every item is covered by a step.
    Set<String> covered =
        provider.script(Variant.SELF_HOSTED, "16.0", "argos", List.of()).steps().stream()
            .flatMap(s -> s.requiredFor().stream())
            .collect(Collectors.toSet());
    assertThat(covered).containsAll(SqlServerItems.all().stream().map(CollectionItem::id).toList());
  }

  @Test
  @Tag("req:SEC-100")
  @DisplayName(
      "T-SEC-114a SQL Server setup SQL is least privilege: no server role, no database role, no"
          + " CONTROL, ALTER, IMPERSONATE, EXECUTE, INSERT, UPDATE, DELETE or SELECT on a user"
          + " table; the only object grant is SELECT on msdb backupset; the password is a"
          + " placeholder")
  void installSqlLeastPrivilege() {
    for (String version : new String[] {null, "11.0", "12.0", "13.0", "14.0", "15.0", "16.0"}) {
      for (Variant v : List.of(Variant.SELF_HOSTED, Variant.AWS_RDS)) {
        String s =
            sql(new SqlServerInstallSql().script(v, version, "argos", List.of("shop")))
                .toUpperCase(Locale.ROOT);
        assertThat(s)
            .as(version + " " + v)
            .doesNotContain("SP_ADDSRVROLEMEMBER")
            .doesNotContain("ALTER SERVER ROLE")
            .doesNotContain("ALTER ROLE")
            .doesNotContain("SP_ADDROLEMEMBER")
            .doesNotContain("SYSADMIN")
            .doesNotContain("DB_OWNER")
            .doesNotContain("DB_DATAREADER")
            .doesNotContain("CONTROL")
            .doesNotContain("IMPERSONATE")
            .doesNotContain("GRANT EXECUTE")
            .doesNotContain("GRANT ALTER")
            .doesNotContain("GRANT INSERT")
            .doesNotContain("GRANT UPDATE")
            .doesNotContain("GRANT DELETE")
            .contains("'<PASSWORD>'");
        List<String> objectGrants = new ArrayList<>();
        for (String line : s.split("\n", -1)) {
          if (line.startsWith("GRANT SELECT ON")) {
            objectGrants.add(line);
          }
        }
        assertThat(objectGrants).containsExactly("GRANT SELECT ON [DBO].[BACKUPSET] TO [ARGOS];");
      }
    }
  }

  @Test
  @DisplayName(
      "T-SV-253b catalog: seven SQL Server items with ids sqlserver_*, SQL Server only, intervals"
          + " (query metrics and plans 60 s, activity 10 s down to 5 s, deadlocks and settings 10"
          + " min, metrics 15 s, indexes 1 h), all on by default")
  void catalog() {
    List<CollectionItem> items =
        ItemCatalog.builtIn().stream()
            .filter(i -> i.vendors().equals(Set.of(Vendor.SQLSERVER)))
            .toList();
    assertThat(items)
        .extracting(CollectionItem::id)
        .containsExactly(
            "sqlserver_query_metrics",
            "sqlserver_activity",
            "sqlserver_plans",
            "sqlserver_deadlocks",
            "sqlserver_metrics",
            "sqlserver_settings",
            "sqlserver_indexes");
    Map<String, CollectionItem> byId =
        items.stream().collect(Collectors.toMap(CollectionItem::id, i -> i));
    assertThat(byId.get("sqlserver_query_metrics").defaultInterval())
        .isEqualTo(Duration.ofSeconds(60));
    assertThat(byId.get("sqlserver_activity").defaultInterval()).isEqualTo(Duration.ofSeconds(10));
    assertThat(byId.get("sqlserver_activity").minimumInterval()).isEqualTo(Duration.ofSeconds(5));
    assertThat(byId.get("sqlserver_deadlocks").defaultInterval()).isEqualTo(Duration.ofMinutes(10));
    assertThat(byId.get("sqlserver_metrics").defaultInterval()).isEqualTo(Duration.ofSeconds(15));
    assertThat(byId.get("sqlserver_settings").defaultInterval()).isEqualTo(Duration.ofMinutes(10));
    assertThat(byId.get("sqlserver_indexes").defaultInterval()).isEqualTo(Duration.ofHours(1));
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
      "T-SV-253c reason codes: every SQL Server and Oracle collector reason has an English hint"
          + " and a name in the en and ko UI messages")
  void reasons() throws IOException {
    List<String> codes =
        List.of(
            Reasons.SQLSERVER_SERVER_STATE_MISSING,
            Reasons.SQLSERVER_DEFINITION_MISSING,
            Reasons.SQLSERVER_XE_SESSION_MISSING,
            Reasons.ORACLE_VIEW_ACCESS_MISSING,
            Reasons.ORACLE_TIMED_STATISTICS_OFF,
            Reasons.ORACLE_INDEX_SCOPE_LIMITED);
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
      "T-SEC-113a (SQL Server) statement texts lose password and secret literals before they"
          + " leave the collector (texts, session texts, deadlock input buffers and documents)")
  void passwordsRedacted() {
    assertThat(
            SqlServerRows.cut(
                "CREATE LOGIN [x] WITH PASSWORD = N'Sup3r''Secret', CHECK_POLICY = ON", 4096))
        .isEqualTo("CREATE LOGIN [x] WITH PASSWORD = '****', CHECK_POLICY = ON");
    assertThat(
            SqlServerRows.redact(
                "ALTER LOGIN x WITH password='n3w' OLD_PASSWORD = 'old1'; CREATE CREDENTIAL c"
                    + " WITH IDENTITY = 'u', SECRET = 'k3y'"))
        .doesNotContain("n3w", "old1", "k3y")
        .contains("password='****'", "OLD_PASSWORD = '****'", "SECRET = '****'");
    // a literal cut by the text limit is still hidden
    assertThat(SqlServerRows.cut("ALTER LOGIN x WITH PASSWORD = N'abcdefgh", 4096))
        .doesNotContain("abcdefgh");
    String plain = "SELECT password_hash FROM dbo.users WHERE id = @id";
    assertThat(SqlServerRows.cut(plain, 4096)).isEqualTo(plain);
    assertThat(SqlServerRows.redact(null)).isNull();
  }

  @Test
  @Tag("req:C-321")
  @DisplayName(
      "T-SV-430a SQL Server availability and replication series for the alert templates:"
          + " AG health per group from dm_hadr_availability_group_states, the primary flag per"
          + " replica from dm_hadr_availability_replica_states, sync with backup only for"
          + " published, merge published or distribution databases, Failed Auto-Params/sec read"
          + " with the SQL Statistics counters; db_role from the local replicas (primary,"
          + " secondary, resolving, mixed, none without a local replica)")
  void availabilityAndReplicationSeries() {
    assertThat(SqlServerSql.AVAILABILITY_GROUPS.text())
        .contains("sys.dm_hadr_availability_group_states")
        .contains("synchronization_health")
        .contains("JOIN sys.availability_groups");
    assertThat(SqlServerSql.AVAILABILITY_REPLICAS.text())
        .contains("sys.dm_hadr_availability_replica_states")
        .contains("ars.role")
        .contains("ars.is_local")
        .contains("ar.replica_server_name");
    assertThat(SqlServerSql.SYNC_WITH_BACKUP.text())
        .contains("is_sync_with_backup")
        .contains("d.is_published = 1 OR d.is_merge_published = 1 OR d.is_distributor = 1");
    assertThat(SqlServerSql.PERFORMANCE_COUNTERS.text())
        .contains("N'Failed Auto-Params/sec'")
        .contains("N'Processes blocked'");
    for (var sql :
        List.of(
            SqlServerSql.AVAILABILITY_GROUPS,
            SqlServerSql.AVAILABILITY_REPLICAS,
            SqlServerSql.SYNC_WITH_BACKUP)) {
      assertThat(sql.text()).startsWith("SELECT TOP (").doesNotContainIgnoringCase("INSERT");
    }

    assertThat(SqlServerMetricsItem.dbRole(List.of())).isNull();
    assertThat(SqlServerMetricsItem.dbRole(List.of(1L))).isEqualTo("primary");
    assertThat(SqlServerMetricsItem.dbRole(List.of(1L, 1L))).isEqualTo("primary");
    assertThat(SqlServerMetricsItem.dbRole(List.of(2L))).isEqualTo("secondary");
    assertThat(SqlServerMetricsItem.dbRole(List.of(0L))).isEqualTo("resolving");
    List<Long> unknown = new ArrayList<>();
    unknown.add(null);
    assertThat(SqlServerMetricsItem.dbRole(unknown)).isEqualTo("resolving");
    assertThat(SqlServerMetricsItem.dbRole(List.of(1L, 2L))).isEqualTo("mixed");
  }

  @Test
  @Tag("req:C-306")
  @DisplayName(
      "T-SV-431a SQL Server missing index rows become suggestions for the DBM core: database,"
          + " schema and table from [db].[schema].[table], equality, inequality and included"
          + " columns from the bracketed lists (]] is ]), seeks, scans, cost and impact; a row"
          + " without a table or key columns is left out; the fact text is unchanged")
  void missingIndexSuggestions() {
    assertThat(SqlServerIndexesItem.bracketed("[customer_id], [status]"))
        .containsExactly("customer_id", "status");
    assertThat(SqlServerIndexesItem.bracketed("[shop].[dbo].[odd]]name]"))
        .containsExactly("shop", "dbo", "odd]name");
    assertThat(SqlServerIndexesItem.bracketed("[a], [unclosed")).containsExactly("a");
    assertThat(SqlServerIndexesItem.bracketed(null)).isEmpty();

    var row =
        new SqlServerIndexesItem.MissingRow(
            "shop",
            "[shop].[dbo].[orders]",
            "[customer_id]",
            "[created_at], [amount]",
            "[note]",
            12,
            3,
            0.65,
            87.5);
    var m = row.suggestion();
    assertThat(m).isNotNull();
    assertThat(m.database()).isEqualTo("shop");
    assertThat(m.schema()).isEqualTo("dbo");
    assertThat(m.table()).isEqualTo("orders");
    assertThat(m.equalityColumns()).containsExactly("customer_id");
    assertThat(m.inequalityColumns()).containsExactly("created_at", "amount");
    assertThat(m.includedColumns()).containsExactly("note");
    assertThat(m.seeks()).isEqualTo(12);
    assertThat(m.scans()).isEqualTo(3);
    assertThat(m.avgTotalUserCost()).isEqualTo(0.65);
    assertThat(m.avgUserImpact()).isEqualTo(87.5);

    var twoPart =
        new SqlServerIndexesItem.MissingRow(
            "shop", "[dbo].[orders]", null, "[id]", null, 1, 0, null, null);
    assertThat(twoPart.suggestion()).isNotNull();
    assertThat(twoPart.suggestion().database()).isEqualTo("shop");
    assertThat(twoPart.suggestion().equalityColumns()).isEmpty();
    assertThat(
            new SqlServerIndexesItem.MissingRow(
                    "shop", "[orders]", "[a]", null, null, 1, 0, 1.0, 1.0)
                .suggestion())
        .as("no schema")
        .isNull();
    assertThat(
            new SqlServerIndexesItem.MissingRow(
                    "shop", "[shop].[dbo].[orders]", null, null, "[x]", 1, 0, 1.0, 1.0)
                .suggestion())
        .as("no key columns")
        .isNull();
    assertThat(SqlServerSql.MISSING_INDEXES.text())
        .contains("sys.dm_db_missing_index_details")
        .contains("gs.avg_total_user_cost")
        .contains("gs.avg_user_impact");
  }

  private static String sql(InstallScript s) {
    return s.steps().stream().map(InstallScript.Step::sql).collect(Collectors.joining("\n"));
  }
}
