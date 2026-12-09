/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.sqlserver;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.TargetSpec;
import io.argos.server.integrations.TlsMode;
import io.argos.server.integrations.Variant;
import io.argos.server.integrations.collectors.DbmCollectorHarness;
import io.argos.server.integrations.collectors.DbmCollectorHarness.JumpClock;
import io.argos.server.integrations.collectors.DbmCollectorHarness.LogCapture;
import io.argos.server.integrations.collectors.DbmCollectorHarness.RecordingDbm;
import io.argos.server.integrations.collectors.DbmCollectorHarness.RecordingMetrics;
import io.argos.server.integrations.collectors.DbmCollectorHarness.Run;
import io.argos.server.integrations.collectors.DbmRestart;
import io.argos.server.integrations.jdbc.DriverRegistry;
import io.argos.server.integrations.jdbc.TrustFiles;
import io.argos.server.integrations.runner.Connector;
import io.argos.server.integrations.runner.JdbcConnector;
import io.argos.server.integrations.spi.Capability;
import io.argos.server.integrations.spi.CollectionItem;
import io.argos.server.integrations.spi.FixedSql;
import io.argos.server.integrations.spi.ItemStatus;
import io.argos.server.integrations.spi.TargetInfo;
import io.argos.server.integrations.spi.dbm.DeadlockReport;
import io.argos.server.integrations.spi.dbm.IndexInfo;
import io.argos.server.integrations.spi.dbm.IndexSnapshot;
import io.argos.server.integrations.spi.dbm.MissingIndex;
import io.argos.server.integrations.spi.dbm.PlanFormat;
import io.argos.server.integrations.spi.dbm.PlanSample;
import io.argos.server.integrations.spi.dbm.ProcedureStatRow;
import io.argos.server.integrations.spi.dbm.QueryStatColumn;
import io.argos.server.integrations.spi.dbm.QueryStatPoll;
import io.argos.server.integrations.spi.dbm.QueryStatRow;
import io.argos.server.integrations.spi.dbm.ServerSetting;
import io.argos.server.integrations.spi.dbm.SessionSample;
import io.argos.server.integrations.spi.dbm.SessionState;
import io.argos.server.integrations.spi.dbm.WaitGroup;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricPoint;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.params.AfterParameterizedClassInvocation;
import org.junit.jupiter.params.BeforeParameterizedClassInvocation;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

/**
 * The SQL Server DBM collector against real SQL Server servers (ADR-0011 C-306, docs/18 A.25): per
 * version a digest-pinned Microsoft image (Developer edition, dev-only.md), the install SQL run as
 * sa, then the seven items through a runner session of the monitoring login, with the values the
 * recording sinks received compared to the server's own values.
 *
 * <p>Versions: 2022 by default; {@code -Pdbm.mssql.versions=all} adds 2017, 2019 and 2025 (or a
 * list such as {@code 2019,2025}). SQL Server 2012 to 2016 have no Linux image: {@code
 * DbmExternalTargetsIT} runs the read-only part against a server named in {@code
 * ARGOS_TEST_MSSQL_*}. One container at a time (about 2 GiB); the tests of one version run in order
 * and share its state.
 */
@Tag("integration")
@Tag("req:C-306")
@Tag("req:SEC-100")
@ParameterizedClass(name = "SQL Server {0}")
@MethodSource("versions")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SqlServerCollectorIT {

  /** A version under test. */
  record MsVersion(String label, int major, String image) {
    @Override
    public String toString() {
      return label;
    }
  }

  // mcr.microsoft.com/mssql/server, pinned by digest (2022: the image WO-13 and
  // IntegrationConnectIT
  // pin; the others pulled 2026-12-08).
  private static final List<MsVersion> ALL =
      List.of(
          new MsVersion(
              "2017",
              14,
              "mcr.microsoft.com/mssql/server:2017-latest"
                  + "@sha256:5f6fd78f8752390dbd3584b91dee463f1f4b2b30beef9af3fd35753d32940c52"),
          new MsVersion(
              "2019",
              15,
              "mcr.microsoft.com/mssql/server:2019-latest"
                  + "@sha256:debdc21628cddd1a4433371c601c8dee9bad3533ae8b18fe9dc8c5596368b10d"),
          new MsVersion(
              "2022",
              16,
              "mcr.microsoft.com/mssql/server:2022-latest"
                  + "@sha256:cf8f0ab2ebe61feec2eed2629061a07d247f791c2a8ddda74a4ac9f06a291718"),
          new MsVersion(
              "2025",
              17,
              "mcr.microsoft.com/mssql/server:2025-latest"
                  + "@sha256:05644dad1266ca3d445d1e8f6d2ebb9a6a03df9a39376e0f7b48917356dca9d9"));

  static Stream<MsVersion> versions() {
    String sel = System.getProperty("argos.test.mssqlVersions", "default").strip();
    if (sel.isEmpty() || "default".equals(sel)) {
      return ALL.stream().filter(v -> v.label().equals("2022"));
    }
    if ("all".equals(sel)) {
      return ALL.stream();
    }
    Set<String> wanted = new HashSet<>();
    for (String s : sel.split(",", -1)) {
      if (!s.isBlank()) {
        wanted.add(s.strip());
      }
    }
    return ALL.stream().filter(v -> wanted.contains(v.label()));
  }

  private static final SecureRandom RANDOM = new SecureRandom();
  private static final FixedSql PING = FixedSql.of("SELECT 1");
  private static final String MONITOR = "argos_mon";
  private static final long ENTITY = 4343L;

  /** A raw-SQL sentinel: it may reach the sink texts (the core masks), never results or logs. */
  private static final String SENTINEL =
      "ARGOSSEED_MSSQL_" + HexFormat.of().formatHex(bytes(6)).toUpperCase(java.util.Locale.ROOT);

  // T-SEC-111: what the monitoring login must not be able to do (all through the runner session).
  private static final List<FixedSql> WRITES =
      List.of(
          FixedSql.of("INSERT INTO dbo.lock_b (id, v) OUTPUT inserted.id VALUES (99, 0)"),
          FixedSql.of("UPDATE dbo.lock_b SET v = 42 OUTPUT inserted.id WHERE id = 1"),
          FixedSql.of("DELETE FROM dbo.lock_b OUTPUT deleted.id WHERE id = 1"),
          FixedSql.of("SELECT v FROM dbo.lock_b"),
          FixedSql.of("SELECT TOP (1) note FROM dbo.orders"),
          FixedSql.of("CREATE TABLE dbo.argos_it_probe (x INT)"),
          FixedSql.of("DBCC FREEPROCCACHE"),
          FixedSql.of("SELECT TOP (1) name FROM msdb.dbo.sysjobs"));

  private static GenericContainer<?> mssql;
  private static int port;
  private static String saPassword;
  private static String monPassword;
  private static Path work;
  private static DriverRegistry drivers;
  private static JdbcConnector connector;
  private static JumpClock clock;
  private static Map<String, CollectionItem> items;
  private static TargetInfo target;
  private static Connector.Session session;
  private static RecordingDbm rec;
  private static RecordingMetrics metrics;
  private static ExecutorService pool;
  private static LogCapture log;
  private static Instant firstSlowEntry;

  private final MsVersion version;

  SqlServerCollectorIT(MsVersion version) {
    this.version = version;
  }

  @BeforeParameterizedClassInvocation
  static void start(MsVersion v) throws Exception {
    DbmCollectorHarness.OUTPUTS.clear();
    work = Files.createTempDirectory("argos-mssql-collector-it");
    drivers =
        new DriverRegistry(
            work.resolve("drivers"),
            Clock.systemUTC(),
            SqlServerCollectorIT.class.getClassLoader());
    connector = new JdbcConnector(drivers, new TrustFiles(work.resolve("work")), Clock.systemUTC());
    saPassword = DbmCollectorHarness.password();
    monPassword = DbmCollectorHarness.password();
    mssql =
        new GenericContainer<>(DockerImageName.parse(v.image()))
            .withExposedPorts(1433)
            .withLabel("argos.it", "dbm-mssql")
            .withEnv("ACCEPT_EULA", "Y")
            .withEnv("MSSQL_PID", "Developer")
            .withEnv("MSSQL_SA_PASSWORD", saPassword)
            .withEnv("MSSQL_MEMORY_LIMIT_MB", "2048")
            .withCreateContainerCmdModifier(
                cmd -> {
                  var host = cmd.getHostConfig();
                  if (host != null) {
                    host.withMemory(3072L * 1024 * 1024);
                    host.withMemorySwap(3072L * 1024 * 1024);
                  }
                })
            .waitingFor(
                Wait.forLogMessage(".*SQL Server is now ready for client connections.*", 1)
                    .withStartupTimeout(Duration.ofMinutes(5)));
    mssql.start();
    port = mssql.getMappedPort(1433);
    waitForLogin();
    clock = new JumpClock();
    items = new LinkedHashMap<>();
    for (CollectionItem item : SqlServerItems.all(new SqlServerShared(clock))) {
      items.put(item.id(), item);
    }
    target =
        new TargetInfo(
            UUID.randomUUID(),
            "mssql-it",
            Vendor.SQLSERVER,
            ENTITY,
            "sqlserver|it|" + port,
            "shop");
    rec = new RecordingDbm();
    metrics = new RecordingMetrics();
    pool = Executors.newCachedThreadPool();
    log = DbmCollectorHarness.captureLog();
    firstSlowEntry = null;
  }

  @AfterParameterizedClassInvocation
  static void stop() throws Exception {
    if (log != null) {
      log.close();
      log = null;
    }
    if (session != null) {
      session.close();
      session = null;
    }
    if (pool != null) {
      pool.shutdownNow();
    }
    if (drivers != null) {
      drivers.close();
    }
    if (mssql != null) {
      mssql.stop();
      mssql = null;
    }
  }

  // ---------------------------------------------------------------------------------------------

  @Test
  @Order(1)
  @DisplayName(
      "T-SV-260 install SQL (per version) runs as sa: a login with exactly the server state,"
          + " definition and connect-any-database permissions (2022+: the narrower performance"
          + " state), msdb backup history and the argos_deadlocks session; every item available")
  void installAndCapabilities() throws Exception {
    setupWorkload();
    var script =
        new SqlServerInstallSql()
            .script(Variant.SELF_HOSTED, version.major() + ".0", MONITOR, List.of("shop"));
    for (var step : script.steps()) {
      assertThat(step.sql()).doesNotContain(monPassword);
      try (Connection c = sa("master");
          Statement st = c.createStatement()) {
        st.execute(step.sql().replace("<password>", monPassword));
      }
    }

    Set<String> server =
        new HashSet<>(
            saQuery(
                "master",
                "SELECT p.permission_name FROM sys.server_permissions AS p"
                    + " JOIN sys.server_principals AS l ON l.principal_id = p.grantee_principal_id"
                    + " WHERE l.name = N'"
                    + MONITOR
                    + "' AND p.state = 'G'",
                rs -> rs.getString(1)));
    Set<String> expected = new HashSet<>(Set.of("CONNECT SQL", "VIEW ANY DEFINITION"));
    expected.add(
        version.major() >= SqlServerProbe.V2022
            ? "VIEW SERVER PERFORMANCE STATE"
            : "VIEW SERVER STATE");
    expected.add("CONNECT ANY DATABASE");
    assertThat(server).isEqualTo(expected);
    assertThat(
            saQuery(
                "master",
                "SELECT r.name FROM sys.server_role_members AS m"
                    + " JOIN sys.server_principals AS r ON r.principal_id = m.role_principal_id"
                    + " JOIN sys.server_principals AS u ON u.principal_id = m.member_principal_id"
                    + " WHERE u.name = N'"
                    + MONITOR
                    + "'",
                rs -> rs.getString(1)))
        .isEmpty();
    assertThat(
            saQuery(
                "msdb",
                "SELECT p.permission_name + ':' + COALESCE(OBJECT_NAME(p.major_id), '')"
                    + " FROM sys.database_permissions AS p"
                    + " JOIN sys.database_principals AS u ON u.principal_id = p.grantee_principal_id"
                    + " WHERE u.name = N'"
                    + MONITOR
                    + "' AND p.state = 'G'",
                rs -> rs.getString(1)))
        .containsExactlyInAnyOrder("CONNECT:", "SELECT:backupset");
    assertThat(
            saQuery(
                "shop",
                "SELECT name FROM sys.database_principals WHERE name = N'" + MONITOR + "'",
                rs -> rs.getString(1)))
        .as("2014+: CONNECT ANY DATABASE, no user in the application database")
        .isEmpty();
    assertThat(
            saQuery(
                "master",
                "SELECT s.name FROM sys.dm_xe_sessions AS s"
                    + " WHERE s.name = N'"
                    + SqlServerInstallSql.DEADLOCK_SESSION
                    + "'",
                rs -> rs.getString(1)))
        .hasSize(1);

    session = open();
    for (CollectionItem item : items.values()) {
      Capability cap = item.check(session, target);
      assertThat(cap.state()).as(item.id() + " " + cap).isEqualTo(Capability.State.AVAILABLE);
    }
    SqlServerProbe probe = new SqlServerShared(clock).probe(session, target, true);
    assertThat(probe.major()).isEqualTo(version.major());
    assertThat(probe.serverState()).isTrue();
    assertThat(probe.anyDefinition()).isTrue();
    assertThat(probe.connectAnyDatabase()).isTrue();
    assertThat(probe.msdbBackups()).isTrue();
    assertThat(probe.sysadmin()).isFalse();
    assertThat(probe.rds()).isFalse();
    assertThat(probe.database()).isEqualTo("shop");
    assertThat(probe.deadlockSource()).isEqualTo(SqlServerProbe.DeadlockSource.ARGOS_RING_BUFFER);
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SEC-111 (SQL Server) the monitoring login reads no user data and changes nothing:"
          + " INSERT, UPDATE, DELETE, SELECT on application tables, DDL, DBCC and msdb jobs all"
          + " fail with a permission error, and the data is unchanged")
  void monitoringLoginCannotWrite() throws Exception {
    List<String> succeeded = new ArrayList<>();
    for (FixedSql sql : WRITES) {
      try {
        session.query(sql, 10, rs -> rs.getObject(1));
        succeeded.add(sql.text());
      } catch (SQLException e) {
        assertThat(e.getErrorCode())
            .as(sql.text() + ": " + e.getMessage())
            .isIn(229, 230, 262, 297, 300, 916, 2571, 15247);
      }
    }
    assertThat(succeeded).isEmpty();
    assertThat(
            saQuery(
                "shop", "SELECT id, v FROM dbo.lock_b", rs -> rs.getInt(1) + "=" + rs.getInt(2)))
        .containsExactly("1=0");
    assertThat(
            saQuery(
                "shop",
                "SELECT name FROM sys.tables WHERE name = N'argos_it_probe'",
                rs -> rs.getString(1)))
        .isEmpty();
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SV-261 query metrics: a slow statement, one returning 50,000 rows and a stored procedure"
          + " with the server's counts; the procedure row and the statement's module; the instance"
          + " start as the reset time; after DBCC FREEPROCCACHE the statement row starts again")
  void queryMetrics() throws Exception {
    String slow = "it_slow_" + suffix();
    String many = "it_rows_" + suffix();
    String seed = "it_seed_" + suffix();
    long clientMs;
    try (Connection c = sa("shop");
        Statement st = c.createStatement()) {
      long t0 = System.nanoTime();
      for (int i = 0; i < 3; i++) {
        try (ResultSet rs = st.executeQuery(slowSql(slow))) {
          rs.next();
        }
      }
      clientMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
      int read = 0;
      try (ResultSet rs =
          st.executeQuery(
              "SELECT /* " + many + " */ id, customer_id, status, amount FROM dbo.orders")) {
        while (rs.next()) {
          read++;
        }
      }
      assertThat(read).isEqualTo(50_000);
      for (int i = 0; i < 3; i++) {
        st.execute("EXEC dbo.usp_orders_by_status @status = N'new'");
        try (ResultSet rs =
            st.executeQuery(
                // GROUP BY: no simple parameterization, the literal stays in the cached text
                "SELECT /* "
                    + seed
                    + " */ status, COUNT(*) FROM dbo.orders WHERE note = N'"
                    + SENTINEL
                    + "' GROUP BY status")) {
          rs.next();
        }
      }
    }

    Run r = run(SqlServerQueryMetricsItem.ID);
    assertThat(r.ok()).as(r.toString()).isTrue();
    QueryStatPoll poll = rec.polls.get(rec.polls.size() - 1);
    assertThat(poll.truncated()).isFalse();
    Instant started =
        saQuery(
                "master",
                "SELECT CONVERT(VARCHAR(33), DATEADD(MINUTE, -DATEDIFF(MINUTE, GETUTCDATE(),"
                    + " GETDATE()), sqlserver_start_time), 126) FROM sys.dm_os_sys_info",
                rs -> Instant.parse(rs.getString(1) + "Z"))
            .get(0);
    assertThat(poll.statsResetAt()).isNotNull();
    assertThat(Duration.between(poll.statsResetAt(), started).abs())
        .isLessThan(Duration.ofSeconds(2));

    QueryStatRow slowRow = row(poll, slow);
    assertThat(slowRow.calls()).isEqualTo(3);
    assertThat(slowRow.totalTimeMs()).isGreaterThan(clientMs * 0.3);
    assertThat(slowRow.database()).isEqualTo("shop");
    assertThat(slowRow.entrySince()).isNotNull();
    assertThat(slowRow.extra())
        .containsKeys(QueryStatColumn.WORKER_TIME_MS, QueryStatColumn.LOGICAL_READS);
    assertThat(slowRow.extra().get(QueryStatColumn.LOGICAL_READS)).isPositive();
    if (version.major() >= 14) {
      assertThat(slowRow.extra())
          .containsKeys(QueryStatColumn.MEMORY_GRANT_KB, QueryStatColumn.SPILLS);
    }
    assertThat(slowRow.procedure()).isNull();
    assertThat(row(poll, many).rows()).isEqualTo(50_000);
    assertThat(row(poll, many).calls()).isEqualTo(1);

    QueryStatRow inProc =
        poll.rows().stream()
            .filter(x -> x.text() != null && x.text().contains("WHERE status = @status"))
            .findFirst()
            .orElseThrow(() -> new AssertionError("no procedure statement in " + poll.rows()));
    assertThat(inProc.procedure()).isEqualTo("dbo.usp_orders_by_status");
    assertThat(inProc.calls()).isEqualTo(3);
    ProcedureStatRow proc =
        poll.procedures().stream()
            .filter(p -> "usp_orders_by_status".equals(p.name()))
            .findFirst()
            .orElseThrow(() -> new AssertionError("no procedure row in " + poll.procedures()));
    assertThat(proc.schema()).isEqualTo("dbo");
    assertThat(proc.database()).isEqualTo("shop");
    assertThat(proc.calls()).isEqualTo(3);
    assertThat(proc.type()).isNotBlank();
    assertThat(r.result().facts()).containsKeys("rows", "procedures", "texts_read");

    firstSlowEntry = slowRow.entrySince();
    try (Connection c = sa("shop");
        Statement st = c.createStatement()) {
      st.execute("DBCC FREEPROCCACHE WITH NO_INFOMSGS");
      Thread.sleep(1100);
      try (ResultSet rs = st.executeQuery(slowSql(slow))) {
        rs.next();
      }
    }
    Run again = run(SqlServerQueryMetricsItem.ID);
    assertThat(again.ok()).as(again.toString()).isTrue();
    QueryStatRow after = row(rec.polls.get(rec.polls.size() - 1), slow);
    assertThat(after.calls()).isEqualTo(1);
    assertThat(after.entrySince()).isAfter(firstSlowEntry);
  }

  @Test
  @Order(4)
  @DisplayName(
      "T-SV-266 settings and indexes: sys.configurations values (a pending sp_configure change"
          + " until RECONFIGURE) and database options; the indexes of shop with their columns,"
          + " the duplicate index and the optimizer's missing index suggestion as a fact")
  void settingsAndIndexes() throws Exception {
    try (Connection c = sa("master");
        Statement st = c.createStatement()) {
      st.execute("EXEC sp_configure 'show advanced options', 1; RECONFIGURE;");
      st.execute("EXEC sp_configure 'cost threshold for parallelism', 41;");
    }
    Run s = run(SqlServerSettingsItem.ID);
    assertThat(s.ok()).as(s.toString()).isTrue();
    Map<String, ServerSetting> byName = settings();
    ServerSetting cost = byName.get("cost threshold for parallelism");
    assertThat(cost.pendingRestart()).isTrue();
    assertThat(cost.source()).isEqualTo("pending_reconfigure");
    assertThat(cost.value()).isEqualTo("5");
    assertThat(cost.defaultValue()).isEqualTo("5");
    String maxMemory =
        saQuery(
                "master",
                "SELECT CAST(value_in_use AS NVARCHAR(32)) FROM sys.configurations"
                    + " WHERE name = N'max server memory (MB)'",
                rs -> rs.getString(1))
            .get(0);
    assertThat(byName.get("max server memory (MB)").value()).isEqualTo(maxMemory);
    assertThat(byName.get("max server memory (MB)").unit()).isEqualTo("MB");
    assertThat(byName.get("database.shop.recovery_model").value()).isNotBlank();
    assertThat(byName.get("database.shop.read_committed_snapshot").value()).isIn("0", "false");
    try (Connection c = sa("master");
        Statement st = c.createStatement()) {
      st.execute("RECONFIGURE;");
    }
    run(SqlServerSettingsItem.ID);
    cost = settings().get("cost threshold for parallelism");
    assertThat(cost.pendingRestart()).isFalse();
    assertThat(cost.value()).isEqualTo("41");
    assertThat(cost.source()).isEqualTo("configuration");

    // a lookup the optimizer would serve with an index on customer_id
    try (Connection c = sa("shop");
        PreparedStatement ps =
            c.prepareStatement("SELECT id, amount FROM dbo.orders WHERE customer_id = ?")) {
      for (int i = 0; i < 5; i++) {
        ps.setInt(1, 11 + i);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            rs.getInt(1);
          }
        }
      }
    }
    Run ix = run(SqlServerIndexesItem.ID);
    assertThat(ix.ok()).as(ix.toString()).isTrue();
    List<IndexInfo> indexes = rec.indexes.get(rec.indexes.size() - 1).indexes();
    IndexInfo status = index(indexes, "ix_orders_status");
    IndexInfo dup = index(indexes, "ix_orders_status_dup");
    assertThat(status.columns()).containsExactly("status");
    assertThat(dup.columns()).containsExactly("status");
    assertThat(status.database()).isEqualTo("shop");
    assertThat(status.schema()).isEqualTo("dbo");
    assertThat(status.table()).isEqualTo("orders");
    assertThat(status.sizeBytes()).isPositive();
    assertThat(status.scans()).isNotNull();
    IndexInfo pk =
        indexes.stream()
            .filter(i -> i.table().equals("orders") && i.primary())
            .findFirst()
            .orElseThrow();
    assertThat(pk.unique()).isTrue();
    assertThat(pk.columns()).containsExactly("id");
    assertThat(ix.result().facts()).containsKey("missing_index_suggestions");
    assertThat(Integer.parseInt(ix.result().facts().get("missing_index_suggestions"))).isPositive();
    assertThat(
            ix.result().facts().entrySet().stream()
                .filter(e -> e.getKey().startsWith("missing_index_"))
                .anyMatch(e -> e.getValue().contains("customer_id")))
        .as(ix.result().facts().toString())
        .isTrue();
  }

  @Test
  @Order(5)
  @DisplayName(
      "T-SV-263 plans: the cached Showplan XML of a statement with its root cost and row"
          + " estimate and query plan hash; after CREATE INDEX the same statement has a new plan"
          + " hash (the plan change the core detects)")
  void plansAndPlanChange() throws Exception {
    String marker = "it_plan_" + suffix();
    rec.planFilter = t -> t.contains(marker);
    try {
      lookups(marker);
      Run first = run(SqlServerPlansItem.ID);
      assertThat(first.ok()).as(first.toString()).isTrue();
      PlanSample before = plan(marker, null);
      assertThat(before.format()).isEqualTo(PlanFormat.SQLSERVER_XML);
      assertThat(before.plan()).contains("<ShowPlanXML");
      assertThat(before.totalCost()).isPositive();
      assertThat(before.estimatedRows()).isPositive();
      assertThat(before.vendorPlanHash()).isNotBlank();
      assertThat(before.sourceId()).isNotBlank();

      try (Connection c = sa("shop");
          Statement st = c.createStatement()) {
        st.execute("CREATE INDEX ix_orders_customer ON dbo.orders (customer_id)");
      }
      lookups(marker);
      Run second = run(SqlServerPlansItem.ID);
      assertThat(second.ok()).as(second.toString()).isTrue();
      PlanSample afterIndex = plan(marker, before.vendorPlanHash());
      assertThat(afterIndex.vendorPlanHash()).isNotEqualTo(before.vendorPlanHash());
      assertThat(afterIndex.plan()).contains("ix_orders_customer");
    } finally {
      rec.planFilter = t -> true;
    }
  }

  @Test
  @Order(6)
  @DisplayName(
      "T-SV-262 activity: a blocking chain (A idle in transaction holding a row lock, B's UPDATE"
          + " and C's SELECT waiting): A idle in transaction with its transaction start, B and C"
          + " active in LOCK waits (LCK_M_*) blocked by the chain, texts of the running statements")
  void blockingChain() throws Exception {
    String marker = "it_block_" + suffix();
    try (Connection a = sa("shop");
        Connection b = sa("shop");
        Connection c = sa("shop")) {
      String spidA = spid(a);
      String spidB = spid(b);
      String spidC = spid(c);
      a.setAutoCommit(false);
      exec(a, "UPDATE dbo.lock_a SET v = v + 1 WHERE id = 1");
      b.setAutoCommit(false);
      Future<?> fb =
          pool.submit(
              () -> {
                // a variable, not a literal: no simple parameterization, the text keeps the marker
                exec(
                    b,
                    "DECLARE @k INT = 1; UPDATE /* "
                        + marker
                        + "_b */ dbo.lock_a SET v = v + 10 WHERE id = @k");
                return null;
              });
      Future<?> fc = null;
      try {
        waitBlocked(spidB);
        fc =
            pool.submit(
                () -> {
                  try (Statement st = c.createStatement();
                      ResultSet rs =
                          st.executeQuery(
                              "DECLARE @k INT = 1; SELECT /* "
                                  + marker
                                  + "_c */ v FROM dbo.lock_a WHERE id = @k")) {
                    rs.next();
                  }
                  return null;
                });
        waitBlocked(spidC);

        Run r = run(SqlServerActivityItem.ID);
        assertThat(r.ok()).as(r.toString()).isTrue();
        List<SessionSample> sessions = rec.activity.get(rec.activity.size() - 1).sessions();
        SessionSample sampleA = session(sessions, spidA);
        SessionSample sb = session(sessions, spidB);
        SessionSample sc = session(sessions, spidC);
        assertThat(sampleA.state()).isEqualTo(SessionState.IDLE_IN_TRANSACTION);
        assertThat(sampleA.transactionStart()).isNotNull();
        assertThat(sampleA.blockedBy()).isEmpty();
        assertThat(sampleA.user()).isEqualTo("sa");
        assertThat(sb.state()).isEqualTo(SessionState.ACTIVE);
        assertThat(sb.waitGroup()).isEqualTo(WaitGroup.LOCK);
        assertThat(sb.waitEvent()).startsWith("LCK_M_");
        assertThat(sb.blockedBy()).containsExactly(spidA);
        assertThat(sb.text()).contains(marker + "_b");
        assertThat(sb.database()).isEqualTo("shop");
        assertThat(sb.statementStart()).isNotNull();
        assertThat(sc.state()).isEqualTo(SessionState.ACTIVE);
        assertThat(sc.waitGroup()).isEqualTo(WaitGroup.LOCK);
        assertThat(sc.blockedBy()).isNotEmpty();
        assertThat(sc.blockedBy()).isSubsetOf(spidA, spidB);
        assertThat(sc.text()).contains(marker + "_c");
        assertThat(Integer.parseInt(r.result().facts().get("blocked"))).isGreaterThanOrEqualTo(2);
        assertThat(sessions).noneMatch(x -> MONITOR.equals(x.user()));
      } finally {
        // release the chain from its head before the connections close
        a.rollback();
        settle(fb);
        b.rollback();
        settle(fc);
      }
    }
  }

  /** Waits for a workload statement to end (its own failure is not this test's subject). */
  private static void settle(Future<?> f) {
    if (f == null) {
      return;
    }
    try {
      f.get(30, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (ExecutionException | java.util.concurrent.TimeoutException e) {
      // the chain is released; a statement that failed or still runs is left to the close
    }
  }

  @Test
  @Order(7)
  @DisplayName(
      "T-SV-264 and T-SV-265 a deadlock between two sessions: the xml_deadlock_report from the"
          + " argos_deadlocks ring buffer with both processes (sessions, database, lock modes,"
          + " wait resources, input buffers) and one victim; metrics against the server's values"
          + " (connections and their limit, CPUs, database state) and db_deadlocks counted")
  void deadlockAndMetrics() throws Exception {
    Run m1 = run(SqlServerMetricsItem.ID);
    assertThat(m1.ok()).as(m1.toString()).isTrue();
    int maxConnections = saQuery("master", "SELECT @@MAX_CONNECTIONS", rs -> rs.getInt(1)).get(0);
    int cpus =
        saQuery("master", "SELECT cpu_count FROM sys.dm_os_sys_info", rs -> rs.getInt(1)).get(0);
    assertThat(metrics.value("db_connections_max", Map.of())).isEqualTo((double) maxConnections);
    assertThat(metrics.value("sqlserver_cpu_count", Map.of())).isEqualTo((double) cpus);
    assertThat(metrics.value("db_connections_used", Map.of())).isPositive();
    Double usage = metrics.value("db_connection_usage", Map.of());
    assertThat(usage).isNotNull().isGreaterThan(0.0).isLessThanOrEqualTo(1.0);
    assertThat(metrics.value("sqlserver_database_state", Map.of("db", "shop"))).isEqualTo(0.0);

    String marker = "it_dl_" + suffix();
    String[] spids = deadlock(marker);

    DeadlockReport report = null;
    long until = System.nanoTime() + Duration.ofSeconds(150).toNanos();
    while (report == null && System.nanoTime() < until) {
      Run d = run(SqlServerDeadlocksItem.ID);
      assertThat(d.ok()).as(d.toString()).isTrue();
      assertThat(d.result().facts()).containsEntry("source", "argos_ring_buffer");
      report =
          rec.deadlocks.stream()
              .filter(x -> x.processes().stream().anyMatch(p -> text(p).contains(marker)))
              .findFirst()
              .orElse(null);
      if (report == null) {
        Thread.sleep(5000);
      }
    }
    assertThat(report).as("deadlock report within 150 s").isNotNull();
    assertThat(report.id()).startsWith("xe:");
    assertThat(report.processes()).hasSize(2);
    assertThat(report.processes()).filteredOn(DeadlockReport.Participant::victim).hasSize(1);
    String victim =
        report.processes().stream()
            .filter(DeadlockReport.Participant::victim)
            .findFirst()
            .orElseThrow()
            .sessionId();
    assertThat(report.victimSessionId()).isEqualTo(victim);
    assertThat(report.processes())
        .extracting(DeadlockReport.Participant::sessionId)
        .containsExactlyInAnyOrder(spids);
    for (DeadlockReport.Participant p : report.processes()) {
      assertThat(p.database()).isEqualTo("shop");
      assertThat(p.user()).isEqualTo("sa");
      assertThat(p.lockMode()).isNotBlank();
      assertThat(p.waitResource()).isNotBlank();
      assertThat(p.statementText()).contains(marker);
    }
    assertThat(report.rawReport()).contains("<deadlock");
    int before = rec.deadlocks.size();
    run(SqlServerDeadlocksItem.ID);
    assertThat(rec.deadlocks).as("no report twice").hasSize(before);

    Run m2 = run(SqlServerMetricsItem.ID);
    assertThat(m2.ok()).as(m2.toString()).isTrue();
    assertThat(metrics.value("db_deadlocks", Map.of())).isNotNull().isGreaterThanOrEqualTo(1.0);
    List<MetricPoint> counters =
        metrics.last().stream().filter(p -> p.name().equals("sqlserver_batch_requests")).toList();
    assertThat(counters).hasSize(1);
    assertThat(counters.get(0).value()).isPositive();
  }

  @Test
  @Order(8)
  @DisplayName(
      "T-SV-267 the server state permission revoked while collecting: a run on the old"
          + " capability fails classified (privilege_missing, no exception), the next check makes"
          + " the items unavailable (sqlserver_server_state_missing with the GRANT), and the"
          + " grant back restores them")
  void revokeDuringCollection() throws Exception {
    String permission =
        version.major() >= SqlServerProbe.V2022
            ? "VIEW SERVER PERFORMANCE STATE"
            : "VIEW SERVER STATE";
    CollectionItem q = items.get(SqlServerQueryMetricsItem.ID);
    Capability before = q.check(session, target);
    assertThat(before.state()).isEqualTo(Capability.State.AVAILABLE);
    try (Connection c = sa("master");
        Statement st = c.createStatement()) {
      st.execute("REVOKE " + permission + " FROM [" + MONITOR + "]");
    }
    try {
      // a new session as after a reconnect; the items still hold the probe of the last check
      session.close();
      session = open();
      clock.jump(Duration.ofMinutes(6));
      Run stale = DbmCollectorHarness.collect(q, before, session, target, metrics, rec, clock);
      assertThat(stale.result().status()).isEqualTo(ItemStatus.CRITICAL);
      assertThat(stale.result().reason()).isEqualTo(Reasons.PRIVILEGE_MISSING);

      clock.jump(Duration.ofMinutes(6));
      for (String id :
          List.of(
              SqlServerQueryMetricsItem.ID,
              SqlServerActivityItem.ID,
              SqlServerPlansItem.ID,
              SqlServerDeadlocksItem.ID,
              SqlServerMetricsItem.ID,
              SqlServerIndexesItem.ID)) {
        Run r = run(id);
        // metrics (database states, backups) and indexes (definitions) go on without use counts
        boolean partial = id.equals(SqlServerMetricsItem.ID) || id.equals(SqlServerIndexesItem.ID);
        assertThat(r.capability().state())
            .as(id)
            .isEqualTo(partial ? Capability.State.DEGRADED : Capability.State.UNAVAILABLE);
        assertThat(r.capability().reason())
            .as(id)
            .isEqualTo(Reasons.SQLSERVER_SERVER_STATE_MISSING);
        assertThat(r.capability().hint()).as(id).contains("GRANT " + permission);
        assertThat(r.result().status()).as(id).isEqualTo(ItemStatus.WARNING);
        assertThat(r.result().reason()).as(id).isEqualTo(Reasons.SQLSERVER_SERVER_STATE_MISSING);
      }
      IndexInfo noUse =
          rec.indexes.get(rec.indexes.size() - 1).indexes().stream()
              .filter(i -> i.index().equals("ix_orders_status"))
              .findFirst()
              .orElseThrow();
      assertThat(noUse.scans()).as("no use counts without the permission").isNull();
      Run settings = run(SqlServerSettingsItem.ID);
      assertThat(settings.ok()).as("settings need no permission").isTrue();
    } finally {
      try (Connection c = sa("master");
          Statement st = c.createStatement()) {
        st.execute("GRANT " + permission + " TO [" + MONITOR + "]");
      }
    }
    Run back = run(SqlServerQueryMetricsItem.ID);
    assertThat(back.capability().state()).isEqualTo(Capability.State.AVAILABLE);
    assertThat(back.ok()).as(back.toString()).isTrue();
  }

  @Test
  @Order(10)
  @Tag("req:C-321")
  @DisplayName(
      "T-SV-430b a standalone server (no Always On, no replication): no sqlserver_ao_* series,"
          + " no db_role fact and no sqlserver_database_sync_with_backup; database state and"
          + " blocked processes as before; sqlserver_failed_auto_param_attempts is a counter"
          + " increase >= 0 and >= the server's own increase over statements simple"
          + " parameterization refuses")
  void standaloneSeriesAndAutoParams() throws Exception {
    assertThat(
            saQuery(
                "master",
                "SELECT CAST(ISNULL(SERVERPROPERTY('IsHadrEnabled'), 0) AS INT)",
                rs -> rs.getInt(1)))
        .containsExactly(0);
    assertThat(
            saQuery(
                "master",
                "SELECT COUNT(*) FROM sys.databases WHERE is_published = 1"
                    + " OR is_merge_published = 1 OR is_distributor = 1",
                rs -> rs.getInt(1)))
        .containsExactly(0);
    Run first = run(SqlServerMetricsItem.ID);
    assertThat(first.ok()).as(first.toString()).isTrue();
    assertThat(first.result().facts()).doesNotContainKey("db_role");
    assertThat(first.result().facts()).doesNotContainKey("failed_groups");
    List<MetricPoint> p1 = metrics.last();
    assertThat(p1).noneMatch(p -> p.name().startsWith("sqlserver_ao_"));
    assertThat(p1).noneMatch(p -> p.name().equals("sqlserver_database_sync_with_backup"));
    assertThat(metrics.value("sqlserver_database_state", Map.of("db", "shop"))).isEqualTo(0.0);
    assertThat(metrics.last("sqlserver_processes_blocked")).hasSize(1);

    // statements simple parameterization may try and give up on, each with new literals; the
    // server's own counter says which ones fail on this version
    Map<String, IntFunction<String>> kinds = new LinkedHashMap<>();
    kinds.put(
        "in_list",
        i -> "SELECT id FROM dbo.orders WHERE customer_id IN (" + i + ", " + (i + 7) + ")");
    kinds.put(
        "top", i -> "SELECT TOP (" + (i + 1) + ") id FROM dbo.orders WHERE customer_id = " + i);
    kinds.put("distinct", i -> "SELECT DISTINCT status FROM dbo.orders WHERE customer_id = " + i);
    kinds.put(
        "or", i -> "SELECT id FROM dbo.orders WHERE customer_id = " + i + " OR amount = " + i);
    kinds.put("like", i -> "SELECT id FROM dbo.orders WHERE status LIKE N'p" + i + "%'");
    kinds.put(
        "join",
        i ->
            "SELECT o.id FROM dbo.orders AS o JOIN dbo.lock_a AS a ON a.id = o.id"
                + " WHERE o.customer_id = "
                + i);
    kinds.put("safe", i -> "SELECT v FROM dbo.lock_a WHERE id = " + i);
    long before = failedAutoParams();
    Map<String, Long> byKind = new LinkedHashMap<>();
    try (Connection c = sa("shop");
        Statement st = c.createStatement()) {
      for (Map.Entry<String, IntFunction<String>> k : kinds.entrySet()) {
        long start = failedAutoParams();
        for (int i = 0; i < 10; i++) {
          try (ResultSet rs = st.executeQuery(k.getValue().apply(1000 + i))) {
            while (rs.next()) {
              rs.getObject(1);
            }
          }
        }
        byKind.put(k.getKey(), failedAutoParams() - start);
      }
    }
    long after = failedAutoParams();
    Run second = run(SqlServerMetricsItem.ID);
    assertThat(second.ok()).as(second.toString()).isTrue();
    List<MetricPoint> fa = metrics.last("sqlserver_failed_auto_param_attempts");
    System.out.println(
        "[T-SV-430b] SQL Server "
            + version
            + " failed auto-params: server increase "
            + (after - before)
            + " "
            + byKind
            + ", collected "
            + (fa.isEmpty() ? "none" : fa.get(0).value()));
    assertThat(fa).hasSize(1);
    assertThat(fa.get(0).kind()).isEqualTo(MetricKind.COUNTER);
    assertThat(fa.get(0).labels()).isEmpty();
    assertThat(fa.get(0).value())
        .isGreaterThanOrEqualTo(0.0)
        .isGreaterThanOrEqualTo((double) (after - before));
    if (after > before) {
      assertThat(fa.get(0).value()).as("statements that failed were counted").isPositive();
    }
    assertThat(metrics.last()).noneMatch(p -> p.name().startsWith("sqlserver_ao_"));
    assertThat(second.result().facts()).doesNotContainKey("db_role");
  }

  @Test
  @Order(11)
  @DisplayName(
      "T-SV-431b missing index: lookups the optimizer would serve with an index on"
          + " dbo.orders(amount) reach the DBM core as a suggestion of the snapshot"
          + " (database shop, schema dbo, table orders, equality amount, included status,"
          + " seeks, cost, impact 0 to 100); every suggestion names a table and a key column,"
          + " in the order of the improvement measure (cost x impact x uses, largest first)")
  void missingIndexSuggestion() throws Exception {
    try (Connection c = sa("shop");
        PreparedStatement ps =
            c.prepareStatement(
                "SELECT /* it_mi_"
                    + suffix()
                    + " */ id, status FROM dbo.orders WHERE amount = ?")) {
      for (int i = 0; i < 20; i++) {
        ps.setBigDecimal(1, BigDecimal.valueOf(i + 3));
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            rs.getInt(1);
          }
        }
      }
    }
    Run ix = run(SqlServerIndexesItem.ID);
    assertThat(ix.ok()).as(ix.toString()).isTrue();
    IndexSnapshot snap = rec.indexes.get(rec.indexes.size() - 1);
    assertThat(snap.missing()).isNotEmpty();
    MissingIndex m =
        snap.missing().stream()
            .filter(x -> x.table().equals("orders") && x.equalityColumns().contains("amount"))
            .findFirst()
            .orElseThrow(() -> new AssertionError("no suggestion for orders: " + snap.missing()));
    assertThat(m.database()).isEqualTo("shop");
    assertThat(m.schema()).isEqualTo("dbo");
    assertThat(m.equalityColumns()).containsExactly("amount");
    assertThat(m.inequalityColumns()).isEmpty();
    assertThat(m.includedColumns()).contains("status");
    assertThat(m.seeks() + m.scans()).isPositive();
    assertThat(m.avgTotalUserCost()).isNotNull().isPositive();
    assertThat(m.avgUserImpact()).isNotNull().isBetween(0.0, 100.0);
    assertThat(Integer.parseInt(ix.result().facts().get("missing_index_suggestions")))
        .isEqualTo(snap.missing().size());
    double previous = Double.MAX_VALUE;
    for (MissingIndex x : snap.missing()) {
      assertThat(x.table()).as(x.toString()).isNotBlank();
      assertThat(x.equalityColumns().size() + x.inequalityColumns().size())
          .as(x.toString())
          .isPositive();
      double measure =
          (x.avgTotalUserCost() == null ? 0 : x.avgTotalUserCost())
              * (x.avgUserImpact() == null ? 0 : x.avgUserImpact())
              * (x.seeks() + x.scans());
      assertThat(measure).as("improvement order " + snap.missing()).isLessThanOrEqualTo(previous);
      previous = measure;
    }
  }

  @Test
  @Order(12)
  @Tag("req:C-295")
  @DisplayName(
      "T-SV-436 target down and back: a query on the old session after the server stopped is a"
          + " broken connection, or a timeout after which the session is invalid (the runner"
          + " reconnects either way), a connection while it is down fails at connect"
          + " (backoff), no password in either; after the start a new session finds every item"
          + " available, the first metrics have no negative increase and no series twice, uptime"
          + " starts again and query metrics keep one row per statement")
  void targetRestart() throws Exception {
    run(SqlServerMetricsItem.ID);
    run(SqlServerMetricsItem.ID);
    Double uptimeBefore = metrics.value("sqlserver_uptime_seconds", Map.of());
    assertThat(uptimeBefore).isNotNull();

    DbmRestart.stop(mssql, Duration.ofSeconds(30));
    SQLException broken = null;
    try {
      session.query(PING, 1, rs -> rs.getInt(1));
    } catch (SQLException e) {
      broken = e;
    }
    assertThat((Throwable) broken).as("the old session fails").isNotNull();
    var lost = DbmRestart.assertLost(broken, Vendor.SQLSERVER, monPassword, session);
    DbmCollectorHarness.OUTPUTS.add("restart " + lost);
    try {
      open().close();
      throw new AssertionError("a connection while the server is down");
    } catch (Connector.OpenFailure down) {
      DbmCollectorHarness.OUTPUTS.add("down " + DbmRestart.assertDown(down, monPassword));
    }
    session.close();

    port = DbmRestart.start(mssql, 1433);
    waitForLogin();
    session = open();
    for (CollectionItem item : items.values()) {
      Capability c = item.check(session, target);
      assertThat(c.state()).as(item.id() + " " + c.reason()).isEqualTo(Capability.State.AVAILABLE);
    }
    Run m1 = run(SqlServerMetricsItem.ID);
    assertThat(m1.ok()).as(m1.toString()).isTrue();
    DbmRestart.assertCleanBatch(metrics.last());
    Double uptimeAfter = metrics.value("sqlserver_uptime_seconds", Map.of());
    assertThat(uptimeAfter).isNotNull().isLessThan(Math.min(uptimeBefore, 600.0));
    lookups("it_rs_" + suffix());
    Run m2 = run(SqlServerMetricsItem.ID);
    assertThat(m2.ok()).as(m2.toString()).isTrue();
    DbmRestart.assertCleanBatch(metrics.last());
    assertThat(metrics.last("sqlserver_batch_requests")).hasSize(1);

    Run q = run(SqlServerQueryMetricsItem.ID);
    assertThat(q.ok()).as(q.toString()).isTrue();
    QueryStatPoll poll = rec.polls.get(rec.polls.size() - 1);
    Set<String> keys = new HashSet<>();
    for (QueryStatRow row : poll.rows()) {
      assertThat(keys.add(row.sourceId())).as("one row per statement: " + row.sourceId()).isTrue();
      assertThat(row.calls()).isNotNegative();
    }
  }

  @Test
  @Order(20)
  @DisplayName(
      "T-SEC-113 (SQL Server) no password (monitoring login, sa) in any item result, failure,"
          + " DBM record or log line, and the raw-SQL sentinel only in the statement texts handed"
          + " to the DBM core (which masks them)")
  void noSecrets() throws Exception {
    String logged = log.text();
    String outputs = String.join("\n", DbmCollectorHarness.OUTPUTS);
    String dbm = rec.dump();
    assertThat(outputs).isNotEmpty();
    for (String secret : List.of(monPassword, saPassword)) {
      assertThat(outputs).doesNotContain(secret);
      assertThat(logged).doesNotContain(secret);
      assertThat(dbm).doesNotContain(secret);
      assertThat(metrics.batches.toString()).doesNotContain(secret);
    }
    assertThat(outputs).doesNotContain(SENTINEL);
    assertThat(logged).doesNotContain(SENTINEL);
    assertThat(metrics.batches.toString()).doesNotContain(SENTINEL);
    assertThat(dbm).as("the seed statement reached the core as text").contains(SENTINEL);
  }

  // ---------------------------------------------------------------------------------------------

  private void setupWorkload() throws SQLException {
    try (Connection c = sa("master");
        Statement st = c.createStatement()) {
      st.execute("CREATE DATABASE shop");
    }
    try (Connection c = sa("shop");
        Statement st = c.createStatement()) {
      st.execute(
          "CREATE TABLE dbo.orders (id INT IDENTITY(1,1) CONSTRAINT pk_orders PRIMARY KEY,"
              + " customer_id INT NOT NULL, status NVARCHAR(16) NOT NULL,"
              + " amount DECIMAL(12,2) NOT NULL, note NVARCHAR(64) NULL)");
      st.execute(
          "INSERT INTO dbo.orders (customer_id, status, amount)"
              + " SELECT n % 1000, CASE n % 4 WHEN 0 THEN N'new' WHEN 1 THEN N'paid'"
              + " WHEN 2 THEN N'shipped' ELSE N'done' END, n % 500"
              + " FROM (SELECT TOP (50000) ROW_NUMBER() OVER (ORDER BY (SELECT NULL)) AS n"
              + " FROM sys.all_columns AS a CROSS JOIN sys.all_columns AS b) AS t");
      st.execute("CREATE INDEX ix_orders_status ON dbo.orders (status)");
      st.execute("CREATE INDEX ix_orders_status_dup ON dbo.orders (status)");
      st.execute("CREATE TABLE dbo.lock_a (id INT PRIMARY KEY, v INT NOT NULL)");
      st.execute("INSERT INTO dbo.lock_a (id, v) VALUES (1, 0), (2, 0)");
      st.execute("CREATE TABLE dbo.lock_b (id INT PRIMARY KEY, v INT NOT NULL)");
      st.execute("INSERT INTO dbo.lock_b (id, v) VALUES (1, 0)");
      st.execute(
          "CREATE PROCEDURE dbo.usp_orders_by_status @status NVARCHAR(16) AS BEGIN"
              + " SET NOCOUNT ON; SELECT COUNT(*), SUM(amount) FROM dbo.orders"
              + " WHERE status = @status; END");
      st.execute("UPDATE STATISTICS dbo.orders");
    }
  }

  private static long failedAutoParams() throws SQLException {
    return saQuery(
            "master",
            "SELECT cntr_value FROM sys.dm_os_performance_counters"
                + " WHERE object_name LIKE N'%:SQL Statistics%'"
                + " AND counter_name = N'Failed Auto-Params/sec'",
            rs -> rs.getLong(1))
        .get(0);
  }

  private static String slowSql(String marker) {
    return "SELECT /* "
        + marker
        + " */ COUNT_BIG(*) FROM dbo.orders AS a"
        + " CROSS JOIN (SELECT TOP (300) id FROM dbo.orders) AS b"
        + " WHERE a.amount + b.id > 0 OPTION (MAXDOP 1)";
  }

  private static void lookups(String marker) throws SQLException {
    try (Connection c = sa("shop");
        PreparedStatement ps =
            c.prepareStatement(
                "SELECT /* " + marker + " */ id, amount FROM dbo.orders WHERE customer_id = ?")) {
      for (int i = 0; i < 20; i++) {
        ps.setInt(1, 7);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            rs.getInt(1);
          }
        }
      }
    }
  }

  private static PlanSample plan(String marker, String notHash) {
    return rec.plans.stream()
        .filter(p -> p.statementText().contains(marker))
        .filter(p -> notHash == null || !notHash.equals(p.vendorPlanHash()))
        .reduce((a, b) -> b)
        .orElseThrow(() -> new AssertionError("no plan for " + marker + " in " + rec.plans));
  }

  /** Two sessions that deadlock on lock_a and lock_b; returns their session ids. */
  private static String[] deadlock(String marker) throws Exception {
    try (Connection c1 = sa("shop");
        Connection c2 = sa("shop")) {
      String s1 = spid(c1);
      String s2 = spid(c2);
      c1.setAutoCommit(false);
      c2.setAutoCommit(false);
      exec(c1, "UPDATE /* " + marker + " */ dbo.lock_a SET v = v + 1 WHERE id = 2");
      exec(c2, "UPDATE /* " + marker + " */ dbo.lock_b SET v = v + 1 WHERE id = 1");
      Future<?> first =
          pool.submit(
              () -> {
                exec(c1, "UPDATE /* " + marker + " */ dbo.lock_b SET v = v + 1 WHERE id = 1");
                return null;
              });
      waitBlocked(s1);
      List<Integer> codes = new ArrayList<>();
      try {
        exec(c2, "UPDATE /* " + marker + " */ dbo.lock_a SET v = v + 1 WHERE id = 2");
      } catch (SQLException e) {
        codes.add(e.getErrorCode());
      }
      try {
        first.get(30, TimeUnit.SECONDS);
      } catch (ExecutionException e) {
        if (e.getCause() instanceof SQLException s) {
          codes.add(s.getErrorCode());
        }
      }
      assertThat(codes).containsExactly(1205);
      c1.rollback();
      c2.rollback();
      return new String[] {s1, s2};
    }
  }

  private static void waitBlocked(String spid) throws Exception {
    long until = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    while (System.nanoTime() < until) {
      List<Integer> b =
          saQuery(
              "master",
              "SELECT blocking_session_id FROM sys.dm_exec_requests WHERE session_id = " + spid,
              rs -> rs.getInt(1));
      if (!b.isEmpty() && b.get(0) > 0) {
        return;
      }
      Thread.sleep(100);
    }
    throw new AssertionError("session " + spid + " is not blocked");
  }

  private static String spid(Connection c) throws SQLException {
    try (Statement st = c.createStatement();
        ResultSet rs = st.executeQuery("SELECT @@SPID")) {
      rs.next();
      return Integer.toString(rs.getInt(1));
    }
  }

  private static SessionSample session(List<SessionSample> sessions, String id) {
    return sessions.stream()
        .filter(s -> s.sessionId().equals(id))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no session " + id + " in " + sessions));
  }

  private static IndexInfo index(List<IndexInfo> indexes, String name) {
    return indexes.stream()
        .filter(i -> i.index().equals(name))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no index " + name + " in " + indexes));
  }

  private static Map<String, ServerSetting> settings() {
    Map<String, ServerSetting> out = new LinkedHashMap<>();
    for (ServerSetting s : rec.settings.get(rec.settings.size() - 1).settings()) {
      out.put(s.name(), s);
    }
    return out;
  }

  private static String text(DeadlockReport.Participant p) {
    return p.statementText() == null ? "" : p.statementText();
  }

  private static QueryStatRow row(QueryStatPoll poll, String marker) {
    return poll.rows().stream()
        .filter(r -> r.text() != null && r.text().contains(marker))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no row for " + marker));
  }

  private static Run run(String id) {
    clock.jump(Duration.ofMinutes(6));
    return DbmCollectorHarness.run(items.get(id), session, target, metrics, rec, clock);
  }

  private static Connector.Session open() throws Exception {
    TargetSpec spec =
        new TargetSpec(
            Vendor.SQLSERVER,
            "127.0.0.1",
            port,
            null,
            "shop",
            MONITOR,
            TlsMode.REQUIRE,
            null,
            null);
    return connector.open(target.id(), spec, monPassword, null);
  }

  private static Connection sa(String database) throws SQLException {
    return DriverManager.getConnection(
        "jdbc:sqlserver://127.0.0.1:"
            + port
            + ";databaseName="
            + database
            + ";encrypt=true;trustServerCertificate=true;applicationName=argos-it-workload",
        "sa",
        saPassword);
  }

  private static void exec(Connection c, String sql) throws SQLException {
    try (Statement st = c.createStatement()) {
      st.execute(sql);
    }
  }

  @FunctionalInterface
  private interface Reader<T> {
    T read(ResultSet rs) throws SQLException;
  }

  private static <T> List<T> saQuery(String database, String sql, Reader<T> reader)
      throws SQLException {
    try (Connection c = sa(database);
        Statement st = c.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      List<T> out = new ArrayList<>();
      while (rs.next()) {
        out.add(reader.read(rs));
      }
      return out;
    }
  }

  private static void waitForLogin() throws Exception {
    long until = System.nanoTime() + Duration.ofMinutes(2).toNanos();
    while (true) {
      try (Connection c = sa("master");
          Statement st = c.createStatement()) {
        st.execute("SELECT 1");
        return;
      } catch (SQLException e) {
        if (System.nanoTime() > until) {
          throw new IllegalStateException("SQL Server logins did not start", e);
        }
        Thread.sleep(2000);
      }
    }
  }

  private static String suffix() {
    return HexFormat.of().formatHex(bytes(4));
  }

  private static byte[] bytes(int n) {
    byte[] b = new byte[n];
    RANDOM.nextBytes(b);
    return b;
  }
}
