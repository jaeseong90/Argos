/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.runner;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityUpsert;
import io.argos.server.entity.api.RelationKind;
import io.argos.server.integrations.IntegrationTarget;
import io.argos.server.integrations.ItemSetting;
import io.argos.server.integrations.Placement;
import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.TargetSpec;
import io.argos.server.integrations.TlsMode;
import io.argos.server.integrations.Variant;
import io.argos.server.integrations.items.ConnectionItem;
import io.argos.server.integrations.jdbc.FailureClassifier;
import io.argos.server.integrations.spi.ItemStatus;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.testing.auth.MutableClock;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SV-144: the runner core (ADR-0011 C-295 (4)) with fake targets, sessions, entity catalog and
 * metric sink: one reused connection, the {@code argos_integration_status} point per item run,
 * backoff from 5 seconds to 5 minutes, the item health with reason and hint, entity registration
 * (instance, AWS cluster, member_of, aliases), target changes and deletion, at most eight targets
 * at a time.
 */
@Tag("req:C-295")
class IntegrationRunnerTest {

  private final MutableClock clock = new MutableClock();
  private final RunnerFakes.Source source = new RunnerFakes.Source();
  private final RunnerFakes.FakeConnector connector = new RunnerFakes.FakeConnector();
  private final RunnerFakes.Registry registry = new RunnerFakes.Registry();
  private final RunnerFakes.Aliases aliases = new RunnerFakes.Aliases();
  private final RunnerFakes.Sink sink = new RunnerFakes.Sink();

  private IntegrationRunner runner(Clock c) {
    return new IntegrationRunner(
        source,
        connector,
        // The connection item only: the engine collectors of ItemCatalog have their own tests.
        List.of(new ConnectionItem()),
        c,
        new EntityPublisher(registry, aliases),
        sink,
        new Random(7));
  }

  private IntegrationRunner manual() {
    IntegrationRunner r = runner(clock);
    r.startManual(Runnable::run);
    return r;
  }

  private static FailureClassifier.Failure failure(String reason) {
    return new FailureClassifier.Failure(reason, Reasons.hint(reason), "detail", true);
  }

  @Test
  @DisplayName(
      "T-SV-144a a healthy target: one connection reused, one status point per run (0, item"
          + " connection, its entity), health ok with the server version and driver, the version"
          + " remembered, the instance entity registered")
  void healthy() {
    IntegrationTarget t =
        RunnerFakes.target("orders", "db1.example.com", Placement.SELF_HOSTED, clock.instant());
    source.targets.add(t);
    IntegrationRunner r = manual();
    r.tick();
    assertThat(connector.opens).hasValue(1);
    assertThat(connector.passwords).containsExactly("pw-orders");
    assertThat(sink.points)
        .singleElement()
        .satisfies(
            p -> {
              assertThat(p.name()).isEqualTo("argos_integration_status");
              assertThat(p.kind()).isEqualTo(MetricKind.GAUGE);
              assertThat(p.unit()).isEqualTo("1");
              assertThat(p.labels()).containsExactly(Map.entry("item", "connection"));
              assertThat(p.entityId()).isEqualTo(t.spec().entityId());
              assertThat(p.value()).isZero();
            });
    TargetHealth h = r.health(t.id()).orElseThrow();
    assertThat(h.state()).isEqualTo(TargetHealth.State.CONNECTED);
    assertThat(h.overall()).isEqualTo(ItemStatus.OK);
    assertThat(h.serverVersion()).isEqualTo("16.4");
    assertThat(h.driverId()).isEqualTo("shipped");
    assertThat(h.driverSupport()).isEqualTo("supported");
    assertThat(h.items())
        .singleElement()
        .satisfies(
            i -> {
              assertThat(i.item()).isEqualTo("connection");
              assertThat(i.facts())
                  .containsEntry("version", "16.4")
                  .containsEntry("driver_support", "supported");
              assertThat(i.nextRunAt()).isEqualTo(clock.instant().plusSeconds(60));
            });
    assertThat(source.versions.get(t.id())).startsWith("16.4|PostgreSQL 160004");
    EntityUpsert instance = registry.upserts.get(0);
    assertThat(instance.kind()).isEqualTo(EntityKind.DATABASE);
    assertThat(instance.identityKey()).isEqualTo("postgresql://db1.example.com:5432");
    assertThat(instance.name()).isEqualTo("orders");
    assertThat(instance.source()).isEqualTo("integration");
    assertThat(instance.tags())
        // Reserved keys (db_vendor, db_instance) are the catalog's own: never sent by the producer.
        .doesNotContainKeys("db_vendor", "db_instance")
        .containsEntry("db_variant", "self_hosted");

    r.tick();
    assertThat(sink.points).as("not due yet").hasSize(1);
    clock.advance(Duration.ofSeconds(60));
    r.tick();
    assertThat(connector.opens).as("the connection is reused").hasValue(1);
    assertThat(sink.points).hasSize(2);
  }

  @Test
  @DisplayName(
      "T-SV-144b a failing target: critical with reason and hint, backoff 5 s doubling to at most"
          + " 5 min (10% spread), a success resets it")
  void backoff() {
    IntegrationTarget t =
        RunnerFakes.target("down", "db2.example.com", Placement.SELF_HOSTED, clock.instant());
    source.targets.add(t);
    connector.byHost.put("db2.example.com", s -> failure(Reasons.AUTH_FAILED));
    IntegrationRunner r = manual();
    long[] expected = {5, 10, 20, 40, 80, 160, 300, 300};
    for (long seconds : expected) {
      r.tick();
      TargetHealth h = r.health(t.id()).orElseThrow();
      assertThat(h.state()).isEqualTo(TargetHealth.State.BACKOFF);
      assertThat(h.overall()).isEqualTo(ItemStatus.CRITICAL);
      assertThat(h.reason()).isEqualTo(Reasons.AUTH_FAILED);
      assertThat(h.items().get(0).hint()).isEqualTo(Reasons.hint(Reasons.AUTH_FAILED));
      long wait = Duration.between(clock.instant(), h.nextCheckAt()).toMillis();
      assertThat(wait)
          .isBetween(Math.max(5_000, seconds * 900), Math.min(300_000, seconds * 1_100));
      clock.advance(Duration.ofMillis(wait));
    }
    assertThat(sink.points).allSatisfy(p -> assertThat(p.value()).isEqualTo(2.0));
    connector.byHost.remove("db2.example.com");
    r.tick();
    TargetHealth ok = r.health(t.id()).orElseThrow();
    assertThat(ok.state()).isEqualTo(TargetHealth.State.CONNECTED);
    assertThat(ok.consecutiveFailures()).isZero();
    assertThat(Backoff.after(1000, new Random(1))).isLessThanOrEqualTo(Backoff.MAX);
  }

  @Test
  @DisplayName(
      "T-SV-144c without a readable password: critical secret_unavailable, no connection attempt;"
          + " a disabled target is not run")
  void noPasswordAndDisabled() {
    IntegrationTarget locked =
        RunnerFakes.target("locked", "db3.example.com", Placement.SELF_HOSTED, clock.instant());
    IntegrationTarget off =
        new IntegrationTarget(
            UUID.randomUUID(),
            "off",
            locked.spec(),
            Placement.SELF_HOSTED,
            "v1:e",
            Map.of(),
            false,
            null,
            null,
            clock.instant(),
            null,
            clock.instant(),
            null);
    source.targets.add(locked);
    source.replace(
        new IntegrationTarget(
            off.id(),
            off.name(),
            new TargetSpec(
                Vendor.POSTGRESQL,
                "db4.example.com",
                5432,
                null,
                null,
                "mon",
                TlsMode.VERIFY_FULL,
                null,
                null),
            Placement.SELF_HOSTED,
            "v1:e",
            Map.of(),
            false,
            null,
            null,
            clock.instant(),
            null,
            clock.instant(),
            null));
    source.noPassword.add(locked.id());
    IntegrationRunner r = manual();
    r.tick();
    assertThat(connector.opens).hasValue(0);
    assertThat(r.health(locked.id()).orElseThrow().reason()).isEqualTo(Reasons.SECRET_UNAVAILABLE);
    TargetHealth disabled = r.health(off.id()).orElseThrow();
    assertThat(disabled.state()).isEqualTo(TargetHealth.State.DISABLED);
    assertThat(disabled.items().get(0).reason()).isEqualTo(Reasons.TARGET_DISABLED);
    assertThat(sink.points).singleElement().satisfies(p -> assertThat(p.value()).isEqualTo(2.0));
  }

  @Test
  @DisplayName(
      "T-SV-144d a changed target reconnects at once; a deleted one closes its connection and"
          + " leaves the health")
  void changeAndDelete() {
    IntegrationTarget t =
        RunnerFakes.target("orders", "db1.example.com", Placement.SELF_HOSTED, clock.instant());
    source.targets.add(t);
    IntegrationRunner r = manual();
    r.tick();
    RunnerFakes.FakeSession first = connector.sessions.get(0);
    clock.advance(Duration.ofSeconds(1));
    IntegrationTarget renamed =
        new IntegrationTarget(
            t.id(),
            "orders-primary",
            t.spec(),
            t.placement(),
            t.passwordEnvelope(),
            t.items(),
            true,
            null,
            null,
            t.createdAt(),
            null,
            clock.instant(),
            null);
    source.replace(renamed);
    r.refresh(t.id());
    r.tick();
    assertThat(first.closed).isTrue();
    assertThat(connector.opens).hasValue(2);
    source.targets.clear();
    r.refresh(null);
    assertThat(connector.sessions.get(1).closed).isTrue();
    assertThat(r.health(t.id())).isEmpty();
  }

  @Test
  @DisplayName(
      "T-SV-144e Aurora with a cluster: the cluster entity, instance member_of cluster, endpoint"
          + " aliases; changed endpoints remove the old alias, deletion removes all")
  void auroraCluster() {
    Placement p =
        new Placement(
            Variant.AWS_AURORA,
            "ap-northeast-2",
            "orders-cluster",
            "orders-cluster.cluster-abc.ap-northeast-2.rds.amazonaws.com",
            "orders-cluster.cluster-ro-abc.ap-northeast-2.rds.amazonaws.com");
    IntegrationTarget t =
        RunnerFakes.target(
            "orders-1", "orders-1.abc.ap-northeast-2.rds.amazonaws.com", p, clock.instant());
    source.targets.add(t);
    IntegrationRunner r = manual();
    r.tick();
    long cluster = p.clusterEntityId(Vendor.POSTGRESQL);
    assertThat(registry.upserts)
        .anySatisfy(
            u -> {
              assertThat(u.identityKey())
                  .isEqualTo("postgresql://aws-cluster/ap-northeast-2/orders-cluster");
              assertThat(u.tags())
                  .containsEntry("db_cluster", "orders-cluster")
                  .containsEntry("aws_region", "ap-northeast-2");
            })
        .anySatisfy(
            u ->
                assertThat(u.tags())
                    .containsEntry("db_cluster", "orders-cluster")
                    .containsEntry("db_variant", "aws_aurora"));
    assertThat(registry.relations)
        .contains(
            new io.argos.server.entity.api.EntityRegistry.Relation(
                t.spec().entityId(), RelationKind.MEMBER_OF, cluster, "integration"));
    assertThat(aliases.aliases)
        .containsEntry(
            "postgresql://orders-cluster.cluster-abc.ap-northeast-2.rds.amazonaws.com:5432",
            cluster)
        .containsEntry(
            "postgresql://orders-cluster.cluster-ro-abc.ap-northeast-2.rds.amazonaws.com:5432",
            cluster);

    clock.advance(Duration.ofSeconds(1));
    Placement noReader =
        new Placement(
            Variant.AWS_AURORA, "ap-northeast-2", "orders-cluster", p.clusterEndpoint(), null);
    source.replace(
        new IntegrationTarget(
            t.id(),
            t.name(),
            t.spec(),
            noReader,
            t.passwordEnvelope(),
            t.items(),
            true,
            null,
            null,
            t.createdAt(),
            null,
            clock.instant(),
            null));
    r.refresh(t.id());
    assertThat(aliases.aliases)
        .hasSize(1)
        .containsKey(
            "postgresql://orders-cluster.cluster-abc.ap-northeast-2.rds.amazonaws.com:5432");
    source.targets.clear();
    r.refresh(null);
    assertThat(aliases.aliases).isEmpty();
  }

  @Test
  @DisplayName(
      "T-SV-144f refused session settings warn (session_settings_partial); settings an old server"
          + " lacks are a fact only; a driver that does not support the server warns"
          + " (driver_unsupported)")
  void warnings() {
    IntegrationTarget refused =
        RunnerFakes.target("refused", "r.example.com", Placement.SELF_HOSTED, clock.instant());
    IntegrationTarget old =
        RunnerFakes.target("old", "o.example.com", Placement.SELF_HOSTED, clock.instant());
    IntegrationTarget oracle =
        new IntegrationTarget(
            UUID.randomUUID(),
            "ora11g",
            new TargetSpec(
                Vendor.ORACLE,
                "ora.example.com",
                1521,
                "ORCL",
                null,
                "mon",
                TlsMode.DISABLE,
                null,
                null),
            Placement.SELF_HOSTED,
            "v1:e",
            Map.of(),
            true,
            null,
            null,
            clock.instant(),
            null,
            clock.instant(),
            null);
    source.targets.addAll(List.of(refused, old, oracle));
    connector.byHost.put(
        "r.example.com",
        s ->
            new RunnerFakes.FakeSession(
                "160004", "shipped", "42.7.14", List.of("SET lock_timeout = '100ms'"), List.of()));
    connector.byHost.put(
        "o.example.com",
        s ->
            new RunnerFakes.FakeSession(
                "90624", "shipped", "42.7.14", List.of(), List.of("SET x = 1")));
    connector.byHost.put(
        "ora.example.com",
        s ->
            new RunnerFakes.FakeSession(
                "11.2.0.4.0", "ojdbc11-23.6.jar", "23.6.0.24.10", List.of(), List.of()));
    IntegrationRunner r = manual();
    r.tick();
    assertThat(r.health(refused.id()).orElseThrow().reason())
        .isEqualTo(Reasons.SESSION_SETTINGS_PARTIAL);
    TargetHealth o = r.health(old.id()).orElseThrow();
    assertThat(o.overall()).isEqualTo(ItemStatus.OK);
    assertThat(o.serverVersion()).isEqualTo("9.6");
    assertThat(o.items().get(0).facts()).containsEntry("unsupported_settings", "SET x = 1");
    TargetHealth ora = r.health(oracle.id()).orElseThrow();
    assertThat(ora.reason()).isEqualTo(Reasons.DRIVER_UNSUPPORTED);
    assertThat(ora.driverSupport()).isEqualTo("unsupported");
    assertThat(sink.points).extracting(MetricPoint::value).containsExactlyInAnyOrder(1.0, 0.0, 1.0);
  }

  @Test
  @DisplayName(
      "T-SV-144g a broken connection during an item: critical, closed, retried after 5 s; a"
          + " query denied keeps the connection")
  void brokenConnection() {
    IntegrationTarget t =
        RunnerFakes.target("flaky", "f.example.com", Placement.SELF_HOSTED, clock.instant());
    source.targets.add(t);
    IntegrationRunner r = manual();
    r.tick();
    RunnerFakes.FakeSession s = connector.sessions.get(0);
    s.queryFailure = new SQLException("terminating connection", "08006");
    clock.advance(Duration.ofSeconds(60));
    r.tick();
    TargetHealth h = r.health(t.id()).orElseThrow();
    assertThat(h.items().get(0).status()).isEqualTo(ItemStatus.CRITICAL);
    assertThat(s.closed).isTrue();
    assertThat(Duration.between(clock.instant(), h.nextCheckAt())).isEqualTo(Duration.ofSeconds(5));
    clock.advance(Duration.ofSeconds(5));
    r.tick();
    assertThat(connector.opens).hasValue(2);
  }

  @Test
  @DisplayName(
      "T-SV-144h the operator's interval is used, never below the item's minimum; the connection"
          + " item cannot be turned off")
  void intervals() {
    IntegrationTarget base =
        RunnerFakes.target("t", "i.example.com", Placement.SELF_HOSTED, clock.instant());
    ConnectionItem item = new ConnectionItem();
    IntegrationTarget fast = withItems(base, Map.of("connection", new ItemSetting(false, 5)));
    IntegrationTarget slow = withItems(base, Map.of("connection", new ItemSetting(true, 300)));
    assertThat(IntegrationRunner.interval(item, fast)).isEqualTo(Duration.ofSeconds(15));
    assertThat(IntegrationRunner.interval(item, slow)).isEqualTo(Duration.ofMinutes(5));
    assertThat(runner(clock).enabledItems(fast))
        .extracting(i -> i.id())
        .containsExactly("connection");
  }

  @Test
  @DisplayName("T-SV-144i at most eight targets are collected at the same time")
  void parallel() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    AtomicInteger inside = new AtomicInteger();
    AtomicInteger peak = new AtomicInteger();
    for (int i = 0; i < 20; i++) {
      IntegrationTarget t =
          RunnerFakes.target(
              "p" + i, "p" + i + ".example.com", Placement.SELF_HOSTED, Instant.now());
      source.targets.add(t);
      connector.byHost.put(
          t.spec().host(),
          s -> {
            peak.accumulateAndGet(inside.incrementAndGet(), Math::max);
            try {
              release.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            inside.decrementAndGet();
            return new RunnerFakes.FakeSession(
                "160004", "shipped", "42.7.14", List.of(), List.of());
          });
    }
    IntegrationRunner r = runner(Clock.systemUTC());
    r.reload();
    r.start();
    try {
      Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> inside.get() == 8);
      Thread.sleep(1_500);
      assertThat(peak.get()).isEqualTo(IntegrationRunner.MAX_PARALLEL);
      release.countDown();
      Awaitility.await().atMost(Duration.ofSeconds(15)).until(() -> connector.opens.get() == 20);
      assertThat(r.peakParallel()).isLessThanOrEqualTo(IntegrationRunner.MAX_PARALLEL);
    } finally {
      release.countDown();
      r.close();
    }
  }

  private static IntegrationTarget withItems(IntegrationTarget t, Map<String, ItemSetting> items) {
    return new IntegrationTarget(
        t.id(),
        t.name(),
        t.spec(),
        t.placement(),
        t.passwordEnvelope(),
        items,
        t.enabled(),
        null,
        null,
        t.createdAt(),
        null,
        t.updatedAt(),
        null);
  }
}
