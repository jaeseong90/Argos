/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerPort;
import io.argos.server.config.ArgosProperties;
import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.ndm.trap.MatchMethod;
import io.argos.server.ndm.trap.ReceivedTrap;
import io.argos.server.ndm.trap.TrapCounters;
import io.argos.server.ndm.trap.TrapIds;
import io.argos.server.ndm.trap.TrapLimits;
import io.argos.server.ndm.trap.TrapRecord;
import io.argos.server.ndm.trap.TrapResult;
import io.argos.server.ndm.trap.TrapSeverity;
import io.argos.server.ndm.trap.TrapStore;
import io.argos.server.ndm.trap.TrapVersion;
import io.argos.server.storage.api.Column;
import io.argos.server.storage.api.Table;
import io.argos.server.storage.clickhouse.BlockInserter;
import io.argos.server.storage.clickhouse.ClickHouseBlockInserter;
import io.argos.server.storage.postgres.ndm.NdmTrapOverrideRepository;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.storage.clickhouse.Account;
import java.net.InetAddress;
import java.net.URI;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;

/**
 * T-SV-346a~c: storage of received traps (ADR-0011 C-307, docs/24 sections 8.6 and 9.3, PD-8) on
 * real ClickHouse and PostgreSQL migrated by the server: CH V009 {@code ndm_trap} columns, order
 * and TTL, a row written by the trap writer through the {@code argos_writer} account read back, PG
 * V037 {@code ndm_trap_overrides} with its checks; rows waiting in memory while ClickHouse does not
 * answer and inserted once (same block token) when it is back; rows over the bounds dropped and
 * counted {@code store_failed}.
 */
@Tag("integration")
@Tag("req:C-307")
class TrapStoreIT {

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ArgosProperties properties;

  @BeforeAll
  static void start() {
    env = ServerTestEnvironment.start();
    server = ArgosTestServer.start(env, Map.of());
    properties = server.bean(ArgosProperties.class);
  }

  @AfterAll
  static void stop() {
    try {
      if (server != null) {
        server.close();
      }
    } finally {
      if (env != null) {
        env.close();
      }
    }
  }

  private static TrapRecord record(Instant ts, String trapOid, long entity, int n) {
    List<TrapRecord.StoredVarbind> vbs = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      vbs.add(
          new TrapRecord.StoredVarbind(
              "1.3.6.1.2.1.2.2.1.1." + i, i == 0 ? "ifIndex" : "", "integer", Integer.toString(i)));
    }
    return new TrapRecord(
        TrapIds.next(ts),
        ts,
        entity,
        entity == 0 ? "" : "default",
        InetAddress.getLoopbackAddress(),
        TrapVersion.V2C,
        UUID.randomUUID(),
        trapOid,
        "linkDown",
        "IF-MIB",
        TrapSeverity.WARNING,
        null,
        "",
        entity == 0 ? MatchMethod.UNMATCHED : MatchMethod.SOURCE,
        List.of(),
        1,
        4242L,
        vbs);
  }

  private static long count(String where) {
    return env.clickHouse(Account.READER)
        .scalarLong("SELECT count() FROM argos.ndm_trap WHERE " + where);
  }

  @Test
  @DisplayName(
      "T-SV-346a CH V009 ndm_trap columns, order and TTL; a full row read back; PG V037 checks")
  void schema() throws Exception {
    List<List<String>> cols =
        env.clickHouse(Account.READER)
            .rows(
                "SELECT name, type FROM system.columns WHERE database = 'argos'"
                    + " AND table = 'ndm_trap' ORDER BY position");
    assertThat(cols)
        .containsExactlyElementsOf(
            Table.NDM_TRAP.columns().stream().map(c -> List.of(c.name(), c.type())).toList());
    assertThat(Table.NDM_TRAP.columns()).extracting(Column::name).startsWith("id", "ts");
    String create =
        env.clickHouse(Account.READER)
            .scalar(
                "SELECT engine_full FROM system.tables WHERE database = 'argos'"
                    + " AND name = 'ndm_trap'");
    assertThat(create)
        .contains("PARTITION BY toDate(ts)")
        .contains("ORDER BY (device_entity_id, ts)")
        .contains("TTL toDateTime(ts) + toIntervalDay(30)");

    // One row with every field through the server's writer account.
    TrapCounters counters = new TrapCounters(null);
    Instant ts = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    String oid = "1.3.6.1.4.1.99999.2.0.17";
    TrapRecord r =
        new TrapRecord(
            TrapIds.next(ts),
            ts,
            77,
            "dc-1",
            InetAddress.getByName("192.0.2.9"),
            TrapVersion.V1,
            UUID.randomUUID(),
            oid,
            "",
            "",
            TrapSeverity.CRITICAL,
            new ReceivedTrap.V1Fields(
                Oid.parse("1.3.6.1.4.1.99999.2"), 6, 17, InetAddress.getByName("192.0.2.10")),
            "",
            MatchMethod.AGENT_ADDR,
            List.of(TrapRecord.SOURCE_REWRITTEN, TrapRecord.TRUNCATED),
            3,
            null,
            List.of(
                new TrapRecord.StoredVarbind(
                    "1.3.6.1.4.1.99999.2.1.0", "", "octet_string", "fan <ip>"),
                new TrapRecord.StoredVarbind(
                    "1.3.6.1.4.1.99999.2.2.0", "secret", "octet_string", "****")));
    try (ClickHouseBlockInserter inserter = ClickHouseBlockInserter.open(properties.clickhouse());
        TrapStore store =
            new TrapStore(
                properties.clickhouse(),
                inserter,
                counters,
                System::nanoTime,
                TrapLimits.STORE_BUFFER_ROWS,
                TrapLimits.STORE_BUFFER_TIME)) {
      assertThat(store.add(r)).isTrue();
      store.flushOnce();
      assertThat(store.waiting()).isZero();
      assertThat(store.failing()).isFalse();
    }
    List<List<String>> back =
        env.clickHouse(Account.READER)
            .rows(
                "SELECT toUnixTimestamp64Milli(ts), device_entity_id, namespace,"
                    + " toString(source_ip), toString(version), trap_oid,"
                    + " toString(severity), v1_enterprise, v1_generic, v1_specific,"
                    + " toString(assumeNotNull(v1_agent_addr)), toString(match_method),"
                    + " arrayStringConcat(flags, ','), repeat_count, isNull(uptime_ticks),"
                    + " arrayStringConcat(vb_oid, ','), arrayStringConcat(vb_name, ','),"
                    + " arrayStringConcat(vb_type, ','), arrayStringConcat(vb_value, ',')"
                    + " FROM argos.ndm_trap WHERE id = toUUID('"
                    + r.id()
                    + "')");
    assertThat(back)
        .containsExactly(
            List.of(
                Long.toString(ts.toEpochMilli()),
                "77",
                "dc-1",
                "::ffff:192.0.2.9",
                "v1",
                oid,
                "critical",
                "1.3.6.1.4.1.99999.2",
                "6",
                "17",
                "::ffff:192.0.2.10",
                "agent_addr",
                "source_rewritten,truncated",
                "3",
                "1",
                "1.3.6.1.4.1.99999.2.1.0,1.3.6.1.4.1.99999.2.2.0",
                ",secret",
                "octet_string,octet_string",
                "fan <ip>,****"));

    // PG V037: the overrides table and its checks.
    try (Connection c = env.connect(PgAccount.APP);
        Statement s = c.createStatement()) {
      s.executeUpdate(
          "INSERT INTO argos.ndm_trap_overrides (trap_oid, severity, ignored)"
              + " VALUES ('1.3.6.1.6.3.1.1.5.3', 'critical', false)");
      assertThatThrownBy(
              () ->
                  s.executeUpdate(
                      "INSERT INTO argos.ndm_trap_overrides (trap_oid, severity)"
                          + " VALUES ('linkDown', 'critical')"))
          .isInstanceOf(SQLException.class);
      assertThatThrownBy(
              () ->
                  s.executeUpdate(
                      "INSERT INTO argos.ndm_trap_overrides (trap_oid, severity)"
                          + " VALUES ('1.3.6.1.6.3.1.1.5.4', 'fatal')"))
          .isInstanceOf(SQLException.class);
      assertThatThrownBy(
              () ->
                  s.executeUpdate(
                      "INSERT INTO argos.ndm_trap_overrides (trap_oid, severity, ignored)"
                          + " VALUES ('1.3.6.1.6.3.1.1.5.4', NULL, false)"))
          .as("an override must set a severity or ignore")
          .isInstanceOf(SQLException.class);
      s.executeUpdate("DELETE FROM argos.ndm_trap_overrides");
    }
    NdmTrapOverrideRepository repo = server.bean(NdmTrapOverrideRepository.class);
    repo.replaceAll(
        List.of(
            new NdmTrapOverrideRepository.Change("1.3.6.1.6.3.1.1.5.1", null, true),
            new NdmTrapOverrideRepository.Change("1.3.6.1.6.3.1.1.5.3", "critical", false)),
        null);
    assertThat(repo.list())
        .extracting(NdmTrapOverrideRepository.TrapOverride::trapOid)
        .containsExactlyInAnyOrder("1.3.6.1.6.3.1.1.5.1", "1.3.6.1.6.3.1.1.5.3");
    repo.replaceAll(List.of(), null);
    assertThat(repo.list()).isEmpty();
  }

  @Test
  @DisplayName(
      "T-SV-346b rows wait in memory while ClickHouse does not answer and are inserted once after")
  void outage() throws Exception {
    String oid = "1.3.6.1.4.1.99999.0.346";
    TrapCounters counters = new TrapCounters(null);
    String container = clickHouseContainer();
    DockerClient docker = DockerClientFactory.instance().client();
    try (ClickHouseBlockInserter inserter = ClickHouseBlockInserter.open(properties.clickhouse());
        TrapStore store =
            new TrapStore(
                properties.clickhouse(),
                inserter,
                counters,
                System::nanoTime,
                TrapLimits.STORE_BUFFER_ROWS,
                TrapLimits.STORE_BUFFER_TIME)) {
      Instant t0 = Instant.now();
      for (int i = 0; i < 1_500; i++) {
        store.add(record(t0.plusMillis(i), oid, 5, 2));
      }
      docker.pauseContainerCmd(container).exec();
      try {
        store.flushOnce();
        assertThat(store.failing()).isTrue();
        for (int i = 1_500; i < 3_000; i++) {
          store.add(record(t0.plusMillis(i), oid, 5, 2));
        }
        assertThat(store.waiting()).isEqualTo(3_000);
      } finally {
        docker.unpauseContainerCmd(container).exec();
      }
      long deadline = System.nanoTime() + Duration.ofSeconds(150).toNanos();
      while (store.waiting() > 0 && System.nanoTime() < deadline) {
        store.flushOnce();
      }
      assertThat(store.waiting()).isZero();
      assertThat(store.failing()).isFalse();
    }
    // The block sent during the pause may have landed too: the retry with the same token is
    // deduplicated, so every row exists once.
    assertThat(count("trap_oid = '" + oid + "'")).isEqualTo(3_000);
    assertThat(
            env.clickHouse(Account.READER)
                .scalarLong(
                    "SELECT count() FROM (SELECT id FROM argos.ndm_trap WHERE trap_oid = '"
                        + oid
                        + "' GROUP BY id HAVING count() > 1)"))
        .isZero();
    assertThat(counters.total(TrapResult.STORE_FAILED)).isZero();
  }

  @Test
  @DisplayName(
      "T-SV-346c past 50,000 waiting rows or 60 s of waiting: dropped and counted store_failed")
  void bounds() throws Exception {
    TrapCounters counters = new TrapCounters(null);
    AtomicBoolean down = new AtomicBoolean(true);
    AtomicLong nanos = new AtomicLong(1_000_000_000L);
    String oid = "1.3.6.1.4.1.99999.0.347";
    try (ClickHouseBlockInserter real = ClickHouseBlockInserter.open(properties.clickhouse())) {
      BlockInserter inserter =
          (table, token, data) -> {
            if (down.get()) {
              throw new java.io.IOException("Connection refused");
            }
            real.insert(table, token, data);
          };
      try (TrapStore store =
          new TrapStore(
              properties.clickhouse(),
              inserter,
              counters,
              nanos::get,
              TrapLimits.STORE_BUFFER_ROWS,
              TrapLimits.STORE_BUFFER_TIME)) {
        Instant t0 = Instant.now();
        int accepted = 0;
        for (int i = 0; i < TrapLimits.STORE_BUFFER_ROWS + 500; i++) {
          if (store.add(record(t0, oid, 6, 0))) {
            accepted++;
          }
        }
        assertThat(accepted).isEqualTo(TrapLimits.STORE_BUFFER_ROWS);
        assertThat(counters.total(TrapResult.STORE_FAILED)).isEqualTo(500);
        store.flushOnce();
        assertThat(store.failing()).isTrue();
        // 59 s later the rows still wait; past 60 s they are dropped and counted.
        nanos.addAndGet(Duration.ofSeconds(59).toNanos());
        store.flushOnce();
        assertThat(store.waiting()).isEqualTo(TrapLimits.STORE_BUFFER_ROWS);
        nanos.addAndGet(Duration.ofSeconds(2).toNanos());
        store.flushOnce();
        assertThat(store.waiting()).isZero();
        assertThat(counters.total(TrapResult.STORE_FAILED))
            .isEqualTo(500L + TrapLimits.STORE_BUFFER_ROWS);
        // Back: new rows go in.
        down.set(false);
        assertThat(store.add(record(Instant.now(), oid, 6, 1))).isTrue();
        store.flushOnce();
        assertThat(store.waiting()).isZero();
        assertThat(store.failing()).isFalse();
      }
    }
    assertThat(count("trap_oid = '" + oid + "'")).isEqualTo(1);
  }

  private static String clickHouseContainer() {
    int port = URI.create(env.clickHouseUrl()).getPort();
    DockerClient docker = DockerClientFactory.instance().client();
    for (Container c : docker.listContainersCmd().exec()) {
      for (ContainerPort p : c.getPorts()) {
        if (p.getPublicPort() != null && p.getPublicPort() == port) {
          return c.getId();
        }
      }
    }
    throw new IllegalStateException("No container publishes port " + port);
  }
}
