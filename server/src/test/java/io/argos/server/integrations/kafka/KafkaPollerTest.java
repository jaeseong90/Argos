/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.kafka;

import static io.argos.server.integrations.kafka.KafkaFakes.has;
import static io.argos.server.integrations.kafka.KafkaFakes.value;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.integrations.kafka.KafkaFakes.FakeAdmin;
import io.argos.server.integrations.kafka.KafkaSettings.WatchedTopic;
import io.argos.server.integrations.spi.ItemStatus;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricPoint;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SV-610 to T-SV-618 (docs/27 sections 2.2 and 3.2): one poll of the Kafka collector over a fake
 * Admin API: cluster and broker gauges, expected brokers from the last 24 hours, partition state,
 * topic inflow, consumer lag in messages and estimated seconds, stall, a group stopped with lag and
 * the inflow watch.
 */
@Tag("req:C-335")
class KafkaPollerTest {

  private static final Instant T0 = Instant.parse("2026-12-13T09:00:00Z");

  /** The registration's identity ({@code KafkaFakes.cluster} has a fixed id). */
  private static final String CLUSTER_IDENTITY = "kafka-reg:6b61666b-1111-4000-8000-000000000001";

  private static final long CLUSTER = EntityIds.of(EntityKind.KAFKA_CLUSTER, CLUSTER_IDENTITY);
  private static final Map<String, String> ORDERS = Map.of("topic", "orders");

  private static long group(String id) {
    return EntityIds.of(EntityKind.KAFKA_CONSUMER_GROUP, CLUSTER_IDENTITY + "/" + id);
  }

  private static long broker(int id) {
    return EntityIds.of(EntityKind.KAFKA_BROKER, CLUSTER_IDENTITY + "/" + id);
  }

  private static KafkaPoller poller(KafkaSettings s) {
    return new KafkaPoller(KafkaFakes.cluster(s), new KafkaEntities(null, null));
  }

  @Test
  @DisplayName(
      "T-SV-610 a healthy cluster: kafka_cluster_up 1, brokers 3 of 3 expected, controller"
          + " present, every broker up, no offline or under-replicated partition, status ok")
  void healthyCluster() {
    FakeAdmin admin = new FakeAdmin().topic("orders", 3);
    KafkaPoller.Outcome o = poller(KafkaFakes.settings("orders-kafka")).poll(admin, T0);
    assertThat(o.status()).isEqualTo(ItemStatus.OK);
    assertThat(o.clusterEntityId()).isEqualTo(CLUSTER);
    List<MetricPoint> p = o.points();
    assertThat(value(p, CLUSTER, KafkaMetrics.CLUSTER_UP, Map.of())).contains(1.0);
    assertThat(value(p, CLUSTER, KafkaMetrics.BROKERS, Map.of())).contains(3.0);
    assertThat(value(p, CLUSTER, KafkaMetrics.BROKERS_EXPECTED, Map.of())).contains(3.0);
    assertThat(value(p, CLUSTER, KafkaMetrics.CONTROLLER_PRESENT, Map.of())).contains(1.0);
    assertThat(value(p, CLUSTER, KafkaMetrics.PARTITIONS_OFFLINE, Map.of())).contains(0.0);
    assertThat(value(p, CLUSTER, KafkaMetrics.PARTITIONS_UNDER_REPLICATED, Map.of())).contains(0.0);
    for (int b = 1; b <= 3; b++) {
      assertThat(value(p, broker(b), KafkaMetrics.BROKER_UP, Map.of())).contains(1.0);
    }
    assertThat(o.snapshot().brokers()).hasSize(3);
    assertThat(o.facts()).containsEntry("cluster_id", "fake-cluster-id-1");
    // The collector only reads: describe, list, offsets and groups.
    assertThat(admin.calls)
        .containsOnly(
            "describeCluster",
            "listTopics",
            "describeTopics",
            "minInSyncReplicas",
            "endOffsets",
            "listConsumerGroups");
  }

  @Test
  @DisplayName(
      "T-SV-611 a broker that leaves the metadata stays expected for 24 hours: kafka_broker_up 0"
          + " for it, brokers 2 of 3 expected; after 24 hours it is forgotten. An operator's"
          + " expected count wins")
  void brokerMemory() {
    FakeAdmin admin = new FakeAdmin().topic("orders", 1);
    KafkaPoller poller = poller(KafkaFakes.settings("orders-kafka"));
    poller.poll(admin, T0);
    admin.brokers.remove(3);
    KafkaPoller.Outcome o = poller.poll(admin, T0.plusSeconds(30));
    assertThat(value(o.points(), CLUSTER, KafkaMetrics.BROKERS, Map.of())).contains(2.0);
    assertThat(value(o.points(), CLUSTER, KafkaMetrics.BROKERS_EXPECTED, Map.of())).contains(3.0);
    assertThat(value(o.points(), broker(3), KafkaMetrics.BROKER_UP, Map.of())).contains(0.0);
    assertThat(o.snapshot().brokers())
        .filteredOn(b -> b.id() == 3)
        .singleElement()
        .satisfies(b -> assertThat(b.up()).isFalse());
    KafkaPoller.Outcome later = poller.poll(admin, T0.plus(Duration.ofHours(25)));
    assertThat(value(later.points(), CLUSTER, KafkaMetrics.BROKERS_EXPECTED, Map.of()))
        .contains(2.0);
    assertThat(value(later.points(), broker(3), KafkaMetrics.BROKER_UP, Map.of())).isEmpty();

    KafkaSettings s = KafkaFakes.settings("orders-kafka");
    KafkaSettings five =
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
            5,
            true,
            s.teamIds());
    KafkaPoller.Outcome fixed = poller(five).poll(admin, T0);
    assertThat(value(fixed.points(), CLUSTER, KafkaMetrics.BROKERS_EXPECTED, Map.of()))
        .contains(5.0);
  }

  @Test
  @DisplayName(
      "T-SV-612 no controller, an offline partition (no leader), an under-replicated one and one"
          + " under min.insync.replicas are counted for the cluster and per topic")
  void partitionState() {
    FakeAdmin admin = new FakeAdmin().topic("orders", 4);
    admin.controller = -1;
    admin.partition("orders", 0).leader = -1;
    admin.partition("orders", 1).inSync = 2;
    admin.partition("orders", 2).inSync = 1;
    admin.minIsr.put("orders", 2);
    KafkaPoller.Outcome o = poller(KafkaFakes.settings("orders-kafka")).poll(admin, T0);
    List<MetricPoint> p = o.points();
    assertThat(value(p, CLUSTER, KafkaMetrics.CONTROLLER_PRESENT, Map.of())).contains(0.0);
    assertThat(value(p, CLUSTER, KafkaMetrics.PARTITIONS_OFFLINE, Map.of())).contains(1.0);
    assertThat(value(p, CLUSTER, KafkaMetrics.PARTITIONS_UNDER_REPLICATED, Map.of())).contains(2.0);
    assertThat(value(p, CLUSTER, KafkaMetrics.PARTITIONS_UNDER_MIN_ISR, Map.of())).contains(1.0);
    KafkaSnapshot.Topic t = o.snapshot().topics().get(0);
    assertThat(t.offline()).isEqualTo(1);
    assertThat(t.underReplicated()).isEqualTo(2);
    assertThat(t.underMinIsr()).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "T-SV-613 topic inflow: no counter on the first poll (baseline), then the increase of the"
          + " end offsets as kafka_topic_messages_in (counter) and its rate in the snapshot")
  void inflow() {
    FakeAdmin admin = new FakeAdmin().topic("orders", 2);
    KafkaPoller poller = poller(KafkaFakes.settings("orders-kafka"));
    KafkaPoller.Outcome first = poller.poll(admin, T0);
    assertThat(has(first.points(), KafkaMetrics.TOPIC_MESSAGES_IN)).isFalse();
    admin.produce("orders", 150);
    KafkaPoller.Outcome second = poller.poll(admin, T0.plusSeconds(30));
    MetricPoint in =
        second.points().stream()
            .filter(x -> x.name().equals(KafkaMetrics.TOPIC_MESSAGES_IN))
            .findFirst()
            .orElseThrow();
    assertThat(in.kind()).isEqualTo(MetricKind.COUNTER);
    assertThat(in.labels()).isEqualTo(ORDERS);
    assertThat(in.value()).isEqualTo(300.0);
    assertThat(second.snapshot().topics().get(0).messagesInPerSecond()).isEqualTo(10.0);
  }

  @Test
  @DisplayName(
      "T-SV-614 consumer lag per group and topic in messages (sum and largest partition) and the"
          + " estimated time lag: committed offsets reached the end offsets of 2 minutes ago")
  void lagAndEstimatedSeconds() {
    FakeAdmin admin = new FakeAdmin().topic("orders", 2);
    admin.group("billing");
    KafkaPoller poller = poller(KafkaFakes.settings("orders-kafka"));
    Instant t = T0;
    for (int i = 0; i < 10; i++) {
      admin.produce("orders", 60);
      admin.commit("billing", "orders", Math.max(0, admin.partition("orders", 0).end - 240));
      poller.poll(admin, t);
      t = t.plusSeconds(30);
    }
    admin.produce("orders", 60);
    admin.commit("billing", "orders", admin.partition("orders", 0).end - 240);
    KafkaPoller.Outcome o = poller.poll(admin, t);
    long g = group("billing");
    assertThat(value(o.points(), g, KafkaMetrics.CONSUMER_LAG, ORDERS)).contains(480.0);
    assertThat(value(o.points(), g, KafkaMetrics.CONSUMER_LAG_MAX, ORDERS)).contains(240.0);
    // 60 records per 30 s: 240 records behind = 120 s.
    assertThat(value(o.points(), g, KafkaMetrics.CONSUMER_LAG_SECONDS, ORDERS).orElseThrow())
        .isCloseTo(120.0, within(1.0));
    assertThat(value(o.points(), g, KafkaMetrics.CONSUMER_STALLED, ORDERS)).contains(0.0);
    assertThat(value(o.points(), g, KafkaMetrics.CONSUMER_GROUP_MEMBERS, Map.of())).contains(1.0);
    assertThat(value(o.points(), g, KafkaMetrics.CONSUMER_INACTIVE_WITH_LAG, Map.of()))
        .contains(0.0);
    // Consumed: the committed offsets moved by 60 on each of 2 partitions.
    assertThat(value(o.points(), g, KafkaMetrics.CONSUMER_MESSAGES_CONSUMED, ORDERS))
        .contains(120.0);
    KafkaSnapshot.Group view = o.snapshot().groups().get(0);
    assertThat(view.lag()).isEqualTo(480);
    assertThat(view.topics().get(0).lagSecondsLowerBound()).isFalse();
  }

  @Test
  @DisplayName(
      "T-SV-615 a consumer with members that keeps its committed offset while lag exists is"
          + " stalled once the stall window (300 s) passes; it recovers when the offset moves; a"
          + " caught-up group is never stalled")
  void stall() {
    FakeAdmin admin = new FakeAdmin().topic("orders", 1);
    admin.group("billing");
    admin.group("audit");
    KafkaPoller poller = poller(KafkaFakes.settings("orders-kafka"));
    admin.produce("orders", 100);
    admin.commit("billing", "orders", 50);
    admin.commit("audit", "orders", 100);
    Instant t = T0;
    poller.poll(admin, t);
    long billing = group("billing");
    long audit = group("audit");
    KafkaPoller.Outcome o = null;
    for (int i = 1; i <= 9; i++) {
      t = t.plusSeconds(30);
      o = poller.poll(admin, t);
      assertThat(value(o.points(), billing, KafkaMetrics.CONSUMER_STALLED, ORDERS))
          .as("after %d s", i * 30)
          .contains(0.0);
    }
    t = t.plusSeconds(30);
    o = poller.poll(admin, t);
    assertThat(value(o.points(), billing, KafkaMetrics.CONSUMER_STALLED, ORDERS)).contains(1.0);
    assertThat(o.snapshot().groups())
        .filteredOn(g -> g.groupId().equals("billing"))
        .singleElement()
        .satisfies(g -> assertThat(g.stalled()).isTrue());
    assertThat(value(o.points(), audit, KafkaMetrics.CONSUMER_STALLED, ORDERS)).contains(0.0);
    admin.commit("billing", "orders", 60);
    o = poller.poll(admin, t.plusSeconds(30));
    assertThat(value(o.points(), billing, KafkaMetrics.CONSUMER_STALLED, ORDERS)).contains(0.0);
  }

  @Test
  @DisplayName(
      "T-SV-616 a group without members (Empty) with lag: kafka_consumer_inactive_with_lag 1 and"
          + " members 0; it is not reported as stalled (one alert, not two); without lag 0")
  void inactiveWithLag() {
    FakeAdmin admin = new FakeAdmin().topic("orders", 1);
    KafkaFakes.Group g = admin.group("billing");
    g.state = "Empty";
    g.members = 0;
    admin.produce("orders", 100);
    admin.commit("billing", "orders", 40);
    KafkaPoller poller = poller(KafkaFakes.settings("orders-kafka"));
    KafkaPoller.Outcome o = null;
    for (int i = 0; i < 15; i++) {
      o = poller.poll(admin, T0.plusSeconds(30L * i));
    }
    long id = group("billing");
    assertThat(value(o.points(), id, KafkaMetrics.CONSUMER_INACTIVE_WITH_LAG, Map.of()))
        .contains(1.0);
    assertThat(value(o.points(), id, KafkaMetrics.CONSUMER_GROUP_MEMBERS, Map.of())).contains(0.0);
    assertThat(value(o.points(), id, KafkaMetrics.CONSUMER_STALLED, ORDERS)).contains(0.0);
    admin.commit("billing", "orders", 100);
    o = poller.poll(admin, T0.plusSeconds(600));
    assertThat(value(o.points(), id, KafkaMetrics.CONSUMER_INACTIVE_WITH_LAG, Map.of()))
        .contains(0.0);
  }

  @Test
  @DisplayName(
      "T-SV-617 the inflow watch: only watched topics get kafka_topic_idle_seconds; it counts"
          + " from the first observation, grows while nothing arrives, kafka_topic_inflow_stopped"
          + " turns 1 at the allowance and both reset when records arrive")
  void inflowWatch() {
    FakeAdmin admin = new FakeAdmin().topic("orders", 2).topic("quiet", 1);
    KafkaSettings s =
        KafkaFakes.settings("orders-kafka", List.of(new WatchedTopic("ord.*", true, 120)), null);
    KafkaPoller poller = poller(s);
    KafkaPoller.Outcome first = poller.poll(admin, T0);
    assertThat(value(first.points(), CLUSTER, KafkaMetrics.TOPIC_IDLE_SECONDS, ORDERS))
        .contains(0.0);
    assertThat(
            value(
                first.points(), CLUSTER, KafkaMetrics.TOPIC_IDLE_SECONDS, Map.of("topic", "quiet")))
        .isEmpty();
    KafkaPoller.Outcome o = poller.poll(admin, T0.plusSeconds(90));
    assertThat(value(o.points(), CLUSTER, KafkaMetrics.TOPIC_IDLE_SECONDS, ORDERS)).contains(90.0);
    assertThat(value(o.points(), CLUSTER, KafkaMetrics.TOPIC_INFLOW_STOPPED, ORDERS)).contains(0.0);
    o = poller.poll(admin, T0.plusSeconds(120));
    assertThat(value(o.points(), CLUSTER, KafkaMetrics.TOPIC_IDLE_SECONDS, ORDERS)).contains(120.0);
    assertThat(value(o.points(), CLUSTER, KafkaMetrics.TOPIC_INFLOW_STOPPED, ORDERS)).contains(1.0);
    KafkaSnapshot.Topic view =
        o.snapshot().topics().stream().filter(t -> t.name().equals("orders")).findFirst().get();
    assertThat(view.watched()).isTrue();
    assertThat(view.maxIdleSeconds()).isEqualTo(120);
    admin.produce("orders", 1);
    o = poller.poll(admin, T0.plusSeconds(150));
    assertThat(value(o.points(), CLUSTER, KafkaMetrics.TOPIC_IDLE_SECONDS, ORDERS)).contains(0.0);
    assertThat(value(o.points(), CLUSTER, KafkaMetrics.TOPIC_INFLOW_STOPPED, ORDERS)).contains(0.0);
  }

  @Test
  @DisplayName(
      "T-SV-618a limits and partial access: consumer groups not authorized and min.insync.replicas"
          + " not readable are warnings (cluster metrics still written), a cluster that cannot be"
          + " described throws, include and exclude filters choose groups and topics")
  void partialAccessAndFilters() {
    FakeAdmin admin = new FakeAdmin().topic("orders", 1).topic("internal-x", 1);
    admin.groupsFailure = new KafkaFailure(KafkaReasons.NOT_AUTHORIZED, "GroupAuthorization");
    admin.configsFailure = new KafkaFailure(KafkaReasons.NOT_AUTHORIZED, "TopicAuthorization");
    KafkaPoller.Outcome o = poller(KafkaFakes.settings("orders-kafka")).poll(admin, T0);
    assertThat(o.status()).isEqualTo(ItemStatus.WARNING);
    assertThat(o.reason())
        .isIn(KafkaReasons.GROUPS_NOT_AUTHORIZED, KafkaReasons.CONFIGS_NOT_AUTHORIZED);
    assertThat(value(o.points(), CLUSTER, KafkaMetrics.CLUSTER_UP, Map.of())).contains(1.0);
    assertThat(has(o.points(), KafkaMetrics.PARTITIONS_UNDER_MIN_ISR)).isFalse();

    FakeAdmin down = new FakeAdmin();
    down.describeFailure = new KafkaFailure(KafkaReasons.UNREACHABLE, "TimeoutException");
    assertThatThrownBy(() -> poller(KafkaFakes.settings("x")).poll(down, T0))
        .isInstanceOf(KafkaFailure.class)
        .satisfies(
            e -> assertThat(((KafkaFailure) e).reason()).isEqualTo(KafkaReasons.UNREACHABLE));

    FakeAdmin many = new FakeAdmin().topic("orders", 1).topic("payments", 1);
    many.group("billing");
    many.group("tmp-console-1");
    KafkaSettings s = KafkaFakes.settings("orders-kafka");
    KafkaSettings filtered =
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
            "tmp-.*",
            "orders",
            null,
            List.of(),
            300,
            null,
            true,
            s.teamIds());
    KafkaPoller.Outcome f = poller(filtered).poll(many, T0);
    assertThat(f.snapshot().topics())
        .extracting(KafkaSnapshot.Topic::name)
        .containsExactly("orders");
    assertThat(f.snapshot().groups())
        .extracting(KafkaSnapshot.Group::groupId)
        .containsExactly("billing");
  }

  @Test
  @DisplayName(
      "T-SV-618b the registration is the cluster identity (kafka-reg:<uuid>, or the MSK ARN): the"
          + " cluster id becomes the alias kafka:<cluster.id>; another cluster at the same"
          + " addresses (a new cluster id) keeps the entity, forgets the brokers, offsets and flows"
          + " of the old one and adds its own alias; an alias another registration holds stays"
          + " there")
  void identity() {
    KafkaFakes.Catalog catalog = new KafkaFakes.Catalog();
    FakeAdmin admin = new FakeAdmin().topic("orders", 1);
    KafkaPoller poller =
        new KafkaPoller(
            KafkaFakes.cluster(KafkaFakes.settings("orders-kafka")),
            new KafkaEntities(catalog, catalog));
    assertThat(poller.clusterEntity(T0)).isEqualTo(CLUSTER);
    assertThat(catalog.aliases).isEmpty();
    assertThat(catalog.upserts)
        .singleElement()
        .satisfies(
            u -> {
              assertThat(u.identityKey()).isEqualTo(CLUSTER_IDENTITY);
              assertThat(u.name()).isEqualTo("orders-kafka");
            });
    assertThat(poller.poll(admin, T0).clusterEntityId()).isEqualTo(CLUSTER);
    assertThat(catalog.aliases).containsEntry("kafka:fake-cluster-id-1", CLUSTER);
    admin.clusterId = "another-cluster";
    admin.brokers.remove(3);
    KafkaPoller.Outcome o = poller.poll(admin, T0.plusSeconds(30));
    assertThat(o.clusterEntityId()).isEqualTo(CLUSTER);
    assertThat(value(o.points(), CLUSTER, KafkaMetrics.BROKERS_EXPECTED, Map.of())).contains(2.0);
    assertThat(catalog.aliases).containsEntry("kafka:another-cluster", CLUSTER);

    // A second registration of the same cluster: its own entity, the alias stays with the first.
    KafkaCluster second =
        new KafkaCluster(
            UUID.fromString("6b61666b-2222-4000-8000-000000000002"),
            KafkaFakes.settings("orders-kafka-2"),
            null,
            null,
            null,
            Map.of(),
            T0,
            null,
            T0,
            null);
    long secondEntity =
        new KafkaPoller(second, new KafkaEntities(catalog, catalog))
            .poll(new FakeAdmin().topic("orders", 1), T0)
            .clusterEntityId();
    assertThat(secondEntity)
        .isEqualTo(
            EntityIds.of(
                EntityKind.KAFKA_CLUSTER, "kafka-reg:6b61666b-2222-4000-8000-000000000002"));
    assertThat(catalog.aliases).containsEntry("kafka:fake-cluster-id-1", CLUSTER);

    String arn = "arn:aws:kafka:ap-northeast-2:123456789012:cluster/orders/abcd-1";
    KafkaPoller msk = poller(KafkaFakes.settings("orders-msk", List.of(), arn));
    assertThat(msk.poll(new FakeAdmin(), T0).clusterEntityId())
        .isEqualTo(EntityIds.of(EntityKind.KAFKA_CLUSTER, arn));
    assertThat(msk.clusterEntity(T0)).isEqualTo(EntityIds.of(EntityKind.KAFKA_CLUSTER, arn));
  }
}
