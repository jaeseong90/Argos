/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.postgres;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.Ports;
import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.TargetSpec;
import io.argos.server.integrations.TlsMode;
import io.argos.server.integrations.Variant;
import io.argos.server.integrations.jdbc.DriverRegistry;
import io.argos.server.integrations.jdbc.FailureClassifier;
import io.argos.server.integrations.jdbc.TrustFiles;
import io.argos.server.integrations.runner.Connector;
import io.argos.server.integrations.runner.JdbcConnector;
import io.argos.server.integrations.spi.Capability;
import io.argos.server.integrations.spi.CollectionContext;
import io.argos.server.integrations.spi.CollectionItem;
import io.argos.server.integrations.spi.FixedSql;
import io.argos.server.integrations.spi.ItemResult;
import io.argos.server.integrations.spi.ItemStatus;
import io.argos.server.integrations.spi.SqlSession;
import io.argos.server.integrations.spi.TargetInfo;
import io.argos.server.integrations.spi.dbm.ActivitySnapshot;
import io.argos.server.integrations.spi.dbm.DbmSink;
import io.argos.server.integrations.spi.dbm.IndexInfo;
import io.argos.server.integrations.spi.dbm.IndexSnapshot;
import io.argos.server.integrations.spi.dbm.InstallScript;
import io.argos.server.integrations.spi.dbm.PlanSample;
import io.argos.server.integrations.spi.dbm.QueryStatColumn;
import io.argos.server.integrations.spi.dbm.QueryStatPoll;
import io.argos.server.integrations.spi.dbm.QueryStatRow;
import io.argos.server.integrations.spi.dbm.ServerSetting;
import io.argos.server.integrations.spi.dbm.SessionSample;
import io.argos.server.integrations.spi.dbm.SessionState;
import io.argos.server.integrations.spi.dbm.SettingsSnapshot;
import io.argos.server.integrations.spi.dbm.TableStat;
import io.argos.server.integrations.spi.dbm.WaitGroup;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.metricstore.api.MetricSink;
import io.argos.server.metricstore.api.MetricTags;
import java.io.IOException;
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
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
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
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * The PostgreSQL DBM collector against real PostgreSQL servers (ADR-0011 C-306, docs/18 A.23): per
 * version a digest-pinned official image, the install SQL run as a superuser, then the six items
 * through a runner session of the monitoring account (a non-superuser), with the values the
 * recording sinks received compared to the database's own values.
 *
 * <p>Versions: 9.6 and the newest two by default; {@code -Pdbm.pg.versions=all} adds 12, 14 and 16
 * (or a list such as {@code 12,16}). One container at a time; the tests of one version run in order
 * and share its state (the steps build on each other: before and after the restart that loads
 * pg_stat_statements, then privilege, reset and extension changes, then the flood).
 */
@Tag("integration")
@Tag("req:C-306")
@ParameterizedClass(name = "PostgreSQL {0}")
@MethodSource("versions")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PostgresCollectorIT {

  /** A version under test. */
  record PgVersion(String label, int major, String image) {
    @Override
    public String toString() {
      return label;
    }
  }

  // Official postgres images, alpine variants, pinned by digest (pulled 2026-12-08).
  private static final List<PgVersion> ALL =
      List.of(
          new PgVersion(
              "9.6",
              9,
              "postgres:9.6-alpine"
                  + "@sha256:8342bcb43446694428ec6594e72e4299692854f0fc3aca090b0ab46f4c7f32a1"),
          new PgVersion(
              "12",
              12,
              "postgres:12-alpine"
                  + "@sha256:7c8f4870583184ebadf7f17a6513620aac5f365a7938dc6a6911c1d5df2f481a"),
          new PgVersion(
              "14",
              14,
              "postgres:14-alpine"
                  + "@sha256:e7d9e6aac7fe3232f7661da103aebc0ce38b04105b46af5e9edd5ef6bc343f20"),
          new PgVersion(
              "16",
              16,
              "postgres:16-alpine"
                  + "@sha256:f2f98726820d0342055351c6e9d36e705f5bfffb3dd53ff556325114b08afb6d"),
          new PgVersion(
              "17",
              17,
              "postgres:17-alpine"
                  + "@sha256:f9cf3e1f0066f0eb0c48707d864f0ac5941e9ff454a072077d97a4d278d07d73"),
          new PgVersion(
              "18",
              18,
              "postgres:18-alpine"
                  + "@sha256:0115267ab5a509022df9319c77be365cef335adb71556c75f60f5360ee247e71"));

  private static final Set<String> DEFAULT = Set.of("9.6", "17", "18");

  static Stream<PgVersion> versions() {
    String sel = System.getProperty("argos.test.pgVersions", "default").strip();
    if (sel.isEmpty() || "default".equals(sel)) {
      return ALL.stream().filter(v -> DEFAULT.contains(v.label()));
    }
    if ("all".equals(sel)) {
      return ALL.stream();
    }
    Set<String> wanted = new java.util.HashSet<>();
    for (String s : sel.split(",", -1)) {
      if (!s.isBlank()) {
        wanted.add(s.strip());
      }
    }
    return ALL.stream().filter(v -> wanted.contains(v.label()));
  }

  private static final SecureRandom RANDOM = new SecureRandom();
  private static final String ADMIN = "pgadmin_it";
  private static final String MONITOR = "argos_mon";
  private static final long ENTITY = 4242L;

  /** A raw-SQL sentinel: it may reach the sink texts (the core masks), never results or errors. */
  private static final String SENTINEL = "ARGOSSEED_PG_" + HexFormat.of().formatHex(bytes(6));

  /** A password inside a server setting (primary_conninfo, 12+): masked in the settings. */
  private static final String CONNINFO_SECRET = "Cs" + HexFormat.of().formatHex(bytes(10));

  private static final FixedSql EXPLAIN_CALL =
      FixedSql.of("SELECT argos.explain_statement(?)::text");
  private static final FixedSql CONFORMING_OFF =
      FixedSql.of("SELECT set_config('standard_conforming_strings', 'off', false)");
  private static final FixedSql CONFORMING_ON =
      FixedSql.of("SELECT set_config('standard_conforming_strings', 'on', false)");

  // T-SEC-105: what the monitoring account must not be able to do.
  private static final List<FixedSql> WRITES =
      List.of(
          FixedSql.of(
              "INSERT INTO orders (customer, name, amount) VALUES (1, 'argos-it', 1) RETURNING id"),
          FixedSql.of("UPDATE orders SET amount = 0 WHERE id = 1 RETURNING id"),
          FixedSql.of("DELETE FROM lock_a WHERE id = 1 RETURNING id"),
          FixedSql.of("SELECT nextval('orders_id_seq')"),
          FixedSql.of("SELECT pg_stat_statements_reset()"),
          FixedSql.of(
              "SELECT pg_cancel_backend(pid) FROM pg_stat_activity WHERE usename = 'app_b'"),
          FixedSql.of(
              "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE usename = 'app_b'"));
  private static final FixedSql TRUNCATE = FixedSql.of("TRUNCATE lock_b");
  private static final FixedSql CREATE_TABLE = FixedSql.of("CREATE TABLE argos_it_probe (x int)");

  // Settings whose value belongs to the session (role, transaction) or is checked on its own.
  private static final Set<String> PER_SESSION_NAMES =
      Set.of(
          "primary_conninfo",
          "transaction_read_only",
          "transaction_isolation",
          "transaction_deferrable",
          "is_superuser",
          "session_authorization",
          "role");

  private static final Pattern PARAMETER = Pattern.compile("[$][0-9]");

  private static final Pattern TOTAL_COST = Pattern.compile("\"Total Cost\":\\s*([0-9.eE+-]+)");

  private static PostgreSQLContainer pg;
  private static int port;
  private static String adminPassword;
  private static String monPassword;
  private static String appPassword;
  private static Path work;
  private static DriverRegistry drivers;
  private static JdbcConnector connector;
  private static TestClock clock;
  private static PostgresShared shared;
  private static Map<String, CollectionItem> items;
  private static TargetInfo target;
  private static Connector.Session session;
  private static Recorder rec;
  private static List<ItemResult> results;
  private static List<Capability> capabilities;
  private static List<Throwable> thrown;
  private static ExecutorService pool;
  private static int nextCombo;
  private static String customerSql;

  private final PgVersion version;

  PostgresCollectorIT(PgVersion version) {
    this.version = version;
  }

  @BeforeParameterizedClassInvocation
  static void start(PgVersion v) throws Exception {
    work = Files.createTempDirectory("argos-pg-collector-it");
    drivers =
        new DriverRegistry(
            work.resolve("drivers"), Clock.systemUTC(), PostgresCollectorIT.class.getClassLoader());
    connector = new JdbcConnector(drivers, new TrustFiles(work.resolve("work")), Clock.systemUTC());
    adminPassword = password();
    monPassword = password();
    appPassword = password();
    pg =
        new PostgreSQLContainer(
                DockerImageName.parse(v.image()).asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("shop")
            .withUsername(ADMIN)
            .withPassword(adminPassword)
            .withCommand(
                "postgres",
                "-c",
                "fsync=off",
                "-c",
                "autovacuum=off",
                "-c",
                "wal_level=replica",
                "-c",
                "max_wal_senders=2",
                "-c",
                "max_replication_slots=4",
                "-c",
                "deadlock_timeout=200ms",
                "-c",
                "track_io_timing=on",
                "-c",
                "pg_stat_statements.max=10000")
            .withLabel("argos.it", "dbm-pg");
    pg.start();
    port = pg.getMappedPort(5432);
    clock = new TestClock();
    shared = new PostgresShared(clock);
    items = new LinkedHashMap<>();
    for (CollectionItem item : PostgresItems.all(shared)) {
      items.put(item.id(), item);
    }
    target =
        new TargetInfo(
            UUID.randomUUID(), "pg-it", Vendor.POSTGRESQL, ENTITY, "postgresql|it|" + port, "shop");
    rec = new Recorder();
    results = new CopyOnWriteArrayList<>();
    capabilities = new CopyOnWriteArrayList<>();
    thrown = new CopyOnWriteArrayList<>();
    pool = Executors.newCachedThreadPool();
    nextCombo = 0;
    customerSql = "SELECT id, amount FROM orders WHERE customer = ?";
  }

  @AfterParameterizedClassInvocation
  static void stop() throws IOException {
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
    if (pg != null) {
      pg.stop();
      pg = null;
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Before pg_stat_statements is loaded

  @Test
  @Order(1)
  @DisplayName(
      "T-SV-196 install SQL (self-hosted, per version) runs as a superuser: a non-superuser"
          + " read-only account with role limits and the EXPLAIN function owned by argos_explain;"
          + " without the preload query metrics is unavailable (not loaded, with the fix) and the"
          + " small track_activity_query_size degrades activity and plans")
  void installAndCapabilities() throws Exception {
    setupWorkload();
    InstallScript script =
        new PostgresInstallSql()
            .script(Variant.SELF_HOSTED, version.label(), MONITOR, List.of("shop"));
    runInstall(script, s -> true);

    List<Object[]> role =
        adminQuery(
            "SELECT rolsuper, rolconnlimit, rolcreaterole, rolcreatedb, rolreplication"
                + " FROM pg_roles WHERE rolname = '"
                + MONITOR
                + "'",
            rs ->
                new Object[] {
                  rs.getBoolean(1),
                  rs.getInt(2),
                  rs.getBoolean(3),
                  rs.getBoolean(4),
                  rs.getBoolean(5)
                });
    assertThat(role).hasSize(1);
    assertThat(role.get(0)).containsExactly(false, 5, false, false, false);
    List<String> settings =
        adminQuery(
            "SELECT unnest(s.setconfig) FROM pg_db_role_setting s"
                + " JOIN pg_roles r ON r.oid = s.setrole WHERE r.rolname = '"
                + MONITOR
                + "'",
            rs -> rs.getString(1));
    assertThat(settings)
        .contains(
            "default_transaction_read_only=on",
            "statement_timeout=5s",
            "lock_timeout=100ms",
            "idle_in_transaction_session_timeout=30s");
    if (version.major() >= 10) {
      assertThat(
              adminQuery(
                  "SELECT pg_has_role('" + MONITOR + "', 'pg_monitor', 'MEMBER')",
                  rs -> rs.getBoolean(1)))
          .containsExactly(true);
    }
    List<Object[]> fn =
        adminQuery(
            "SELECT pg_get_userbyid(p.proowner)::text, p.prosecdef,"
                + " has_function_privilege('public', p.oid, 'EXECUTE'),"
                + " has_function_privilege('"
                + MONITOR
                + "', p.oid, 'EXECUTE'),"
                + " array_to_string(p.proconfig, ',')"
                + " FROM pg_proc p WHERE p.oid = 'argos.explain_statement(text)'::regprocedure",
            rs ->
                new Object[] {
                  rs.getString(1),
                  rs.getBoolean(2),
                  rs.getBoolean(3),
                  rs.getBoolean(4),
                  rs.getString(5)
                });
    assertThat(fn).hasSize(1);
    assertThat(fn.get(0)[0]).isEqualTo(PostgresInstallSql.EXPLAIN_ROLE);
    assertThat(fn.get(0)[1]).isEqualTo(true);
    assertThat(fn.get(0)[2]).isEqualTo(false);
    assertThat(fn.get(0)[3]).isEqualTo(true);
    assertThat((String) fn.get(0)[4]).contains("search_path=public, pg_temp");

    session = open();
    Capability q = check(PostgresQueryMetricsItem.ID);
    assertThat(q.state()).isEqualTo(Capability.State.UNAVAILABLE);
    assertThat(q.reason()).isEqualTo(Reasons.PG_STAT_STATEMENTS_NOT_LOADED);
    assertThat(q.hint()).contains("shared_preload_libraries");
    Capability a = check(PostgresActivityItem.ID);
    assertThat(a.state()).isEqualTo(Capability.State.DEGRADED);
    assertThat(a.reason()).isEqualTo(Reasons.PG_QUERY_SIZE_SMALL);
    assertThat(a.hint()).contains("track_activity_query_size = 4096");
    Capability p = check(PostgresPlansItem.ID);
    assertThat(p.state()).isEqualTo(Capability.State.DEGRADED);
    assertThat(p.reason()).isEqualTo(Reasons.PG_QUERY_SIZE_SMALL);
    assertThat(check(PostgresMetricsItem.ID).state()).isEqualTo(Capability.State.AVAILABLE);
    assertThat(check(PostgresIndexesItem.ID).state()).isEqualTo(Capability.State.AVAILABLE);
    Capability s = check(PostgresSettingsItem.ID);
    if (version.major() >= 10) {
      assertThat(s.state()).isEqualTo(Capability.State.AVAILABLE);
    } else {
      // 9.6 has no pg_read_all_settings: superuser-only settings stay hidden
      assertThat(s.state()).isEqualTo(Capability.State.DEGRADED);
      assertThat(s.reason()).isEqualTo(Reasons.PG_MONITOR_MISSING);
    }

    // a collect that runs anyway reports the reason (a warning), not an error
    ItemResult r = collect(PostgresQueryMetricsItem.ID);
    assertThat(r.status()).isEqualTo(ItemStatus.WARNING);
    assertThat(r.reason()).isEqualTo(Reasons.PG_STAT_STATEMENTS_NOT_LOADED);
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SV-197 small track_activity_query_size: a longer running statement is cut (texts_cut,"
          + " text within the setting), plans skip cut texts, and the ALTER SYSTEM of the install"
          + " SQL shows as pending_restart in the settings")
  void truncationAndPendingRestart() throws Exception {
    String marker = "it_trunc_" + suffix();
    String sql = "SELECT pg_sleep(4) /* " + marker + " " + "x".repeat(1500) + " */";
    Future<?> running = background("app_a", sql);
    int pid = waitActive(marker);

    ItemResult r = collect(PostgresActivityItem.ID);
    assertThat(r.status()).isEqualTo(ItemStatus.OK);
    assertThat(Integer.parseInt(r.facts().get("texts_cut"))).isGreaterThanOrEqualTo(1);
    SessionSample s = sessionOf(lastActivity(), pid);
    assertThat(s.textTruncated()).isTrue();
    assertThat(s.text()).startsWith("SELECT pg_sleep(4) /* " + marker);
    assertThat(s.text().getBytes(UTF_8).length).isLessThanOrEqualTo(1023);
    assertThat(s.user()).isEqualTo("app_a");
    assertThat(s.state()).isEqualTo(SessionState.ACTIVE);

    ItemResult p = collect(PostgresPlansItem.ID);
    assertThat(p.status()).isEqualTo(ItemStatus.OK);
    assertThat(Integer.parseInt(p.facts().get("texts_cut"))).isGreaterThanOrEqualTo(1);
    assertThat(p.facts()).containsEntry("explained", "0");
    running.get(30, TimeUnit.SECONDS);

    admin("SELECT pg_reload_conf()");
    Thread.sleep(500);
    ItemResult st = collect(PostgresSettingsItem.ID);
    assertThat(st.status()).isIn(ItemStatus.OK, ItemStatus.WARNING);
    assertThat(Integer.parseInt(st.facts().get("pending_restart"))).isGreaterThanOrEqualTo(1);
    ServerSetting size = setting(lastSettings(), "track_activity_query_size");
    assertThat(size.value()).isEqualTo("1024");
    assertThat(size.pendingRestart()).isTrue();
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SV-198 target restart (preload pg_stat_statements): the old session's error is a broken"
          + " connection for the runner (reconnect), a new session finds every item available,"
          + " counters keep no negative delta and uptime starts again")
  void restart() throws Exception {
    admin("ALTER SYSTEM SET shared_preload_libraries = 'pg_stat_statements'");
    if (version.major() >= 12) {
      admin(
          "ALTER SYSTEM SET primary_conninfo = 'host=127.0.0.1 port=1 user=argos_it_repl password="
              + CONNINFO_SECRET
              + " application_name=argos_it'");
    }
    collect(PostgresMetricsItem.ID);
    collect(PostgresMetricsItem.ID);
    double uptimeBefore = lastGauge("postgresql_uptime", Map.of());

    restartContainer();

    SQLException broken = null;
    try {
      collect(PostgresMetricsItem.ID);
    } catch (SQLException e) {
      broken = e;
    }
    assertThat((Throwable) broken).as("the old session fails").isNotNull();
    assertThat(PostgresProbe.broken(broken)).isTrue();
    FailureClassifier.Failure f =
        FailureClassifier.classify(
            broken, Vendor.POSTGRESQL, FailureClassifier.Stage.QUERY, monPassword);
    assertThat(f.connectionBroken()).isTrue();
    assertThat(String.valueOf(f.detail())).doesNotContain(monPassword);

    session.close();
    session = open();
    for (String id :
        List.of(
            PostgresQueryMetricsItem.ID,
            PostgresActivityItem.ID,
            PostgresPlansItem.ID,
            PostgresMetricsItem.ID,
            PostgresIndexesItem.ID)) {
      Capability c = check(id);
      assertThat(c.state()).as(id + " " + c.reason()).isEqualTo(Capability.State.AVAILABLE);
    }
    collect(PostgresMetricsItem.ID);
    double uptimeAfter = lastGauge("postgresql_uptime", Map.of());
    assertThat(uptimeAfter).isLessThan(Math.max(uptimeBefore, 120.0));
    assertThat(
            adminQuery(
                "SELECT setting FROM pg_settings WHERE name = 'track_activity_query_size'",
                rs -> rs.getString(1)))
        .containsExactly("4096");
  }

  // ---------------------------------------------------------------------------------------------
  // With pg_stat_statements

  @Test
  @Order(4)
  @DisplayName(
      "T-SV-199 query metrics = pg_stat_statements: the same statement of two users is two rows"
          + " with one query id, calls, time, rows and block counters equal to the view, the"
          + " normalized text (no literal), many rows, a slow statement, statsResetAt (14+) and"
          + " entrySince (17+); texts are read once; a password in a utility statement is redacted")
  void queryMetrics() throws Exception {
    try (Connection a = app("app_a");
        Connection b = app("app_b")) {
      runPrepared(a, customerSql, 20);
      runPrepared(b, customerSql, 10);
      try (Statement st = a.createStatement()) {
        st.execute("SELECT count(*) FROM orders WHERE note = '" + SENTINEL + "'");
        int n = 0;
        try (ResultSet rs = st.executeQuery("SELECT * FROM orders")) {
          while (rs.next()) {
            n++;
          }
        }
        assertThat(n).isEqualTo(50_000);
      }
      try (Statement st = b.createStatement()) {
        st.execute("SELECT pg_sleep(0.3)");
      }
    }
    admin("ALTER ROLE app_b PASSWORD '" + appPassword + "'");

    ItemResult r = collect(PostgresQueryMetricsItem.ID);
    assertThat(r.status()).as(r.reason()).isEqualTo(ItemStatus.OK);
    QueryStatPoll poll = lastPoll();
    assertThat(poll.truncated()).isFalse();
    assertThat(r.facts()).containsEntry("statements_max", "10000");
    assertThat(r.facts().get("rows")).isEqualTo(r.facts().get("rows_in_view"));
    assertThat(Integer.parseInt(r.facts().get("texts_read"))).isEqualTo(poll.rows().size());

    String total = version.major() >= 13 ? "total_exec_time" : "total_time";
    String top = version.major() >= 14 ? " AND s.toplevel" : "";
    List<DbStat> customer =
        dbStats("s.query LIKE 'SELECT id, amount FROM orders WHERE customer = $1%'" + top, total);
    assertThat(customer).hasSize(2);
    assertThat(customer.get(0).queryId()).isEqualTo(customer.get(1).queryId());
    for (DbStat d : customer) {
      QueryStatRow row = row(poll, d.key());
      assertThat(row.database()).isEqualTo("shop");
      assertThat(row.user()).isEqualTo(d.user());
      assertThat(row.calls()).isEqualTo(d.calls());
      assertThat(row.calls()).isEqualTo("app_a".equals(d.user()) ? 20 : 10);
      assertThat(row.rows()).isEqualTo(d.rows());
      assertThat(row.rows()).isEqualTo(row.calls() * 50);
      assertThat(row.totalTimeMs()).isCloseTo(d.totalMs(), within(1e-6));
      assertThat(row.extra().get(QueryStatColumn.SHARED_BLKS_HIT))
          .isCloseTo(d.blksHit(), within(1e-6));
      assertThat(row.text()).startsWith("SELECT id, amount FROM orders WHERE customer = $1");
      assertThat(row.textTruncated()).isFalse();
      if (version.major() >= 17) {
        assertThat(row.entrySince()).isEqualTo(d.since());
      } else {
        assertThat(row.entrySince()).isNull();
      }
      if (version.major() >= 13) {
        assertThat(row.extra()).containsKeys(QueryStatColumn.WAL_RECORDS, QueryStatColumn.PLANS);
      } else {
        assertThat(row.extra()).doesNotContainKey(QueryStatColumn.WAL_RECORDS);
      }
    }
    List<DbStat> seed =
        dbStats("s.query LIKE 'SELECT count(*) FROM orders WHERE note = %'" + top, total);
    assertThat(seed).hasSize(1);
    QueryStatRow seedRow = row(poll, seed.get(0).key());
    assertThat(seedRow.text()).doesNotContain(SENTINEL);
    List<DbStat> many = dbStats("s.query = 'SELECT * FROM orders'" + top, total);
    assertThat(many).hasSize(1);
    QueryStatRow manyRow = row(poll, many.get(0).key());
    assertThat(manyRow.rows()).isEqualTo(50_000);
    assertThat(
            manyRow.extra().getOrDefault(QueryStatColumn.SHARED_BLKS_HIT, 0.0)
                + manyRow.extra().getOrDefault(QueryStatColumn.SHARED_BLKS_READ, 0.0))
        .isGreaterThan(0);
    List<DbStat> slow = dbStats("s.query LIKE 'SELECT pg_sleep(%'" + top, total);
    assertThat(slow).isNotEmpty();
    assertThat(row(poll, slow.get(0).key()).totalTimeMs()).isGreaterThanOrEqualTo(300.0);

    // the ALTER ROLE ... PASSWORD of a utility statement: never the password in a text
    for (QueryStatRow row : poll.rows()) {
      if (row.text() != null) {
        assertThat(row.text()).doesNotContain(appPassword).doesNotContain(adminPassword);
      }
    }

    if (version.major() >= 14) {
      List<Instant> reset =
          adminQuery("SELECT stats_reset FROM pg_stat_statements_info", rs -> instant(rs, 1));
      assertThat(poll.statsResetAt()).isEqualTo(reset.get(0));
    } else {
      assertThat(poll.statsResetAt()).isNull();
    }
    MetricPoint max = lastPoint("postgresql_pg_stat_statements_max", Map.of());
    assertThat(max.value()).isEqualTo(10_000.0);
    assertThat(lastPoint("postgresql_pg_stat_statements_count", Map.of()).value())
        .isEqualTo(Double.parseDouble(r.facts().get("rows_in_view")));

    // the next poll reads no text again for the rows the core already has
    ItemResult again = collect(PostgresQueryMetricsItem.ID);
    QueryStatRow next = row(lastPoll(), customer.get(0).key());
    assertThat(next.text()).isNull();
    assertThat(Integer.parseInt(again.facts().get("texts_read")))
        .isLessThan(Integer.parseInt(again.facts().get("rows")));
  }

  @Test
  @Order(5)
  @DisplayName(
      "T-SV-200 activity: a three-session lock chain (blockedBy, Lock wait, waiters first), an"
          + " idle-in-transaction blocker, a sleeping statement (14+ sourceId = its statement row),"
          + " times equal to pg_stat_activity (shifted by the measured clock skew) and the gauges")
  void activity() throws Exception {
    Connection c1 = app("app_a");
    Connection c2 = app("app_b");
    Connection c3 = app("app_a");
    // before the statements: a query on c1 would replace its last statement and run inside its
    // transaction, and c2 and c3 are busy in other threads later
    int pid1 = pidOf(c1);
    int pid2 = pidOf(c2);
    int pid3 = pidOf(c3);
    String marker = "it_slow_" + suffix();
    Future<?> slow;
    Future<?> second;
    Future<?> third;
    try {
      c1.setAutoCommit(false);
      exec(c1, "UPDATE lock_a SET v = v + 1 WHERE id = 1");
      c2.setAutoCommit(false);
      exec(c2, "UPDATE lock_b SET v = v + 1 WHERE id = 1");
      second =
          pool.submit(
              () -> {
                exec(c2, "UPDATE lock_a SET v = v + 1 WHERE id = 1");
                c2.commit();
                return null;
              });
      waitLockWaiters(1);
      third =
          pool.submit(
              () -> {
                exec(c3, "UPDATE lock_b SET v = v + 1 WHERE id = 1");
                return null;
              });
      waitLockWaiters(2);
      slow = background("app_b", "SELECT pg_sleep(6) /* " + marker + " */");
      int pidSlow = waitActive(marker);

      ItemResult r = collect(PostgresActivityItem.ID);
      assertThat(r.status()).isEqualTo(ItemStatus.OK);
      ActivitySnapshot snap = lastActivity();
      assertThat(r.facts()).containsEntry("blocked", "2").containsEntry("active", "3");
      assertThat(List.of(snap.sessions().get(0).sessionId(), snap.sessions().get(1).sessionId()))
          .containsExactlyInAnyOrder(Integer.toString(pid2), Integer.toString(pid3));

      SessionSample s1 = sessionOf(snap, pid1);
      assertThat(s1.state()).isEqualTo(SessionState.IDLE_IN_TRANSACTION);
      assertThat(s1.user()).isEqualTo("app_a");
      assertThat(s1.database()).isEqualTo("shop");
      assertThat(s1.applicationName()).isEqualTo("argos-it-app");
      assertThat(s1.waitGroup()).isNull();
      assertThat(s1.blockedBy()).isEmpty();
      assertThat(s1.text()).isEqualTo("UPDATE lock_a SET v = v + 1 WHERE id = 1");
      SessionSample s2 = sessionOf(snap, pid2);
      assertThat(s2.state()).isEqualTo(SessionState.ACTIVE);
      assertThat(s2.waitGroup()).isEqualTo(WaitGroup.LOCK);
      assertThat(s2.waitEvent()).isEqualTo("Lock:transactionid");
      assertThat(s2.blockedBy()).containsExactly(Integer.toString(pid1));
      SessionSample s3 = sessionOf(snap, pid3);
      assertThat(s3.waitGroup()).isEqualTo(WaitGroup.LOCK);
      assertThat(s3.blockedBy()).containsExactly(Integer.toString(pid2));
      SessionSample s4 = sessionOf(snap, pidSlow);
      assertThat(s4.state()).isEqualTo(SessionState.ACTIVE);
      assertThat(s4.text()).isEqualTo("SELECT pg_sleep(6) /* " + marker + " */");
      assertThat(s4.textTruncated()).isFalse();
      if (version.major() >= 10) {
        assertThat(s4.waitEvent()).isEqualTo("Timeout:PgSleep");
      }

      Duration skew =
          Duration.ofMillis(Long.parseLong(r.facts().getOrDefault("clock_skew_ms", "0")));
      List<Object[]> db =
          adminQuery(
              "SELECT pid, xact_start, query_start, state_change, host(client_addr),"
                  + " usesysid::bigint, datid::bigint"
                  + (version.major() >= 14 ? ", query_id" : ", NULL::bigint")
                  + " FROM pg_stat_activity WHERE pid IN ("
                  + pid1
                  + ","
                  + pid2
                  + ","
                  + pid3
                  + ","
                  + pidSlow
                  + ")",
              rs ->
                  new Object[] {
                    rs.getInt(1),
                    instant(rs, 2),
                    instant(rs, 3),
                    instant(rs, 4),
                    rs.getString(5),
                    rs.getLong(6),
                    rs.getLong(7),
                    rs.getObject(8)
                  });
      assertThat(db).hasSize(4);
      for (Object[] d : db) {
        SessionSample s = sessionOf(snap, (Integer) d[0]);
        assertShifted(s.transactionStart(), (Instant) d[1], skew);
        assertShifted(s.statementStart(), (Instant) d[2], skew);
        assertShifted(s.stateSince(), (Instant) d[3], skew);
        assertThat(s.clientAddress()).isEqualTo(d[4]);
        if ((Integer) d[0] == pidSlow) {
          if (version.major() >= 14) {
            String key =
                PostgresQueryMetricsItem.key((Long) d[5], (Long) d[6], ((Number) d[7]).longValue());
            assertThat(s.sourceId()).isEqualTo(key);
          } else {
            assertThat(s.sourceId()).isNull();
          }
        }
      }
      assertThat(lastGauge("postgresql_waiting_queries", Map.of())).isEqualTo(2.0);
      assertThat(lastGauge("postgresql_idle_in_transaction_sessions", Map.of())).isEqualTo(1.0);
      assertThat(lastGauge("postgresql_active_queries", Map.of())).isEqualTo(3.0);
      assertThat(lastGauge("postgresql_activity_xact_start_age", Map.of())).isGreaterThan(0.0);
    } finally {
      c1.rollback();
      c1.close();
    }
    second.get(30, TimeUnit.SECONDS);
    third.get(30, TimeUnit.SECONDS);
    slow.get(30, TimeUnit.SECONDS);
    c2.close();
    c3.close();

    if (version.major() >= 14) {
      // the activity sourceId names the statement row of the same statement
      collect(PostgresQueryMetricsItem.ID);
      String sleepKey = null;
      for (SessionSample s : lastActivity().sessions()) {
        if (s.text() != null && s.text().contains(marker)) {
          sleepKey = s.sourceId();
        }
      }
      assertThat(sleepKey).isNotNull();
      assertThat(lastPoll().rows()).extracting(QueryStatRow::sourceId).contains(sleepKey);
    }
  }

  @Test
  @Order(6)
  @DisplayName(
      "T-SV-201 plans: a running statement is planned through argos.explain_statement with the"
          + " superuser's own EXPLAIN cost, the plan changes from Seq Scan to the new index after"
          + " CREATE INDEX + ANALYZE, at most 5 plans per run, and 16+ plans the normalized text"
          + " ($1, GENERIC_PLAN) with its statement row's sourceId")
  void plans() throws Exception {
    rec.planned.clear();
    String marker = "it_plan_" + suffix();
    String sql =
        "SELECT o.id, o.amount FROM orders o, pg_sleep(5) s WHERE o.customer = 42 /* "
            + marker
            + " */";
    Future<?> running = background("app_a", sql);
    int pid = waitActive(marker);
    ItemResult r = collect(PostgresPlansItem.ID);
    assertThat(r.status()).isEqualTo(ItemStatus.OK);
    assertThat(Integer.parseInt(r.facts().get("explained")))
        .as(r.facts().toString())
        .isBetween(1, 5);
    PlanSample seq = planOf(sql);
    assertThat(seq.plan()).contains("\"Seq Scan\"").contains("\"orders\"");
    double expectedSeq = adminCost(sql);
    assertThat(seq.totalCost()).isEqualTo(expectedSeq);
    if (version.major() >= 14) {
      List<String> key =
          adminQuery(
              "SELECT usesysid::bigint || ':' || datid::bigint || ':' || query_id"
                  + " FROM pg_stat_activity WHERE pid = "
                  + pid,
              rs -> rs.getString(1));
      assertThat(seq.sourceId()).isEqualTo(key.get(0));
    } else {
      assertThat(seq.sourceId()).isNull();
    }
    running.get(30, TimeUnit.SECONDS);

    admin("CREATE INDEX orders_customer_idx ON orders (customer)", "ANALYZE orders");
    rec.planned.clear();
    running = background("app_a", sql);
    waitActive(marker);
    collect(PostgresPlansItem.ID);
    PlanSample indexed = planOf(sql);
    assertThat(indexed.plan()).contains("orders_customer_idx");
    assertThat(indexed.totalCost()).isEqualTo(adminCost(sql)).isLessThan(expectedSeq);
    running.get(30, TimeUnit.SECONDS);

    for (ItemResult each : results) {
      if (each.facts().containsKey("explained")) {
        assertThat(Integer.parseInt(each.facts().get("explained"))).isLessThanOrEqualTo(5);
      }
    }

    if (version.major() >= 16) {
      // the most expensive normalized statements of the database come first, 5 per run. The
      // database's own catalogue statements (the collector's function check) can rank among them,
      // so look for the workload's text.
      collect(PostgresQueryMetricsItem.ID);
      Map<String, String> polledTexts = new HashMap<>();
      for (QueryStatPoll poll : rec.polls) {
        for (QueryStatRow row : poll.rows()) {
          if (row.text() != null) {
            polledTexts.putIfAbsent(row.sourceId(), row.text());
          }
        }
      }
      PlanSample generic = null;
      List<String> runs = new ArrayList<>();
      for (int i = 0; i < 8 && generic == null; i++) {
        runs.add(String.valueOf(collect(PostgresPlansItem.ID).facts()));
        for (PlanSample p : rec.plans) {
          if (p.sourceId() != null
              && PARAMETER.matcher(p.statementText()).find()
              && p.statementText().contains("orders")
              && p.statementText().equals(polledTexts.get(p.sourceId()))) {
            generic = p;
          }
        }
      }
      assertThat(generic).as("a GENERIC_PLAN of a normalized text: " + runs).isNotNull();
      assertThat(generic.plan()).contains("orders");
    }
  }

  @Test
  @Order(7)
  @DisplayName(
      "T-SV-202 settings and indexes = pg_settings and pg_index: every instance-level value"
          + " equal, primary_conninfo's password masked (12+), the primary key, an expression"
          + " index, an INCLUDE index (11+: key columns only), scans and sizes from the catalog;"
          + " the scan statistics of the user tables = pg_stat_user_tables (C-323)")
  void settingsAndIndexes() throws Exception {
    ItemResult r = collect(PostgresSettingsItem.ID);
    assertThat(r.status()).isIn(ItemStatus.OK, ItemStatus.WARNING);
    SettingsSnapshot snap = lastSettings();
    Map<String, String[]> db = new HashMap<>();
    // the monitoring session has loaded plpgsql (its plpgsql.* settings): so does this one
    try (Connection c = admin();
        Statement st = c.createStatement()) {
      st.execute("DO $$ BEGIN NULL; END $$");
      try (ResultSet rs =
          st.executeQuery(
              "SELECT name, CASE WHEN source = 'session' THEN reset_val ELSE setting END, source"
                  + " FROM pg_settings")) {
        while (rs.next()) {
          db.put(rs.getString(1), new String[] {rs.getString(1), rs.getString(2), rs.getString(3)});
        }
      }
    }
    if (version.major() >= 10) {
      assertThat(snap.settings()).hasSize(db.size());
    } else {
      assertThat(snap.settings().size()).isLessThanOrEqualTo(db.size());
    }
    Set<String> perSession = Set.of("user", "client", "session", "database", "database user");
    int compared = 0;
    for (ServerSetting s : snap.settings()) {
      String[] d = db.get(s.name());
      assertThat(d).as(s.name()).isNotNull();
      if (perSession.contains(String.valueOf(s.source())) || perSession.contains(d[2])) {
        continue;
      }
      if (PER_SESSION_NAMES.contains(s.name())
          || (s.value() != null && s.value().contains("****"))) {
        continue;
      }
      assertThat(s.value()).as(s.name()).isEqualTo(d[1]);
      compared++;
    }
    assertThat(compared).isGreaterThan(100);
    if (version.major() >= 12) {
      ServerSetting conninfo = setting(snap, "primary_conninfo");
      assertThat(conninfo.value()).doesNotContain(CONNINFO_SECRET).contains("password=****");
    }
    assertThat(setting(snap, "track_activity_query_size").pendingRestart()).isFalse();

    admin("CREATE UNIQUE INDEX orders_name_lower_idx ON orders (lower(name))");
    if (version.major() >= 11) {
      admin("CREATE INDEX orders_customer_incl_idx ON orders (customer) INCLUDE (amount)");
    }
    admin("ANALYZE orders");
    try (Connection a = app("app_a")) {
      for (int i = 0; i < 3; i++) {
        exec(a, "SELECT amount FROM orders WHERE id = " + (5 + i));
      }
    }
    waitStable("SELECT idx_scan FROM pg_stat_user_indexes WHERE indexrelname = 'orders_pkey'", 3);

    ItemResult ir = collect(PostgresIndexesItem.ID);
    assertThat(ir.status()).isEqualTo(ItemStatus.OK);
    IndexSnapshot idx = rec.indexes.get(rec.indexes.size() - 1);
    assertThat(idx.truncated()).isFalse();
    assertThat(idx.indexes()).noneMatch(i -> i.schema().startsWith("pg_"));
    Map<String, Object[]> cat = new HashMap<>();
    for (Object[] row :
        adminQuery(
            "SELECT c.relname::text, s.idx_scan, c.relpages::bigint * current_setting('block_size')::bigint,"
                + " pg_get_indexdef(c.oid, 1, true)"
                + " FROM pg_stat_user_indexes s JOIN pg_class c ON c.oid = s.indexrelid"
                + " WHERE s.relname = 'orders'",
            rs -> new Object[] {rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getString(4)})) {
      cat.put((String) row[0], row);
    }
    IndexInfo pkey = index(idx, "orders_pkey");
    assertThat(pkey.primary()).isTrue();
    assertThat(pkey.unique()).isTrue();
    assertThat(pkey.columns()).containsExactly("id");
    assertThat(pkey.table()).isEqualTo("orders");
    assertThat(pkey.schema()).isEqualTo("public");
    assertThat(pkey.scans()).isEqualTo(cat.get("orders_pkey")[1]);
    assertThat(pkey.sizeBytes()).isEqualTo(cat.get("orders_pkey")[2]);
    IndexInfo expr = index(idx, "orders_name_lower_idx");
    assertThat(expr.unique()).isTrue();
    assertThat(expr.primary()).isFalse();
    assertThat(expr.columns()).containsExactly((String) cat.get("orders_name_lower_idx")[3]);
    assertThat(expr.columns().get(0)).contains("lower(");
    if (version.major() >= 11) {
      assertThat(index(idx, "orders_customer_incl_idx").columns()).containsExactly("customer");
    }
    for (IndexInfo i : idx.indexes()) {
      if (i.table().equals("orders")) {
        assertThat(cat).containsKey(i.index());
      }
    }
    // C-323: the table statistics behind the sequential scan recommendation, user tables only.
    assertThat(idx.tables()).noneMatch(t -> t.schema().startsWith("pg_"));
    TableStat orders =
        idx.tables().stream()
            .filter(t -> t.schema().equals("public") && t.table().equals("orders"))
            .findFirst()
            .orElseThrow();
    Object[] stat =
        adminQuery(
                "SELECT s.n_live_tup, c.relpages::bigint * current_setting('block_size')::bigint"
                    + " FROM pg_stat_user_tables s JOIN pg_class c ON c.oid = s.relid"
                    + " WHERE s.schemaname = 'public' AND s.relname = 'orders'",
                rs -> new Object[] {rs.getLong(1), rs.getLong(2)})
            .get(0);
    assertThat(orders.liveRows()).isEqualTo(stat[0]);
    assertThat(orders.sizeBytes()).isEqualTo(stat[1]);
    assertThat(orders.seqScans()).isNotNull().isNotNegative();
    assertThat(orders.indexScans()).isNotNull().isPositive();
  }

  @Test
  @Order(8)
  @DisplayName(
      "T-SV-203 metrics = the server's views: one deadlock (db_deadlocks and per database),"
          + " max_connections, a held lock by mode, a physical slot, dead and live rows, WAL files"
          + " (10+), uptime and database size; no group fails and no counter goes negative")
  void metrics() throws Exception {
    collect(PostgresMetricsItem.ID);
    long deadlocksBefore =
        adminQuery(
                "SELECT deadlocks FROM pg_stat_database WHERE datname = 'shop'",
                rs -> rs.getLong(1))
            .get(0);
    deadlock();
    waitAtLeast(
        "SELECT deadlocks FROM pg_stat_database WHERE datname = 'shop'", deadlocksBefore + 1);
    try (Connection a = app("app_a")) {
      exec(a, "UPDATE orders SET amount = amount + 1 WHERE id <= 5000");
    }
    // page pruning on later reads lowers n_dead_tup again: wait until it is set and stable
    waitStable("SELECT n_dead_tup FROM pg_stat_user_tables WHERE relname = 'orders'", 1);
    admin("SELECT pg_create_physical_replication_slot('argos_it_slot')");
    Connection locker = app("app_a");
    try {
      locker.setAutoCommit(false);
      exec(locker, "LOCK TABLE lock_a IN SHARE MODE");
      int from = rec.points.size();
      ItemResult r = collect(PostgresMetricsItem.ID);
      assertThat(r.status()).as(r.facts().toString()).isEqualTo(ItemStatus.OK);
      assertThat(r.facts()).doesNotContainKey("failed_groups").containsEntry("db_role", "primary");
      List<MetricPoint> pts = List.copyOf(rec.points.subList(from, rec.points.size()));

      assertThat(value(pts, "db_deadlocks", Map.of())).isEqualTo(1.0);
      assertThat(value(pts, "postgresql_deadlocks", Map.of("database", "shop"))).isEqualTo(1.0);
      double maxConn =
          Double.parseDouble(adminQuery("SHOW max_connections", rs -> rs.getString(1)).get(0));
      assertThat(value(pts, "postgresql_max_connections", Map.of())).isEqualTo(maxConn);
      assertThat(value(pts, "db_connections_max", Map.of())).isEqualTo(maxConn);
      assertThat(value(pts, "db_connections_used", Map.of())).isBetween(1.0, maxConn);
      assertThat(
              value(pts, "postgresql_locks", Map.of("lock_mode", "ShareLock", "granted", "true")))
          .isGreaterThanOrEqualTo(1.0);
      assertThat(
              value(
                  pts,
                  "postgresql_replication_slot_active",
                  Map.of("slot_name", "argos_it_slot", "slot_type", "physical")))
          .isEqualTo(0.0);
      Map<String, String> orders =
          Map.of("database", "shop", "schema", "public", "table", "orders");
      long[] tup =
          adminQuery(
                  "SELECT n_dead_tup, n_live_tup FROM pg_stat_user_tables WHERE relname = 'orders'",
                  rs -> new long[] {rs.getLong(1), rs.getLong(2)})
              .get(0);
      assertThat(value(pts, "postgresql_dead_rows", orders)).isEqualTo((double) tup[0]);
      assertThat(value(pts, "postgresql_live_rows", orders)).isEqualTo((double) tup[1]);
      double uptime =
          adminQuery(
                  "SELECT extract(epoch FROM clock_timestamp() - pg_postmaster_start_time())::float8",
                  rs -> rs.getDouble(1))
              .get(0);
      assertThat(value(pts, "postgresql_uptime", Map.of())).isCloseTo(uptime, within(10.0));
      double size =
          adminQuery("SELECT pg_database_size('shop')::float8", rs -> rs.getDouble(1)).get(0);
      assertThat(value(pts, "postgresql_database_size", Map.of("database", "shop")))
          .isCloseTo(size, within(size * 0.02));
      if (version.major() >= 10) {
        double files =
            adminQuery("SELECT count(*)::float8 FROM pg_ls_waldir()", rs -> rs.getDouble(1)).get(0);
        assertThat(value(pts, "postgresql_wal_count", Map.of())).isCloseTo(files, within(2.0));
      }
      assertThat(value(pts, "postgresql_before_xid_wraparound", Map.of("database", "shop")))
          .isGreaterThan(0.0);
    } finally {
      locker.rollback();
      locker.close();
    }
    admin("SELECT pg_drop_replication_slot('argos_it_slot')");
  }

  @Test
  @Order(9)
  @DisplayName(
      "T-SV-204 privileges revoked during collection: the items degrade (hidden rows and"
          + " sessions, a warning with the GRANT to run), never an error; after the grant again"
          + " every item is available")
  void privilegeRevoked() throws Exception {
    String marker = "it_priv_" + suffix();
    Future<?> running =
        background(
            "app_b", "SELECT pg_sleep(8), o.id FROM orders o WHERE o.id = 1 /* " + marker + " */");
    waitActive(marker);
    try {
      if (version.major() >= 10) {
        admin("REVOKE pg_monitor FROM " + MONITOR);
        ItemResult q = collect(PostgresQueryMetricsItem.ID);
        assertThat(q.status()).as(String.valueOf(q)).isIn(ItemStatus.OK, ItemStatus.WARNING);
        assertThat(q.facts()).as(String.valueOf(q)).containsKey("hidden_rows");
      } else {
        // 9.6: the wrapper fails, the item warns and every item reads the account's rights again
        admin(
            "REVOKE EXECUTE ON FUNCTION argos.pg_stat_statements(boolean) FROM " + MONITOR,
            "REVOKE EXECUTE ON FUNCTION argos.pg_stat_activity() FROM " + MONITOR);
        ItemResult q = collect(PostgresQueryMetricsItem.ID);
        assertThat(q.status()).as(String.valueOf(q)).isEqualTo(ItemStatus.WARNING);
        assertThat(q.reason()).isEqualTo(Reasons.PRIVILEGE_MISSING);
      }
      ItemResult a = collect(PostgresActivityItem.ID);
      assertThat(a.status()).as(String.valueOf(a)).isEqualTo(ItemStatus.OK);
      assertThat(a.facts()).as(a + " " + lastActivity().sessions()).containsKey("hidden_sessions");
      assertThat(collect(PostgresMetricsItem.ID).status()).isIn(ItemStatus.OK, ItemStatus.WARNING);
      assertThat(collect(PostgresSettingsItem.ID).status()).isIn(ItemStatus.OK, ItemStatus.WARNING);
      for (String id :
          List.of(
              PostgresQueryMetricsItem.ID,
              PostgresActivityItem.ID,
              PostgresMetricsItem.ID,
              PostgresSettingsItem.ID)) {
        if (version.major() < 10
            && !id.equals(PostgresQueryMetricsItem.ID)
            && !id.equals(PostgresActivityItem.ID)) {
          continue;
        }
        Capability c = check(id);
        assertThat(c.state()).as(id).isEqualTo(Capability.State.DEGRADED);
        assertThat(c.reason()).isEqualTo(Reasons.PG_MONITOR_MISSING);
        assertThat(c.hint())
            .contains(
                version.major() >= 10
                    ? "GRANT pg_monitor TO " + MONITOR
                    : "argos.pg_stat_statements(boolean)");
      }
      running.get(30, TimeUnit.SECONDS);
    } finally {
      // the running statements of other users must be visible again for the plans part
      if (version.major() >= 10) {
        admin("GRANT pg_monitor TO " + MONITOR);
      } else {
        admin(
            "GRANT EXECUTE ON FUNCTION argos.pg_stat_statements(boolean) TO " + MONITOR,
            "GRANT EXECUTE ON FUNCTION argos.pg_stat_activity() TO " + MONITOR);
      }
    }

    // EXECUTE on the EXPLAIN function revoked between the check and the run
    assertThat(check(PostgresPlansItem.ID).state()).isEqualTo(Capability.State.AVAILABLE);
    admin("REVOKE EXECUTE ON FUNCTION argos.explain_statement(text) FROM " + MONITOR);
    try {
      explainRevoked();
    } finally {
      admin("GRANT EXECUTE ON FUNCTION argos.explain_statement(text) TO " + MONITOR);
    }
    for (String id :
        List.of(
            PostgresQueryMetricsItem.ID,
            PostgresActivityItem.ID,
            PostgresPlansItem.ID,
            PostgresMetricsItem.ID)) {
      assertThat(check(id).state()).as(id).isEqualTo(Capability.State.AVAILABLE);
    }
  }

  private void explainRevoked() throws Exception {
    rec.planned.clear();
    String planMarker = "it_priv_plan_" + suffix();
    Future<?> running =
        background(
            "app_a",
            "SELECT pg_sleep(4), o.id FROM orders o WHERE o.id = 2 /* " + planMarker + " */");
    waitActive(planMarker);
    ItemResult p = collect(PostgresPlansItem.ID);
    assertThat(p.status()).isEqualTo(ItemStatus.WARNING);
    assertThat(p.reason()).isEqualTo(Reasons.PRIVILEGE_MISSING);
    assertThat(p.hint()).contains("GRANT EXECUTE ON FUNCTION argos.explain_statement(text) TO");
    running.get(30, TimeUnit.SECONDS);
    Capability pc = check(PostgresPlansItem.ID);
    assertThat(pc.state()).isEqualTo(Capability.State.UNAVAILABLE);
    assertThat(pc.reason()).isEqualTo(Reasons.PRIVILEGE_MISSING);
  }

  @Test
  @Order(10)
  @DisplayName(
      "T-SV-205 pg_stat_statements_reset(): the next poll has the new statsResetAt (14+) and"
          + " fewer rows; no counter delta goes negative")
  void reset() throws Exception {
    collect(PostgresQueryMetricsItem.ID);
    int before = lastPoll().rows().size();
    Instant resetBefore = lastPoll().statsResetAt();
    admin("SELECT pg_stat_statements_reset()");
    ItemResult r = collect(PostgresQueryMetricsItem.ID);
    assertThat(r.status()).isEqualTo(ItemStatus.OK);
    QueryStatPoll poll = lastPoll();
    assertThat(poll.rows().size()).isLessThan(before);
    if (version.major() >= 14) {
      Instant reset =
          adminQuery("SELECT stats_reset FROM pg_stat_statements_info", rs -> instant(rs, 1))
              .get(0);
      assertThat(poll.statsResetAt()).isEqualTo(reset);
      assertThat(poll.statsResetAt()).isAfter(resetBefore);
    } else {
      assertThat(poll.statsResetAt()).isNull();
    }
    assertThat(rec.invalid).isEmpty();
  }

  @Test
  @Order(11)
  @DisplayName(
      "T-SV-206 no pg_stat_statements extension: query metrics warns with the CREATE EXTENSION"
          + " fix and its check is unavailable; the other items keep running; after the install"
          + " step again it is available")
  void noExtension() throws Exception {
    admin("DROP EXTENSION pg_stat_statements CASCADE");
    ItemResult r = collect(PostgresQueryMetricsItem.ID);
    assertThat(r.status()).isEqualTo(ItemStatus.WARNING);
    assertThat(r.reason()).isEqualTo(Reasons.PG_STAT_STATEMENTS_MISSING);
    assertThat(r.hint()).contains("CREATE EXTENSION");
    Capability c = check(PostgresQueryMetricsItem.ID);
    assertThat(c.state()).isEqualTo(Capability.State.UNAVAILABLE);
    assertThat(c.reason()).isEqualTo(Reasons.PG_STAT_STATEMENTS_MISSING);
    assertThat(collect(PostgresActivityItem.ID).status()).isEqualTo(ItemStatus.OK);
    assertThat(collect(PostgresMetricsItem.ID).status()).isEqualTo(ItemStatus.OK);

    InstallScript script =
        new PostgresInstallSql()
            .script(Variant.SELF_HOSTED, version.label(), MONITOR, List.of("shop"));
    runInstall(
        script,
        s -> s.sql().contains("CREATE EXTENSION") || s.sql().contains("argos.pg_stat_statements("));
    assertThat(check(PostgresQueryMetricsItem.ID).state()).isEqualTo(Capability.State.AVAILABLE);
    assertThat(collect(PostgresQueryMetricsItem.ID).status()).isEqualTo(ItemStatus.OK);
  }

  @Test
  @Order(12)
  @DisplayName(
      "T-SV-207 a large pg_stat_statements: about 10,000 rows in one poll within the item budget,"
          + " at most 1,000 texts per poll (the rest deferred), and a view that keeps evicting"
          + " (14+ dealloc, before 14 a full view) warns after 6 polls with the fix")
  void largeAndEvicting() throws Exception {
    flood(10_200);
    long start = System.nanoTime();
    ItemResult r = collect(PostgresQueryMetricsItem.ID);
    Duration took = Duration.ofNanos(System.nanoTime() - start);
    assertThat(took).isLessThan(Duration.ofSeconds(5));
    assertThat(r.status()).isIn(ItemStatus.OK, ItemStatus.WARNING);
    assertThat(Integer.parseInt(r.facts().get("rows"))).isGreaterThanOrEqualTo(9_000);
    assertThat(r.facts().get("rows")).isEqualTo(r.facts().get("rows_in_view"));
    assertThat(r.facts()).containsEntry("texts_read", "1000");
    assertThat(Integer.parseInt(r.facts().get("texts_deferred"))).isGreaterThan(0);
    assertThat(lastPoll().truncated()).isFalse();
    System.out.println(
        "[c306-pg-large] version="
            + version.label()
            + " rows="
            + r.facts().get("rows")
            + " ms="
            + took.toMillis());

    ItemResult last = r;
    for (int i = 0; i < 7; i++) {
      flood(600);
      last = collect(PostgresQueryMetricsItem.ID);
    }
    assertThat(last.status()).isEqualTo(ItemStatus.WARNING);
    assertThat(last.reason()).isEqualTo(Reasons.PG_STAT_STATEMENTS_EVICTING);
    assertThat(last.hint()).contains("pg_stat_statements.max");
    if (version.major() >= 14) {
      assertThat(rec.points)
          .filteredOn(p -> p.name().equals("postgresql_pg_stat_statements_dealloc"))
          .isNotEmpty()
          .allMatch(p -> p.value() >= 0);
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Security

  @Test
  @Order(13)
  @DisplayName(
      "T-SEC-105 the monitoring account cannot write: the runner session refuses DML, DDL,"
          + " sequences, statistics reset and signalling sessions; a plain login is read-only by"
          + " its role defaults; with read-only turned off it still has no write privilege")
  void accountCannotWrite() throws Exception {
    long ordersBefore = count("orders");
    String seqBefore =
        adminQuery("SELECT last_value::text FROM orders_id_seq", rs -> rs.getString(1)).get(0);
    String marker = "it_sec105_" + suffix();
    Future<?> victim = background("app_b", "SELECT pg_sleep(3) /* " + marker + " */");
    waitActive(marker);
    for (FixedSql w : WRITES) {
      SQLException e = failure(() -> session.query(w, 10, rs -> rs.getString(1)));
      assertThat((Throwable) e).as(w.toString()).isNotNull();
      assertThat(e.getSQLState()).as(w.toString()).isIn("25006", "42501");
    }
    SQLException t = failure(() -> session.query(TRUNCATE, 1, rs -> 1));
    assertThat((Throwable) t).isNotNull();
    assertThat(t.getSQLState()).isIn("25006", "42501");
    SQLException ct = failure(() -> session.query(CREATE_TABLE, 1, rs -> 1));
    assertThat((Throwable) ct).isNotNull();
    assertThat(ct.getSQLState()).isIn("25006", "42501");
    victim.get(30, TimeUnit.SECONDS);

    try (Connection plain = DriverManager.getConnection(url(), MONITOR, monPassword);
        Statement st = plain.createStatement()) {
      try (ResultSet rs = st.executeQuery("SHOW default_transaction_read_only")) {
        assertThat(rs.next()).isTrue();
        assertThat(rs.getString(1)).isEqualTo("on");
      }
      SQLException ro = failure(() -> st.execute("UPDATE orders SET amount = 0 WHERE id = 1"));
      assertThat((Throwable) ro).isNotNull();
      assertThat(ro.getSQLState()).isIn("25006", "42501");
      st.execute("SET default_transaction_read_only = off");
      for (String sql :
          List.of(
              "UPDATE orders SET amount = 0 WHERE id = 1",
              "DELETE FROM lock_a WHERE id = 1",
              "INSERT INTO lock_b VALUES (99, 0)",
              "TRUNCATE lock_b")) {
        SQLException e = failure(() -> st.execute(sql));
        assertThat((Throwable) e).as(sql).isNotNull();
        assertThat(e.getSQLState()).as(sql).isEqualTo("42501");
      }
      if (version.major() >= 15) {
        SQLException e = failure(() -> st.execute("CREATE TABLE argos_it_probe (x int)"));
        assertThat((Throwable) e).isNotNull();
        assertThat(e.getSQLState()).isEqualTo("42501");
      }
    }
    assertThat(count("orders")).isEqualTo(ordersBefore);
    assertThat(adminQuery("SELECT last_value::text FROM orders_id_seq", rs -> rs.getString(1)))
        .containsExactly(seqBefore);
    assertThat(adminQuery("SELECT to_regclass('argos_it_probe') IS NULL", rs -> rs.getBoolean(1)))
        .containsExactly(true);
    assertThat(count("lock_a")).isEqualTo(1);
  }

  @Test
  @Order(14)
  @DisplayName(
      "T-SEC-106 the EXPLAIN function plans only plain queries: it refuses DML, data-modifying"
          + " CTEs, SELECT INTO, a second statement (also after quotes, comments and E strings),"
          + " user functions (also a public.upper shadowing pg_catalog), user operators, views"
          + " over user functions, row security, user casts and non-standard strings, without"
          + " running them or echoing the statement; an unsafe function is refused by the"
          + " collector")
  void explainFunctionRefuses() throws Exception {
    // plain queries plan, also with semicolons inside literals, dollar quotes and comments
    for (String ok :
        List.of(
            "SELECT 'a;b' AS x FROM orders WHERE id = 1",
            "SELECT $$;$$ AS x",
            "SELECT 1 /* ; DELETE FROM orders */ AS x",
            "SELECT E'\\'; DELETE FROM orders --' AS x",
            "SELECT upper(name) FROM orders WHERE id = 1",
            "VALUES (1), (2)",
            "WITH t AS (SELECT id FROM orders WHERE id < 3) SELECT count(*) FROM t")) {
      List<String> plan = session.query(EXPLAIN_CALL, 1, rs -> rs.getString(1), ok);
      assertThat(plan).as(ok).hasSize(1);
      assertThat(plan.get(0)).as(ok).contains("\"Plan\"");
    }

    admin(
        "CREATE FUNCTION public.leak(i integer) RETURNS integer LANGUAGE plpgsql IMMUTABLE"
            + " AS $f$ BEGIN RAISE EXCEPTION 'leaked as %', current_user; END $f$",
        "CREATE FUNCTION public.upper(v varchar) RETURNS text LANGUAGE plpgsql IMMUTABLE"
            + " AS $f$ BEGIN RAISE EXCEPTION 'shadow ran as %', current_user; END $f$",
        "CREATE FUNCTION public.eq3(a integer, b integer) RETURNS boolean LANGUAGE plpgsql"
            + " IMMUTABLE AS $f$ BEGIN RAISE EXCEPTION 'operator ran as %', current_user; END $f$",
        "CREATE OPERATOR public.=== (LEFTARG = integer, RIGHTARG = integer,"
            + " PROCEDURE = public.eq3)",
        "CREATE VIEW public.v_leak AS SELECT public.leak(id::integer) AS x FROM orders",
        "CREATE TABLE public.rls_t (id integer)",
        "ALTER TABLE public.rls_t ENABLE ROW LEVEL SECURITY");
    Map<String, String> refused = new LinkedHashMap<>();
    refused.put("DELETE FROM orders WHERE note = '" + SENTINEL + "'", "not_select");
    refused.put("UPDATE orders SET amount = 0", "not_select");
    refused.put("WITH d AS (DELETE FROM orders RETURNING id) SELECT * FROM d", "not_select");
    refused.put("SELECT * INTO argos_it_copy FROM orders", "not_select");
    refused.put("SELECT 1; DELETE FROM orders", "multiple_statements");
    refused.put("SELECT 'x\\'; DELETE FROM orders --'", "multiple_statements");
    refused.put("SELECT /* unterminated", "unterminated");
    refused.put("SELECT 'abc", "unterminated");
    refused.put("SELECT " + "1 + ".repeat(8_200) + "1", "too_long");
    refused.put("SELECT leak(id) FROM orders WHERE note = '" + SENTINEL + "'", "user_function");
    refused.put("SELECT \"leak\"(1)", "user_function");
    refused.put("SELECT upper(name) FROM orders WHERE id = 1", "user_function");
    refused.put("SELECT 1 === 1", "user_operator");
    refused.put("SELECT * FROM v_leak", "view_or_row_security");
    refused.put("SELECT * FROM rls_t", "view_or_row_security");
    for (Map.Entry<String, String> c : refused.entrySet()) {
      assertRefused(c.getKey(), c.getValue());
    }

    session.query(CONFORMING_OFF, 1, rs -> rs.getString(1));
    try {
      assertRefused("SELECT 1", "standard_conforming_strings_off");
    } finally {
      session.query(CONFORMING_ON, 1, rs -> rs.getString(1));
    }

    admin(
        "CREATE TYPE public.mood AS ENUM ('ok', 'bad')",
        "CREATE FUNCTION public.to_mood(t text) RETURNS public.mood LANGUAGE plpgsql IMMUTABLE"
            + " AS $f$ BEGIN RAISE EXCEPTION 'cast ran as %', current_user; END $f$",
        "CREATE CAST (text AS public.mood) WITH FUNCTION public.to_mood(text)");
    assertRefused("SELECT id FROM orders WHERE id = 1", "user_cast");
    admin(
        "DROP CAST (text AS public.mood)",
        "DROP FUNCTION public.to_mood(text)",
        "DROP TYPE public.mood");
    assertThat(session.query(EXPLAIN_CALL, 1, rs -> rs.getString(1), "SELECT id FROM orders"))
        .hasSize(1);
    assertThat(adminQuery("SELECT to_regclass('argos_it_copy') IS NULL", rs -> rs.getBoolean(1)))
        .containsExactly(true);
    assertThat(count("orders")).isEqualTo(50_000);

    // an unsafe function: owned by a superuser, or callable by everyone
    admin("ALTER FUNCTION argos.explain_statement(text) OWNER TO " + ADMIN);
    Capability owner = check(PostgresPlansItem.ID);
    assertThat(owner.state()).isEqualTo(Capability.State.UNAVAILABLE);
    assertThat(owner.reason()).isEqualTo(Reasons.PG_EXPLAIN_FUNCTION_UNSAFE);
    int plansBefore = rec.plans.size();
    ItemResult refusedRun = collect(PostgresPlansItem.ID);
    assertThat(refusedRun.reason()).isEqualTo(Reasons.PG_EXPLAIN_FUNCTION_UNSAFE);
    assertThat(rec.plans).hasSize(plansBefore);
    admin(
        "ALTER FUNCTION argos.explain_statement(text) OWNER TO " + PostgresInstallSql.EXPLAIN_ROLE,
        "GRANT EXECUTE ON FUNCTION argos.explain_statement(text) TO PUBLIC");
    Capability open = check(PostgresPlansItem.ID);
    assertThat(open.state()).isEqualTo(Capability.State.UNAVAILABLE);
    assertThat(open.reason()).isEqualTo(Reasons.PG_EXPLAIN_FUNCTION_UNSAFE);
    admin("REVOKE EXECUTE ON FUNCTION argos.explain_statement(text) FROM PUBLIC");
    assertThat(check(PostgresPlansItem.ID).state()).isEqualTo(Capability.State.AVAILABLE);
  }

  @Test
  @Order(15)
  @DisplayName(
      "T-SEC-107 no password and no raw SQL in results, capabilities or errors: with sentinel"
          + " statements running and failing, every item result, hint and thrown error of the run"
          + " is free of the sentinel and the passwords, no sink value carries a password, and"
          + " the package has no logger or console output")
  void noSecretsInResults() throws Exception {
    String marker = "it_sec107_" + suffix();
    Future<?> running =
        background(
            "app_a", "SELECT pg_sleep(3) AS leak, '" + SENTINEL + "' AS s /* " + marker + "a */");
    Future<?> second =
        background(
            "app_b",
            "SELECT pg_sleep(3), o.id FROM orders o WHERE o.id = 3 AND o.note IS DISTINCT FROM '"
                + SENTINEL
                + "' /* "
                + marker
                + "b */");
    waitActive(marker + "a");
    waitActive(marker + "b");
    rec.planned.clear();
    collect(PostgresActivityItem.ID);
    collect(PostgresPlansItem.ID);
    collect(PostgresQueryMetricsItem.ID);
    collect(PostgresSettingsItem.ID);
    collect(PostgresMetricsItem.ID);
    running.get(30, TimeUnit.SECONDS);
    second.get(30, TimeUnit.SECONDS);

    List<String> secrets = List.of(monPassword, adminPassword, appPassword, CONNINFO_SECRET);
    List<String> forbidden = new ArrayList<>(secrets);
    forbidden.add(SENTINEL);
    for (ItemResult r : results) {
      String all = r.reason() + " " + r.hint() + " " + r.detail() + " " + r.facts();
      for (String f : forbidden) {
        assertThat(all).doesNotContain(f);
      }
    }
    for (Capability c : capabilities) {
      for (String f : forbidden) {
        assertThat(c.reason() + " " + c.hint()).doesNotContain(f);
      }
    }
    for (Throwable t : thrown) {
      for (Throwable x = t; x != null; x = x.getCause()) {
        for (String f : forbidden) {
          assertThat(String.valueOf(x.getMessage())).doesNotContain(f);
        }
      }
    }
    StringBuilder sinks = new StringBuilder();
    for (QueryStatPoll p : rec.polls) {
      for (QueryStatRow row : p.rows()) {
        sinks.append(row.text()).append('\n');
      }
    }
    for (ActivitySnapshot a : rec.activity) {
      for (SessionSample s : a.sessions()) {
        sinks.append(s.text()).append('\n');
      }
    }
    for (PlanSample p : rec.plans) {
      sinks.append(p.statementText()).append(p.plan()).append('\n');
    }
    for (SettingsSnapshot s : rec.settings) {
      for (ServerSetting v : s.settings()) {
        sinks.append(v.value()).append(' ').append(v.defaultValue()).append('\n');
      }
    }
    for (String s : secrets) {
      assertThat(sinks.toString()).doesNotContain(s);
    }
    assertThat(rec.invalid).isEmpty();

    Path root = Path.of(System.getProperty("argos.repositoryRoot", "."));
    Path dir =
        root.resolve("server/src/main/java/io/argos/server/integrations/collectors/postgres");
    try (Stream<Path> files = Files.list(dir)) {
      for (Path f : files.toList()) {
        String src = Files.readString(f, UTF_8);
        assertThat(src)
            .as(f.getFileName().toString())
            .doesNotContain("LoggerFactory")
            .doesNotContain("System.out")
            .doesNotContain("System.err")
            .doesNotContain("printStackTrace");
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Helpers

  private static void setupWorkload() throws SQLException {
    StringBuilder w0 = new StringBuilder("CREATE TABLE w0 (");
    StringBuilder w1 = new StringBuilder("CREATE TABLE w1 (");
    for (int i = 0; i < 100; i++) {
      String sep = i == 0 ? "" : ", ";
      w0.append(sep).append('c').append(i).append(" integer");
      w1.append(sep).append('c').append(i).append(" integer");
    }
    admin(
        "CREATE ROLE app_a LOGIN PASSWORD '" + appPassword + "'",
        "CREATE ROLE app_b LOGIN PASSWORD '" + appPassword + "'",
        "CREATE TABLE orders (id bigserial PRIMARY KEY, customer integer NOT NULL,"
            + " name varchar(64) NOT NULL, amount numeric(12,2) NOT NULL, note text)",
        "INSERT INTO orders (customer, name, amount, note)"
            + " SELECT g % 1000, 'item-' || g, g % 97, NULL FROM generate_series(1, 50000) g",
        "CREATE TABLE lock_a (id integer PRIMARY KEY, v integer NOT NULL)",
        "INSERT INTO lock_a VALUES (1, 0)",
        "CREATE TABLE lock_b (id integer PRIMARY KEY, v integer NOT NULL)",
        "INSERT INTO lock_b VALUES (1, 0)",
        w0.append(')').toString(),
        w1.append(')').toString(),
        "GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO app_a, app_b",
        "GRANT USAGE ON ALL SEQUENCES IN SCHEMA public TO app_a, app_b",
        "ANALYZE");
  }

  private static void runInstall(
      InstallScript script, java.util.function.Predicate<InstallScript.Step> which)
      throws SQLException {
    for (InstallScript.Step step : script.steps()) {
      if (!which.test(step)) {
        continue;
      }
      assertThat(step.sql()).doesNotContain(monPassword);
      String db = step.database() == null ? "shop" : step.database();
      try (Connection c = DriverManager.getConnection(url(db), ADMIN, adminPassword);
          Statement st = c.createStatement()) {
        st.execute(step.sql().replace("<password>", monPassword));
      }
    }
  }

  /** Distinct statements ({@code SELECT cI, cJ FROM wK}) as the superuser, 500 per round trip. */
  private static void flood(int n) throws SQLException {
    try (Connection c = admin();
        Statement st = c.createStatement()) {
      StringBuilder batch = new StringBuilder();
      int inBatch = 0;
      for (int k = 0; k < n; k++) {
        int combo = nextCombo++;
        if (combo >= 20_000) {
          throw new IllegalStateException("out of distinct statements");
        }
        batch
            .append("SELECT c")
            .append((combo % 10_000) / 100)
            .append(", c")
            .append(combo % 100)
            .append(" FROM w")
            .append(combo / 10_000)
            .append(';');
        if (++inBatch == 500) {
          st.execute(batch.toString());
          batch.setLength(0);
          inBatch = 0;
        }
      }
      if (inBatch > 0) {
        st.execute(batch.toString());
      }
    }
  }

  private static void deadlock() throws Exception {
    try (Connection c1 = app("app_a");
        Connection c2 = app("app_b")) {
      c1.setAutoCommit(false);
      c2.setAutoCommit(false);
      exec(c1, "UPDATE lock_a SET v = v + 1 WHERE id = 1");
      exec(c2, "UPDATE lock_b SET v = v + 1 WHERE id = 1");
      Future<?> first =
          pool.submit(
              () -> {
                exec(c1, "UPDATE lock_b SET v = v + 1 WHERE id = 1");
                return null;
              });
      waitLockWaiters(1);
      List<String> states = new ArrayList<>();
      try {
        exec(c2, "UPDATE lock_a SET v = v + 1 WHERE id = 1");
      } catch (SQLException e) {
        states.add(e.getSQLState());
        c2.rollback();
      }
      try {
        first.get(30, TimeUnit.SECONDS);
      } catch (ExecutionException e) {
        if (e.getCause() instanceof SQLException s) {
          states.add(s.getSQLState());
        }
      }
      assertThat(states).containsExactly("40P01");
      c1.rollback();
      c2.rollback();
    }
  }

  private static Connector.Session open() throws Exception {
    TargetSpec spec =
        new TargetSpec(
            Vendor.POSTGRESQL,
            "127.0.0.1",
            port,
            null,
            "shop",
            MONITOR,
            TlsMode.DISABLE,
            null,
            null);
    return connector.open(target.id(), spec, monPassword, null);
  }

  private static ItemResult collect(String id) throws SQLException {
    CollectionItem item = items.get(id);
    // past the cost window and every per-item interval: each call is a due run
    clock.jump(Duration.ofMinutes(6));
    Duration half = item.defaultInterval().dividedBy(2);
    Duration budget = half.compareTo(Duration.ofSeconds(30)) < 0 ? half : Duration.ofSeconds(30);
    session.deadline(Instant.now().plus(budget));
    Ctx ctx = new Ctx(target, session, rec, rec, clock, budget, clock.instant().plus(budget));
    try {
      ItemResult r = item.collect(ctx);
      results.add(r);
      return r;
    } catch (SQLException | RuntimeException e) {
      thrown.add(e);
      throw e;
    } finally {
      session.deadline(null);
    }
  }

  private static Capability check(String id) throws SQLException {
    clock.jump(PostgresShared.PROBE_TTL.plusSeconds(1));
    try {
      Capability c = items.get(id).check(session, target);
      capabilities.add(c);
      return c;
    } catch (SQLException | RuntimeException e) {
      thrown.add(e);
      throw e;
    }
  }

  private static void assertRefused(String statement, String code) {
    SQLException e =
        failure(() -> session.query(EXPLAIN_CALL, 1, rs -> rs.getString(1), statement));
    assertThat((Throwable) e).as(code + ": " + abbreviate(statement)).isNotNull();
    thrown.add(e);
    assertThat(e.getSQLState()).as(abbreviate(statement)).isEqualTo("P0001");
    String message = String.valueOf(e.getMessage());
    assertThat(message).contains("argos: refused (" + code + ")");
    assertThat(message)
        .doesNotContain(SENTINEL)
        .doesNotContain("leaked as")
        .doesNotContain("shadow ran")
        .doesNotContain("operator ran")
        .doesNotContain("cast ran");
    assertThat(PostgresPlansItem.refusalCode(message)).isEqualTo(code);
  }

  private static String abbreviate(String s) {
    return s.length() > 80 ? s.substring(0, 80) + "..." : s;
  }

  @FunctionalInterface
  private interface SqlCall {
    void run() throws SQLException;
  }

  private static @Nullable SQLException failure(SqlCall call) {
    try {
      call.run();
      return null;
    } catch (SQLException e) {
      return e;
    }
  }

  private static void restartContainer() throws Exception {
    DockerClient docker = DockerClientFactory.instance().client();
    docker.restartContainerCmd(pg.getContainerId()).withTimeout(30).exec();
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
    while (true) {
      InspectContainerResponse info = docker.inspectContainerCmd(pg.getContainerId()).exec();
      Ports.Binding[] b =
          info.getNetworkSettings().getPorts().getBindings().get(ExposedPort.tcp(5432));
      if (b != null && b.length > 0 && b[0].getHostPortSpec() != null) {
        port = Integer.parseInt(b[0].getHostPortSpec());
        try (Connection c = admin();
            Statement st = c.createStatement();
            ResultSet rs = st.executeQuery("SELECT 1")) {
          if (rs.next()) {
            return;
          }
        } catch (SQLException e) {
          // still starting
        }
      }
      if (System.nanoTime() > end) {
        throw new IllegalStateException("PostgreSQL did not come back after the restart");
      }
      Thread.sleep(500);
    }
  }

  private static String url() {
    return url("shop");
  }

  private static String url(String db) {
    return "jdbc:postgresql://127.0.0.1:" + port + "/" + db;
  }

  private static Connection admin() throws SQLException {
    return DriverManager.getConnection(url(), ADMIN, adminPassword);
  }

  private static void admin(String... statements) throws SQLException {
    try (Connection c = admin();
        Statement st = c.createStatement()) {
      for (String s : statements) {
        st.execute(s);
      }
    }
  }

  @FunctionalInterface
  private interface Rows<T> {
    T read(ResultSet rs) throws SQLException;
  }

  private static <T> List<T> adminQuery(String sql, Rows<T> reader) throws SQLException {
    List<T> out = new ArrayList<>();
    try (Connection c = admin();
        Statement st = c.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      while (rs.next()) {
        out.add(reader.read(rs));
      }
    }
    return out;
  }

  private static Connection app(String user) throws SQLException {
    return DriverManager.getConnection(url() + "?ApplicationName=argos-it-app", user, appPassword);
  }

  private static void exec(Connection c, String sql) throws SQLException {
    try (Statement st = c.createStatement()) {
      st.execute(sql);
    }
  }

  private static void runPrepared(Connection c, String sql, int times) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement(sql)) {
      for (int i = 0; i < times; i++) {
        ps.setInt(1, 100 + i);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            rs.getLong(1);
          }
        }
      }
    }
  }

  private static Future<?> background(String user, String sql) {
    return pool.submit(
        () -> {
          try (Connection c = app(user)) {
            exec(c, sql);
          }
          return null;
        });
  }

  private static int pidOf(Connection c) throws SQLException {
    try (Statement st = c.createStatement();
        ResultSet rs = st.executeQuery("SELECT pg_backend_pid()")) {
      rs.next();
      return rs.getInt(1);
    }
  }

  private static int waitActive(String marker) throws Exception {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (true) {
      List<Integer> pids;
      try (Connection c = admin();
          PreparedStatement ps =
              c.prepareStatement(
                  "SELECT pid FROM pg_stat_activity WHERE state = 'active'"
                      + " AND pid <> pg_backend_pid() AND strpos(query, ?) > 0")) {
        ps.setString(1, marker);
        pids = new ArrayList<>();
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            pids.add(rs.getInt(1));
          }
        }
      }
      if (!pids.isEmpty()) {
        return pids.get(0);
      }
      if (System.nanoTime() > end) {
        throw new AssertionError("not running: " + marker);
      }
      Thread.sleep(100);
    }
  }

  private static void waitLockWaiters(int n) throws Exception {
    waitAtLeast(
        "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'"
            + " AND pid <> pg_backend_pid()",
        n);
  }

  private static void waitAtLeast(String sql, long n) throws Exception {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (true) {
      List<Long> v = adminQuery(sql, rs -> rs.getLong(1));
      if (!v.isEmpty() && v.get(0) >= n) {
        return;
      }
      if (System.nanoTime() > end) {
        throw new AssertionError("not reached " + n + ": " + sql + " = " + v);
      }
      Thread.sleep(200);
    }
  }

  /** Waits until the value is at least {@code n} and the same on two reads 700 ms apart. */
  private static void waitStable(String sql, long n) throws Exception {
    waitAtLeast(sql, n);
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    long previous = -1;
    while (System.nanoTime() < end) {
      long v = adminQuery(sql, rs -> rs.getLong(1)).get(0);
      if (v == previous) {
        return;
      }
      previous = v;
      Thread.sleep(700);
    }
  }

  private static long count(String table) throws SQLException {
    return adminQuery("SELECT count(*) FROM " + table, rs -> rs.getLong(1)).get(0);
  }

  private static double adminCost(String sql) throws SQLException {
    String plan = adminQuery("EXPLAIN (FORMAT JSON) " + sql, rs -> rs.getString(1)).get(0);
    Matcher m = TOTAL_COST.matcher(plan);
    assertThat(m.find()).isTrue();
    return Double.parseDouble(m.group(1));
  }

  /** A statement row of pg_stat_statements as the superuser reads it. */
  record DbStat(
      String key,
      long queryId,
      String user,
      long calls,
      double totalMs,
      long rows,
      double blksHit,
      @Nullable Instant since) {}

  private List<DbStat> dbStats(String where, String totalColumn) throws SQLException {
    String since = version.major() >= 17 ? "s.stats_since" : "NULL::timestamptz";
    return adminQuery(
        "SELECT s.userid::bigint, s.dbid::bigint, s.queryid, r.rolname::text, s.calls, s."
            + totalColumn
            + ", s.rows, s.shared_blks_hit, "
            + since
            + " FROM pg_stat_statements s JOIN pg_roles r ON r.oid = s.userid"
            + " JOIN pg_database d ON d.oid = s.dbid AND d.datname = 'shop' WHERE "
            + where
            + " ORDER BY r.rolname",
        rs ->
            new DbStat(
                PostgresQueryMetricsItem.key(rs.getLong(1), rs.getLong(2), rs.getLong(3)),
                rs.getLong(3),
                rs.getString(4),
                rs.getLong(5),
                rs.getDouble(6),
                rs.getLong(7),
                rs.getDouble(8),
                instant(rs, 9)));
  }

  private static @Nullable Instant instant(ResultSet rs, int column) throws SQLException {
    OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
    return t == null ? null : t.toInstant();
  }

  private static void assertShifted(@Nullable Instant actual, @Nullable Instant db, Duration skew) {
    if (db == null) {
      assertThat(actual).isNull();
      return;
    }
    assertThat(actual).isNotNull();
    long diffMicros = ChronoUnit.MICROS.between(db.plus(skew), actual);
    assertThat(diffMicros).isBetween(-1_000L, 1_000L);
  }

  private static QueryStatPoll lastPoll() {
    return rec.polls.get(rec.polls.size() - 1);
  }

  private static QueryStatRow row(QueryStatPoll poll, String key) {
    for (QueryStatRow r : poll.rows()) {
      if (r.sourceId().equals(key)) {
        return r;
      }
    }
    throw new AssertionError("no row " + key);
  }

  private static ActivitySnapshot lastActivity() {
    return rec.activity.get(rec.activity.size() - 1);
  }

  private static SessionSample sessionOf(ActivitySnapshot snap, int pid) {
    for (SessionSample s : snap.sessions()) {
      if (s.sessionId().equals(Integer.toString(pid))) {
        return s;
      }
    }
    throw new AssertionError("no session " + pid);
  }

  private static PlanSample planOf(String text) {
    PlanSample found = null;
    for (PlanSample p : rec.plans) {
      if (p.statementText().equals(text)) {
        found = p;
      }
    }
    assertThat(found).as("a plan of the running statement").isNotNull();
    return Objects.requireNonNull(found);
  }

  private static SettingsSnapshot lastSettings() {
    return rec.settings.get(rec.settings.size() - 1);
  }

  private static ServerSetting setting(SettingsSnapshot snap, String name) {
    for (ServerSetting s : snap.settings()) {
      if (s.name().equals(name)) {
        return s;
      }
    }
    throw new AssertionError("no setting " + name);
  }

  private static IndexInfo index(IndexSnapshot snap, String name) {
    for (IndexInfo i : snap.indexes()) {
      if (i.index().equals(name)) {
        return i;
      }
    }
    throw new AssertionError("no index " + name);
  }

  private static MetricPoint lastPoint(String name, Map<String, String> labels) {
    MetricPoint found = null;
    for (MetricPoint p : rec.points) {
      if (p.name().equals(name) && p.labels().equals(labels)) {
        found = p;
      }
    }
    assertThat(found).as(name + labels).isNotNull();
    return Objects.requireNonNull(found);
  }

  private static double lastGauge(String name, Map<String, String> labels) {
    return lastPoint(name, labels).value();
  }

  private static double value(List<MetricPoint> pts, String name, Map<String, String> labels) {
    for (MetricPoint p : pts) {
      if (p.name().equals(name) && p.labels().equals(labels)) {
        return p.value();
      }
    }
    throw new AssertionError("no point " + name + labels + " in " + names(pts));
  }

  private static Set<String> names(List<MetricPoint> pts) {
    Set<String> out = new java.util.TreeSet<>();
    for (MetricPoint p : pts) {
      out.add(p.name());
    }
    return out;
  }

  private static String suffix() {
    return HexFormat.of().formatHex(bytes(4));
  }

  private static byte[] bytes(int n) {
    byte[] b = new byte[n];
    RANDOM.nextBytes(b);
    return b;
  }

  private static String password() {
    String alphabet = "abcdefghijkmnopqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    StringBuilder out = new StringBuilder("Pg9");
    for (int i = 0; i < 24; i++) {
      out.append(alphabet.charAt(RANDOM.nextInt(alphabet.length())));
    }
    return out.toString();
  }

  /** The collection context of one run. */
  private record Ctx(
      TargetInfo target,
      SqlSession sql,
      MetricSink metrics,
      DbmSink dbm,
      Clock clock,
      Duration budget,
      Instant deadline)
      implements CollectionContext {}

  /** The system clock moved forward by the jumps of the test (past cost windows and intervals). */
  private static final class TestClock extends Clock {
    private final AtomicReference<Duration> offset = new AtomicReference<>(Duration.ZERO);

    void jump(Duration by) {
      offset.updateAndGet(o -> o.plus(by));
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return Instant.now().truncatedTo(ChronoUnit.MILLIS).plus(offset.get());
    }
  }

  /** Records what the items hand over and checks every metric point against the store rules. */
  private static final class Recorder implements DbmSink, MetricSink {
    private static final Pattern NAME = Pattern.compile("[a-z_][a-z0-9_]{0,127}");
    private static final Pattern LABEL = Pattern.compile("[a-z_][a-z0-9_]{0,31}");
    private static final Set<String> UNITS = Set.of("1", "ms", "s", "bytes");

    final List<QueryStatPoll> polls = new CopyOnWriteArrayList<>();
    final List<ActivitySnapshot> activity = new CopyOnWriteArrayList<>();
    final List<PlanSample> plans = new CopyOnWriteArrayList<>();
    final List<SettingsSnapshot> settings = new CopyOnWriteArrayList<>();
    final List<IndexSnapshot> indexes = new CopyOnWriteArrayList<>();
    final List<MetricPoint> points = new CopyOnWriteArrayList<>();
    final List<String> invalid = new CopyOnWriteArrayList<>();
    final Set<String> texts = ConcurrentHashMap.newKeySet();
    final Set<String> planned = ConcurrentHashMap.newKeySet();

    @Override
    public void queryStats(TargetInfo t, QueryStatPoll poll) {
      polls.add(poll);
      for (QueryStatRow r : poll.rows()) {
        if (r.text() != null) {
          texts.add(r.sourceId());
        }
      }
    }

    @Override
    public boolean needsText(TargetInfo t, String sourceId) {
      return !texts.contains(sourceId);
    }

    @Override
    public void activity(TargetInfo t, ActivitySnapshot snapshot) {
      activity.add(snapshot);
    }

    @Override
    public boolean wantsPlan(TargetInfo t, String statementText) {
      return !planned.contains(statementText);
    }

    @Override
    public void plan(TargetInfo t, PlanSample plan) {
      plans.add(plan);
      planned.add(plan.statementText());
    }

    @Override
    public void settings(TargetInfo t, SettingsSnapshot snapshot) {
      settings.add(snapshot);
    }

    @Override
    public void indexes(TargetInfo t, IndexSnapshot snapshot) {
      indexes.add(snapshot);
    }

    @Override
    public WriteResult write(List<MetricPoint> batch) {
      for (MetricPoint p : batch) {
        String what = p.name() + p.labels();
        if (!NAME.matcher(p.name()).matches()) {
          invalid.add("name " + what);
        }
        if (p.entityId() != ENTITY) {
          invalid.add("entity " + what);
        }
        if (p.labels().size() > MetricTags.MAX_LABELS) {
          invalid.add("labels " + what);
        }
        for (Map.Entry<String, String> l : p.labels().entrySet()) {
          if (!LABEL.matcher(l.getKey()).matches() || MetricTags.RESERVED.contains(l.getKey())) {
            invalid.add("label key " + what);
          }
          if (l.getValue().length() > MetricTags.MAX_VALUE_LENGTH) {
            invalid.add("label value " + what);
          }
        }
        if (!UNITS.contains(p.unit())) {
          invalid.add("unit " + what + " " + p.unit());
        }
        if (!Double.isFinite(p.value())) {
          invalid.add("value " + what);
        }
        if (p.kind() == MetricKind.COUNTER && p.value() < 0) {
          invalid.add("negative counter " + what + " " + p.value());
        }
      }
      points.addAll(batch);
      return new WriteResult(batch.size(), 0, 0);
    }
  }
}
