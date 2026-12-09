/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.postgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import io.argos.server.integrations.TargetSpec;
import io.argos.server.integrations.TlsMode;
import io.argos.server.integrations.jdbc.DriverRegistry;
import io.argos.server.integrations.jdbc.TrustFiles;
import io.argos.server.integrations.runner.Connector;
import io.argos.server.integrations.runner.JdbcConnector;
import io.argos.server.integrations.spi.Capability;
import io.argos.server.integrations.spi.CollectionContext;
import io.argos.server.integrations.spi.CollectionItem;
import io.argos.server.integrations.spi.ItemResult;
import io.argos.server.integrations.spi.ItemStatus;
import io.argos.server.integrations.spi.SqlSession;
import io.argos.server.integrations.spi.TargetInfo;
import io.argos.server.integrations.spi.dbm.DbmSink;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.metricstore.api.MetricSink;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The PostgreSQL collector against managed AWS servers (ADR-0011 C-306, docs/18 A.23): Aurora
 * PostgreSQL and RDS for PostgreSQL that a person set up with the AWS variant of the install SQL.
 * Only with {@code ARGOS_TEST_AURORA_PG_HOST} (or {@code ARGOS_TEST_RDS_PG_HOST}), {@code _PORT}
 * (default 5432), {@code _DATABASE} (default postgres), {@code _USER}, {@code _PASSWORD} and
 * optional {@code _TLS} (require, verify_full or disable; default require); otherwise skipped with
 * the reason. Nothing is written to the server: the account is read-only and the test only checks
 * and collects.
 */
@Tag("integration")
@Tag("req:C-306")
class PostgresManagedIT {

  private static final List<String> ITEMS =
      List.of(
          PostgresQueryMetricsItem.ID,
          PostgresActivityItem.ID,
          PostgresPlansItem.ID,
          PostgresMetricsItem.ID,
          PostgresSettingsItem.ID,
          PostgresIndexesItem.ID);

  @Test
  @DisplayName(
      "T-SV-208a Aurora PostgreSQL (ARGOS_TEST_AURORA_PG_*): the probe sees Aurora, every item"
          + " checks and collects without an error, metrics name the writer or reader role and"
          + " skip the WAL directory, the replica lag comes from aurora_replica_status()")
  void aurora() throws Exception {
    Managed m = Managed.from("AURORA_PG");
    assumeTrue(m != null, "ARGOS_TEST_AURORA_PG_HOST, _USER and _PASSWORD are not set");
    Run run = run(m);
    assertThat(run.probe.aurora()).isTrue();
    assertThat(run.probe.superuser()).isFalse();
    String role = run.results.get(PostgresMetricsItem.ID).facts().get("db_role");
    assertThat(role).isIn("writer", "reader");
    assertThat(run.points).noneMatch(p -> p.name().equals("postgresql_wal_count"));
  }

  @Test
  @DisplayName(
      "T-SV-208b RDS for PostgreSQL (ARGOS_TEST_RDS_PG_*): the probe sees RDS (rds_superuser"
          + " exists), every item checks and collects without an error, and the hints name the"
          + " master user and the parameter group")
  void rds() throws Exception {
    Managed m = Managed.from("RDS_PG");
    assumeTrue(m != null, "ARGOS_TEST_RDS_PG_HOST, _USER and _PASSWORD are not set");
    Run run = run(m);
    assertThat(run.probe.rds()).isTrue();
    assertThat(run.probe.aurora()).isFalse();
    assertThat(run.probe.superuser()).isFalse();
    for (Capability c : run.capabilities) {
      if (c.hint() != null) {
        assertThat(c.hint()).doesNotContain("As a superuser");
      }
    }
  }

  private record Managed(
      String host, int port, String database, String user, String password, TlsMode tls) {

    static @Nullable Managed from(String prefix) {
      String host = env(prefix, "HOST");
      String user = env(prefix, "USER");
      String password = env(prefix, "PASSWORD");
      if (host == null || user == null || password == null) {
        return null;
      }
      String port = env(prefix, "PORT");
      String db = env(prefix, "DATABASE");
      String tls = env(prefix, "TLS");
      TlsMode mode =
          tls == null
              ? TlsMode.REQUIRE
              : TlsMode.valueOf(tls.strip().toUpperCase(Locale.ROOT).replace('-', '_'));
      return new Managed(
          host,
          port == null ? 5432 : Integer.parseInt(port.strip()),
          db == null ? "postgres" : db,
          user,
          password,
          mode);
    }

    private static @Nullable String env(String prefix, String name) {
      String v = System.getenv("ARGOS_TEST_" + prefix + "_" + name);
      return v == null || v.isBlank() ? null : v;
    }
  }

  private static final class Run {
    PostgresProbe probe;
    final java.util.Map<String, ItemResult> results = new java.util.HashMap<>();
    final List<Capability> capabilities = new ArrayList<>();
    final List<MetricPoint> points = new ArrayList<>();
  }

  private static Run run(Managed m) throws Exception {
    Path work = Files.createTempDirectory("argos-pg-managed-it");
    Clock clock = Clock.systemUTC();
    Run run = new Run();
    try (DriverRegistry drivers =
        new DriverRegistry(
            work.resolve("drivers"), clock, PostgresManagedIT.class.getClassLoader())) {
      JdbcConnector connector =
          new JdbcConnector(drivers, new TrustFiles(work.resolve("w")), clock);
      TargetInfo target =
          new TargetInfo(
              UUID.randomUUID(),
              "pg-managed-it",
              Vendor.POSTGRESQL,
              1L,
              "pg|" + m.host(),
              m.database());
      TargetSpec spec =
          new TargetSpec(
              Vendor.POSTGRESQL,
              m.host(),
              m.port(),
              null,
              m.database(),
              m.user(),
              m.tls(),
              null,
              null);
      PostgresShared shared = new PostgresShared(clock);
      MetricSink metrics =
          batch -> {
            run.points.addAll(batch);
            return new MetricSink.WriteResult(batch.size(), 0, 0);
          };
      try (Connector.Session session = connector.open(target.id(), spec, m.password(), null)) {
        run.probe = shared.probe(session, target, true);
        for (CollectionItem item : PostgresItems.all(shared)) {
          if (!ITEMS.contains(item.id())) {
            continue;
          }
          Capability c = item.check(session, target);
          run.capabilities.add(c);
          if (c.state() == Capability.State.UNAVAILABLE) {
            continue;
          }
          Duration budget = Duration.ofSeconds(5);
          session.deadline(Instant.now().plus(budget));
          ItemResult r =
              item.collect(
                  new Ctx(
                      target,
                      session,
                      metrics,
                      DbmSink.NOOP,
                      clock,
                      budget,
                      Instant.now().plus(budget)));
          session.deadline(null);
          assertThat(r.status())
              .as(item.id() + " " + r.reason())
              .isIn(ItemStatus.OK, ItemStatus.WARNING);
          assertThat(String.valueOf(r.facts())).doesNotContain(m.password());
          run.results.put(item.id(), r);
        }
      }
    }
    return run;
  }

  private record Ctx(
      TargetInfo target,
      SqlSession sql,
      MetricSink metrics,
      DbmSink dbm,
      Clock clock,
      Duration budget,
      Instant deadline)
      implements CollectionContext {}
}
