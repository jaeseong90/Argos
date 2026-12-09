/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.test.soak;

import com.github.dockerjava.api.model.HostConfig;
import io.argos.agent.testing.jvm.ClassHistogram;
import io.argos.agent.testing.jvm.JcmdClient;
import io.argos.server.auth.Role;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.TestUsers;
import io.argos.storage.clickhouse.Account;
import io.argos.test.soak.DbmVerdicts.ServerSample;
import io.argos.test.soak.DbmVerdicts.TargetFacts;
import io.argos.test.soak.DbmVerdicts.TargetSample;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;

/**
 * The Database Monitoring targets of a soak run ({@code --dbm=postgres,mysql}, docs/21 §9, ADR-0011
 * C-306): a PostgreSQL 17 and a MySQL 8.4 container (pinned like the collector tests), each
 * registered through the API with the install SQL of the API run as the superuser and the default
 * items, a small JDBC workload of the runner on each (one connection), and the samples of {@link
 * DbmVerdicts}: the monitoring account's sessions and statement time and the container's CPU time
 * of each target, and the server's Database Monitoring classes in its class histogram.
 *
 * <p>MySQL Connector/J is dev-only (docs/licenses/dev-only.md): the runner loads it from {@code
 * --dbm-driver-dir} (the server's {@code itMysqlDrivers} output) in a class loader of its own and
 * copies the jar into the server's driver directory, as an operator does. No password reaches a log
 * line or the report; the install SQL with the monitoring password lives in the MySQL container for
 * the one command that runs it.
 */
final class DbmSoak implements AutoCloseable {

  static final String POSTGRES_IMAGE =
      "postgres:17-alpine"
          + "@sha256:f9cf3e1f0066f0eb0c48707d864f0ac5941e9ff454a072077d97a4d278d07d73";
  static final String MYSQL_IMAGE =
      "mysql:8.4@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902";

  static final String MONITOR = "argos_monitor";
  static final String APP_USER = "soak_app";
  static final String DATABASE = "shop";
  private static final String POSTGRES_SUPERUSER = "soak_admin";
  private static final long MIB = 1024L * 1024;
  private static final SecureRandom RANDOM = new SecureRandom();

  private final SoakOptions o;
  private final Path dir;
  private final Path samplesFile;
  private final RunFacts f;
  final DbmVerdicts.Results results;
  private final Map<String, Target> targets = new LinkedHashMap<>();
  private final AtomicBoolean running = new AtomicBoolean(true);
  private final List<Thread> workers = new ArrayList<>();
  private volatile Instant windowStart = Instant.now();
  private Driver mysqlDriver;
  private Path mysqlDriverJar;

  /** One target container. */
  private static final class Target {
    final String engine;
    GenericContainer<?> container;
    final String superPassword = password();
    final String monitorPassword = password();
    final String appPassword = password();
    final AtomicLong statements = new AtomicLong();

    Target(String engine) {
      this.engine = engine;
    }
  }

  DbmSoak(SoakOptions options, Path dir, Path out, RunFacts facts) {
    this.o = options;
    this.dir = dir;
    this.samplesFile = out.resolve("dbm-samples.tsv");
    this.f = facts;
    this.results = new DbmVerdicts.Results(options.dbm());
    for (String engine : options.dbm()) {
      targets.put(engine, new Target(engine));
    }
  }

  /** Starts the target containers, their schema and the server's driver directory. */
  void startTargets() throws Exception {
    Files.createDirectories(dir.resolve("drivers"));
    Files.createDirectories(dir.resolve("integrations"));
    Files.writeString(
        samplesFile,
        "ts\tseconds\tkind\tengine\tsessions\tmonitor_ms\tcpu_us\tdbm_bytes\tintegrations_bytes\n",
        StandardCharsets.UTF_8);
    for (Target t : targets.values()) {
      TargetFacts facts = results.facts.get(t.engine);
      try {
        if (t.engine.equals("mysql")) {
          startMysql(t);
        } else {
          startPostgres(t);
        }
        facts.image = t.engine.equals("mysql") ? MYSQL_IMAGE : POSTGRES_IMAGE;
      } catch (Exception e) {
        facts.error = "container start failed: " + e.getClass().getSimpleName();
        SoakRunner.log("DBM " + t.engine + " target did not start: " + e.getClass().getName());
      }
    }
  }

  /** The integrations runner's directories of the server (driver and work). */
  Map<String, String> serverProperties() {
    return Map.of(
        "argos.integrations.driver-dir", dir.resolve("drivers").toAbsolutePath().toString(),
        "argos.integrations.work-dir", dir.resolve("integrations").toAbsolutePath().toString());
  }

  /**
   * Registers every started target through the API as an administrator: the install SQL of {@code
   * GET /api/v1/admin/integrations/install-sql} run as the superuser, {@code POST
   * /api/v1/admin/integrations/targets} with the default items, then waits until the query
   * statistics item reports ok or a warning.
   */
  void register(ServerTestEnvironment env, String baseUrl) {
    TestUsers.TestUser user =
        new TestUsers(env).create(Role.ADMIN, u -> u.mustChangePassword(false));
    ApiTestClient admin = ApiTestClient.of(baseUrl);
    ApiResponse login = admin.login(user.username(), user.password());
    if (login.status() != 200) {
      throw new IllegalStateException("Administrator login failed: " + login.status());
    }
    for (Target t : targets.values()) {
      TargetFacts facts = results.facts.get(t.engine);
      if (t.container == null) {
        continue;
      }
      try {
        install(admin, t);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("vendor", t.engine.equals("mysql") ? "mysql" : "postgresql");
        body.put("name", "soak-" + t.engine);
        body.put("host", t.container.getHost());
        body.put("port", t.container.getMappedPort(port(t)));
        body.put("database", DATABASE);
        body.put("username", MONITOR);
        body.put("password", t.monitorPassword);
        body.put("tls_mode", t.engine.equals("mysql") ? "require" : "disable");
        ApiResponse created = admin.post("/api/v1/admin/integrations/targets", body);
        if (created.status() != 201) {
          facts.error = "target registration answered " + created.status();
          continue;
        }
        facts.entityId = created.json().path("data").path("entity_id").asString();
        String item = t.engine.equals("mysql") ? "mysql_query_metrics" : "pg_query_metrics";
        long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(3);
        String status = "";
        while (System.nanoTime() < deadline) {
          status = itemStatus(admin, facts.entityId, item);
          if (status.equals("ok") || status.equals("warning")) {
            facts.collecting = true;
            break;
          }
          TimeUnit.SECONDS.sleep(2);
        }
        SoakRunner.log(
            "DBM "
                + t.engine
                + " target "
                + facts.entityId
                + (facts.collecting
                    ? " collects (" + item + " " + status + ")"
                    : " not collecting"));
      } catch (Exception e) {
        facts.error = "registration failed: " + e.getClass().getSimpleName();
        SoakRunner.log("DBM " + t.engine + " registration failed: " + e.getClass().getName());
      }
    }
  }

  /** Starts the runner's workload on every started target. */
  void startWorkload() {
    for (Target t : targets.values()) {
      if (t.container == null) {
        continue;
      }
      Thread w = new Thread(() -> workload(t), "soak-dbm-" + t.engine);
      w.setDaemon(true);
      w.start();
      workers.add(w);
    }
  }

  /** The start of the measured window (the samples' seconds count from it). */
  void windowStart(Instant start) {
    windowStart = start;
  }

  /** One sample of every target: sessions, statement time and CPU time. */
  void sampleTargets() {
    Instant now = Instant.now();
    for (Target t : targets.values()) {
      if (t.container == null) {
        continue;
      }
      long sessions = -1;
      double monitorMs = -1;
      try (Connection c = superuser(t);
          Statement st = c.createStatement()) {
        if (t.engine.equals("mysql")) {
          sessions =
              longOf(
                  st,
                  "SELECT COUNT(*) FROM information_schema.PROCESSLIST WHERE USER = '"
                      + MONITOR
                      + "'");
          // SUM_TIMER_WAIT is in picoseconds.
          monitorMs =
              doubleOf(
                      st,
                      "SELECT COALESCE(SUM(SUM_TIMER_WAIT), 0) FROM performance_schema"
                          + ".events_statements_summary_by_user_by_event_name WHERE USER = '"
                          + MONITOR
                          + "'")
                  / 1e9;
        } else {
          sessions =
              longOf(st, "SELECT count(*) FROM pg_stat_activity WHERE usename = '" + MONITOR + "'");
          monitorMs =
              doubleOf(
                  st,
                  "SELECT coalesce(sum(s.total_exec_time + s.total_plan_time), 0)"
                      + " FROM pg_stat_statements s JOIN pg_roles r ON r.oid = s.userid"
                      + " WHERE r.rolname = '"
                      + MONITOR
                      + "'");
        }
      } catch (SQLException e) {
        f.note("DBM " + t.engine + " sample failed: " + e.getClass().getSimpleName());
      }
      long cpu = containerCpuMicros(t);
      TargetSample s = new TargetSample(seconds(now), t.engine, sessions, monitorMs, cpu);
      results.add(s);
      append(
          now,
          s.seconds(),
          "target",
          t.engine,
          sessions,
          monitorMs < 0 ? "-1" : String.format(Locale.ROOT, "%.3f", monitorMs),
          cpu,
          -1,
          -1);
    }
  }

  /** One class histogram of the server (a full GC). */
  void sampleServer(long pid) {
    Instant now = Instant.now();
    String exe =
        System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")
            ? "jcmd.exe"
            : "jcmd";
    try {
      ClassHistogram h =
          new JcmdClient(Paths.get(System.getProperty("java.home"), "bin", exe), pid)
              .classHistogram();
      ServerSample s =
          new ServerSample(
              seconds(now),
              h.bytesOf("io.argos.server.dbm."),
              h.bytesOf("io.argos.server.integrations."));
      results.add(s);
      append(now, s.seconds(), "server", "", -1, "-1", -1, s.dbmBytes(), s.integrationsBytes());
    } catch (RuntimeException e) {
      f.note("DBM server histogram failed: " + e.getClass().getSimpleName());
    }
  }

  /** End facts: workload statements and the stored query statistics rows of every target. */
  void finish(ServerTestEnvironment env) {
    for (Target t : targets.values()) {
      TargetFacts facts = results.facts.get(t.engine);
      facts.workloadStatements = t.statements.get();
      if (facts.entityId == null) {
        continue;
      }
      try {
        facts.storedRows =
            env.clickHouse(Account.MIGRATOR)
                .scalarLong(
                    "SELECT count() FROM argos.dbm_query_stat WHERE entity_id = "
                        + Long.toUnsignedString(Long.parseUnsignedLong(facts.entityId)));
      } catch (RuntimeException e) {
        f.note("DBM " + t.engine + " stored rows could not be read: " + e.getMessage());
      }
    }
  }

  @Override
  public void close() {
    running.set(false);
    for (Thread w : workers) {
      try {
        w.join(TimeUnit.SECONDS.toMillis(15));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    for (Target t : targets.values()) {
      if (t.container != null) {
        try {
          t.container.stop();
        } catch (RuntimeException e) {
          SoakRunner.log("DBM " + t.engine + " container stop failed: " + e);
        }
      }
    }
  }

  // --- targets -------------------------------------------------------------------------------

  private void startPostgres(Target t) throws Exception {
    GenericContainer<?> c =
        new GenericContainer<>(DockerImageName.parse(POSTGRES_IMAGE))
            .withExposedPorts(5432)
            .withEnv("POSTGRES_USER", POSTGRES_SUPERUSER)
            .withEnv("POSTGRES_PASSWORD", t.superPassword)
            .withEnv("POSTGRES_DB", DATABASE)
            .withCommand(
                "postgres",
                "-c",
                "shared_preload_libraries=pg_stat_statements",
                "-c",
                "track_activity_query_size=4096")
            .withLabel(ServerTestEnvironment.CONTAINER_LABEL, "soak-dbm-postgres")
            .withCreateContainerCmdModifier(cmd -> limit(cmd.getHostConfig(), 512 * MIB))
            .waitingFor(
                Wait.forLogMessage(".*database system is ready to accept connections.*", 2)
                    .withStartupTimeout(Duration.ofMinutes(3)));
    t.container = c;
    c.start();
    try (Connection conn = superuser(t);
        Statement st = conn.createStatement()) {
      st.execute("CREATE ROLE " + APP_USER + " LOGIN PASSWORD '" + t.appPassword + "'");
      st.execute(
          "CREATE TABLE orders (id bigserial PRIMARY KEY, customer integer NOT NULL,"
              + " note text NOT NULL, created_at timestamptz NOT NULL DEFAULT now())");
      st.execute(
          "INSERT INTO orders (customer, note) SELECT g % 500, 'note-' || g"
              + " FROM generate_series(1, 20000) g");
      st.execute("CREATE INDEX orders_customer ON orders (customer)");
      st.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON orders TO " + APP_USER);
      st.execute("GRANT USAGE ON SEQUENCE orders_id_seq TO " + APP_USER);
      st.execute("ANALYZE orders");
    }
    SoakRunner.log("DBM postgres target " + c.getHost() + ":" + c.getMappedPort(5432));
  }

  private void startMysql(Target t) throws Exception {
    mysqlDriver = mysqlDriver();
    GenericContainer<?> c =
        new GenericContainer<>(DockerImageName.parse(MYSQL_IMAGE))
            .withExposedPorts(3306)
            .withEnv("MYSQL_ROOT_PASSWORD", t.superPassword)
            .withLabel(ServerTestEnvironment.CONTAINER_LABEL, "soak-dbm-mysql")
            .withCreateContainerCmdModifier(cmd -> limit(cmd.getHostConfig(), 1024 * MIB))
            .waitingFor(
                Wait.forLogMessage(".*port: 3306.*", 1).withStartupTimeout(Duration.ofMinutes(5)));
    t.container = c;
    c.start();
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
    while (true) {
      try (Connection probe = superuser(t)) {
        if (probe.isValid(5)) {
          break;
        }
      } catch (SQLException e) {
        if (System.nanoTime() > deadline) {
          throw e;
        }
      }
      TimeUnit.SECONDS.sleep(2);
    }
    try (Connection conn = superuser(t);
        Statement st = conn.createStatement()) {
      st.execute("CREATE DATABASE " + DATABASE);
      st.execute(
          "CREATE TABLE shop.orders (id BIGINT PRIMARY KEY AUTO_INCREMENT,"
              + " customer INT NOT NULL, note VARCHAR(200) NOT NULL,"
              + " created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,"
              + " KEY orders_customer (customer)) ENGINE=InnoDB");
      st.execute("INSERT INTO shop.orders (customer, note) VALUES (0, 'seed')");
      for (int i = 0; i < 14; i++) {
        st.execute(
            "INSERT INTO shop.orders (customer, note)"
                + " SELECT (id * 7 + 3) % 500, note FROM shop.orders");
      }
      st.execute("CREATE USER '" + APP_USER + "'@'%' IDENTIFIED BY '" + t.appPassword + "'");
      st.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON shop.* TO '" + APP_USER + "'@'%'");
      st.execute("ANALYZE TABLE shop.orders");
    }
    Files.copy(
        mysqlDriverJar,
        dir.resolve("drivers").resolve(mysqlDriverJar.getFileName()),
        StandardCopyOption.REPLACE_EXISTING);
    SoakRunner.log("DBM mysql target " + c.getHost() + ":" + c.getMappedPort(3306));
  }

  private static void limit(HostConfig host, long bytes) {
    if (host != null) {
      host.withMemory(bytes).withMemorySwap(bytes);
    }
  }

  /** Connector/J 9 of the driver directory, in a class loader of its own (dev-only). */
  private Driver mysqlDriver() throws Exception {
    Path driverDir = Objects.requireNonNull(o.dbmDriverDir(), "--dbm-driver-dir");
    Path jar = null;
    try (DirectoryStream<Path> jars =
        Files.newDirectoryStream(driverDir, "mysql-connector-j-9*.jar")) {
      for (Path p : jars) {
        jar = p;
      }
    }
    if (jar == null) {
      throw new IllegalStateException("No mysql-connector-j-9*.jar in " + driverDir);
    }
    mysqlDriverJar = jar;
    URLClassLoader loader =
        new URLClassLoader(new URL[] {jar.toUri().toURL()}, ClassLoader.getPlatformClassLoader());
    return (Driver)
        loader.loadClass("com.mysql.cj.jdbc.Driver").getDeclaredConstructor().newInstance();
  }

  /** The install SQL of the API, run as the superuser (the {@code <password>} placeholder set). */
  private void install(ApiTestClient admin, Target t) throws Exception {
    boolean mysql = t.engine.equals("mysql");
    ApiResponse r =
        admin.get(
            "/api/v1/admin/integrations/install-sql?vendor="
                + (mysql ? "mysql&version=8.4" : "postgresql&version=17")
                + "&username="
                + MONITOR
                + "&databases="
                + DATABASE);
    if (r.status() != 200) {
      throw new IllegalStateException("install-sql answered " + r.status());
    }
    JsonNode steps = r.json().path("data").path("steps");
    if (mysql) {
      StringBuilder sql = new StringBuilder();
      for (JsonNode step : steps) {
        sql.append(step.path("sql").asString().replace("<password>", t.monitorPassword))
            .append('\n');
      }
      t.container.copyFileToContainer(
          Transferable.of(sql.toString().getBytes(StandardCharsets.UTF_8)),
          "/tmp/argos-install.sql");
      Container.ExecResult result =
          t.container.execInContainer(
              "sh",
              "-c",
              "mysql --user=root --password=\"$MYSQL_ROOT_PASSWORD\" < /tmp/argos-install.sql"
                  + " > /dev/null 2>&1; rc=$?; rm -f /tmp/argos-install.sql; exit $rc");
      if (result.getExitCode() != 0) {
        throw new IllegalStateException("MySQL install SQL exit code " + result.getExitCode());
      }
      return;
    }
    for (JsonNode step : steps) {
      String db = step.path("database").isString() ? step.path("database").asString() : DATABASE;
      try (Connection c =
              DriverManager.getConnection(postgresUrl(t, db), POSTGRES_SUPERUSER, t.superPassword);
          Statement st = c.createStatement()) {
        st.execute(step.path("sql").asString().replace("<password>", t.monitorPassword));
      }
    }
  }

  private static String itemStatus(ApiTestClient admin, String entityId, String item) {
    ApiResponse r = admin.get("/api/v1/databases/" + entityId + "/monitoring");
    if (r.status() != 200) {
      return "";
    }
    for (JsonNode instance : r.json().path("data").path("instances")) {
      for (JsonNode i : instance.path("items")) {
        if (item.equals(i.path("item").asString())) {
          return i.path("status").asString();
        }
      }
    }
    return "";
  }

  // --- workload ------------------------------------------------------------------------------

  /**
   * The runner's application on a target: one connection, a prepared lookup, an update and an
   * insert every 100 ms, an aggregate every second, the oldest 100 rows deleted every 10 seconds
   * (the table stays near its size). Reconnects after an error.
   */
  private void workload(Target t) {
    boolean mysql = t.engine.equals("mysql");
    boolean noted = false;
    while (running.get()) {
      try (Connection c = app(t);
          PreparedStatement lookup =
              c.prepareStatement("SELECT id, note FROM orders WHERE customer = ? LIMIT 20");
          PreparedStatement update = c.prepareStatement("UPDATE orders SET note = ? WHERE id = ?");
          PreparedStatement insert =
              c.prepareStatement("INSERT INTO orders (customer, note) VALUES (?, ?)");
          Statement st = c.createStatement()) {
        for (long i = 0; running.get(); i++) {
          lookup.setInt(1, (int) (i % 500));
          try (ResultSet rs = lookup.executeQuery()) {
            while (rs.next()) {
              rs.getLong(1);
            }
          }
          update.setString(1, "n" + (i % 1000));
          update.setLong(2, 1 + i % 10_000);
          update.executeUpdate();
          insert.setInt(1, (int) (i % 500));
          insert.setString(2, "w" + (i % 1000));
          insert.executeUpdate();
          long n = 3;
          if (i % 10 == 0) {
            try (ResultSet rs =
                st.executeQuery(
                    "SELECT customer, count(*) FROM orders GROUP BY customer"
                        + " ORDER BY 2 DESC LIMIT 5")) {
              while (rs.next()) {
                rs.getLong(2);
              }
            }
            n++;
          }
          if (i % 100 == 99) {
            st.executeUpdate(
                mysql
                    ? "DELETE FROM orders ORDER BY id LIMIT 100"
                    : "DELETE FROM orders WHERE id IN (SELECT id FROM orders ORDER BY id LIMIT 100)");
            n++;
          }
          t.statements.addAndGet(n);
          TimeUnit.MILLISECONDS.sleep(100);
        }
      } catch (SQLException e) {
        if (!noted && running.get()) {
          f.note("DBM " + t.engine + " workload error: " + e.getClass().getSimpleName());
          noted = true;
        }
        sleepQuietly(1_000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  // --- connections ---------------------------------------------------------------------------

  private Connection superuser(Target t) throws SQLException {
    if (t.engine.equals("mysql")) {
      return mysql(t, "root", t.superPassword, "");
    }
    return DriverManager.getConnection(
        postgresUrl(t, DATABASE), POSTGRES_SUPERUSER, t.superPassword);
  }

  private Connection app(Target t) throws SQLException {
    if (t.engine.equals("mysql")) {
      return mysql(t, APP_USER, t.appPassword, DATABASE);
    }
    return DriverManager.getConnection(postgresUrl(t, DATABASE), APP_USER, t.appPassword);
  }

  private Connection mysql(Target t, String user, String pw, String database) throws SQLException {
    Properties p = new Properties();
    p.setProperty("user", user);
    p.setProperty("password", pw);
    p.setProperty("sslMode", "REQUIRED");
    p.setProperty("allowPublicKeyRetrieval", "true");
    p.setProperty("connectTimeout", "10000");
    p.setProperty("socketTimeout", "60000");
    Connection c =
        Objects.requireNonNull(mysqlDriver)
            .connect(
                "jdbc:mysql://"
                    + t.container.getHost()
                    + ":"
                    + t.container.getMappedPort(3306)
                    + "/"
                    + database,
                p);
    if (c == null) {
      throw new SQLException("MySQL driver refused the URL");
    }
    return c;
  }

  private static String postgresUrl(Target t, String db) {
    return "jdbc:postgresql://"
        + t.container.getHost()
        + ":"
        + t.container.getMappedPort(5432)
        + "/"
        + db;
  }

  private static int port(Target t) {
    return t.engine.equals("mysql") ? 3306 : 5432;
  }

  // --- probes and output ---------------------------------------------------------------------

  /** cgroup v2 {@code cpu.stat} usage_usec, else cgroup v1 {@code cpuacct.usage}; -1 if neither. */
  private static long containerCpuMicros(Target t) {
    try {
      Container.ExecResult v2 = t.container.execInContainer("cat", "/sys/fs/cgroup/cpu.stat");
      if (v2.getExitCode() == 0) {
        for (String line : v2.getStdout().lines().toList()) {
          if (line.startsWith("usage_usec ")) {
            return Long.parseLong(line.substring("usage_usec ".length()).strip());
          }
        }
      }
      Container.ExecResult v1 =
          t.container.execInContainer("cat", "/sys/fs/cgroup/cpuacct/cpuacct.usage");
      if (v1.getExitCode() == 0) {
        return Long.parseLong(v1.getStdout().strip()) / 1000;
      }
    } catch (IOException | RuntimeException e) {
      return -1;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    return -1;
  }

  private double seconds(Instant now) {
    return Duration.between(windowStart, now).toMillis() / 1000.0;
  }

  private synchronized void append(
      Instant ts,
      double seconds,
      String kind,
      String engine,
      long sessions,
      String monitorMs,
      long cpu,
      long dbmBytes,
      long integrationsBytes) {
    String line =
        String.join(
                "\t",
                ts.toString(),
                String.format(Locale.ROOT, "%.1f", seconds),
                kind,
                engine,
                Long.toString(sessions),
                monitorMs,
                Long.toString(cpu),
                Long.toString(dbmBytes),
                Long.toString(integrationsBytes))
            + "\n";
    try {
      Files.writeString(samplesFile, line, StandardCharsets.UTF_8, StandardOpenOption.APPEND);
    } catch (IOException e) {
      f.note("dbm-samples.tsv could not be written: " + e.getMessage());
    }
  }

  private static long longOf(Statement st, String sql) throws SQLException {
    try (ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : -1;
    }
  }

  private static double doubleOf(Statement st, String sql) throws SQLException {
    try (ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getDouble(1) : -1;
    }
  }

  private static void sleepQuietly(long millis) {
    try {
      TimeUnit.MILLISECONDS.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static String password() {
    String alphabet = "abcdefghijkmnopqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    StringBuilder out = new StringBuilder("Sk9");
    for (int i = 0; i < 24; i++) {
      out.append(alphabet.charAt(RANDOM.nextInt(alphabet.length())));
    }
    return out.toString();
  }
}
