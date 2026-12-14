/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.kafka;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.integrations.kafka.KafkaFakes.FakeAdmin;
import io.argos.server.integrations.runner.IntegrationRunner;
import io.argos.server.integrations.runner.TargetHealth.ItemHealth;
import io.argos.server.integrations.spi.ItemStatus;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SV-621 (docs/27 section 3.2.2): the Kafka runner over a fake Admin API: the cluster entity
 * exists from the registration on, a cluster that cannot be reached (also one that never answered)
 * writes {@code kafka_cluster_up} 0 on it and backs off, a deleted registration writes nothing
 * more, a successful poll stores what it learned, a missing password stops before any connection,
 * and the connection never carries a password a mechanism does not take.
 */
@Tag("req:C-335")
class KafkaRunnerTest {

  private static final Instant T0 = Instant.parse("2026-12-13T09:00:00Z");
  private static final String ARN =
      "arn:aws:kafka:ap-northeast-2:123456789012:cluster/orders/0a1b2c3d-1";

  private final KafkaFakes.Source source = new KafkaFakes.Source();
  private final KafkaFakes.Sink sink = new KafkaFakes.Sink();
  private final KafkaFakes.MutableClock clock = new KafkaFakes.MutableClock(T0);
  private final List<KafkaAdminFactory.Connection> opened = new CopyOnWriteArrayList<>();
  private FakeAdmin admin = new FakeAdmin().topic("orders", 1);

  private KafkaRunner runner() {
    return runner(new KafkaEntities(null, null));
  }

  private KafkaRunner runner(KafkaEntities entities) {
    return new KafkaRunner(
        source,
        c -> {
          opened.add(c);
          return admin;
        },
        entities,
        sink,
        clock,
        new SplittableRandom(7));
  }

  @Test
  @DisplayName(
      "T-SV-621a an unreachable MSK cluster: kafka_cluster_up 0 on the ARN entity, status"
          + " critical kafka_unreachable with argos_integration_status{item=kafka} 2, the client"
          + " closed and the next try not before the interval")
  void unreachable() {
    KafkaCluster c = KafkaFakes.cluster(KafkaFakes.settings("orders-msk", List.of(), ARN));
    source.clusters.add(c);
    admin.describeFailure = new KafkaFailure(KafkaReasons.UNREACHABLE, "TimeoutException");
    KafkaRunner r = runner();
    r.runDue();
    long entity = EntityIds.of(EntityKind.KAFKA_CLUSTER, ARN);
    assertThat(sink.last(entity, KafkaMetrics.CLUSTER_UP, Map.of())).contains(0.0);
    assertThat(sink.last(entity, IntegrationRunner.STATUS_METRIC, Map.of("item", "kafka")))
        .contains((double) ItemStatus.CRITICAL.metricValue());
    ItemHealth h = r.health(c.id()).orElseThrow();
    assertThat(h.status()).isEqualTo(ItemStatus.CRITICAL);
    assertThat(h.reason()).isEqualTo(KafkaReasons.UNREACHABLE);
    assertThat(h.hint()).isNotBlank();
    assertThat(h.facts()).containsEntry("consecutive_failures", "1");
    assertThat(h.nextRunAt()).isAfterOrEqualTo(T0.plusSeconds(30));
    assertThat(admin.closed).isTrue();
    assertThat(r.entities()).containsEntry(c.id(), entity);
    // Not due again yet: no second connection.
    clock.advance(Duration.ofSeconds(5));
    r.runDue();
    assertThat(opened).hasSize(1);
  }

  @Test
  @DisplayName(
      "T-SV-621b a self-run cluster that never answers: its entity kafka-reg:<registration uuid>"
          + " (named by the registration) is registered and stored at registration, and every"
          + " failed poll writes kafka_cluster_up 0 on it; after it answers, the same entity gets"
          + " 1 and the alias kafka:<cluster.id>")
  void neverReachedThenUp() {
    KafkaFakes.Catalog catalog = new KafkaFakes.Catalog();
    KafkaCluster c = KafkaFakes.cluster(KafkaFakes.settings("orders-kafka"));
    long entity = EntityIds.of(EntityKind.KAFKA_CLUSTER, "kafka-reg:" + c.id());
    source.clusters.add(c);
    admin.describeFailure = new KafkaFailure(KafkaReasons.UNREACHABLE, "TimeoutException");
    KafkaRunner r = runner(new KafkaEntities(catalog, catalog));
    // What KafkaClusterService.create does after storing the row.
    r.refresh(c.id());
    assertThat(source.learned).containsEntry(c.id(), entity);
    assertThat(r.entities()).containsEntry(c.id(), entity);
    assertThat(catalog.upserts)
        .singleElement()
        .satisfies(
            u -> {
              assertThat(u.kind()).isEqualTo(EntityKind.KAFKA_CLUSTER);
              assertThat(u.identityKey()).isEqualTo("kafka-reg:" + c.id());
              assertThat(u.name()).isEqualTo("orders-kafka");
              assertThat(u.env()).isEqualTo("prod");
            });
    r.runDue();
    assertThat(sink.last(entity, KafkaMetrics.CLUSTER_UP, Map.of())).contains(0.0);
    assertThat(r.health(c.id()).orElseThrow().status()).isEqualTo(ItemStatus.CRITICAL);
    assertThat(r.snapshot(c.id())).isEmpty();
    clock.advance(Duration.ofMinutes(10));
    r.runDue();
    assertThat(sink.points.stream().filter(p -> p.name().equals(KafkaMetrics.CLUSTER_UP)))
        .hasSize(2)
        .allSatisfy(p -> assertThat(p.entityId()).isEqualTo(entity));

    admin = new FakeAdmin().topic("orders", 1);
    clock.advance(Duration.ofMinutes(10));
    r.runDue();
    assertThat(sink.last(entity, KafkaMetrics.CLUSTER_UP, Map.of())).contains(1.0);
    assertThat(catalog.aliases).containsEntry("kafka:fake-cluster-id-1", entity);
    assertThat(r.health(c.id()).orElseThrow().status()).isEqualTo(ItemStatus.OK);
    assertThat(r.snapshot(c.id())).isPresent();
    assertThat(r.clusterOfEntity(entity)).contains(c.id());
    assertThat(source.learned).containsEntry(c.id(), entity);
  }

  @Test
  @DisplayName(
      "T-SV-621c a password that cannot be opened stops before any connection; the connection"
          + " has the argos-monitor client id and no password for PLAINTEXT")
  void passwordAndConnection() {
    KafkaCluster c = KafkaFakes.cluster(KafkaFakes.settings("orders-kafka"));
    source.clusters.add(c);
    source.passwordFailure = new KafkaFailure(KafkaReasons.SECRET_UNAVAILABLE, null);
    KafkaRunner r = runner();
    r.runDue();
    assertThat(opened).isEmpty();
    assertThat(r.health(c.id()).orElseThrow().reason()).isEqualTo(KafkaReasons.SECRET_UNAVAILABLE);

    source.passwordFailure = null;
    source.password = "never-sent";
    clock.advance(Duration.ofMinutes(10));
    r.runDue();
    assertThat(opened)
        .singleElement()
        .satisfies(
            conn -> {
              assertThat(conn.clientId()).isEqualTo("argos-monitor-6b61666b");
              assertThat(conn.password()).isNull();
              assertThat(conn.toString()).doesNotContain("never-sent");
            });
  }

  @Test
  @DisplayName(
      "T-SV-621d a disabled cluster is not polled and has no health; a removed cluster is"
          + " dropped at the next reload; a deleted registration of an unreachable cluster writes"
          + " no more kafka_cluster_up 0")
  void disabledAndRemoved() {
    KafkaSettings s = KafkaFakes.settings("orders-kafka");
    KafkaSettings off =
        new KafkaSettings(
            s.name(),
            s.env(),
            s.bootstrapServers(),
            s.security(),
            null,
            null,
            null,
            true,
            null,
            null,
            30,
            null,
            null,
            null,
            null,
            List.of(),
            300,
            null,
            false,
            s.teamIds());
    KafkaCluster c = KafkaFakes.cluster(off);
    source.clusters.add(c);
    KafkaRunner r = runner();
    r.runDue();
    assertThat(opened).isEmpty();
    assertThat(r.health(c.id())).isEmpty();
    source.clusters.clear();
    r.refresh(null);
    assertThat(r.entities()).isEmpty();
    assertThat(r.health(UUID.randomUUID())).isEmpty();

    KafkaCluster down = KafkaFakes.cluster(KafkaFakes.settings("orders-kafka"));
    source.clusters.add(down);
    admin.describeFailure = new KafkaFailure(KafkaReasons.UNREACHABLE, "TimeoutException");
    r.refresh(down.id());
    r.runDue();
    assertThat(sink.points).filteredOn(p -> p.name().equals(KafkaMetrics.CLUSTER_UP)).hasSize(1);
    // What KafkaClusterService.delete does after deleting the row.
    source.clusters.clear();
    r.refresh(null);
    for (int i = 0; i < 5; i++) {
      clock.advance(Duration.ofMinutes(10));
      r.runDue();
    }
    assertThat(sink.points).filteredOn(p -> p.name().equals(KafkaMetrics.CLUSTER_UP)).hasSize(1);
    assertThat(r.entities()).isEmpty();
  }
}
