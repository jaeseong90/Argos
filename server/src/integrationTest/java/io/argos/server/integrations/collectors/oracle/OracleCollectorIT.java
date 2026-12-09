/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.oracle;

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
import io.argos.server.integrations.spi.dbm.IndexInfo;
import io.argos.server.integrations.spi.dbm.PlanFormat;
import io.argos.server.integrations.spi.dbm.PlanSample;
import io.argos.server.integrations.spi.dbm.QueryStatColumn;
import io.argos.server.integrations.spi.dbm.QueryStatPoll;
import io.argos.server.integrations.spi.dbm.QueryStatRow;
import io.argos.server.integrations.spi.dbm.ServerSetting;
import io.argos.server.integrations.spi.dbm.SessionSample;
import io.argos.server.integrations.spi.dbm.SessionState;
import io.argos.server.integrations.spi.dbm.WaitGroup;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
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
 * The Oracle DBM collector against real Oracle databases (ADR-0011 C-306, docs/18 A.25): per
 * version a digest-pinned gvenzl image (Oracle Free 23ai, XE 21, 18 and 11g; dev-only.md), the
 * install SQL run as SYSTEM in the pluggable database, then the six items through a runner session
 * of the monitoring account (ojdbc11 from the driver directory, as in production), with the values
 * the recording sinks received compared to the database's own values.
 *
 * <p>Versions: 23ai by default; {@code -Pdbm.oracle.versions=all} adds XE 21, 18 and 11 (or a list
 * such as {@code 21,11}). Oracle 19c has no free image: {@code DbmExternalTargetsIT} runs the
 * read-only part against a database named in {@code ARGOS_TEST_ORACLE_*}. One container at a time
 * (3 to 4 GiB); the tests of one version run in order and share its state.
 */
@Tag("integration")
@Tag("req:C-306")
@Tag("req:C-298")
@Tag("req:SEC-100")
@ParameterizedClass(name = "Oracle {0}")
@MethodSource("versions")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class OracleCollectorIT {

  /** A version under test. */
  record OraVersion(String label, int major, String image, String service) {
    @Override
    public String toString() {
      return label;
    }
  }

  // gvenzl images, pinned by digest (pulled 2026-12-08).
  private static final List<OraVersion> ALL =
      List.of(
          new OraVersion(
              "23ai",
              23,
              "gvenzl/oracle-free:23-slim-faststart"
                  + "@sha256:f5ff19033860d662c821cb04eb10483fa94f14f78eae252d054291ea07028093",
              "FREEPDB1"),
          new OraVersion(
              "21",
              21,
              "gvenzl/oracle-xe:21-slim"
                  + "@sha256:ecdf4302ac3d134e1bac5ef6e0c223c2d0f4d4d2b6d551aa79b2346f1ab8f792",
              "XEPDB1"),
          new OraVersion(
              "18",
              18,
              "gvenzl/oracle-xe:18-slim"
                  + "@sha256:118d22f6df24caff2456323e334c14b9cfcc8fad7475b5421fa1638baa6f54ca",
              "XEPDB1"),
          new OraVersion(
              "11",
              11,
              "gvenzl/oracle-xe:11-slim"
                  + "@sha256:a546a62d6574d125c6520011cad328748c869038d52cd94ca4eb0fed7407d1fe",
              "XE"));

  static Stream<OraVersion> versions() {
    String sel = System.getProperty("argos.test.oracleVersions", "default").strip();
    if (sel.isEmpty() || "default".equals(sel)) {
      return ALL.stream().filter(v -> v.label().equals("23ai"));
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
  private static final String MONITOR = "ARGOS_MON";
  private static final long ENTITY = 4444L;

  /** A raw-SQL sentinel: it may reach the sink texts (the core masks), never results or logs. */
  private static final String SENTINEL =
      "ARGOSSEED_ORA_" + HexFormat.of().formatHex(bytes(6)).toUpperCase(Locale.ROOT);

  private static final FixedSql SESSION_PRIVS =
      FixedSql.of("SELECT privilege FROM session_privs ORDER BY privilege");
  private static final FixedSql SESSION_ROLES = FixedSql.of("SELECT role FROM session_roles");
  private static final FixedSql PING = FixedSql.of("SELECT 1 FROM dual");

  // T-SEC-111: what the monitoring account must not be able to do (all through the runner session).
  private static final List<FixedSql> WRITES =
      List.of(
          FixedSql.of("SELECT id FROM shop.orders WHERE ROWNUM = 1"),
          FixedSql.of("SELECT note FROM shop.orders"),
          FixedSql.of("INSERT INTO shop.lock_b (id, v) VALUES (99, 0)"),
          FixedSql.of("UPDATE shop.lock_b SET v = 42 WHERE id = 1"),
          FixedSql.of("DELETE FROM shop.lock_b"),
          FixedSql.of("CREATE TABLE argos_it_probe (x NUMBER)"),
          FixedSql.of("ALTER SYSTEM FLUSH SHARED_POOL"),
          FixedSql.of("SELECT username FROM dba_users"),
          FixedSql.of("SELECT COUNT(*) FROM v$active_session_history"));

  private static OraVersion current;
  private static GenericContainer<?> oracle;
  private static int port;
  private static String systemPassword;
  private static String shopPassword;
  private static String monPassword;
  private static Driver oracleDriver;
  private static URLClassLoader driverLoader;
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

  private final OraVersion version;

  OracleCollectorIT(OraVersion version) {
    this.version = version;
  }

  @BeforeParameterizedClassInvocation
  static void start(OraVersion v) throws Exception {
    current = v;
    DbmCollectorHarness.OUTPUTS.clear();
    work = Files.createTempDirectory("argos-oracle-collector-it");
    Path driverDir = Files.createDirectories(work.resolve("drivers"));
    Path source = Path.of(System.getProperty("argos.test.oracleDriverDir", "missing"));
    List<URL> jars = new ArrayList<>();
    try (DirectoryStream<Path> s = Files.newDirectoryStream(source, "*.jar")) {
      for (Path jar : s) {
        Path copy = driverDir.resolve(jar.getFileName().toString());
        Files.copy(jar, copy);
        jars.add(copy.toUri().toURL());
      }
    }
    assertThat(jars).as("ojdbc in " + source + " (Gradle itOracleDrivers)").isNotEmpty();
    driverLoader =
        new URLClassLoader(jars.toArray(URL[]::new), ClassLoader.getPlatformClassLoader());
    oracleDriver =
        Class.forName("oracle.jdbc.OracleDriver", true, driverLoader)
            .asSubclass(Driver.class)
            .getDeclaredConstructor()
            .newInstance();
    drivers =
        new DriverRegistry(driverDir, Clock.systemUTC(), OracleCollectorIT.class.getClassLoader());
    connector = new JdbcConnector(drivers, new TrustFiles(work.resolve("work")), Clock.systemUTC());
    systemPassword = DbmCollectorHarness.password();
    shopPassword = DbmCollectorHarness.password();
    monPassword = DbmCollectorHarness.password();
    oracle =
        new GenericContainer<>(DockerImageName.parse(v.image()))
            .withExposedPorts(1521)
            .withLabel("argos.it", "dbm-oracle")
            .withEnv("ORACLE_PASSWORD", systemPassword)
            .withCreateContainerCmdModifier(
                cmd -> {
                  var host = cmd.getHostConfig();
                  if (host != null) {
                    host.withMemory(4096L * 1024 * 1024);
                    host.withMemorySwap(4096L * 1024 * 1024);
                    host.withShmSize(1024L * 1024 * 1024);
                  }
                })
            .waitingFor(
                Wait.forLogMessage(".*DATABASE IS READY TO USE!.*", 1)
                    .withStartupTimeout(Duration.ofMinutes(10)));
    oracle.start();
    port = oracle.getMappedPort(1521);
    waitForLogin();
    clock = new JumpClock();
    items = new LinkedHashMap<>();
    for (CollectionItem item : OracleItems.all(new OracleShared(clock))) {
      items.put(item.id(), item);
    }
    target =
        new TargetInfo(
            UUID.randomUUID(), "oracle-it", Vendor.ORACLE, ENTITY, "oracle|it|" + port, null);
    rec = new RecordingDbm();
    metrics = new RecordingMetrics();
    pool = Executors.newCachedThreadPool();
    log = DbmCollectorHarness.captureLog();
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
    if (driverLoader != null) {
      driverLoader.close();
    }
    if (oracle != null) {
      oracle.stop();
      oracle = null;
    }
  }

  // ---------------------------------------------------------------------------------------------

  @Test
  @Order(1)
  @DisplayName(
      "T-SV-270 install SQL (per version) runs as SYS AS SYSDBA: an account with a capped"
          + " profile, only CREATE SESSION and SELECT on the allowed views one by one (no role, no"
          + " license-pack object); every item available, the probe reads version, container and"
          + " block size")
  void installAndCapabilities() throws Exception {
    setupWorkload();
    var script =
        new OracleInstallSql()
            .script(Variant.SELF_HOSTED, version.major() + ".0", MONITOR, List.of());
    for (var step : script.steps()) {
      assertThat(step.sql()).doesNotContain(monPassword);
      assertThat(step.connectAs()).startsWith("SYS AS SYSDBA");
      try (Connection c = sys();
          Statement st = c.createStatement()) {
        for (String statement : statements(step.sql().replace("<password>", monPassword))) {
          st.execute(statement);
        }
      }
    }

    Set<String> granted =
        new HashSet<>(
            systemQuery(
                "SELECT table_name FROM dba_tab_privs WHERE grantee = '" + MONITOR + "'",
                rs -> rs.getString(1)));
    Set<String> expected = new HashSet<>();
    for (String view : OracleInstallSql.views(version.major())) {
      expected.add(OracleViews.grantName(view));
    }
    assertThat(granted).isEqualTo(expected);
    for (String grant : granted) {
      String view = grant.startsWith("V_$") ? "V$" + grant.substring(3) : grant;
      assertThat(OracleViews.ALLOWED).as(grant).contains(view);
      assertThat(OracleViews.violations("SELECT * FROM " + view)).as(view).isEmpty();
    }
    assertThat(
            systemQuery(
                "SELECT privilege FROM dba_sys_privs WHERE grantee = '" + MONITOR + "'",
                rs -> rs.getString(1)))
        .containsExactly("CREATE SESSION");
    assertThat(
            systemQuery(
                "SELECT granted_role FROM dba_role_privs WHERE grantee = '" + MONITOR + "'",
                rs -> rs.getString(1)))
        .isEmpty();
    assertThat(
            systemQuery(
                "SELECT resource_name || '=' || limit FROM dba_profiles"
                    + " WHERE profile = '"
                    + OracleInstallSql.PROFILE
                    + "' AND resource_name IN"
                    + " ('SESSIONS_PER_USER', 'CPU_PER_CALL', 'LOGICAL_READS_PER_CALL')",
                rs -> rs.getString(1)))
        .containsExactlyInAnyOrder(
            "SESSIONS_PER_USER=" + OracleInstallSql.SESSIONS_PER_USER,
            "CPU_PER_CALL=" + OracleInstallSql.CPU_PER_CALL,
            "LOGICAL_READS_PER_CALL=" + OracleInstallSql.LOGICAL_READS_PER_CALL);

    session = open();
    for (CollectionItem item : items.values()) {
      Capability cap = item.check(session, target);
      assertThat(cap.state()).as(item.id() + " " + cap).isEqualTo(Capability.State.AVAILABLE);
    }
    OracleProbe probe = new OracleShared(clock).probe(session, target, true);
    assertThat(probe.major()).isEqualTo(version.major());
    assertThat(probe.readableKnown()).isTrue();
    assertThat(probe.readable()).containsAll(OracleInstallSql.views(version.major()));
    assertThat(probe.broad()).isEmpty();
    assertThat(probe.user()).isEqualTo(MONITOR);
    assertThat(probe.timedStatistics()).isTrue();
    assertThat(probe.blockSize()).isEqualTo(8192);
    if (version.major() >= 12) {
      assertThat(probe.cdb()).isTrue();
      assertThat(probe.containerName()).isEqualTo(version.service());
      assertThat(probe.containerColumns()).isTrue();
    } else {
      assertThat(probe.cdb()).isFalse();
    }
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SEC-111 (Oracle) the monitoring account has only CREATE SESSION and no role, reads no"
          + " application rows, changes nothing and cannot read license-pack views (ORA-00942 or"
          + " ORA-01031), and the data is unchanged")
  void monitoringAccountCannotWrite() throws Exception {
    assertThat(session.query(SESSION_PRIVS, 100, rs -> rs.getString(1)))
        .containsExactly("CREATE SESSION");
    assertThat(session.query(SESSION_ROLES, 100, rs -> rs.getString(1))).isEmpty();
    List<String> succeeded = new ArrayList<>();
    for (FixedSql sql : WRITES) {
      try {
        session.query(sql, 10, rs -> rs.getObject(1));
        succeeded.add(sql.text());
      } catch (SQLException e) {
        assertThat(e.getErrorCode()).as(sql.text() + ": " + e.getMessage()).isIn(942, 1031);
      }
    }
    assertThat(succeeded).isEmpty();
    assertThat(systemQuery("SELECT id || '=' || v FROM shop.lock_b", rs -> rs.getString(1)))
        .containsExactly("1=0");
    assertThat(
            systemQuery(
                "SELECT object_name FROM dba_objects WHERE object_name = 'ARGOS_IT_PROBE'",
                rs -> rs.getString(1)))
        .isEmpty();
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SV-271 query metrics: a slow statement and one returning 50,000 rows with the"
          + " database's counts, the wait-class times, parse calls and IO bytes; the instance"
          + " start as the reset time; after a shared pool flush the statement starts again")
  void queryMetrics() throws Exception {
    String slow = "it_slow_" + suffix();
    String many = "it_rows_" + suffix();
    String seed = "it_seed_" + suffix();
    long clientMs;
    try (Connection c = shop();
        Statement st = c.createStatement()) {
      st.setFetchSize(500);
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
              "SELECT /* " + many + " */ id, customer_id, status, amount FROM orders")) {
        while (rs.next()) {
          read++;
        }
      }
      assertThat(read).isEqualTo(50_000);
      for (int i = 0; i < 3; i++) {
        try (ResultSet rs =
            st.executeQuery(
                "SELECT /* " + seed + " */ COUNT(*) FROM orders WHERE note = '" + SENTINEL + "'")) {
          rs.next();
        }
      }
    }

    Run r = run(OracleQueryMetricsItem.ID);
    assertThat(r.ok()).as(r.toString()).isTrue();
    QueryStatPoll poll = rec.polls.get(rec.polls.size() - 1);
    assertThat(poll.truncated()).isFalse();
    Instant started =
        systemQuery(
                // the start time is in the database host's zone, the zone of SYSTIMESTAMP
                "SELECT TO_CHAR(SYS_EXTRACT_UTC(FROM_TZ(CAST(startup_time AS TIMESTAMP),"
                    + " TO_CHAR(SYSTIMESTAMP, 'TZH:TZM'))), 'YYYY-MM-DD\"T\"HH24:MI:SS')"
                    + " FROM v$instance",
                rs -> LocalDateTime.parse(rs.getString(1)).toInstant(ZoneOffset.UTC))
            .get(0);
    assertThat(poll.statsResetAt()).isNotNull();
    assertThat(Duration.between(poll.statsResetAt(), started).abs())
        .isLessThan(Duration.ofSeconds(2));

    QueryStatRow slowRow = row(poll, slow);
    assertThat(slowRow.calls()).isEqualTo(3);
    assertThat(slowRow.totalTimeMs()).isGreaterThan(clientMs * 0.3);
    assertThat(slowRow.sourceId()).matches("[0-9a-z]{13}:\\d+(:\\d+)?");
    if (version.major() >= 12) {
      assertThat(slowRow.database()).isEqualTo(version.service());
    }
    assertThat(slowRow.extra())
        .containsKeys(
            QueryStatColumn.CPU_TIME_MS,
            QueryStatColumn.BUFFER_GETS,
            QueryStatColumn.FETCHES,
            QueryStatColumn.PARSE_CALLS,
            QueryStatColumn.USER_IO_WAIT_TIME_MS,
            QueryStatColumn.APPLICATION_WAIT_TIME_MS,
            QueryStatColumn.CONCURRENCY_WAIT_TIME_MS,
            QueryStatColumn.PHYSICAL_READ_BYTES);
    assertThat(slowRow.extra().get(QueryStatColumn.BUFFER_GETS)).isPositive();
    assertThat(slowRow.extra().get(QueryStatColumn.CPU_TIME_MS)).isPositive();
    QueryStatRow manyRow = row(poll, many);
    assertThat(manyRow.rows()).isEqualTo(50_000);
    assertThat(manyRow.calls()).isEqualTo(1);
    assertThat(manyRow.extra().get(QueryStatColumn.FETCHES)).isGreaterThanOrEqualTo(100.0);
    assertThat(r.result().facts()).containsKeys("rows", "texts_read", "lookback_seconds");

    try (Connection c = system();
        Statement st = c.createStatement()) {
      st.execute("ALTER SYSTEM FLUSH SHARED_POOL");
    }
    try (Connection c = shop();
        Statement st = c.createStatement();
        ResultSet rs = st.executeQuery(slowSql(slow))) {
      rs.next();
    }
    Run again = run(OracleQueryMetricsItem.ID);
    assertThat(again.ok()).as(again.toString()).isTrue();
    assertThat(row(rec.polls.get(rec.polls.size() - 1), slow).calls())
        .as("loaded again after the flush: the count starts over")
        .isEqualTo(1);
  }

  @Test
  @Order(4)
  @DisplayName(
      "T-SV-272 settings and indexes: V$PARAMETER values (an ALTER SYSTEM change with its"
          + " source) and the indexes of the application schema with their key columns and size")
  void settingsAndIndexes() throws Exception {
    try (Connection c = system();
        Statement st = c.createStatement()) {
      st.execute("ALTER SYSTEM SET open_cursors = 333 SCOPE = MEMORY");
    }
    Run s = run(OracleSettingsItem.ID);
    assertThat(s.ok()).as(s.toString()).isTrue();
    Map<String, ServerSetting> byName = settings();
    ServerSetting cursors = byName.get("open_cursors");
    assertThat(cursors.value()).isEqualTo("333");
    assertThat(cursors.source()).isEqualTo("alter_system");
    for (String name : List.of("db_block_size", "processes", "cursor_sharing")) {
      String expected =
          systemQuery(
                  "SELECT display_value FROM v$parameter WHERE name = '" + name + "'",
                  rs -> rs.getString(1))
              .get(0);
      assertThat(byName.get(name).value()).as(name).isEqualTo(expected);
    }
    assertThat(byName.get("cursor_sharing").source()).isEqualTo("default");
    if (version.major() > 12) {
      assertThat(byName.get("cursor_sharing").defaultValue()).isEqualToIgnoringCase("EXACT");
    }
    assertThat(s.result().facts()).containsKeys("parameters", "pending_restart", "spfile");

    Run ix = run(OracleIndexesItem.ID);
    assertThat(ix.ok()).as(ix.toString()).isTrue();
    assertThat(ix.result().facts()).containsEntry("scope", "dba");
    List<IndexInfo> indexes = rec.indexes.get(rec.indexes.size() - 1).indexes();
    IndexInfo status = index(indexes, "IX_ORDERS_STATUS");
    assertThat(status.schema()).isEqualTo("SHOP");
    assertThat(status.table()).isEqualTo("ORDERS");
    assertThat(status.columns()).containsExactly("STATUS");
    assertThat(status.unique()).isFalse();
    assertThat(status.sizeBytes()).isPositive();
    // index use only from index usage tracking (DBA_INDEX_USAGE, 12.2+, no pack): T-SV-434b
    assertThat(status.scans()).as("a young instance: no counted use yet").isNull();
    IndexInfo pk =
        indexes.stream()
            .filter(i -> i.table().equals("ORDERS") && i.primary())
            .findFirst()
            .orElseThrow();
    assertThat(pk.unique()).isTrue();
    assertThat(pk.columns()).containsExactly("ID");
    assertThat(indexes).noneMatch(i -> i.schema().equals("SYS") || i.schema().equals("SYSTEM"));
  }

  @Test
  @Order(5)
  @DisplayName(
      "T-SV-273 plans: the V$SQL_PLAN rows of a statement as JSON with the root cost and"
          + " cardinality and the plan hash; after CREATE INDEX the same statement has a new plan"
          + " hash that uses the index (the plan change the core detects)")
  void plansAndPlanChange() throws Exception {
    String marker = "it_plan_" + suffix();
    rec.planFilter = t -> t.contains(marker);
    try {
      lookups(marker);
      Run first = run(OraclePlansItem.ID);
      assertThat(first.ok()).as(first.toString()).isTrue();
      PlanSample before = plan(marker, null);
      assertThat(before.format()).isEqualTo(PlanFormat.ORACLE_ROWS_JSON);
      assertThat(before.plan()).startsWith("[").contains("\"OPERATION\"").contains("ORDERS");
      assertThat(before.totalCost()).isPositive();
      assertThat(before.estimatedRows()).isPositive();
      assertThat(before.vendorPlanHash()).matches("\\d+");
      assertThat(before.sourceId()).startsWith(before.sourceId().substring(0, 13) + ":");

      try (Connection c = shop();
          Statement st = c.createStatement()) {
        st.execute("CREATE INDEX ix_orders_customer ON orders (customer_id)");
      }
      lookups(marker);
      Run second = run(OraclePlansItem.ID);
      assertThat(second.ok()).as(second.toString()).isTrue();
      PlanSample after = plan(marker, before.vendorPlanHash());
      assertThat(after.vendorPlanHash()).isNotEqualTo(before.vendorPlanHash());
      assertThat(after.plan()).contains("IX_ORDERS_CUSTOMER");
    } finally {
      rec.planFilter = t -> true;
    }
  }

  @Test
  @Order(6)
  @DisplayName(
      "T-SV-274 activity: a blocking chain A <- B <- D on row locks: A idle in transaction with"
          + " its transaction start, B and D active in LOCK waits (enq: TX) blocked by A and B"
          + " (SID,SERIAL#), the running statements' texts and statistics keys")
  void blockingChain() throws Exception {
    String marker = "it_block_" + suffix();
    try (Connection a = shop();
        Connection b = shop();
        Connection d = shop()) {
      String idA = sessionId(a);
      String idB = sessionId(b);
      String idD = sessionId(d);
      a.setAutoCommit(false);
      b.setAutoCommit(false);
      d.setAutoCommit(false);
      exec(a, "UPDATE lock_a SET v = v + 1 WHERE id = 1");
      exec(b, "UPDATE lock_b SET v = v + 1 WHERE id = 1");
      Future<?> fb =
          pool.submit(
              () -> {
                exec(b, "UPDATE /* " + marker + "_b */ lock_a SET v = v + 10 WHERE id = 1");
                return null;
              });
      Future<?> fd = null;
      try {
        waitBlocked(idB);
        fd =
            pool.submit(
                () -> {
                  exec(d, "UPDATE /* " + marker + "_d */ lock_b SET v = v + 100 WHERE id = 1");
                  return null;
                });
        waitBlocked(idD);
        chainSeen(marker, idA, idB, idD);
      } finally {
        // release the chain from its head before the connections close (closing a connection
        // whose statement waits for a lock would wait with it)
        a.rollback();
        settle(fb);
        b.rollback();
        settle(fd);
        d.rollback();
      }
    }
  }

  private void chainSeen(String marker, String idA, String idB, String idD) {
    Run r = run(OracleActivityItem.ID);
    assertThat(r.ok()).as(r.toString()).isTrue();
    List<SessionSample> sessions = rec.activity.get(rec.activity.size() - 1).sessions();
    SessionSample sampleA = session(sessions, idA);
    SessionSample sampleB = session(sessions, idB);
    SessionSample sampleD = session(sessions, idD);
    assertThat(sampleA.state()).isEqualTo(SessionState.IDLE_IN_TRANSACTION);
    assertThat(sampleA.transactionStart()).isNotNull();
    assertThat(sampleA.blockedBy()).isEmpty();
    assertThat(sampleA.user()).isEqualTo("SHOP");
    for (SessionSample w : List.of(sampleB, sampleD)) {
      assertThat(w.state()).isEqualTo(SessionState.ACTIVE);
      assertThat(w.waitGroup()).isEqualTo(WaitGroup.LOCK);
      assertThat(w.waitEvent()).startsWith("enq: TX");
      assertThat(w.statementStart()).isNotNull();
      assertThat(w.sourceId()).isNotBlank();
      if (version.major() >= 12) {
        assertThat(w.database()).isEqualTo(version.service());
      }
    }
    assertThat(sampleB.blockedBy()).containsExactly(idA);
    assertThat(sampleD.blockedBy()).containsExactly(idB);
    assertThat(sampleB.text()).contains(marker + "_b");
    assertThat(sampleD.text()).contains(marker + "_d");
    assertThat(r.result().facts()).containsEntry("blocked", "2");
    assertThat(Integer.parseInt(r.result().facts().get("idle_in_transaction")))
        .isGreaterThanOrEqualTo(1);
    assertThat(sessions).noneMatch(x -> MONITOR.equals(x.user()));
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
      "T-SV-275 metrics against the database's values (sessions and their limit, the usage"
          + " ratio, block size) and a deadlock (ORA-00060) counted in db_deadlocks; no"
          + " deadlock report (Oracle writes them to trace files only)")
  void metricsAndDeadlock() throws Exception {
    Run m1 = run(OracleMetricsItem.ID);
    assertThat(m1.ok()).as(m1.toString()).isTrue();
    List<Long> limits =
        systemQuery(
            "SELECT TO_NUMBER(TRIM(limit_value)) FROM v$resource_limit"
                + " WHERE resource_name = 'sessions'",
            rs -> rs.getLong(1));
    if (limits.isEmpty()) {
      // a pluggable database shows no V$RESOURCE_LIMIT rows: the SESSIONS parameter is the limit
      limits =
          systemQuery(
              "SELECT TO_NUMBER(value) FROM v$parameter WHERE name = 'sessions'",
              rs -> rs.getLong(1));
      assertThat(metrics.value("oracle_sessions_limit", Map.of()))
          .isEqualTo((double) limits.get(0));
    }
    assertThat(metrics.value("db_connections_max", Map.of())).isEqualTo((double) limits.get(0));
    assertThat(metrics.value("db_connections_used", Map.of())).isPositive();
    Double usage = metrics.value("db_connection_usage", Map.of());
    assertThat(usage).isNotNull().isGreaterThan(0.0).isLessThanOrEqualTo(1.0);

    deadlock("it_dl_" + suffix());

    Run m2 = run(OracleMetricsItem.ID);
    assertThat(m2.ok()).as(m2.toString()).isTrue();
    assertThat(metrics.value("db_deadlocks", Map.of())).isNotNull().isGreaterThanOrEqualTo(1.0);
    assertThat(metrics.last()).anyMatch(p -> p.name().startsWith("oracle_"));
    assertThat(rec.deadlocks).isEmpty();
  }

  @Test
  @Order(8)
  @DisplayName(
      "T-SV-276 a view grant revoked while collecting: a run on the old capability fails"
          + " classified (privilege_missing, no exception), the next check makes activity"
          + " unavailable naming V$SESSION (oracle_view_access_missing) and skips the metrics"
          + " session group; without DBA_INDEXES the index list falls back to the ALL views"
          + " (oracle_index_scope_limited); the grants back restore both")
  void revokeDuringCollection() throws Exception {
    CollectionItem activity = items.get(OracleActivityItem.ID);
    Capability before = activity.check(session, target);
    assertThat(before.state()).isEqualTo(Capability.State.AVAILABLE);
    sysExec("REVOKE SELECT ON SYS.V_$SESSION FROM " + MONITOR);
    sysExec("REVOKE SELECT ON SYS.DBA_INDEXES FROM " + MONITOR);
    try {
      session.close();
      session = open();
      clock.jump(Duration.ofMinutes(6));
      Run stale =
          DbmCollectorHarness.collect(activity, before, session, target, metrics, rec, clock);
      assertThat(stale.result().status()).isEqualTo(ItemStatus.CRITICAL);
      assertThat(stale.result().reason()).isEqualTo(Reasons.PRIVILEGE_MISSING);

      Run a = run(OracleActivityItem.ID);
      assertThat(a.capability().state()).isEqualTo(Capability.State.UNAVAILABLE);
      assertThat(a.capability().reason()).isEqualTo(Reasons.ORACLE_VIEW_ACCESS_MISSING);
      assertThat(a.capability().hint()).contains("V$SESSION");
      assertThat(a.result().status()).isEqualTo(ItemStatus.WARNING);

      Run m = run(OracleMetricsItem.ID);
      assertThat(m.result().facts().get("skipped_groups")).contains("sessions");

      Run ix = run(OracleIndexesItem.ID);
      assertThat(ix.result().status()).isEqualTo(ItemStatus.WARNING);
      assertThat(ix.result().reason()).isEqualTo(Reasons.ORACLE_INDEX_SCOPE_LIMITED);
      assertThat(ix.result().facts()).containsEntry("scope", "all");
      assertThat(rec.indexes.get(rec.indexes.size() - 1).indexes())
          .as("the account may access no application table")
          .noneMatch(i -> i.schema().equals("SHOP"));
    } finally {
      sysExec("GRANT SELECT ON SYS.V_$SESSION TO " + MONITOR);
      sysExec("GRANT SELECT ON SYS.DBA_INDEXES TO " + MONITOR);
    }
    Run back = run(OracleActivityItem.ID);
    assertThat(back.capability().state()).isEqualTo(Capability.State.AVAILABLE);
    assertThat(back.ok()).as(back.toString()).isTrue();
    Run ixBack = run(OracleIndexesItem.ID);
    assertThat(ixBack.ok()).as(ixBack.toString()).isTrue();
  }

  @Test
  @Order(10)
  @Tag("req:C-321")
  @DisplayName(
      "T-SV-432d db_role of the metrics item: primary for the database's own role"
          + " (V$DATABASE.DATABASE_ROLE PRIMARY), lower case")
  void dbRole() throws Exception {
    Run m = run(OracleMetricsItem.ID);
    assertThat(m.ok()).as(m.toString()).isTrue();
    String role = systemQuery("SELECT database_role FROM v$database", rs -> rs.getString(1)).get(0);
    assertThat(role).isEqualTo("PRIMARY");
    assertThat(m.result().facts()).containsEntry("db_role", "primary");
  }

  @Test
  @Order(11)
  @DisplayName(
      "T-SV-434b index use from index usage tracking (DBA_INDEX_USAGE, no license pack): from"
          + " 12.2 the item reads the tracked counts and the tracking state (V$INDEX_USAGE_INFO);"
          + " an index with a use row has its count as scans, one without a row is unknown on an"
          + " instance up less than 7 days (no false unused index); 11g says"
          + " oracle_index_usage_unavailable; the account never alters an index")
  void indexUsage() throws Exception {
    for (int i = 0; i < 20; i++) {
      try (Connection c = shop();
          PreparedStatement ps =
              c.prepareStatement("SELECT COUNT(*) FROM orders WHERE status = ?")) {
        ps.setString(1, "paid");
        try (ResultSet rs = ps.executeQuery()) {
          rs.next();
        }
      }
    }
    Map<String, Long> before = usageRows();
    Run ix = run(OracleIndexesItem.ID);
    Map<String, Long> after = usageRows();
    assertThat(ix.ok()).as(ix.toString()).isTrue();
    Map<String, String> facts = ix.result().facts();
    List<IndexInfo> indexes = rec.indexes.get(rec.indexes.size() - 1).indexes();
    System.out.println(
        "[T-SV-434b] Oracle " + version + " facts " + facts + " usage rows " + after);
    if (version.major() < 12) {
      assertThat(facts).containsEntry("index_usage", "oracle_index_usage_unavailable");
      assertThat(indexes).allSatisfy(i -> assertThat(i.scans()).isNull());
      return;
    }
    assertThat(facts.get("index_usage")).isIn("tracking_too_short", "tracking_off");
    assertThat(facts).containsKey("index_usage_rows");
    if (facts.containsKey("index_usage_collection")) {
      assertThat(facts.get("index_usage_collection")).isIn("all", "sampled");
    }
    int compared = 0;
    for (IndexInfo i : indexes) {
      String key = i.schema() + "." + i.index();
      if (before.containsKey(key) != after.containsKey(key)
          || (before.containsKey(key) && !before.get(key).equals(after.get(key)))) {
        continue; // a flush (every 15 minutes) between the reads
      }
      if (after.containsKey(key)) {
        assertThat(i.scans()).as(key).isEqualTo(after.get(key));
      } else {
        assertThat(i.scans()).as(key + ": unknown, not unused").isNull();
      }
      compared++;
    }
    assertThat(compared).isPositive();
    assertThat(
            systemQuery(
                "SELECT COUNT(*) FROM dba_indexes WHERE owner = 'SHOP'"
                    + " AND index_name IN (SELECT index_name FROM dba_object_usage"
                    + " WHERE owner = 'SHOP' AND monitoring = 'YES')",
                rs -> rs.getLong(1)))
        .as("no ALTER INDEX ... MONITORING USAGE")
        .containsExactly(0L);
  }

  @Test
  @Order(12)
  @Tag("req:C-295")
  @DisplayName(
      "T-SV-437 target down and back: a query on the old session after the database stopped"
          + " is a broken connection, or a timeout after which the session is invalid (the runner"
          + " reconnects either way), a connection while it is down fails at"
          + " connect (backoff), no password in either; after the start a new session finds"
          + " every item available, the first metrics have no negative increase and no series"
          + " twice, uptime starts again")
  void targetRestart() throws Exception {
    run(OracleMetricsItem.ID);
    Run warm = run(OracleMetricsItem.ID);
    assertThat(warm.ok()).as(warm.toString()).isTrue();
    Double uptimeBefore = metrics.value("oracle_uptime_seconds", Map.of());
    assertThat(uptimeBefore).isNotNull();

    DbmRestart.stop(oracle, Duration.ofMinutes(2));
    SQLException broken = null;
    try {
      session.query(PING, 1, rs -> rs.getInt(1));
    } catch (SQLException e) {
      broken = e;
    }
    assertThat((Throwable) broken).as("the old session fails").isNotNull();
    var lost = DbmRestart.assertLost(broken, Vendor.ORACLE, monPassword, session);
    DbmCollectorHarness.OUTPUTS.add("restart " + lost);
    try {
      open().close();
      throw new AssertionError("a connection while the database is down");
    } catch (Connector.OpenFailure down) {
      DbmCollectorHarness.OUTPUTS.add("down " + DbmRestart.assertDown(down, monPassword));
    }
    session.close();

    port = DbmRestart.start(oracle, 1521);
    waitForLogin(Duration.ofMinutes(8));
    session = open();
    for (CollectionItem item : items.values()) {
      Capability c = item.check(session, target);
      assertThat(c.state()).as(item.id() + " " + c.reason()).isEqualTo(Capability.State.AVAILABLE);
    }
    Run m1 = run(OracleMetricsItem.ID);
    assertThat(m1.ok()).as(m1.toString()).isTrue();
    DbmRestart.assertCleanBatch(metrics.last());
    Double uptimeAfter = metrics.value("oracle_uptime_seconds", Map.of());
    assertThat(uptimeAfter).isNotNull().isLessThan(Math.min(uptimeBefore, 900.0));
    Run m2 = run(OracleMetricsItem.ID);
    assertThat(m2.ok()).as(m2.toString()).isTrue();
    DbmRestart.assertCleanBatch(metrics.last());
    assertThat(m2.result().facts()).containsEntry("db_role", "primary");
  }

  @Test
  @Order(20)
  @DisplayName(
      "T-SEC-113 (Oracle) no password (monitoring, application, SYSTEM) in any item result,"
          + " failure, DBM record or log line, though the shared pool holds the CREATE USER"
          + " statements; the raw-SQL sentinel only in the statement texts handed to the core")
  void noSecrets() throws Exception {
    String logged = log.text();
    String outputs = String.join("\n", DbmCollectorHarness.OUTPUTS);
    String dbm = rec.dump();
    assertThat(outputs).isNotEmpty();
    for (String secret : List.of(monPassword, shopPassword, systemPassword)) {
      assertThat(outputs).doesNotContain(secret);
      assertThat(logged).doesNotContain(secret);
      assertThat(dbm).doesNotContain(secret);
      assertThat(metrics.batches.toString()).doesNotContain(secret);
    }
    assertThat(outputs).doesNotContain(SENTINEL);
    assertThat(logged).doesNotContain(SENTINEL);
    assertThat(dbm).as("the seed statement reached the core as text").contains(SENTINEL);
  }

  // ---------------------------------------------------------------------------------------------

  private void setupWorkload() throws SQLException {
    try (Connection c = system();
        Statement st = c.createStatement()) {
      // XE 11g makes SYSTEM the default tablespace of new users: name USERS explicitly.
      st.execute(
          "CREATE USER shop IDENTIFIED BY \""
              + shopPassword
              + "\" DEFAULT TABLESPACE users QUOTA UNLIMITED ON users");
      st.execute("GRANT CREATE SESSION, CREATE TABLE TO shop");
    }
    try (Connection c = shop();
        Statement st = c.createStatement()) {
      st.execute(
          "CREATE TABLE orders (id NUMBER PRIMARY KEY, customer_id NUMBER NOT NULL,"
              + " status VARCHAR2(16) NOT NULL, amount NUMBER(12,2) NOT NULL, note VARCHAR2(64))");
      st.execute(
          "INSERT INTO orders (id, customer_id, status, amount)"
              + " SELECT LEVEL, MOD(LEVEL, 1000), CASE MOD(LEVEL, 4) WHEN 0 THEN 'new'"
              + " WHEN 1 THEN 'paid' WHEN 2 THEN 'shipped' ELSE 'done' END, MOD(LEVEL, 500)"
              + " FROM dual CONNECT BY LEVEL <= 50000");
      st.execute("CREATE INDEX ix_orders_status ON orders (status)");
      st.execute("CREATE TABLE lock_a (id NUMBER PRIMARY KEY, v NUMBER NOT NULL)");
      st.execute("INSERT INTO lock_a (id, v) VALUES (1, 0)");
      st.execute("INSERT INTO lock_a (id, v) VALUES (2, 0)");
      st.execute("CREATE TABLE lock_b (id NUMBER PRIMARY KEY, v NUMBER NOT NULL)");
      st.execute("INSERT INTO lock_b (id, v) VALUES (1, 0)");
      st.execute("BEGIN DBMS_STATS.GATHER_SCHEMA_STATS(USER); END;");
    }
  }

  /** The statements of an install step (each ends with a semicolon at the end of a line). */
  private static List<String> statements(String sql) {
    List<String> out = new ArrayList<>();
    for (String s : sql.split(";\\s*\\n", -1)) {
      String t = s.strip();
      if (t.endsWith(";")) {
        t = t.substring(0, t.length() - 1).strip();
      }
      if (!t.isEmpty()) {
        out.add(t);
      }
    }
    return out;
  }

  private static String slowSql(String marker) {
    return "SELECT /* "
        + marker
        + " */ COUNT(*) FROM orders a, (SELECT id FROM orders WHERE ROWNUM <= 300) b"
        + " WHERE a.amount + b.id > 0";
  }

  private static void lookups(String marker) throws SQLException {
    try (Connection c = shop();
        PreparedStatement ps =
            c.prepareStatement(
                "SELECT /* " + marker + " */ id, amount FROM orders WHERE customer_id = ?")) {
      for (int i = 0; i < 100; i++) {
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
        .reduce((x, y) -> y)
        .orElseThrow(() -> new AssertionError("no plan for " + marker + " in " + rec.plans));
  }

  /** Two sessions that deadlock on lock_a and lock_b (ORA-00060 for one, which rolls back). */
  private static void deadlock(String marker) throws Exception {
    try (Connection c1 = shop();
        Connection c2 = shop()) {
      String id1 = sessionId(c1);
      c1.setAutoCommit(false);
      c2.setAutoCommit(false);
      exec(c1, "UPDATE /* " + marker + " */ lock_a SET v = v + 1 WHERE id = 2");
      exec(c2, "UPDATE /* " + marker + " */ lock_b SET v = v + 1 WHERE id = 1");
      Future<Integer> first =
          pool.submit(
              () ->
                  updateOrDeadlock(
                      c1, "UPDATE /* " + marker + " */ lock_b SET v = v + 1 WHERE id = 1"));
      waitBlocked(id1);
      Future<Integer> second =
          pool.submit(
              () ->
                  updateOrDeadlock(
                      c2, "UPDATE /* " + marker + " */ lock_a SET v = v + 1 WHERE id = 2"));
      List<Integer> codes = new ArrayList<>();
      for (Future<Integer> f : List.of(first, second)) {
        try {
          codes.add(f.get(60, TimeUnit.SECONDS));
        } catch (ExecutionException e) {
          throw new AssertionError("deadlock workload failed", e.getCause());
        }
      }
      assertThat(codes).containsExactlyInAnyOrder(0, 60);
      c1.rollback();
      c2.rollback();
    }
  }

  /** Runs an update; on ORA-00060 rolls the transaction back (so the other session goes on). */
  private static int updateOrDeadlock(Connection c, String sql) throws SQLException {
    try {
      exec(c, sql);
      return 0;
    } catch (SQLException e) {
      if (e.getErrorCode() == 60) {
        c.rollback();
        return 60;
      }
      throw e;
    }
  }

  private static void waitBlocked(String sessionId) throws Exception {
    String sid = sessionId.substring(0, sessionId.indexOf(','));
    long until = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    while (System.nanoTime() < until) {
      List<String> b =
          systemQuery(
              "SELECT TO_CHAR(blocking_session) FROM v$session WHERE sid = " + sid,
              rs -> rs.getString(1));
      if (!b.isEmpty() && b.get(0) != null) {
        return;
      }
      Thread.sleep(100);
    }
    throw new AssertionError("session " + sessionId + " is not blocked");
  }

  /** {@code SID,SERIAL#} of a connection. */
  private static String sessionId(Connection c) throws SQLException {
    String sid;
    try (Statement st = c.createStatement();
        ResultSet rs = st.executeQuery("SELECT SYS_CONTEXT('USERENV', 'SID') FROM dual")) {
      rs.next();
      sid = rs.getString(1);
    }
    String serial =
        systemQuery("SELECT serial# FROM v$session WHERE sid = " + sid, rs -> rs.getString(1))
            .get(0);
    return sid + "," + serial;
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
            Vendor.ORACLE,
            "127.0.0.1",
            port,
            current.service(),
            null,
            MONITOR,
            TlsMode.DISABLE,
            null,
            null);
    return connector.open(target.id(), spec, monPassword, null);
  }

  private static String url() {
    return "jdbc:oracle:thin:@//127.0.0.1:" + port + "/" + current.service();
  }

  private static Connection connect(String user, String password) throws SQLException {
    return connect(user, password, null);
  }

  private static Connection connect(String user, String password, String role) throws SQLException {
    Properties p = new Properties();
    p.put("user", user);
    p.put("password", password);
    if (role != null) {
      p.put("internal_logon", role);
    }
    p.put("v$session.program", "argos-it-workload");
    Connection c = oracleDriver.connect(url(), p);
    if (c == null) {
      throw new SQLException("the Oracle driver refused " + url());
    }
    return c;
  }

  private static Connection system() throws SQLException {
    return connect("system", systemPassword);
  }

  /** SYS AS SYSDBA in the pluggable database: only SYS grants (and revokes) on its views. */
  private static Connection sys() throws SQLException {
    return connect("sys", systemPassword, "sysdba");
  }

  private static Connection shop() throws SQLException {
    return connect("shop", shopPassword);
  }

  private static void exec(Connection c, String sql) throws SQLException {
    try (Statement st = c.createStatement()) {
      st.execute(sql);
    }
  }

  private static void sysExec(String sql) throws SQLException {
    try (Connection c = sys()) {
      exec(c, sql);
    }
  }

  @FunctionalInterface
  private interface Reader<T> {
    T read(ResultSet rs) throws SQLException;
  }

  private static <T> List<T> systemQuery(String sql, Reader<T> reader) throws SQLException {
    try (Connection c = system();
        Statement st = c.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      List<T> out = new ArrayList<>();
      while (rs.next()) {
        out.add(reader.read(rs));
      }
      return out;
    }
  }

  /** Tracked index use as SYSTEM reads it: owner.name to total_access_count. */
  private static Map<String, Long> usageRows() throws SQLException {
    if (current.major() < 12) {
      return Map.of();
    }
    Map<String, Long> out = new LinkedHashMap<>();
    for (Object[] r :
        systemQuery(
            "SELECT owner, name, total_access_count FROM dba_index_usage WHERE owner = 'SHOP'",
            rs -> new Object[] {rs.getString(1), rs.getString(2), rs.getLong(3)})) {
      out.put(r[0] + "." + r[1], (Long) r[2]);
    }
    return out;
  }

  private static void waitForLogin() throws Exception {
    waitForLogin(Duration.ofMinutes(3));
  }

  private static void waitForLogin(Duration timeout) throws Exception {
    long until = System.nanoTime() + timeout.toNanos();
    while (true) {
      try (Connection c = system();
          Statement st = c.createStatement()) {
        st.execute("SELECT 1 FROM dual");
        return;
      } catch (SQLException e) {
        if (System.nanoTime() > until) {
          throw new IllegalStateException("Oracle logins did not start", e);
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
