/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import io.argos.server.integrations.TargetSpec;
import io.argos.server.integrations.TlsMode;
import io.argos.server.integrations.collectors.DbmCollectorHarness.JumpClock;
import io.argos.server.integrations.collectors.DbmCollectorHarness.RecordingDbm;
import io.argos.server.integrations.collectors.DbmCollectorHarness.RecordingMetrics;
import io.argos.server.integrations.collectors.DbmCollectorHarness.Run;
import io.argos.server.integrations.collectors.oracle.OracleItems;
import io.argos.server.integrations.collectors.oracle.OracleShared;
import io.argos.server.integrations.collectors.sqlserver.SqlServerItems;
import io.argos.server.integrations.collectors.sqlserver.SqlServerShared;
import io.argos.server.integrations.jdbc.DriverRegistry;
import io.argos.server.integrations.jdbc.TrustFiles;
import io.argos.server.integrations.runner.Connector;
import io.argos.server.integrations.runner.JdbcConnector;
import io.argos.server.integrations.spi.CollectionItem;
import io.argos.server.integrations.spi.ItemStatus;
import io.argos.server.integrations.spi.TargetInfo;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The SQL Server and Oracle collectors against a real server a person names (ADR-0011 C-306): the
 * versions without a container image (SQL Server 2012 to 2016, Oracle 19c) and managed services
 * (Amazon RDS). Read-only: the monitoring account must exist already (the setup SQL run by a DBA);
 * the test only connects with it, checks every item and collects twice. Skipped with the reason
 * when the variables are not set; results are kept in the operations records, not in the public
 * repository.
 *
 * <ul>
 *   <li>{@code ARGOS_TEST_MSSQL_URL} ({@code jdbc:sqlserver://host:port;databaseName=db}), {@code
 *       ARGOS_TEST_MSSQL_USER}, {@code ARGOS_TEST_MSSQL_PASSWORD}, optional {@code
 *       ARGOS_TEST_MSSQL_TLS} ({@code require} by default).
 *   <li>{@code ARGOS_TEST_ORACLE_URL} ({@code jdbc:oracle:thin:@//host:port/service}), {@code
 *       ARGOS_TEST_ORACLE_USER}, {@code ARGOS_TEST_ORACLE_PASSWORD}, optional {@code
 *       ARGOS_TEST_ORACLE_TLS} ({@code disable} by default; {@code native_encryption}); the driver
 *       from the Gradle driver directory (ojdbc11).
 * </ul>
 */
@Tag("integration")
@Tag("req:C-306")
class DbmExternalTargetsIT {

  private static final Pattern MSSQL_URL =
      Pattern.compile("jdbc:sqlserver://([^:;/]+)(?::(\\d+))?(?:;.*?databaseName=([^;]+))?.*");
  private static final Pattern ORACLE_URL =
      Pattern.compile("jdbc:oracle:thin:@(?://)?([^:/]+):(\\d+)/([^?]+).*");

  @Test
  @DisplayName(
      "T-SV-268 SQL Server 2012 to 2016 or RDS named in ARGOS_TEST_MSSQL_*: every item checked"
          + " and collected twice with the existing monitoring login, no failure, no password in"
          + " any result (a person runs it)")
  void sqlServer() throws Exception {
    String url = System.getenv("ARGOS_TEST_MSSQL_URL");
    Assumptions.assumeTrue(
        url != null && !url.isBlank(), "ARGOS_TEST_MSSQL_URL is not set (no external server)");
    Matcher m = MSSQL_URL.matcher(url);
    assertThat(m.matches()).as("ARGOS_TEST_MSSQL_URL format").isTrue();
    TargetSpec spec =
        new TargetSpec(
            Vendor.SQLSERVER,
            m.group(1),
            m.group(2) == null ? 1433 : Integer.parseInt(m.group(2)),
            null,
            m.group(3),
            env("ARGOS_TEST_MSSQL_USER"),
            tls("ARGOS_TEST_MSSQL_TLS", TlsMode.REQUIRE),
            null,
            null);
    JumpClock clock = new JumpClock();
    check(
        "mssql",
        spec,
        env("ARGOS_TEST_MSSQL_PASSWORD"),
        SqlServerItems.all(new SqlServerShared(clock)),
        clock,
        null);
  }

  @Test
  @DisplayName(
      "T-SV-278 Oracle 19c or RDS for Oracle named in ARGOS_TEST_ORACLE_*: every item checked"
          + " and collected twice with the existing monitoring account, no failure, no password"
          + " in any result (a person runs it)")
  void oracle() throws Exception {
    String url = System.getenv("ARGOS_TEST_ORACLE_URL");
    Assumptions.assumeTrue(
        url != null && !url.isBlank(), "ARGOS_TEST_ORACLE_URL is not set (no external database)");
    Matcher m = ORACLE_URL.matcher(url);
    assertThat(m.matches()).as("ARGOS_TEST_ORACLE_URL format").isTrue();
    TargetSpec spec =
        new TargetSpec(
            Vendor.ORACLE,
            m.group(1),
            Integer.parseInt(m.group(2)),
            m.group(3),
            null,
            env("ARGOS_TEST_ORACLE_USER"),
            tls("ARGOS_TEST_ORACLE_TLS", TlsMode.DISABLE),
            null,
            null);
    JumpClock clock = new JumpClock();
    check(
        "oracle",
        spec,
        env("ARGOS_TEST_ORACLE_PASSWORD"),
        OracleItems.all(new OracleShared(clock)),
        clock,
        Path.of(System.getProperty("argos.test.oracleDriverDir", "missing")));
  }

  private static void check(
      String label,
      TargetSpec spec,
      String password,
      List<CollectionItem> items,
      JumpClock clock,
      Path driverSource)
      throws Exception {
    Path work = Files.createTempDirectory("argos-dbm-external-it");
    Path drivers = Files.createDirectories(work.resolve("drivers"));
    if (driverSource != null) {
      try (DirectoryStream<Path> s = Files.newDirectoryStream(driverSource, "*.jar")) {
        for (Path jar : s) {
          Files.copy(jar, drivers.resolve(jar.getFileName().toString()));
        }
      }
    }
    DbmCollectorHarness.OUTPUTS.clear();
    RecordingDbm rec = new RecordingDbm();
    RecordingMetrics metrics = new RecordingMetrics();
    TargetInfo target =
        new TargetInfo(
            UUID.randomUUID(),
            label + "-external",
            spec.vendor(),
            spec.entityId(),
            spec.identityKey(),
            spec.database());
    List<String> failed = new ArrayList<>();
    String logged;
    try (DriverRegistry registry =
            new DriverRegistry(
                drivers, Clock.systemUTC(), DbmExternalTargetsIT.class.getClassLoader());
        DbmCollectorHarness.LogCapture log = DbmCollectorHarness.captureLog()) {
      JdbcConnector connector =
          new JdbcConnector(registry, new TrustFiles(work.resolve("work")), Clock.systemUTC());
      try (Connector.Session session = connector.open(target.id(), spec, password, null)) {
        for (int round = 0; round < 2; round++) {
          for (CollectionItem item : items) {
            clock.jump(Duration.ofMinutes(6));
            Run r = DbmCollectorHarness.run(item, session, target, metrics, rec, clock);
            System.out.println(
                "[c306-"
                    + label
                    + "-external] "
                    + item.id()
                    + " "
                    + r.capability().state()
                    + " "
                    + r.result().status()
                    + " "
                    + r.result().reason());
            if (r.result().status() == ItemStatus.CRITICAL) {
              failed.add(item.id() + ": " + r.result());
            }
          }
        }
      }
      logged = log.text();
    }
    assertThat(failed).isEmpty();
    String outputs = String.join("\n", DbmCollectorHarness.OUTPUTS);
    assertThat(outputs).doesNotContain(password);
    assertThat(logged).doesNotContain(password);
    assertThat(rec.dump()).doesNotContain(password);
  }

  private static String env(String name) {
    String v = System.getenv(name);
    assertThat(v).as(name).isNotBlank();
    return v;
  }

  private static TlsMode tls(String name, TlsMode fallback) {
    String v = System.getenv(name);
    return v == null || v.isBlank()
        ? fallback
        : TlsMode.valueOf(v.strip().toUpperCase(Locale.ROOT));
  }
}
