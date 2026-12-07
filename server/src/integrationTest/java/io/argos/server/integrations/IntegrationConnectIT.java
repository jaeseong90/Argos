/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import io.argos.server.integrations.jdbc.DriverRegistry;
import io.argos.server.integrations.jdbc.DriverSupport;
import io.argos.server.integrations.jdbc.TrustFiles;
import io.argos.server.integrations.runner.ConnectionTester;
import io.argos.server.integrations.runner.Connector;
import io.argos.server.integrations.runner.JdbcConnector;
import io.argos.server.integrations.spi.FixedSql;
import io.argos.server.testing.PostgresImage;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * T-SV-146: connection tests against real databases (ADR-0011 C-295 (4), SEC-100): PostgreSQL 16
 * (the server's pinned image) and SQL Server 2022 (the image the agent JDBC suite pins), each with
 * a monitoring account of a random password. Success with the server version, the driver and its
 * support, and the session limits in force; failures with their reason codes: wrong password,
 * unreachable port, unknown host, TLS verification failure, no TLS on the server, and a MySQL or
 * Oracle driver missing from the driver directory. No password appears in a result.
 */
@Tag("integration")
@Tag("req:C-295")
@Tag("req:SEC-100")
class IntegrationConnectIT {

  /** mcr.microsoft.com/mssql/server:2022-latest, Developer edition (dev-only.md), as WO-13 pins. */
  static final String MSSQL_IMAGE =
      "mcr.microsoft.com/mssql/server:2022-latest"
          + "@sha256:cf8f0ab2ebe61feec2eed2629061a07d247f791c2a8ddda74a4ac9f06a291718";

  private static final FixedSql SETTINGS_PG =
      FixedSql.of(
          "SELECT current_setting('default_transaction_read_only'),"
              + " current_setting('statement_timeout') || ' ' || current_setting('lock_timeout')"
              + " || ' ' || current_setting('application_name')");
  private static final FixedSql SETTINGS_MSSQL =
      FixedSql.of("SELECT CAST(@@LOCK_TIMEOUT AS NVARCHAR(16)), APP_NAME()");

  private static final SecureRandom RANDOM = new SecureRandom();

  private static PostgreSQLContainer pg;
  private static GenericContainer<?> mssql;
  private static String pgPassword;
  private static String mssqlPassword;
  private static Path work;
  private static DriverRegistry drivers;
  private static JdbcConnector connector;
  private static ConnectionTester tester;

  @BeforeAll
  static void start() throws Exception {
    work = Files.createTempDirectory("argos-integrations-it");
    drivers =
        new DriverRegistry(
            work.resolve("drivers"),
            Clock.systemUTC(),
            IntegrationConnectIT.class.getClassLoader());
    connector = new JdbcConnector(drivers, new TrustFiles(work.resolve("work")), Clock.systemUTC());
    tester = new ConnectionTester(connector, Clock.systemUTC());

    pgPassword = password();
    pg =
        new PostgreSQLContainer(
                DockerImageName.parse(PostgresImage.bundled().image())
                    .asCompatibleSubstituteFor("postgres"))
            .withPassword(password())
            .withLabel("argos.it", "integrations");
    pg.start();
    try (Connection c =
            DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
        Statement st = c.createStatement()) {
      // A monitoring account without superuser (managed services have none).
      st.execute("CREATE ROLE argos_mon LOGIN PASSWORD '" + pgPassword + "'");
      st.execute("GRANT pg_monitor TO argos_mon");
    }

    mssqlPassword = password();
    mssql =
        new GenericContainer<>(DockerImageName.parse(MSSQL_IMAGE))
            .withExposedPorts(1433)
            .withLabel("argos.it", "integrations")
            .withEnv("ACCEPT_EULA", "Y")
            .withEnv("MSSQL_PID", "Developer")
            .withEnv("MSSQL_SA_PASSWORD", mssqlPassword)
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
                    .withStartupTimeout(Duration.ofMinutes(4)));
    mssql.start();
    waitForMssqlLogin();
  }

  @AfterAll
  static void stop() throws IOException {
    if (drivers != null) {
      drivers.close();
    }
    if (pg != null) {
      pg.stop();
    }
    if (mssql != null) {
      mssql.stop();
    }
  }

  private static String password() {
    String alphabet = "abcdefghijkmnopqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    StringBuilder out = new StringBuilder("Ar9");
    for (int i = 0; i < 24; i++) {
      out.append(alphabet.charAt(RANDOM.nextInt(alphabet.length())));
    }
    return out.toString();
  }

  /**
   * SQL Server logs "ready" before the logins work; the image's sqlcmd reads the password itself.
   */
  private static void waitForMssqlLogin() throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos();
    while (true) {
      Container.ExecResult r =
          mssql.execInContainer(
              "/bin/bash",
              "-c",
              "SQLCMDPASSWORD=\"$MSSQL_SA_PASSWORD\" exec /opt/mssql-tools18/bin/sqlcmd -C -S"
                  + " localhost -U sa -b -Q \"SELECT 1\"");
      if (r.getExitCode() == 0) {
        return;
      }
      if (System.nanoTime() > deadline) {
        throw new IllegalStateException("SQL Server logins did not start");
      }
      Thread.sleep(2000);
    }
  }

  private static TargetSpec pgSpec(String host, int port, TlsMode tls) {
    return new TargetSpec(Vendor.POSTGRESQL, host, port, null, null, "argos_mon", tls, null, null);
  }

  private static TargetSpec mssqlSpec(TlsMode tls) {
    return new TargetSpec(
        Vendor.SQLSERVER,
        "127.0.0.1",
        mssql.getMappedPort(1433),
        null,
        "master",
        "sa",
        tls,
        null,
        null);
  }

  private static void noPassword(ConnectionTester.Report r, String password) {
    assertThat(r.toString()).doesNotContain(password);
    assertThat(String.valueOf(r.detail())).doesNotContain(password);
  }

  @Test
  @DisplayName(
      "T-SV-146a PostgreSQL 16: connected without superuser, version 16, shipped driver"
          + " supported, read-only session with statement and lock timeouts and the program name")
  void postgresSuccess() throws Exception {
    TargetSpec spec = pgSpec("127.0.0.1", pg.getMappedPort(5432), TlsMode.DISABLE);
    ConnectionTester.Report r = tester.test(spec, pgPassword, Placement.SELF_HOSTED, null);
    assertThat(r.status()).isEqualTo(ConnectionTester.StepStatus.OK);
    assertThat(r.serverVersion()).startsWith("16.");
    assertThat(r.serverVersionText()).startsWith("PostgreSQL 16");
    assertThat(r.driverId()).isEqualTo("shipped");
    assertThat(r.driverVersion()).startsWith("42.");
    assertThat(r.driverSupport()).isEqualTo(DriverSupport.Support.SUPPORTED);
    assertThat(r.refusedSettings()).isEmpty();
    assertThat(r.unsupportedSettings()).isEmpty();
    noPassword(r, pgPassword);
    try (Connector.Session s = connector.open(null, spec, pgPassword, null)) {
      List<String> row = s.query(SETTINGS_PG, 1, rs -> rs.getString(1) + " " + rs.getString(2));
      assertThat(row).containsExactly("on 5s 100ms argos-dbm");
    }
  }

  @Test
  @DisplayName(
      "T-SV-146b PostgreSQL failures: wrong password auth_failed, closed port connect_refused,"
          + " unknown host dns_failed, verify_full against a server without TLS tls_unsupported")
  void postgresFailures() throws Exception {
    int port = pg.getMappedPort(5432);
    String wrong = password();
    ConnectionTester.Report auth =
        tester.test(pgSpec("127.0.0.1", port, TlsMode.DISABLE), wrong, Placement.SELF_HOSTED, null);
    assertThat(auth.status()).isEqualTo(ConnectionTester.StepStatus.FAILED);
    assertThat(auth.reason()).isEqualTo(Reasons.AUTH_FAILED);
    assertThat(auth.hint()).isNotBlank();
    noPassword(auth, wrong);

    int closed;
    try (ServerSocket s = new ServerSocket(0)) {
      closed = s.getLocalPort();
    }
    ConnectionTester.Report refused =
        tester.test(
            pgSpec("127.0.0.1", closed, TlsMode.DISABLE), pgPassword, Placement.SELF_HOSTED, null);
    assertThat(refused.reason()).isEqualTo(Reasons.CONNECT_REFUSED);

    ConnectionTester.Report dns =
        tester.test(
            pgSpec("argos-no-such-host.invalid", 5432, TlsMode.DISABLE),
            pgPassword,
            Placement.SELF_HOSTED,
            null);
    assertThat(dns.reason()).isEqualTo(Reasons.DNS_FAILED);

    ConnectionTester.Report tls =
        tester.test(
            pgSpec("127.0.0.1", port, TlsMode.VERIFY_FULL),
            pgPassword,
            Placement.SELF_HOSTED,
            null);
    assertThat(tls.reason()).isEqualTo(Reasons.TLS_UNSUPPORTED);
    noPassword(tls, pgPassword);
  }

  @Test
  @DisplayName(
      "T-SV-146c SQL Server 2022: TLS without verification connects (self-signed certificate),"
          + " version 16, shipped mssql-jdbc supported, lock timeout and program name in force")
  void sqlServerSuccess() throws Exception {
    ConnectionTester.Report r =
        tester.test(mssqlSpec(TlsMode.REQUIRE), mssqlPassword, Placement.SELF_HOSTED, null);
    assertThat(r.status()).isEqualTo(ConnectionTester.StepStatus.OK);
    assertThat(r.serverVersion()).isEqualTo("16.0");
    assertThat(r.driverId()).isEqualTo("shipped");
    assertThat(r.driverVersion()).startsWith("13.");
    assertThat(r.driverSupport()).isEqualTo(DriverSupport.Support.SUPPORTED);
    noPassword(r, mssqlPassword);
    try (Connector.Session s =
        connector.open(null, mssqlSpec(TlsMode.REQUIRE), mssqlPassword, null)) {
      assertThat(s.query(SETTINGS_MSSQL, 1, rs -> rs.getString(1) + " " + rs.getString(2)))
          .containsExactly("1000 argos-dbm");
    }
  }

  @Test
  @DisplayName(
      "T-SV-146d SQL Server failures: verify_full against its self-signed certificate"
          + " tls_verification_failed, wrong password auth_failed")
  void sqlServerFailures() {
    ConnectionTester.Report tls =
        tester.test(mssqlSpec(TlsMode.VERIFY_FULL), mssqlPassword, Placement.SELF_HOSTED, null);
    assertThat(tls.status()).isEqualTo(ConnectionTester.StepStatus.FAILED);
    assertThat(tls.reason()).isEqualTo(Reasons.TLS_VERIFICATION_FAILED);
    noPassword(tls, mssqlPassword);
    String wrong = password();
    ConnectionTester.Report auth =
        tester.test(mssqlSpec(TlsMode.REQUIRE), wrong, Placement.SELF_HOSTED, null);
    assertThat(auth.reason()).isEqualTo(Reasons.AUTH_FAILED);
    noPassword(auth, wrong);
  }

  @Test
  @DisplayName(
      "T-SV-146e MySQL and Oracle without a jar in the driver directory: driver_missing at the"
          + " driver step, nothing connected")
  void missingDrivers() {
    ConnectionTester.Report mysql =
        tester.test(
            new TargetSpec(
                Vendor.MYSQL,
                "127.0.0.1",
                3306,
                null,
                null,
                "mon",
                TlsMode.VERIFY_FULL,
                null,
                null),
            "pw-unused",
            Placement.SELF_HOSTED,
            null);
    assertThat(mysql.reason()).isEqualTo(Reasons.DRIVER_MISSING);
    assertThat(mysql.steps().get(0).status()).isEqualTo(ConnectionTester.StepStatus.FAILED);
    ConnectionTester.Report oracle =
        tester.test(
            new TargetSpec(
                Vendor.ORACLE,
                "127.0.0.1",
                2484,
                "ORCL",
                null,
                "mon",
                TlsMode.VERIFY_FULL,
                null,
                null),
            "pw-unused",
            new Placement(Variant.AWS_RDS, "us-east-1", null, null, null),
            null);
    assertThat(oracle.reason()).isEqualTo(Reasons.DRIVER_MISSING);
    assertThat(drivers.scan(true).directoryState()).isEqualTo("missing");
    assertThatThrownBy(() -> drivers.select(Vendor.ORACLE, null, "19.0"))
        .isInstanceOf(DriverRegistry.DriverUnavailableException.class);
  }
}
