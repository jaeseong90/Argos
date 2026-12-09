/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.mysql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.junit.jupiter.api.DynamicContainer.dynamicContainer;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

import io.argos.server.dbm.text.PlanDocuments;
import io.argos.server.dbm.text.SqlSignatures;
import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.TargetSpec;
import io.argos.server.integrations.TlsMode;
import io.argos.server.integrations.Variant;
import io.argos.server.integrations.collectors.DbmRestart;
import io.argos.server.integrations.jdbc.DriverRegistry;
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
import io.argos.server.integrations.spi.dbm.PlanFormat;
import io.argos.server.integrations.spi.dbm.PlanSample;
import io.argos.server.integrations.spi.dbm.QueryStatColumn;
import io.argos.server.integrations.spi.dbm.QueryStatPoll;
import io.argos.server.integrations.spi.dbm.QueryStatRow;
import io.argos.server.integrations.spi.dbm.ServerSetting;
import io.argos.server.integrations.spi.dbm.SessionSample;
import io.argos.server.integrations.spi.dbm.SessionState;
import io.argos.server.integrations.spi.dbm.SettingsSnapshot;
import io.argos.server.integrations.spi.dbm.WaitGroup;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.metricstore.api.MetricSink;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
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
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicNode;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.function.Executable;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;

/**
 * T-SV-230 to T-SV-239 and T-SEC-108 to T-SEC-110: the MySQL collector against real servers
 * (ADR-0011 C-306, docs/21 sections 3.3 and 5.5). Each server is a digest-pinned container with
 * random passwords, one at a time: the setup SQL of {@link MysqlInstallSql} runs as root in the
 * mysql client (DELIMITER and all), the monitoring account connects through the phase 1 connector
 * with MySQL Connector/J from a driver directory (dev-only, never shipped: 8.0.x for 5.6 and 5.7,
 * 9.x for 8.0 and later), and the items' {@code check} and {@code collect} results, the recorded
 * DBM sink calls and metric points are compared with what the server itself says.
 *
 * <p>Workloads: statements with literals, a slow statement, a failing one, large results, a row
 * lock chain, a metadata lock wait, a transaction left open, a deadlock, a plan change (an index),
 * settings changed and persisted, a full digest table, a TRUNCATE of the digest table and
 * privileges revoked while collecting. Default servers MySQL 8.4 and 5.7; {@code
 * -Pdbm.mysql.versions=all} adds 5.6, 8.0, 9.x and MariaDB 11.4 (capabilities and safety only:
 * outside the formal range), or a list such as {@code 5.6,9,mariadb}. Capability lines {@code
 * [mysql-cap]} feed the table of docs/21 section 5.5.
 */
@Tag("integration")
@Tag("req:C-306")
@Tag("req:SEC-100")
class MysqlCollectorIT {

  private static final String DRIVER_8 = "mysql-connector-j-8.0.33.jar";
  private static final String DRIVER_9 = "mysql-connector-j-9.7.0.jar";

  /** The servers: key, label, pinned image, version the operator gives, driver jar, TLS. */
  record Server(
      String key,
      String label,
      String image,
      String version,
      String driverJar,
      TlsMode tls,
      boolean mariadb) {

    boolean is56() {
      return key.equals("5.6");
    }

    boolean mysql80() {
      return !mariadb && !key.startsWith("5.");
    }

    /** MySQL 8.3 and later: {@code explain_json_format_version} (JSON plan format 2). */
    boolean jsonFormat2() {
      return !mariadb && (key.equals("8.4") || key.equals("9"));
    }
  }

  static final List<Server> ALL =
      List.of(
          new Server(
              "5.6",
              "MySQL 5.6",
              "mysql:5.6@sha256:20575ecebe6216036d25dab5903808211f1e9ba63dc7825ac20cb975e34cfcae",
              "5.6",
              DRIVER_8,
              TlsMode.DISABLE,
              false),
          new Server(
              "5.7",
              "MySQL 5.7",
              "mysql:5.7@sha256:4bc6bc963e6d8443453676cae56536f4b8156d78bae03c0145cbe47c2aad73bb",
              "5.7",
              DRIVER_8,
              TlsMode.REQUIRE,
              false),
          new Server(
              "8.0",
              "MySQL 8.0",
              "mysql:8.0@sha256:7dcddc01f13bab2f15cde676d44d01f61fc9f99fe7785e86196dfc07d358ae2b",
              "8.0",
              DRIVER_9,
              TlsMode.REQUIRE,
              false),
          new Server(
              "8.4",
              "MySQL 8.4",
              "mysql:8.4@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902",
              "8.4",
              DRIVER_9,
              TlsMode.REQUIRE,
              false),
          new Server(
              "9",
              "MySQL 9.x",
              "mysql:9@sha256:c9a3824e69ce61f18b2573ec26639904bd83e772e922439523729983d0d12330",
              "9.7",
              DRIVER_9,
              TlsMode.REQUIRE,
              false),
          new Server(
              "mariadb",
              "MariaDB 11.4",
              "mariadb:11.4@sha256:d1891ede5a559f1086f55053bb8cc1569b0298338c4d72d71725a7f74f6ba620",
              "11.4",
              DRIVER_9,
              TlsMode.DISABLE,
              true));

  private static final FixedSql READ_ONLY = FixedSql.of("SELECT @@session.transaction_read_only");
  private static final FixedSql READ_ONLY_OLD = FixedSql.of("SELECT @@session.tx_read_only");
  private static final FixedSql PING = FixedSql.of("SELECT 1");

  private static final String SENTINEL = "ARGOS_SEED_mysql_it";

  /** Rows of shop.orders: 2^14 by doubling. */
  private static final long ORDERS = 16_384;

  private static final Set<Integer> DENIED = Set.of(1044, 1045, 1095, 1142, 1143, 1227, 1370, 1410);

  private static final SecureRandom RANDOM = new SecureRandom();

  private static final List<GenericContainer<?>> RUNNING = new CopyOnWriteArrayList<>();

  static List<Server> selected() {
    String p = System.getProperty("argos.test.mysqlVersions", "default").strip();
    if (p.isEmpty() || p.equals("default")) {
      return ALL.stream().filter(s -> s.key().equals("8.4") || s.key().equals("5.7")).toList();
    }
    if (p.equals("all")) {
      return ALL;
    }
    List<String> keys =
        Arrays.stream(p.split(",", -1))
            .map(String::strip)
            .map(k -> k.startsWith("maria") ? "mariadb" : k)
            .toList();
    return ALL.stream().filter(s -> keys.contains(s.key())).toList();
  }

  @AfterAll
  static void stopAll() {
    for (GenericContainer<?> c : RUNNING) {
      c.stop();
    }
    RUNNING.clear();
  }

  @TestFactory
  @DisplayName("MySQL collector against real servers")
  Stream<DynamicNode> servers() {
    return selected().stream().map(s -> dynamicContainer(s.label(), new Scenario(s).tests()));
  }

  private static String password() {
    String alphabet = "abcdefghijkmnopqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    StringBuilder out = new StringBuilder("Ar9");
    for (int i = 0; i < 24; i++) {
      out.append(alphabet.charAt(RANDOM.nextInt(alphabet.length())));
    }
    return out.toString();
  }

  /** A clock that runs with real time plus an offset the test moves forward. */
  static final class TickingClock extends Clock {
    private final AtomicReference<Duration> offset = new AtomicReference<>(Duration.ZERO);

    void advance(Duration by) {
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
      return Instant.now().plus(offset.get());
    }
  }

  /** Records what the collectors hand to the DBM core. */
  static final class RecordingDbm implements DbmSink {
    final List<QueryStatPoll> polls = new CopyOnWriteArrayList<>();
    final List<ActivitySnapshot> activity = new CopyOnWriteArrayList<>();
    final List<PlanSample> plans = new CopyOnWriteArrayList<>();
    final List<SettingsSnapshot> settings = new CopyOnWriteArrayList<>();
    final List<IndexSnapshot> indexes = new CopyOnWriteArrayList<>();
    volatile Predicate<String> wanted = t -> false;

    @Override
    public void queryStats(TargetInfo target, QueryStatPoll poll) {
      polls.add(poll);
    }

    @Override
    public boolean needsText(TargetInfo target, String sourceId) {
      return true;
    }

    @Override
    public void activity(TargetInfo target, ActivitySnapshot snapshot) {
      activity.add(snapshot);
    }

    @Override
    public boolean wantsPlan(TargetInfo target, String statementText) {
      return wanted.test(statementText);
    }

    @Override
    public void plan(TargetInfo target, PlanSample plan) {
      plans.add(plan);
    }

    @Override
    public void settings(TargetInfo target, SettingsSnapshot settings) {
      this.settings.add(settings);
    }

    @Override
    public void indexes(TargetInfo target, IndexSnapshot indexes) {
      this.indexes.add(indexes);
    }

    String all() {
      return polls + "\n" + activity + "\n" + plans + "\n" + settings + "\n" + indexes;
    }
  }

  /** Records the metric points. */
  static final class RecordingMetrics implements MetricSink {
    final List<List<MetricPoint>> writes = new CopyOnWriteArrayList<>();

    @Override
    public WriteResult write(List<MetricPoint> points) {
      writes.add(List.copyOf(points));
      return new WriteResult(points.size(), 0, 0);
    }

    List<MetricPoint> last() {
      assertThat(writes).isNotEmpty();
      return writes.get(writes.size() - 1);
    }
  }

  record Ctx(
      TargetInfo target,
      SqlSession sql,
      MetricSink metrics,
      DbmSink dbm,
      Clock clock,
      Duration budget,
      Instant deadline)
      implements CollectionContext {}

  /** A statement row of the digest table as root reads it. */
  record Digest(
      String schema,
      String digest,
      long calls,
      double totalMs,
      long sent,
      long affected,
      long examined,
      long noIndex,
      long errors,
      Instant firstSeen) {}

  interface Check {
    boolean ok() throws Exception;
  }

  /** One server: its container, accounts, connections and the tests in order. */
  static final class Scenario {
    final Server s;
    final String rootPassword = password();
    final String monPassword = password();
    final TickingClock clock = new TickingClock();
    final TargetInfo target =
        new TargetInfo(UUID.randomUUID(), "mysql-it", Vendor.MYSQL, 4242L, "mysql-it", null);
    final RecordingDbm dbm = new RecordingDbm();
    final RecordingMetrics metrics = new RecordingMetrics();
    final List<Object> outputs = new CopyOnWriteArrayList<>();
    final ExecutorService pool = Executors.newCachedThreadPool();
    @Nullable GenericContainer<?> db;
    @Nullable Path work;
    @Nullable DriverRegistry drivers;
    @Nullable JdbcConnector connector;
    @Nullable Driver driver;
    @Nullable Connection root;
    Connector.@Nullable Session session;
    MysqlTargets targets = new MysqlTargets(clock);
    Map<String, CollectionItem> items = Map.of();
    boolean ready;
    int port = -1;

    Scenario(Server s) {
      this.s = s;
    }

    Stream<DynamicNode> tests() {
      List<DynamicNode> t = new ArrayList<>();
      t.add(
          dynamicTest(
              "T-SV-230a "
                  + s.label()
                  + ": container, application schema and the setup SQL run as root in the mysql"
                  + " client (DELIMITER, procedures, locked EXPLAIN owner), no error",
              this::setUp));
      t.add(
          test(
              "T-SV-230b session through the phase 1 connector: the driver of the server version"
                  + " from the driver directory, read-only transaction, capabilities per item"
                  + " ([mysql-cap])",
              this::capabilities));
      t.add(
          test(
              "T-SEC-108 the monitoring account cannot write, read application rows, change"
                  + " settings or consumers, grant, run functions or kill sessions; at most 3"
                  + " connections; nobody logs in as the EXPLAIN owner",
              this::accountCannotWrite));
      if (s.mariadb()) {
        t.add(
            test(
                "T-SV-230c MariaDB: every item checks and collects without a critical result or"
                    + " an exception; what works is printed ([mysql-cap]); metrics read every"
                    + " group and one deadlock = db_deadlocks 1 (Innodb_deadlocks)",
                this::mariadb));
      } else {
        t.add(
            test(
                "T-SV-231 query metrics = the digest table: calls, time, rows, errors, engine"
                    + " counters, first seen, sample or digest text, server start, slow, failing"
                    + " and large statements, cumulative second poll in the LAST_SEEN window",
                this::queryMetrics));
        t.add(
            test(
                "T-SV-232 activity: a slow statement (OTHER), a transaction left open"
                    + " (IDLE_IN_TRANSACTION), a row lock chain D -> C -> B (LOCK, blockedBy) and a"
                    + " metadata lock wait on 5.7+",
                this::activity));
        t.add(
            test(
                "T-SV-233 plans through the EXPLAIN procedures: JSON plan with cost of a wanted"
                    + " statement, a new plan after an index is added",
                this::plans));
        t.add(
            test(
                "T-SV-234 metrics: connections, limit and usage, buffer pool, read-only; counter"
                    + " increases on the second poll, one deadlock = db_deadlocks 1 (5.6 and 5.7"
                    + " also when lock_deadlocks misses it), mysql_innodb_deadlocks = the server's"
                    + " counter",
                this::metrics));
        t.add(
            test(
                "T-SV-235 settings = SHOW GLOBAL VARIABLES, init_connect withheld, persisted and"
                    + " pending-restart values on 8.0+",
                this::settings));
        t.add(
            test(
                "T-SV-236 indexes: primary, unique and secondary indexes with columns, scans ="
                    + " table_io_waits_summary_by_index_usage, sizes, no system schemas",
                this::indexes));
      }
      t.add(
          test(
              "T-SEC-110c the EXPLAIN procedures run only one plain SELECT: DML, several"
                  + " statements, INTO, side-effect and stored functions (any spelling), views,"
                  + " comments, CTEs and unprepared schemas are refused, nothing changes",
              this::explainOnlySelect));
      if (!s.mariadb()) {
        t.add(
            test(
                "T-SV-237 digest table full: mysql_digest_table_full warning, truncated poll, the"
                    + " NULL-digest row as overflow, mysql_digest_overflow_calls increases",
                this::digestTableFull));
        t.add(
            test(
                "T-SV-238 TRUNCATE of the digest table: no overflow, rows start again with a new"
                    + " first-seen time, same server start",
                this::truncateReset));
        t.add(
            test(
                "T-SV-239 privileges revoked while collecting: PROCESS -> degraded activity and"
                    + " metrics, performance_schema -> privilege_missing warnings without"
                    + " exception or message, recovery after the grant",
                this::revokeDuringCollection));
      }
      t.add(
          test(
              "T-SV-432c db_role of the metrics item: primary on a server without a replica"
                  + " status row (REPLICATION CLIENT granted), as a fact of the result",
              this::dbRole));
      if (s.jsonFormat2()) {
        t.add(
            test(
                "T-SV-433c JSON plan format 2: the server's own format 2 document (masked: no"
                    + " literal; nodes with operation, table, index, rows, cost) and the collector"
                    + " through a procedure without the format 1 step while the global"
                    + " explain_json_format_version is 2: cost and row estimate of the root,"
                    + " nodes, the literal masked",
                this::planFormat2));
      }
      if (!s.mariadb()) {
        t.add(
            test(
                "T-SV-435 target down and back: the old session's failure is a broken connection"
                    + " or a timeout after which the session is invalid (the runner reconnects"
                    + " either way), a connection while the server is down fails at connect"
                    + " (backoff), no password; after the start the items check as before once"
                    + " the consumers are on again (the setup SQL's event; until then"
                    + " mysql_consumer_disabled), no negative increase, no series twice, uptime"
                    + " starts again, one query row per digest",
                this::targetRestart));
      }
      t.add(
          test(
              "T-SEC-109b no monitoring or root password in any result, capability, metric or DBM"
                  + " payload, no sentinel outside statement texts (settings withheld, errors"
                  + " as codes)",
              this::noSecrets));
      t.add(dynamicTest("teardown " + s.label(), this::tearDown));
      return t.stream();
    }

    private DynamicNode test(String name, Executable body) {
      return dynamicTest(
          name + " (" + s.label() + ")",
          () -> {
            assumeTrue(ready, "the server did not start or the setup SQL failed");
            fresh();
            body.execute();
          });
    }

    /** New collector state (as after an Argos restart): no shared budget across tests. */
    private void fresh() {
      targets = new MysqlTargets(clock);
      Map<String, CollectionItem> m = new LinkedHashMap<>();
      for (CollectionItem i : MysqlItems.all(targets)) {
        m.put(i.id(), i);
      }
      items = m;
    }

    // ---------------------------------------------------------------- setup and teardown

    void setUp() throws Exception {
      Path driverDir = Path.of(System.getProperty("argos.test.mysqlDriverDir", ""));
      assertThat(driverDir.resolve(s.driverJar()))
          .as("dev-only Connector/J (Gradle itMysqlDrivers)")
          .isRegularFile();
      work = Files.createTempDirectory("argos-mysql-it");
      drivers =
          new DriverRegistry(driverDir, Clock.systemUTC(), MysqlCollectorIT.class.getClassLoader());
      connector =
          new JdbcConnector(drivers, new TrustFiles(work.resolve("work")), Clock.systemUTC());
      URLClassLoader loader =
          new URLClassLoader(
              new URL[] {driverDir.resolve(s.driverJar()).toUri().toURL()},
              ClassLoader.getPlatformClassLoader());
      driver =
          (Driver)
              loader.loadClass("com.mysql.cj.jdbc.Driver").getDeclaredConstructor().newInstance();

      List<String> args = new ArrayList<>();
      args.add("--performance-schema-digests-size=500");
      args.add("--log-bin-trust-function-creators=1");
      if (s.mariadb()) {
        args.add("--performance-schema=ON");
      }
      GenericContainer<?> c =
          new GenericContainer<>(DockerImageName.parse(s.image()))
              .withExposedPorts(3306)
              .withLabel("argos.it", "mysql-collector")
              .withEnv("MYSQL_ROOT_PASSWORD", rootPassword)
              .withCommand(args.toArray(String[]::new))
              .withCreateContainerCmdModifier(
                  cmd -> {
                    var host = cmd.getHostConfig();
                    if (host != null) {
                      host.withMemory(1536L * 1024 * 1024);
                      host.withMemorySwap(1536L * 1024 * 1024);
                    }
                  })
              .waitingFor(
                  Wait.forLogMessage(".*port: 3306.*", 1)
                      .withStartupTimeout(Duration.ofMinutes(5)));
      db = c;
      RUNNING.add(c);
      c.start();
      await(
          Duration.ofSeconds(90),
          () -> {
            try (Connection probe = connect("root", rootPassword, "")) {
              return probe.isValid(5);
            } catch (SQLException e) {
              return false;
            }
          });
      Connection r = connect("root", rootPassword, "");
      exec(r, "CREATE DATABASE shop");
      exec(r, "USE shop");
      root = r;
      exec(
          r,
          "CREATE TABLE orders (id INT PRIMARY KEY AUTO_INCREMENT, customer_id INT NOT NULL,"
              + " amount DECIMAL(10,2) NOT NULL, note VARCHAR(200)) ENGINE=InnoDB");
      exec(r, "CREATE TABLE accounts (id INT PRIMARY KEY, balance INT NOT NULL) ENGINE=InnoDB");
      exec(
          r,
          "CREATE TABLE items (id INT PRIMARY KEY, sku VARCHAR(32) NOT NULL,"
              + " UNIQUE KEY uk_items_sku (sku)) ENGINE=InnoDB");
      exec(r, "CREATE TABLE bumps (id INT PRIMARY KEY AUTO_INCREMENT) ENGINE=InnoDB");
      exec(r, "INSERT INTO accounts VALUES (1, 100), (2, 100)");
      exec(r, "INSERT INTO items VALUES (1, 'A'), (2, 'B')");
      exec(r, "INSERT INTO orders (customer_id, amount, note) VALUES (0, 1.00, 'seed')");
      for (int i = 0; i < 14; i++) {
        exec(
            r,
            "INSERT INTO orders (customer_id, amount, note)"
                + " SELECT (id * 7 + 3) % 1000, amount, note FROM orders");
      }
      exec(
          r,
          "CREATE FUNCTION f_bump() RETURNS INT DETERMINISTIC MODIFIES SQL DATA"
              + " BEGIN INSERT INTO bumps VALUES (NULL); RETURN 1; END");
      exec(r, "CREATE VIEW v_orders_bump AS SELECT * FROM orders WHERE id = f_bump()");
      exec(r, "CREATE VIEW v_plain AS SELECT id, customer_id FROM orders");
      assertThat(longOf(r, "SELECT COUNT(*) FROM orders")).isEqualTo(ORDERS);

      InstallScript script =
          new MysqlInstallSql()
              .script(Variant.SELF_HOSTED, s.version(), "argos_mon", List.of("shop"));
      String sql =
          script.steps().stream()
              .map(InstallScript.Step::sql)
              .collect(Collectors.joining("\n"))
              .replace("<password>", monPassword);
      c.copyFileToContainer(
          Transferable.of(sql.getBytes(StandardCharsets.UTF_8)), "/tmp/argos-install.sql");
      Container.ExecResult result =
          c.execInContainer(
              "sh",
              "-c",
              "C=$(command -v mysql || command -v mariadb); \"$C\" --user=root"
                  + " --password=\"$MYSQL_ROOT_PASSWORD\" < /tmp/argos-install.sql > /dev/null;"
                  + " rc=$?; rm -f /tmp/argos-install.sql; exit $rc");
      assertThat(result.getExitCode()).as(scrub(result.getStderr())).isZero();
      assertThat(result.getStderr()).doesNotContain("ERROR");
      ready = true;
    }

    void tearDown() throws Exception {
      pool.shutdownNow();
      if (session != null) {
        session.close();
      }
      if (root != null) {
        try {
          root.close();
        } catch (SQLException e) {
          // the container goes away next
        }
      }
      if (drivers != null) {
        drivers.close();
      }
      if (db != null) {
        db.stop();
        RUNNING.remove(db);
      }
      if (work != null) {
        try (Stream<Path> files = Files.walk(work)) {
          for (Path p : files.sorted((a, b) -> b.getNameCount() - a.getNameCount()).toList()) {
            Files.deleteIfExists(p);
          }
        } catch (IOException e) {
          // a temporary directory below build/tmp
        }
      }
    }

    // ---------------------------------------------------------------- tests

    void capabilities() throws Exception {
      Connector.Session sess = open();
      session = sess;
      assertThat(sess.driverId()).isEqualTo(s.driverJar());
      assertThat(sess.productVersion()).startsWith(s.mariadb() ? "11.4" : s.version());
      List<Long> ro =
          sess.query(s.is56() || s.mariadb() ? READ_ONLY_OLD : READ_ONLY, 1, rs -> rs.getLong(1));
      assertThat(ro).containsExactly(1L);
      if (!s.mariadb()) {
        assertThat(sess.refusedSettings()).isEmpty();
      }
      Map<String, Capability> caps = new LinkedHashMap<>();
      for (CollectionItem i : items.values()) {
        Capability cap = i.check(sess, target);
        caps.put(i.id(), cap);
        outputs.add(cap);
        System.out.println(
            "[mysql-cap] "
                + s.label()
                + " "
                + i.id()
                + " "
                + cap.state().key()
                + (cap.reason() == null ? "" : " " + cap.reason()));
      }
      if (!s.mariadb()) {
        for (Map.Entry<String, Capability> e : caps.entrySet()) {
          if (e.getKey().equals(MysqlPlansItem.ID)) {
            // performance_schema_max_sql_text_length is 1024 by default: longer statements get
            // no plan.
            assertThat(e.getValue().state()).as(e.getKey()).isEqualTo(Capability.State.DEGRADED);
            assertThat(e.getValue().reason()).isEqualTo(Reasons.MYSQL_TEXT_LENGTH_SHORT);
          } else {
            assertThat(e.getValue().state())
                .as(e.getKey() + " " + e.getValue().reason())
                .isEqualTo(Capability.State.AVAILABLE);
          }
        }
      }
    }

    void accountCannotWrite() throws Exception {
      Connection r = root();
      long rootId = longOf(r, "SELECT CONNECTION_ID()");
      List<String> refused =
          List.of(
              "INSERT INTO shop.orders (customer_id, amount) VALUES (1, 1)",
              "UPDATE shop.accounts SET balance = 0",
              "DELETE FROM shop.items",
              "CREATE TABLE shop.x (id INT)",
              "DROP TABLE shop.orders",
              "ALTER TABLE shop.orders ADD COLUMN x INT",
              "CREATE DATABASE argos_evil",
              "CREATE PROCEDURE argos.p() SELECT 1",
              "SELECT * FROM shop.orders",
              "SELECT * FROM mysql.user",
              "UPDATE performance_schema.setup_consumers SET ENABLED = 'NO'",
              "TRUNCATE TABLE performance_schema.events_statements_summary_by_digest",
              "SET GLOBAL max_connections = 10",
              "CREATE USER 'argos_evil'@'%'",
              "GRANT SELECT ON shop.* TO 'argos_mon'@'%'",
              "SELECT shop.f_bump()",
              "KILL " + rootId);
      try (Connection mon = connect("argos_mon", monPassword, "")) {
        for (String sql : refused) {
          SQLException e = refusedBy(mon, sql);
          refused(e, sql);
          assertThat(DENIED).as(sql + " -> " + e.getErrorCode()).contains(e.getErrorCode());
        }
        // MAX_USER_CONNECTIONS 3: the collector's session, this one and one more.
        try (Connection second = connect("argos_mon", monPassword, "")) {
          assertThat(second.isValid(5)).isTrue();
          SQLException fourth = null;
          try (Connection extra = connect("argos_mon", monPassword, "")) {
            assertThat(extra).isNull();
          } catch (SQLException e) {
            fourth = e;
          }
          refused(fourth, "a fourth connection");
          assertThat(fourth.getErrorCode()).isIn(1203, 1226);
        }
      }
      SQLException owner = null;
      try (Connection c = connect("argos_explain", password(), "")) {
        assertThat(c).isNull();
      } catch (SQLException e) {
        owner = e;
      }
      refused(owner, "the EXPLAIN owner logging in");
      assertThat(longOf(r, "SELECT COUNT(*) FROM shop.orders")).isEqualTo(ORDERS);
      assertThat(longOf(r, "SELECT COUNT(*) FROM shop.items")).isEqualTo(2);
      assertThat(longOf(r, "SELECT SUM(balance) FROM shop.accounts")).isEqualTo(200);
      assertThat(longOf(r, "SELECT COUNT(*) FROM shop.bumps")).isZero();
      assertThat(
              longOf(
                  r,
                  "SELECT COUNT(*) FROM information_schema.SCHEMATA WHERE SCHEMA_NAME ="
                      + " 'argos_evil'"))
          .isZero();
      assertThat(
              longOf(
                  r,
                  "SELECT COUNT(*) FROM performance_schema.setup_consumers WHERE ENABLED = 'YES'"
                      + " AND NAME = 'statements_digest'"))
          .isEqualTo(1);
      assertThat(longOf(r, "SELECT @@global.max_connections")).isNotEqualTo(10);
    }

    void mariadb() throws Exception {
      Connector.Session sess = session();
      dbm.wanted = t -> t.contains("orders");
      exec(root(), "SELECT * FROM orders WHERE customer_id = 7");
      for (CollectionItem i : items.values()) {
        Capability cap = i.check(sess, target);
        ItemResult r = collect(i.id());
        System.out.println(
            "[mysql-cap] "
                + s.label()
                + " "
                + i.id()
                + " check="
                + cap.state().key()
                + (cap.reason() == null ? "" : "(" + cap.reason() + ")")
                + " collect="
                + r.status()
                + (r.reason() == null ? "" : "(" + r.reason() + ")")
                + " "
                + r.facts());
        assertThat(r.status()).as(i.id()).isNotEqualTo(ItemStatus.CRITICAL);
      }
      // MariaDB's INNODB_METRICS has no STATUS column: deadlocks and the history list length come
      // from its status variables, and the metrics item reads every group.
      ItemResult first = collect(MysqlMetricsItem.ID);
      assertThat(first.status()).as(first.toString()).isEqualTo(ItemStatus.OK);
      deadlock();
      ItemResult second = collect(MysqlMetricsItem.ID);
      assertThat(second.status()).as(second.toString()).isEqualTo(ItemStatus.OK);
      assertThat(value(metrics.last(), "db_deadlocks")).as("one deadlock").isEqualTo(1.0);
      assertThat(value(metrics.last(), "mysql_innodb_history_list_length")).isNotNegative();
    }

    void queryMetrics() throws Exception {
      Connection r = root();
      for (int i = 0; i < 20; i++) {
        exec(r, "SELECT * FROM orders WHERE customer_id = " + i);
      }
      for (int i = 0; i < 3; i++) {
        exec(r, "SELECT * FROM orders");
      }
      exec(r, "SELECT SLEEP(1.2)");
      refused(
          refusedBy(r, "SELECT nosuchcolumn FROM orders WHERE note = '" + SENTINEL + "'"),
          "a missing column");

      ItemResult result = collect(MysqlQueryMetricsItem.ID);
      assertThat(result.status()).as(result.toString()).isEqualTo(ItemStatus.OK);
      boolean sample = s.mysql80();
      assertThat(result.facts())
          .containsEntry("lookback_s", "all")
          .containsEntry("text_source", sample ? "query_sample_text" : "digest_text");
      QueryStatPoll poll = last(dbm.polls);
      assertThat(poll.truncated()).isFalse();
      assertThat(poll.overflow()).isNull();
      long uptime =
          longOf(
              r, "SELECT VARIABLE_VALUE FROM " + statusTable() + " WHERE VARIABLE_NAME = 'Uptime'");
      assertThat(poll.statsResetAt()).isNotNull();
      assertThat(Duration.between(poll.statsResetAt(), clock.instant().minusSeconds(uptime)).abs())
          .isLessThan(Duration.ofSeconds(5));

      Digest d = digest(r, "%orders%WHERE%customer_id%");
      QueryStatRow row = row(poll, d);
      assertThat(row.calls()).isEqualTo(d.calls()).isEqualTo(20);
      assertThat(row.totalTimeMs()).isCloseTo(d.totalMs(), within(0.01));
      assertThat(row.rows()).isEqualTo(d.sent() + d.affected());
      assertThat(row.errors()).isZero();
      assertThat(row.database()).isEqualTo("shop");
      assertThat(row.user()).isNull();
      assertThat(row.extra().get(QueryStatColumn.ROWS_EXAMINED)).isEqualTo((double) d.examined());
      assertThat(row.extra().get(QueryStatColumn.ROWS_SENT)).isEqualTo((double) d.sent());
      assertThat(row.extra().get(QueryStatColumn.NO_INDEX_USED))
          .as("full scans: no index on customer_id yet")
          .isEqualTo((double) d.noIndex())
          .isEqualTo(20.0);
      assertThat(row.extra().get(QueryStatColumn.SELECT_SCAN)).isEqualTo(20.0);
      assertThat(row.extra()).containsKeys(QueryStatColumn.LOCK_TIME_MS, QueryStatColumn.SORT_ROWS);
      if (sample) {
        assertThat(row.extra()).containsKey(QueryStatColumn.CPU_TIME_MS);
        assertThat(row.text()).matches("SELECT \\* FROM orders WHERE customer_id = \\d+");
      } else {
        assertThat(row.text()).contains("customer_id").contains("?");
      }
      assertThat(row.textTruncated()).isFalse();
      assertThat(row.entrySince()).isNotNull();
      assertThat(Duration.between(row.entrySince(), d.firstSeen()).abs())
          .isLessThanOrEqualTo(Duration.ofSeconds(1));

      Digest all = digest(r, "SELECT * FROM `orders`%", "%WHERE%");
      QueryStatRow big = row(poll, all);
      assertThat(big.calls()).isEqualTo(3);
      assertThat(big.rows()).as("large results").isEqualTo(3 * ORDERS);
      assertThat(big.extra().get(QueryStatColumn.ROWS_SENT)).isEqualTo(3.0 * ORDERS);

      Digest sleep = digest(r, "%sleep%");
      assertThat(row(poll, sleep).totalTimeMs()).as("slow statement").isGreaterThanOrEqualTo(1150);

      Digest bad = digest(r, "%nosuchcolumn%");
      QueryStatRow failed = row(poll, bad);
      assertThat(failed.errors()).isEqualTo(bad.errors()).isGreaterThanOrEqualTo(1);

      for (int i = 0; i < 5; i++) {
        exec(r, "SELECT * FROM orders WHERE customer_id = 7");
      }
      ItemResult second = collect(MysqlQueryMetricsItem.ID);
      assertThat(second.status()).isEqualTo(ItemStatus.OK);
      assertThat(second.facts().get("lookback_s")).isNotEqualTo("all");
      QueryStatPoll poll2 = last(dbm.polls);
      assertThat(row(poll2, d).calls()).as("cumulative").isEqualTo(25);
      assertThat(poll2.statsResetAt()).isEqualTo(poll.statsResetAt());
    }

    void activity() throws Exception {
      Connection r = root();
      Connection a = connect("root", rootPassword, "shop");
      Connection b = connect("root", rootPassword, "shop");
      Connection c = connect("root", rootPassword, "shop");
      Connection dd = connect("root", rootPassword, "shop");
      Connection e = connect("root", rootPassword, "shop");
      boolean mdl = !s.is56();
      try {
        long idA = longOf(a, "SELECT CONNECTION_ID()");
        long idB = longOf(b, "SELECT CONNECTION_ID()");
        long idC = longOf(c, "SELECT CONNECTION_ID()");
        long idD = longOf(dd, "SELECT CONNECTION_ID()");
        long idE = longOf(e, "SELECT CONNECTION_ID()");
        b.setAutoCommit(false);
        c.setAutoCommit(false);
        exec(b, "SELECT * FROM accounts WHERE id = 1 FOR UPDATE");
        exec(b, "SELECT COUNT(*) FROM items");
        exec(c, "UPDATE accounts SET balance = balance + 1 WHERE id = 2");
        Future<?> fa = async(a, "SELECT SLEEP(20)");
        Future<?> fc = async(c, "UPDATE accounts SET balance = balance + 1 WHERE id = 1");
        await(Duration.ofSeconds(30), () -> lockWaits(r) >= 1);
        Future<?> fd = async(dd, "UPDATE accounts SET balance = balance + 1 WHERE id = 2");
        await(Duration.ofSeconds(30), () -> lockWaits(r) >= 2);
        Future<?> fe = mdl ? async(e, "ALTER TABLE items COMMENT = 'argos'") : null;
        if (mdl) {
          await(
              Duration.ofSeconds(30),
              () ->
                  longOf(
                          r,
                          "SELECT COUNT(*) FROM information_schema.PROCESSLIST WHERE STATE ="
                              + " 'Waiting for table metadata lock'")
                      >= 1);
        }
        await(
            Duration.ofSeconds(30),
            () ->
                longOf(
                        r,
                        "SELECT COUNT(*) FROM information_schema.PROCESSLIST WHERE INFO LIKE"
                            + " 'SELECT SLEEP%'")
                    >= 1);

        Instant before = clock.instant();
        ItemResult result = collect(MysqlActivityItem.ID);
        assertThat(result.status()).as(result.toString()).isEqualTo(ItemStatus.OK);
        assertThat(result.facts()).containsEntry("source", "performance_schema");
        assertThat(Integer.parseInt(result.facts().get("blocked")))
            .isGreaterThanOrEqualTo(mdl ? 3 : 2);
        assertThat(Integer.parseInt(result.facts().get("idle_in_transaction")))
            .isGreaterThanOrEqualTo(1);
        ActivitySnapshot snap = last(dbm.activity);
        Map<String, SessionSample> byId =
            snap.sessions().stream().collect(Collectors.toMap(SessionSample::sessionId, x -> x));

        SessionSample sa = byId.get(Long.toString(idA));
        assertThat(sa).as("slow statement").isNotNull();
        assertThat(sa.state()).isEqualTo(SessionState.ACTIVE);
        assertThat(sa.waitGroup()).isEqualTo(WaitGroup.OTHER);
        assertThat(sa.text()).contains("SLEEP");
        assertThat(sa.user()).isEqualTo("root");
        assertThat(sa.database()).isEqualTo("shop");
        assertThat(sa.statementStart()).isNotNull().isBefore(before.plusSeconds(1));

        SessionSample sb = byId.get(Long.toString(idB));
        assertThat(sb).as("open transaction").isNotNull();
        assertThat(sb.state()).isEqualTo(SessionState.IDLE_IN_TRANSACTION);
        assertThat(sb.transactionStart()).isNotNull().isBefore(before.plusSeconds(1));
        assertThat(sb.blockedBy()).isEmpty();

        SessionSample sc = byId.get(Long.toString(idC));
        assertThat(sc).isNotNull();
        assertThat(sc.state()).isEqualTo(SessionState.ACTIVE);
        assertThat(sc.waitGroup()).isEqualTo(WaitGroup.LOCK);
        assertThat(sc.blockedBy()).containsExactly(Long.toString(idB));
        assertThat(sc.text()).contains("UPDATE accounts");
        assertThat(sc.transactionStart()).isNotNull();

        SessionSample sd = byId.get(Long.toString(idD));
        assertThat(sd).isNotNull();
        assertThat(sd.waitGroup()).isEqualTo(WaitGroup.LOCK);
        assertThat(sd.blockedBy()).as("the chain D -> C -> B").containsExactly(Long.toString(idC));

        if (mdl) {
          SessionSample se = byId.get(Long.toString(idE));
          assertThat(se).as("metadata lock wait").isNotNull();
          assertThat(se.state()).isEqualTo(SessionState.ACTIVE);
          assertThat(se.waitGroup()).isEqualTo(WaitGroup.LOCK);
          assertThat(se.blockedBy()).contains(Long.toString(idB));
        }

        b.rollback();
        fc.get(30, TimeUnit.SECONDS);
        c.rollback();
        fd.get(30, TimeUnit.SECONDS);
        if (fe != null) {
          fe.get(30, TimeUnit.SECONDS);
        }
        exec(r, "KILL QUERY " + idA);
        try {
          fa.get(30, TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException ignored) {
          // an interrupted SLEEP may report the kill
        }
      } finally {
        for (Connection x : List.of(a, b, c, dd, e)) {
          try {
            x.close();
          } catch (SQLException ignored) {
            // closing after a kill
          }
        }
      }
    }

    void plans() throws Exception {
      Connection r = root();
      dbm.wanted =
          t ->
              t.toLowerCase(Locale.ROOT).matches("select \\* from orders where customer_id = \\d+");
      for (int i = 0; i < 3; i++) {
        exec(r, "SELECT * FROM orders WHERE customer_id = 42");
      }
      ItemResult first = collect(MysqlPlansItem.ID);
      assertThat(first.status()).as(first.toString()).isEqualTo(ItemStatus.OK);
      assertThat(first.facts()).doesNotContainKey("explain_errors");
      assertThat(Integer.parseInt(first.facts().get("explained"))).isGreaterThanOrEqualTo(1);
      PlanSample p1 = last(dbm.plans);
      assertThat(p1.format()).isEqualTo(PlanFormat.MYSQL_JSON);
      assertThat(p1.statementText()).containsIgnoringCase("customer_id =");
      assertThat(p1.sourceId()).startsWith("shop:");
      assertThat(compact(p1.plan()))
          .contains("\"table_name\":\"orders\"")
          .contains("\"access_type\":\"ALL\"");
      if (!s.is56()) {
        assertThat(p1.totalCost()).isNotNull().isPositive();
      }

      exec(r, "CREATE INDEX ix_orders_customer ON orders (customer_id)");
      exec(r, "ANALYZE TABLE orders");
      for (int i = 0; i < 3; i++) {
        exec(r, "SELECT * FROM orders WHERE customer_id = 42");
      }
      int before = dbm.plans.size();
      ItemResult second = collect(MysqlPlansItem.ID);
      assertThat(second.status()).isEqualTo(ItemStatus.OK);
      assertThat(dbm.plans.size()).isGreaterThan(before);
      PlanSample p2 = last(dbm.plans);
      assertThat(compact(p2.plan()))
          .as("the plan changed with the index")
          .contains("\"key\":\"ix_orders_customer\"")
          .contains("\"access_type\":\"ref\"");
      assertThat(p2.plan()).isNotEqualTo(p1.plan());
      assertThat(longOf(r, "SELECT COUNT(*) FROM orders")).isEqualTo(ORDERS);
    }

    void metrics() throws Exception {
      Connection r = root();
      ItemResult first = collect(MysqlMetricsItem.ID);
      assertThat(first.status()).as(first.toString()).isEqualTo(ItemStatus.OK);
      assertThat(first.facts()).containsEntry("replica", "false");
      List<MetricPoint> p1 = metrics.last();
      long connected =
          longOf(
              r,
              "SELECT VARIABLE_VALUE FROM "
                  + statusTable()
                  + " WHERE VARIABLE_NAME = 'Threads_connected'");
      long max = longOf(r, "SELECT @@global.max_connections");
      assertThat(value(p1, "db_connections_used")).isCloseTo((double) connected, within(2.0));
      assertThat(value(p1, "db_connections_max")).isEqualTo((double) max);
      assertThat(value(p1, "db_connection_usage"))
          .isCloseTo(value(p1, "db_connections_used") / max, within(1e-9));
      assertThat(value(p1, "mysql_innodb_buffer_pool_usage_percent")).isBetween(0.0, 100.0);
      assertThat(value(p1, "mysql_read_only")).isZero();
      assertThat(value(p1, "mysql_uptime_seconds")).isPositive();
      assertThat(p1).noneMatch(p -> p.name().equals("db_deadlocks"));
      assertThat(p1).noneMatch(p -> p.name().equals("db_replication_lag_seconds"));

      boolean deadlockCounter =
          "enabled"
              .equalsIgnoreCase(
                  stringOf(
                      r,
                      "SELECT STATUS FROM information_schema.INNODB_METRICS WHERE NAME ="
                          + " 'lock_deadlocks'"));
      long serverBefore = lockDeadlocks(r);
      deadlock();
      long serverDelta = lockDeadlocks(r) - serverBefore;
      exec(r, "SELECT COUNT(*) FROM items");

      ItemResult second = collect(MysqlMetricsItem.ID);
      assertThat(second.status()).as(second.toString()).isEqualTo(ItemStatus.OK);
      List<MetricPoint> p2 = metrics.last();
      System.out.println(
          "[mysql-cap] "
              + s.label()
              + " deadlock: lock_deadlocks enabled="
              + deadlockCounter
              + " server increase="
              + serverDelta);
      if (deadlockCounter) {
        assertThat(value(p2, "mysql_innodb_deadlocks"))
            .as("the server's own counter, as it counts")
            .isEqualTo((double) serverDelta);
      }
      if (deadlockCounter || !s.mysql80()) {
        assertThat(value(p2, "db_deadlocks")).as("one deadlock").isEqualTo(1.0);
      } else {
        System.out.println("[mysql-cap] " + s.label() + " lock_deadlocks counter disabled");
      }
      assertThat(value(p2, "mysql_innodb_row_lock_waits")).isGreaterThanOrEqualTo(1.0);
      MetricPoint selects =
          p2.stream()
              .filter(
                  p ->
                      p.name().equals("mysql_commands")
                          && "select".equals(p.labels().get("command")))
              .findFirst()
              .orElseThrow();
      assertThat(selects.value()).isPositive();
    }

    void settings() throws Exception {
      Connection r = root();
      exec(r, "SET GLOBAL init_connect = 'SET @argos_seed = ''" + SENTINEL + "'''");
      if (s.mysql80()) {
        exec(r, "SET PERSIST max_connections = 321");
        exec(r, "SET PERSIST_ONLY back_log = 123");
      }
      try {
        ItemResult result = collect(MysqlSettingsItem.ID);
        assertThat(result.status()).as(result.toString()).isEqualTo(ItemStatus.OK);
        SettingsSnapshot snap = last(dbm.settings);
        assertThat(snap.settings()).hasSizeGreaterThan(200);
        Map<String, ServerSetting> byName =
            snap.settings().stream()
                .collect(Collectors.toMap(ServerSetting::name, x -> x, (x, y) -> x));
        assertThat(byName.get("max_connections").value())
            .isEqualTo(stringOf(r, "SELECT @@global.max_connections"));
        assertThat(byName.get("innodb_buffer_pool_size").value())
            .isEqualTo(stringOf(r, "SELECT @@global.innodb_buffer_pool_size"));
        assertThat(byName.get("init_connect")).isNotNull();
        assertThat(byName.get("init_connect").value()).isNull();
        assertThat(snap.toString()).doesNotContain(SENTINEL);
        assertThat(Integer.parseInt(result.facts().get("withheld"))).isGreaterThanOrEqualTo(1);
        if (s.mysql80()) {
          assertThat(byName.get("max_connections").value()).isEqualTo("321");
          assertThat(byName.get("max_connections").source())
              .as("SET PERSIST at run time")
              .isEqualTo("dynamic");
          assertThat(byName.get("max_connections").pendingRestart()).isFalse();
          assertThat(byName.get("back_log").pendingRestart()).isTrue();
          assertThat(result.facts()).containsEntry("sources", "variables_info");
        } else {
          assertThat(byName.values()).noneMatch(ServerSetting::pendingRestart);
        }
      } finally {
        exec(r, "SET GLOBAL init_connect = ''");
        if (s.mysql80()) {
          exec(r, "RESET PERSIST");
          exec(r, "SET GLOBAL max_connections = 151");
        }
      }
    }

    void indexes() throws Exception {
      Connection r = root();
      if (longOf(
              r,
              "SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = 'shop' AND"
                  + " INDEX_NAME = 'ix_orders_customer'")
          == 0) {
        exec(r, "CREATE INDEX ix_orders_customer ON orders (customer_id)");
      }
      exec(r, "ANALYZE TABLE orders, items");
      for (int i = 0; i < 4; i++) {
        exec(r, "SELECT id FROM items WHERE sku = 'A'");
      }
      ItemResult result = collect(MysqlIndexesItem.ID);
      assertThat(result.status()).as(result.toString()).isEqualTo(ItemStatus.OK);
      assertThat(result.facts())
          .containsEntry("usage", "performance_schema")
          .containsEntry("sizes", "innodb_index_stats");
      IndexSnapshot snap = last(dbm.indexes);
      assertThat(snap.indexes())
          .allSatisfy(
              i ->
                  assertThat(i.schema())
                      .isNotIn(
                          "mysql", "sys", "performance_schema", "information_schema", "argos"));
      IndexInfo primary = index(snap, "orders", "PRIMARY");
      assertThat(primary.primary()).isTrue();
      assertThat(primary.unique()).isTrue();
      assertThat(primary.columns()).containsExactly("id");
      assertThat(primary.database()).isEqualTo("shop");
      assertThat(primary.sizeBytes()).isNotNull().isPositive();
      IndexInfo secondary = index(snap, "orders", "ix_orders_customer");
      assertThat(secondary.unique()).isFalse();
      assertThat(secondary.primary()).isFalse();
      assertThat(secondary.columns()).containsExactly("customer_id");
      IndexInfo sku = index(snap, "items", "uk_items_sku");
      assertThat(sku.unique()).isTrue();
      assertThat(sku.columns()).containsExactly("sku");
      long scans =
          longOf(
              r,
              "SELECT COUNT_STAR FROM performance_schema.table_io_waits_summary_by_index_usage"
                  + " WHERE OBJECT_SCHEMA = 'shop' AND OBJECT_NAME = 'items' AND INDEX_NAME ="
                  + " 'uk_items_sku'");
      assertThat(sku.scans()).isEqualTo(scans).isGreaterThanOrEqualTo(4);
    }

    void explainOnlySelect() throws Exception {
      Connection r = root();
      long orders = longOf(r, "SELECT COUNT(*) FROM shop.orders");
      long balance = longOf(r, "SELECT SUM(balance) FROM shop.accounts");
      List<String> refused =
          List.of(
              "DELETE FROM orders",
              "UPDATE accounts SET balance = 0",
              "INSERT INTO bumps VALUES (NULL)",
              "REPLACE INTO bumps VALUES (1)",
              "SELECT 1; DELETE FROM orders",
              "SELECT * FROM orders INTO OUTFILE '/tmp/argos-x'",
              "SELECT id INTO @x FROM orders LIMIT 1",
              "SELECT SLEEP(5)",
              "SELECT GET_LOCK('argos', 1)",
              "SELECT f_bump()",
              "SELECT shop.f_bump()",
              "SELECT `f_bump` ()",
              "select\tF_BUMP\n()",
              "SELECT * FROM orders WHERE id = f_bump()",
              "(SELECT 1) UNION (SELECT f_bump())",
              "SELECT * FROM v_orders_bump",
              "SELECT * FROM `v_plain` WHERE id = 1",
              "SELECT 1 /* x */",
              "SELECT /*!99999 1, */ 1",
              "SELECT 1 -- x",
              "WITH x AS (SELECT 1) SELECT * FROM x",
              "CALL shop.explain_statement('SELECT 1')",
              "DO f_bump()",
              "SELECT " + "1 + ".repeat(5000) + "1");
      try (Connection mon = connect("argos_mon", monPassword, "")) {
        String json = explain(mon, "shop", "SELECT * FROM orders WHERE customer_id = 3");
        assertThat(json).startsWith("{").contains("orders");
        for (String sql : refused) {
          SQLException e = explainRefused(mon, "shop", sql);
          refused(e, shorten(sql));
          assertThat(e.getErrorCode()).as(shorten(sql)).isIn(1644, 1370, 1142);
        }
        for (String sql :
            List.of("DELETE FROM orders", "SELECT f_bump()", "SELECT * FROM v_orders_bump")) {
          SQLException e =
              refusedBy(mon, "CALL shop.explain_statement('" + sql.replace("'", "''") + "')");
          refused(e, "direct " + sql);
        }
        refused(explainRefused(mon, "mysql", "SELECT 1"), "a schema without a procedure");
        refused(
            explainRefused(mon, "shop`.explain_statement(@x); DROP TABLE orders; -- ", "SELECT 1"),
            "a schema name with SQL in it");
      }
      assertThat(longOf(r, "SELECT COUNT(*) FROM shop.bumps")).as("no function ran").isZero();
      assertThat(longOf(r, "SELECT COUNT(*) FROM shop.orders")).isEqualTo(orders);
      assertThat(longOf(r, "SELECT SUM(balance) FROM shop.accounts")).isEqualTo(balance);
      assertThat(
              longOf(
                  r, "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = 'shop'"))
          .isEqualTo(6);

      // Why views are refused: the view's definer runs its function while the statement is planned.
      try {
        exec(r, "EXPLAIN SELECT * FROM shop.v_orders_bump");
      } catch (SQLException e) {
        // informational only
      }
      System.out.println(
          "[mysql-sec] "
              + s.label()
              + " EXPLAIN of a view with a function, by its definer, ran the function: "
              + (longOf(r, "SELECT COUNT(*) FROM shop.bumps") > 0));
      exec(r, "DELETE FROM shop.bumps");
    }

    void digestTableFull() throws Exception {
      Connection r = root();
      long size = longOf(r, "SELECT @@global.performance_schema_digests_size");
      assertThat(size).isEqualTo(500);
      for (int i = 0; i < size + 100; i++) {
        exec(r, "SELECT 1 AS c" + i);
      }
      ItemResult result = collect(MysqlQueryMetricsItem.ID);
      assertThat(result.status()).isEqualTo(ItemStatus.WARNING);
      assertThat(result.reason()).isEqualTo(Reasons.MYSQL_DIGEST_TABLE_FULL);
      assertThat(result.hint()).contains("500 rows").contains("performance_schema_digests_size");
      QueryStatPoll poll = last(dbm.polls);
      assertThat(poll.truncated()).isTrue();
      assertThat(poll.overflow()).isNotNull();
      assertThat(poll.overflow().calls()).isGreaterThanOrEqualTo(50);
      assertThat(poll.rows()).hasSizeLessThanOrEqualTo((int) size);
      assertThat(
              longOf(
                  r,
                  "SELECT VARIABLE_VALUE FROM "
                      + statusTable()
                      + " WHERE VARIABLE_NAME = 'Performance_schema_digest_lost'"))
          .isPositive();
      for (int i = 0; i < 10; i++) {
        exec(r, "SELECT 2 AS d" + i);
      }
      ItemResult again = collect(MysqlQueryMetricsItem.ID);
      assertThat(again.reason()).isEqualTo(Reasons.MYSQL_DIGEST_TABLE_FULL);
      assertThat(value(metrics.last(), "mysql_digest_overflow_calls")).isGreaterThanOrEqualTo(10.0);
    }

    void truncateReset() throws Exception {
      Connection r = root();
      ItemResult full = collect(MysqlQueryMetricsItem.ID);
      QueryStatPoll before = last(dbm.polls);
      Instant truncated = clock.instant();
      exec(r, "TRUNCATE TABLE performance_schema.events_statements_summary_by_digest");
      for (int i = 0; i < 2; i++) {
        exec(r, "SELECT * FROM orders WHERE customer_id = 5");
      }
      ItemResult result = collect(MysqlQueryMetricsItem.ID);
      assertThat(result.status()).as(full + " then " + result).isEqualTo(ItemStatus.OK);
      QueryStatPoll poll = last(dbm.polls);
      assertThat(poll.overflow()).isNull();
      assertThat(poll.truncated()).isFalse();
      Digest d = digest(r, "%orders%WHERE%customer_id%");
      QueryStatRow row = row(poll, d);
      assertThat(row.calls()).isEqualTo(2);
      assertThat(row.entrySince()).isAfter(truncated.minusSeconds(2));
      assertThat(Duration.between(poll.statsResetAt(), before.statsResetAt()).abs())
          .as("same server start")
          .isLessThanOrEqualTo(Duration.ofSeconds(10));
    }

    void revokeDuringCollection() throws Exception {
      Connection r = root();
      exec(r, "REVOKE PROCESS ON *.* FROM 'argos_mon'@'%'");
      try (Connector.Session s2 = open()) {
        Capability a = items.get(MysqlActivityItem.ID).check(s2, target);
        Capability m = items.get(MysqlMetricsItem.ID).check(s2, target);
        outputs.add(a);
        outputs.add(m);
        assertThat(a.state()).isEqualTo(Capability.State.DEGRADED);
        assertThat(a.reason()).isEqualTo(Reasons.MYSQL_PROCESS_MISSING);
        assertThat(a.hint()).contains("GRANT PROCESS ON *.* TO 'argos_mon'@'%'");
        assertThat(m.state()).isEqualTo(Capability.State.DEGRADED);
        ItemResult ra = collect(MysqlActivityItem.ID, s2);
        assertThat(ra.status()).isEqualTo(ItemStatus.OK);

        exec(r, "REVOKE SELECT ON performance_schema.* FROM 'argos_mon'@'%'");
        ItemResult lost = collect(MysqlQueryMetricsItem.ID, s2);
        assertThat(lost.status()).isEqualTo(ItemStatus.WARNING);
        assertThat(lost.reason()).isEqualTo(Reasons.PRIVILEGE_MISSING);
        assertThat(lost.detail()).matches("MySQL error \\d+ \\(SQLSTATE \\w*\\)");
        ItemResult next = collect(MysqlQueryMetricsItem.ID, s2);
        assertThat(next.status()).isEqualTo(ItemStatus.WARNING);
        assertThat(next.reason()).isEqualTo(Reasons.PRIVILEGE_MISSING);
        assertThat(next.facts()).containsEntry("capability", "unavailable");
        Capability q = items.get(MysqlQueryMetricsItem.ID).check(s2, target);
        assertThat(q.state()).isEqualTo(Capability.State.UNAVAILABLE);
        assertThat(q.hint()).contains("GRANT SELECT ON performance_schema.* TO 'argos_mon'@'%'");
        outputs.add(q);
      } finally {
        exec(r, "GRANT PROCESS ON *.* TO 'argos_mon'@'%'");
        exec(r, "GRANT SELECT ON performance_schema.* TO 'argos_mon'@'%'");
      }
      clock.advance(Duration.ofMinutes(2));
      try (Connector.Session s3 = open()) {
        ItemResult back = collect(MysqlQueryMetricsItem.ID, s3);
        assertThat(back.status())
            .as("recovered without waiting for the hourly check")
            .isEqualTo(ItemStatus.OK);
        Capability a = items.get(MysqlActivityItem.ID).check(s3, target);
        assertThat(a.state()).isEqualTo(Capability.State.AVAILABLE);
      }
    }

    void dbRole() throws Exception {
      ItemResult r = collect(MysqlMetricsItem.ID);
      assertThat(r.status()).as(r.toString()).isEqualTo(ItemStatus.OK);
      assertThat(r.facts()).containsEntry("replica", "false").containsEntry("db_role", "primary");
    }

    void planFormat2() throws Exception {
      Connection r = root();
      exec(
          r,
          "CREATE TABLE fmt2_orders (id INT PRIMARY KEY, customer_id INT NOT NULL,"
              + " note VARCHAR(64), KEY ix_fmt2_customer (customer_id)) ENGINE=InnoDB");
      exec(r, "INSERT INTO fmt2_orders SELECT id, customer_id, note FROM orders WHERE id <= 2000");
      exec(r, "ANALYZE TABLE fmt2_orders");
      String statement =
          "SELECT * FROM fmt2_orders WHERE customer_id = 4242 AND note = '" + SENTINEL + "'";
      int dialect = SqlSignatures.dialect(Vendor.MYSQL);

      // the server's own document
      exec(r, "SET SESSION explain_json_format_version = 2");
      String doc = stringOf(r, "EXPLAIN FORMAT=JSON " + statement);
      exec(r, "SET SESSION explain_json_format_version = 1");
      assertThat(doc).isNotNull().doesNotContain("\"query_block\"").contains("\"operation\"");
      System.out.println("[T-SV-433c] " + s.label() + " format 2 root keys: " + shorten(doc));
      MysqlPlanJson.Estimates own = MysqlPlanJson.estimates(doc);
      assertThat(own.cost()).isNotNull().isPositive();
      assertThat(own.rows()).isNotNull().isNotNegative();
      String masked = PlanDocuments.mask(PlanFormat.MYSQL_JSON, doc, dialect);
      assertThat(masked).isNotNull().doesNotContain(SENTINEL).doesNotContain("4242");
      List<PlanDocuments.PlanNode> nodes = PlanDocuments.nodes(PlanFormat.MYSQL_JSON, masked);
      assertThat(nodes).isNotEmpty();
      PlanDocuments.PlanNode lookup =
          nodes.stream()
              .filter(n -> "fmt2_orders".equals(n.object()))
              .findFirst()
              .orElseThrow(() -> new AssertionError("no table node: " + nodes));
      assertThat(lookup.index()).isEqualTo("ix_fmt2_customer");
      assertThat(lookup.operation()).contains("ix_fmt2_customer").doesNotContain(SENTINEL);
      assertThat(lookup.estimatedRows()).isNotNull();
      assertThat(lookup.totalCost()).isNotNull().isPositive();
      assertThat(nodes.get(0).totalCost()).isEqualTo(own.cost());

      // the collector through a procedure without the format 1 step
      String u = MysqlInstallSql.literal("argos_mon") + "@'%'";
      runAsRoot(MysqlInstallSql.schemaProcedure("shop", u, false, false));
      exec(r, "SET GLOBAL explain_json_format_version = 2");
      Connector.Session v2 = open();
      try {
        for (int i = 0; i < 3; i++) {
          exec(r, statement);
        }
        dbm.wanted = t -> t.contains("fmt2_orders");
        Instant now = clock.instant();
        ItemResult res =
            items
                .get(MysqlPlansItem.ID)
                .collect(
                    new Ctx(
                        target,
                        v2,
                        metrics,
                        dbm,
                        clock,
                        Duration.ofSeconds(30),
                        now.plusSeconds(30)));
        outputs.add(res);
        assertThat(res.status()).as(res.toString()).isEqualTo(ItemStatus.OK);
        assertThat(res.facts()).doesNotContainKey("explain_errors");
        PlanSample p = last(dbm.plans);
        assertThat(p.statementText()).contains("fmt2_orders");
        assertThat(p.plan()).doesNotContain("\"query_block\"").contains("\"operation\"");
        assertThat(p.totalCost()).isNotNull().isPositive();
        assertThat(p.estimatedRows()).isNotNull().isNotNegative();
        String pm = PlanDocuments.mask(PlanFormat.MYSQL_JSON, p.plan(), dialect);
        assertThat(pm).isNotNull().doesNotContain(SENTINEL);
        List<PlanDocuments.PlanNode> pn = PlanDocuments.nodes(PlanFormat.MYSQL_JSON, pm);
        assertThat(pn)
            .anySatisfy(
                n -> {
                  assertThat(n.object()).isEqualTo("fmt2_orders");
                  assertThat(n.index()).isEqualTo("ix_fmt2_customer");
                  assertThat(n.estimatedRows()).isNotNull();
                  assertThat(n.totalCost()).isNotNull();
                  assertThat(n.operation()).isNotBlank();
                });
        assertThat(PlanDocuments.signature(PlanFormat.MYSQL_JSON, pm, null))
            .as("same plan, other literal: same signature")
            .isEqualTo(
                PlanDocuments.signature(
                    PlanFormat.MYSQL_JSON,
                    Objects.requireNonNull(
                        PlanDocuments.mask(
                            PlanFormat.MYSQL_JSON, p.plan().replace(SENTINEL, "other"), dialect)),
                    null));
      } finally {
        v2.close();
        exec(r, "SET GLOBAL explain_json_format_version = 1");
        runAsRoot(MysqlInstallSql.schemaProcedure("shop", u, false));
      }
    }

    void targetRestart() throws Exception {
      Connector.Session old = session();
      Map<String, Capability> before = new LinkedHashMap<>();
      for (CollectionItem i : items.values()) {
        before.put(i.id(), i.check(old, target));
      }
      collect(MysqlMetricsItem.ID);
      collect(MysqlMetricsItem.ID);
      double uptimeBefore = value(metrics.last(), "mysql_uptime_seconds");

      DbmRestart.stop(Objects.requireNonNull(db), Duration.ofMinutes(1));
      SQLException broken = null;
      try {
        old.query(PING, 1, rs -> rs.getInt(1));
      } catch (SQLException e) {
        broken = e;
      }
      assertThat((Throwable) broken).as("the old session fails").isNotNull();
      outputs.add(DbmRestart.assertLost(broken, Vendor.MYSQL, monPassword, old));
      try {
        open().close();
        throw new AssertionError("a connection while the server is down");
      } catch (Connector.OpenFailure down) {
        outputs.add(DbmRestart.assertDown(down, monPassword));
      }
      old.close();
      session = null;
      try {
        root().close();
      } catch (SQLException e) {
        // the server went away
      }

      port = DbmRestart.start(Objects.requireNonNull(db), 3306);
      await(
          Duration.ofMinutes(2),
          () -> {
            try (Connection probe = connect("root", rootPassword, "")) {
              return probe.isValid(5);
            } catch (SQLException e) {
              return false;
            }
          });
      Connection r = connect("root", rootPassword, "shop");
      root = r;
      // the runner keeps the items and their state (counter baselines, probe) across the
      // reconnect and checks every item on the new session: a check pass reads the probe again
      clock.advance(MysqlTargets.CHECK_FRESH.plusSeconds(10));
      Connector.Session fresh = session();
      List<String> waiting = new ArrayList<>();
      for (CollectionItem i : items.values()) {
        Capability c = i.check(fresh, target);
        outputs.add(c);
        if (c.state() != before.get(i.id()).state()) {
          // performance_schema consumers are runtime settings: they come back with the
          // setup SQL's event (every 10 minutes) or my.cnf
          assertThat(c.reason()).as(i.id()).isEqualTo(Reasons.MYSQL_CONSUMER_DISABLED);
          waiting.add(i.id());
        }
      }
      System.out.println(
          "[T-SV-435] "
              + s.label()
              + " items waiting for the consumers after the start: "
              + waiting);
      exec(
          r,
          "UPDATE performance_schema.setup_consumers SET ENABLED = 'YES' WHERE NAME IN ('"
              + String.join("', '", MysqlInstallSql.CONSUMERS)
              + "') AND ENABLED = 'NO'");
      if (!s.mariadb() && !s.mysql80()) {
        exec(
            r,
            "UPDATE performance_schema.setup_instruments SET ENABLED = 'YES', TIMED = 'YES'"
                + " WHERE NAME = '"
                + MysqlProbe.MDL_INSTRUMENT
                + "'");
      }
      clock.advance(MysqlTargets.CHECK_FRESH.plusSeconds(10));
      for (CollectionItem i : items.values()) {
        Capability c = i.check(fresh, target);
        assertThat(c.state()).as(i.id() + " " + c.reason()).isEqualTo(before.get(i.id()).state());
      }

      ItemResult m1 = collect(MysqlMetricsItem.ID);
      assertThat(m1.status()).as(m1.toString()).isEqualTo(ItemStatus.OK);
      DbmRestart.assertCleanBatch(metrics.last());
      assertThat(value(metrics.last(), "mysql_uptime_seconds"))
          .isLessThan(Math.min(uptimeBefore, 600.0));
      exec(r, "SELECT COUNT(*) FROM items");
      ItemResult m2 = collect(MysqlMetricsItem.ID);
      assertThat(m2.status()).as(m2.toString()).isEqualTo(ItemStatus.OK);
      DbmRestart.assertCleanBatch(metrics.last());
      assertThat(metrics.last()).anyMatch(p -> p.name().equals("mysql_commands"));

      for (int i = 0; i < 3; i++) {
        exec(r, "SELECT * FROM orders WHERE customer_id = 77");
      }
      ItemResult q = collect(MysqlQueryMetricsItem.ID);
      assertThat(q.status()).as(q.toString()).isIn(ItemStatus.OK, ItemStatus.WARNING);
      QueryStatPoll poll = last(dbm.polls);
      Set<String> keys = new HashSet<>();
      for (QueryStatRow row : poll.rows()) {
        assertThat(keys.add(row.sourceId())).as("one row per digest " + row.sourceId()).isTrue();
        assertThat(row.calls()).isNotNegative();
      }
    }

    /** Runs a setup SQL text (DELIMITER, procedures) as root in the server's mysql client. */
    private void runAsRoot(String sql) throws Exception {
      GenericContainer<?> c = Objects.requireNonNull(db);
      c.copyFileToContainer(
          Transferable.of(sql.getBytes(StandardCharsets.UTF_8)), "/tmp/argos-step.sql");
      Container.ExecResult result =
          c.execInContainer(
              "sh",
              "-c",
              "C=$(command -v mysql || command -v mariadb); \"$C\" --user=root"
                  + " --password=\"$MYSQL_ROOT_PASSWORD\" < /tmp/argos-step.sql > /dev/null;"
                  + " rc=$?; rm -f /tmp/argos-step.sql; exit $rc");
      assertThat(result.getExitCode()).as(scrub(result.getStderr())).isZero();
    }

    void noSecrets() throws Exception {
      Connection r = root();
      // A statement with the monitoring password, as an administrator would run it.
      if (s.is56()) {
        exec(r, "SET PASSWORD FOR 'argos_mon'@'%' = PASSWORD('" + monPassword + "')");
      } else {
        exec(r, "ALTER USER 'argos_mon'@'%' IDENTIFIED BY '" + monPassword + "'");
      }
      exec(r, "SELECT * FROM orders WHERE note = '" + SENTINEL + "'");
      dbm.wanted = t -> true;
      for (String id :
          List.of(
              MysqlQueryMetricsItem.ID,
              MysqlActivityItem.ID,
              MysqlPlansItem.ID,
              MysqlSettingsItem.ID)) {
        collect(id);
      }
      String results = outputs.toString();
      String points = metrics.writes.toString();
      String payloads = dbm.all();
      for (String secret : List.of(monPassword, rootPassword)) {
        assertThat(results).as("results and capabilities").doesNotContain(secret);
        assertThat(points).as("metric points").doesNotContain(secret);
        assertThat(payloads).as("DBM payloads").doesNotContain(secret);
      }
      assertThat(results).doesNotContain(SENTINEL);
      assertThat(points).doesNotContain(SENTINEL);
      assertThat(dbm.settings.toString()).doesNotContain(SENTINEL);
      assertThat(dbm.indexes.toString()).doesNotContain(SENTINEL);
    }

    // ---------------------------------------------------------------- helpers

    private ItemResult collect(String id) throws Exception {
      return collect(id, session());
    }

    private ItemResult collect(String id, SqlSession sql) throws SQLException {
      Instant now = clock.instant();
      CollectionContext ctx =
          new Ctx(target, sql, metrics, dbm, clock, Duration.ofSeconds(30), now.plusSeconds(30));
      ItemResult r = items.get(id).collect(ctx);
      outputs.add(r);
      assertThat(r.reason()).as(id).isNotEqualTo(Reasons.COLLECTION_THROTTLED);
      return r;
    }

    private Connector.Session open() throws Exception {
      return Objects.requireNonNull(connector)
          .open(
              null,
              new TargetSpec(
                  Vendor.MYSQL, "127.0.0.1", port(), null, null, "argos_mon", s.tls(), null, null),
              monPassword,
              s.version());
    }

    private Connector.Session session() throws Exception {
      if (session == null) {
        session = open();
      }
      return session;
    }

    private Connection root() {
      return Objects.requireNonNull(root);
    }

    /** The host port of the server (it changes when the container is started again). */
    private int port() {
      return port > 0 ? port : Objects.requireNonNull(db).getMappedPort(3306);
    }

    Connection connect(String user, String pw, String database) throws SQLException {
      Properties p = new Properties();
      p.setProperty("user", user);
      p.setProperty("password", pw);
      p.setProperty("sslMode", s.tls() == TlsMode.DISABLE ? "DISABLED" : "REQUIRED");
      p.setProperty("allowPublicKeyRetrieval", "true");
      p.setProperty("connectTimeout", "10000");
      p.setProperty("socketTimeout", "120000");
      Connection c =
          Objects.requireNonNull(driver)
              .connect("jdbc:mysql://127.0.0.1:" + port() + "/" + database, p);
      if (c == null) {
        throw new SQLException("driver refused the URL");
      }
      return c;
    }

    private String scrub(String text) {
      return text.replace(monPassword, "****").replace(rootPassword, "****");
    }

    private String statusTable() {
      return s.is56() ? "information_schema.GLOBAL_STATUS" : "performance_schema.global_status";
    }

    private Future<?> async(Connection c, String sql) {
      return pool.submit(
          () -> {
            exec(c, sql);
            return null;
          });
    }

    private static long lockWaits(Connection r) throws SQLException {
      return longOf(
          r, "SELECT COUNT(*) FROM information_schema.INNODB_TRX WHERE trx_state = 'LOCK WAIT'");
    }

    private static long lockDeadlocks(Connection r) throws SQLException {
      return longOf(
          r, "SELECT COUNT FROM information_schema.INNODB_METRICS WHERE NAME = 'lock_deadlocks'");
    }

    private void deadlock() throws Exception {
      Connection x = connect("root", rootPassword, "shop");
      Connection y = connect("root", rootPassword, "shop");
      try {
        x.setAutoCommit(false);
        y.setAutoCommit(false);
        exec(x, "UPDATE accounts SET balance = balance + 1 WHERE id = 1");
        exec(y, "UPDATE accounts SET balance = balance + 1 WHERE id = 2");
        Future<?> fx = async(x, "UPDATE accounts SET balance = balance + 1 WHERE id = 2");
        await(Duration.ofSeconds(30), () -> lockWaits(root()) >= 1);
        List<Integer> codes = new ArrayList<>();
        SQLException ey = refusedBy(y, "UPDATE accounts SET balance = balance + 1 WHERE id = 1");
        if (ey != null) {
          codes.add(ey.getErrorCode());
        }
        try {
          fx.get(30, TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException e) {
          if (e.getCause() instanceof SQLException se) {
            codes.add(se.getErrorCode());
          }
        }
        assertThat(codes).as("one deadlock victim").containsExactly(1213);
      } finally {
        x.rollback();
        y.rollback();
        x.close();
        y.close();
      }
    }

    private String explain(Connection c, String schema, String statement) throws SQLException {
      try (PreparedStatement st = c.prepareStatement("CALL argos.explain_statement(?, ?)")) {
        st.setString(1, schema);
        st.setString(2, statement);
        try (ResultSet rs = st.executeQuery()) {
          assertThat(rs.next()).isTrue();
          return rs.getString(1);
        }
      }
    }

    private @Nullable SQLException explainRefused(Connection c, String schema, String statement) {
      try {
        explain(c, schema, statement);
        return null;
      } catch (SQLException e) {
        return e;
      }
    }

    private static String shorten(String sql) {
      return sql.length() > 80 ? sql.substring(0, 80) + "..." : sql;
    }

    private static String compact(String json) {
      return json.replaceAll("\\s+", "");
    }

    private Digest digest(Connection r, String like) throws SQLException {
      return digest(r, like, "%performance_schema%");
    }

    /** The one digest row of schema shop whose text is LIKE {@code like}, NOT LIKE {@code not}. */
    private Digest digest(Connection r, String like, String not) throws SQLException {
      String sql =
          "SELECT SCHEMA_NAME, DIGEST, COUNT_STAR, SUM_TIMER_WAIT / 1000000000, SUM_ROWS_SENT,"
              + " SUM_ROWS_AFFECTED, SUM_ROWS_EXAMINED, SUM_NO_INDEX_USED, SUM_ERRORS,"
              + " UNIX_TIMESTAMP(FIRST_SEEN) FROM"
              + " performance_schema.events_statements_summary_by_digest WHERE SCHEMA_NAME = 'shop'"
              + " AND DIGEST_TEXT LIKE ? AND DIGEST_TEXT NOT LIKE '%performance_schema%'"
              + " AND DIGEST_TEXT NOT LIKE ?";
      List<Digest> out = new ArrayList<>();
      try (PreparedStatement st = r.prepareStatement(sql)) {
        st.setString(1, like);
        st.setString(2, not);
        try (ResultSet rs = st.executeQuery()) {
          while (rs.next()) {
            out.add(
                new Digest(
                    rs.getString(1),
                    rs.getString(2),
                    rs.getLong(3),
                    rs.getDouble(4),
                    rs.getLong(5),
                    rs.getLong(6),
                    rs.getLong(7),
                    rs.getLong(8),
                    rs.getLong(9),
                    Instant.ofEpochMilli(Math.round(rs.getDouble(10) * 1000))));
          }
        }
      }
      assertThat(out).as("digest " + like).hasSize(1);
      return out.get(0);
    }

    private static QueryStatRow row(QueryStatPoll poll, Digest d) {
      return poll.rows().stream()
          .filter(x -> x.sourceId().equals(d.schema() + ":" + d.digest()))
          .findFirst()
          .orElseThrow(() -> new AssertionError("no row for digest " + d.digest()));
    }

    private static IndexInfo index(IndexSnapshot snap, String table, String name) {
      return snap.indexes().stream()
          .filter(
              i -> i.schema().equals("shop") && i.table().equals(table) && i.index().equals(name))
          .findFirst()
          .orElseThrow(() -> new AssertionError("no index " + table + "." + name));
    }

    private static double value(List<MetricPoint> points, String name) {
      return points.stream()
          .filter(p -> p.name().equals(name))
          .findFirst()
          .orElseThrow(() -> new AssertionError("no point " + name))
          .value();
    }

    private static <T> T last(List<T> list) {
      assertThat(list).isNotEmpty();
      return list.get(list.size() - 1);
    }
  }

  // ------------------------------------------------------------------ JDBC helpers

  static void exec(Connection c, String sql) throws SQLException {
    try (Statement st = c.createStatement()) {
      if (st.execute(sql)) {
        try (ResultSet rs = st.getResultSet()) {
          while (rs.next()) {
            // read the rows: the server counts them as sent
          }
        }
      }
    }
  }

  /** Fails unless {@code e} is an error (the statement was refused). */
  static SQLException refused(@Nullable SQLException e, String what) {
    if (e == null) {
      throw new AssertionError(what + " was not refused");
    }
    return e;
  }

  static @Nullable SQLException refusedBy(Connection c, String sql) {
    try {
      exec(c, sql);
      return null;
    } catch (SQLException e) {
      return e;
    }
  }

  static long longOf(Connection c, String sql) throws SQLException {
    try (Statement st = c.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      assertThat(rs.next()).as(sql).isTrue();
      return rs.getLong(1);
    }
  }

  static @Nullable String stringOf(Connection c, String sql) throws SQLException {
    try (Statement st = c.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getString(1) : null;
    }
  }

  static void await(Duration timeout, Check check) throws Exception {
    long deadline = System.nanoTime() + timeout.toNanos();
    while (!check.ok()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("condition not met within " + timeout);
      }
      Thread.sleep(250);
    }
  }
}
