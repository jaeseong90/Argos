/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.kafka;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.entity.EntityCatalog;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry.Relation;
import io.argos.server.entity.api.EntityView;
import io.argos.server.entity.api.RelationKind;
import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.embedded.kafka.KafkaClusterService;
import io.argos.server.integrations.kafka.KafkaEntities;
import io.argos.server.integrations.kafka.KafkaReasons;
import io.argos.server.integrations.kafka.KafkaSnapshot;
import io.argos.server.integrations.runner.TargetHealth.ItemHealth;
import io.argos.server.integrations.spi.ItemStatus;
import io.argos.server.metricstore.api.Aggregation;
import io.argos.server.metricstore.api.MetricQuery;
import io.argos.server.metricstore.api.MetricQueryResult;
import io.argos.server.metricstore.api.MetricQueryService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Predicate;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * The Kafka views (docs/27 section 4): every visible {@code kafka_cluster} entity, whether it is a
 * cluster registered for the Kafka integration (the runner's last snapshot: {@code admin_client})
 * or an MSK cluster the AWS integration found ({@code aws_msk_*} metrics of the last 15 minutes:
 * {@code cloudwatch}), or both. A hidden or unknown entity is 404.
 */
@Component
public class KafkaQueries {

  /** Clusters in the list at most. */
  static final int MAX_CLUSTERS = 500;

  /** The window of the latest CloudWatch figures (MSK metrics arrive every 5 minutes). */
  static final Duration CLOUDWATCH_WINDOW = Duration.ofMinutes(15);

  /** The source of a cluster registered for the Kafka integration (Admin API). */
  static final String ADMIN_CLIENT = "admin_client";

  /** The source of an MSK cluster with CloudWatch metrics (the AWS integration). */
  static final String CLOUDWATCH = "cloudwatch";

  private static final Logger LOG = LoggerFactory.getLogger(KafkaQueries.class);

  private final EntityCatalog catalog;
  private final KafkaClusterService clusters;
  private final ObjectProvider<MetricQueryService> metrics;
  private final Clock clock;

  public KafkaQueries(
      EntityCatalog catalog,
      KafkaClusterService clusters,
      ObjectProvider<MetricQueryService> metrics,
      Clock clock) {
    this.catalog = catalog;
    this.clusters = clusters;
    this.metrics = metrics;
    this.clock = clock;
  }

  /** The visible clusters, by name. */
  KafkaDtos.ClusterList list(ArgosPrincipal principal) {
    Predicate<Long> visible = catalog.visibility(principal);
    List<EntityView> entities = new ArrayList<>();
    for (Long id : catalog.matching(EntityKind.KAFKA_CLUSTER, Map.of())) {
      if (visible.test(id)) {
        catalog
            .find(id)
            // A deleted self-run registration leaves its entity (the generic entity rules); it has
            // no source any more and is not listed (PM, ADR-0011 C-335).
            .filter(v -> !orphanRegistration(v))
            .ifPresent(entities::add);
      }
    }
    entities.sort(
        Comparator.comparing((EntityView v) -> v.name().toLowerCase(Locale.ROOT))
            .thenComparingLong(EntityView::id));
    boolean truncated = entities.size() > MAX_CLUSTERS;
    if (truncated) {
      entities = entities.subList(0, MAX_CLUSTERS);
    }
    Msk msk = new Msk(principal, null);
    List<KafkaDtos.ClusterRow> rows = new ArrayList<>();
    for (EntityView v : entities) {
      Optional<KafkaClusterService.View> registered = clusters.ofEntity(v.id());
      rows.add(row(v, registered.orElse(null), msk, countMembers(v.id(), visible)));
    }
    return new KafkaDtos.ClusterList(rows, truncated);
  }

  /**
   * Whether the last poll of a registered cluster failed (ADR-0011 C-341 (4)): its last run is
   * later than its last success (or it never succeeded). Before the first poll (pending) it is not.
   */
  static boolean unreachable(@Nullable ItemHealth h) {
    if (h == null || h.lastRunAt() == null) {
      return false;
    }
    return h.lastOkAt() == null || h.lastOkAt().isBefore(h.lastRunAt());
  }

  /** Whether {@code v} is the entity of a deleted self-run registration. */
  private boolean orphanRegistration(EntityView v) {
    return v.identityKey().startsWith(KafkaEntities.REGISTRATION_PREFIX)
        && clusters.ofEntity(v.id()).isEmpty();
  }

  /** One cluster. */
  KafkaDtos.ClusterDetail cluster(ArgosPrincipal principal, long entityId) {
    EntityView v = visibleEntity(principal, entityId, EntityKind.KAFKA_CLUSTER);
    Predicate<Long> visible = catalog.visibility(principal);
    KafkaClusterService.View registered = clusters.ofEntity(entityId).orElse(null);
    Msk msk = new Msk(principal, v.name());
    Members members = countMembers(entityId, visible);
    KafkaDtos.ClusterRow row = row(v, registered, msk, members);
    KafkaSnapshot snap = registered == null ? null : registered.snapshot();
    // ADR-0011 C-341 (4): the last poll failed, so the brokers of the last snapshot are unknown
    // (their last_seen says when they were last in the metadata), not up.
    boolean unknown = registered != null && unreachable(registered.health());
    List<KafkaDtos.BrokerRow> brokers = new ArrayList<>();
    List<KafkaDtos.TopicRow> topics = new ArrayList<>();
    List<KafkaDtos.GroupRow> groups = new ArrayList<>();
    Integer controller = null;
    if (snap != null) {
      controller = snap.controllerId() >= 0 ? snap.controllerId() : null;
      for (KafkaSnapshot.Broker b : snap.brokers()) {
        brokers.add(
            new KafkaDtos.BrokerRow(
                EntityIds.format(b.entityId()),
                Integer.toString(b.id()),
                b.host(),
                b.port() > 0 ? b.port() : null,
                b.rack(),
                unknown ? null : b.up(),
                millis(b.lastSeen()),
                hostOf(b.entityId(), visible),
                msk.brokerValue("aws_msk_cpu_user_percent", Integer.toString(b.id())),
                msk.brokerValue("aws_msk_data_logs_disk_used_percent", Integer.toString(b.id()))));
      }
      for (KafkaSnapshot.Topic t : snap.topics()) {
        boolean stopped =
            t.watched() && t.idleSeconds() != null && t.idleSeconds() >= t.maxIdleSeconds();
        topics.add(
            new KafkaDtos.TopicRow(
                t.name(),
                t.internal(),
                t.partitions(),
                t.offline(),
                t.underReplicated(),
                t.underMinIsr() < 0 ? null : t.underMinIsr(),
                t.messagesInPerSecond(),
                t.watched(),
                t.idleSeconds(),
                t.watched() ? t.maxIdleSeconds() : null,
                stopped));
      }
      for (KafkaSnapshot.Group g : snap.groups()) {
        if (g.entityId() != null && !visible.test(g.entityId())) {
          continue;
        }
        groups.add(groupRow(g));
      }
    } else {
      // MSK only: the brokers and groups the AWS integration registered.
      for (EntityView b : members.brokers) {
        brokers.add(
            new KafkaDtos.BrokerRow(
                EntityIds.format(b.id()),
                b.name(),
                null,
                null,
                b.tags().get("rack"),
                null,
                millis(b.lastSeen()),
                hostOf(b.id(), visible),
                msk.brokerValue("aws_msk_cpu_user_percent", b.name()),
                msk.brokerValue("aws_msk_data_logs_disk_used_percent", b.name())));
      }
      Map<String, Double> groupLag =
          msk.byLabel("aws_msk_consumer_estimated_max_time_lag_seconds", "consumer_group");
      Map<String, Double> groupOffsets =
          msk.byLabel("aws_msk_consumer_sum_offset_lag", "consumer_group");
      for (EntityView g : members.groups) {
        Double offsets = groupOffsets.get(g.name());
        groups.add(
            new KafkaDtos.GroupRow(
                EntityIds.format(g.id()),
                g.name(),
                null,
                null,
                offsets == null ? null : Math.round(offsets),
                groupLag.get(g.name()),
                null,
                null,
                false,
                null));
      }
    }
    brokers.sort(Comparator.comparing(KafkaDtos.BrokerRow::brokerId, KafkaQueries::numeric));
    groups.sort(Comparator.comparing(KafkaDtos.GroupRow::groupId));
    return new KafkaDtos.ClusterDetail(
        row,
        controller,
        brokers,
        topics,
        groups,
        snap != null && snap.limitExceeded(),
        snap == null ? null : millis(snap.at()));
  }

  /** One consumer group of a cluster. */
  KafkaDtos.GroupDetail group(ArgosPrincipal principal, long clusterEntityId, long groupEntityId) {
    EntityView cluster = visibleEntity(principal, clusterEntityId, EntityKind.KAFKA_CLUSTER);
    EntityView group = visibleEntity(principal, groupEntityId, EntityKind.KAFKA_CONSUMER_GROUP);
    boolean member = false;
    for (Relation r : catalog.relations(groupEntityId)) {
      if (r.relation() == RelationKind.MEMBER_OF
          && r.fromId() == groupEntityId
          && r.toId() == clusterEntityId) {
        member = true;
        break;
      }
    }
    if (!member) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    KafkaClusterService.View registered = clusters.ofEntity(clusterEntityId).orElse(null);
    KafkaSnapshot snap = registered == null ? null : registered.snapshot();
    List<String> sources = new ArrayList<>();
    if (registered != null) {
      sources.add(ADMIN_CLIENT);
    }
    KafkaSnapshot.Group g = null;
    if (snap != null) {
      for (KafkaSnapshot.Group candidate : snap.groups()) {
        if (candidate.entityId() != null && candidate.entityId() == groupEntityId) {
          g = candidate;
          break;
        }
      }
    }
    List<KafkaDtos.GroupTopicRow> topics = new ArrayList<>();
    KafkaDtos.GroupRow row;
    if (g != null) {
      row = groupRow(g);
      for (KafkaSnapshot.GroupTopic t : g.topics()) {
        topics.add(
            new KafkaDtos.GroupTopicRow(
                t.topic(),
                t.partitions(),
                t.lag(),
                t.lagMax(),
                t.lagSeconds(),
                t.lagSecondsLowerBound(),
                t.stalled()));
      }
    } else {
      row =
          new KafkaDtos.GroupRow(
              EntityIds.format(group.id()),
              group.name(),
              null,
              null,
              null,
              null,
              null,
              null,
              false,
              null);
    }
    Msk msk = new Msk(principal, cluster.name());
    Map<String, Double> seconds =
        msk.groupTopics("aws_msk_consumer_estimated_max_time_lag_seconds", group.name());
    if (!seconds.isEmpty()) {
      sources.add(CLOUDWATCH);
      if (g == null) {
        Map<String, Double> sum = msk.groupTopics("aws_msk_consumer_sum_offset_lag", group.name());
        Map<String, Double> max = msk.groupTopics("aws_msk_consumer_max_offset_lag", group.name());
        double worst = 0;
        long total = 0;
        for (Map.Entry<String, Double> e : new TreeMap<>(seconds).entrySet()) {
          Double s = sum.get(e.getKey());
          Double m = max.get(e.getKey());
          topics.add(
              new KafkaDtos.GroupTopicRow(
                  e.getKey(),
                  null,
                  s == null ? null : Math.round(s),
                  m == null ? null : Math.round(m),
                  e.getValue(),
                  false,
                  null));
          worst = Math.max(worst, e.getValue());
          total += s == null ? 0 : Math.round(s);
        }
        row =
            new KafkaDtos.GroupRow(
                row.entityId(),
                row.groupId(),
                null,
                null,
                total,
                worst,
                null,
                null,
                false,
                topics.size());
      }
    }
    topics.sort(Comparator.comparing(KafkaDtos.GroupTopicRow::topic));
    return new KafkaDtos.GroupDetail(
        row,
        EntityIds.format(cluster.id()),
        cluster.name(),
        sources,
        topics,
        snap == null ? null : millis(snap.at()));
  }

  private KafkaDtos.ClusterRow row(
      EntityView v, KafkaClusterService.@Nullable View registered, Msk msk, Members members) {
    List<String> sources = new ArrayList<>();
    String name = v.name();
    Double mskActive = msk.clusterValue("aws_msk_cluster_active", name, Aggregation.MIN);
    if (registered != null) {
      sources.add(ADMIN_CLIENT);
    }
    if (mskActive != null) {
      sources.add(CLOUDWATCH);
    }
    String mskArn = v.tags().get("msk_cluster_arn");
    if (registered != null) {
      KafkaSnapshot snap = registered.snapshot();
      ItemHealth h = registered.health();
      String state;
      if (!registered.cluster().active()) {
        state = "disabled";
      } else if (h == null || Reasons.PENDING.equals(h.reason())) {
        state = "pending";
      } else {
        state = h.status() == ItemStatus.CRITICAL ? "down" : "up";
      }
      String reason = h == null || Reasons.PENDING.equals(h.reason()) ? null : h.reason();
      Integer brokersUp = null;
      Integer offline = null;
      Integer urp = null;
      Integer underMinIsr = null;
      Integer topicCount = null;
      Integer stopped = null;
      Integer groupCount = null;
      Integer stalled = null;
      Integer inactive = null;
      Double maxLag = null;
      if (snap != null) {
        // ADR-0011 C-341 (4): while the cluster does not answer, its brokers are unknown.
        brokersUp =
            unreachable(h)
                ? null
                : (int) snap.brokers().stream().filter(KafkaSnapshot.Broker::up).count();
        offline = snap.topics().stream().mapToInt(KafkaSnapshot.Topic::offline).sum();
        urp = snap.topics().stream().mapToInt(KafkaSnapshot.Topic::underReplicated).sum();
        boolean minIsrKnown = snap.topics().stream().anyMatch(t -> t.underMinIsr() >= 0);
        underMinIsr =
            minIsrKnown
                ? snap.topics().stream().mapToInt(t -> Math.max(0, t.underMinIsr())).sum()
                : null;
        topicCount = (int) snap.topics().stream().filter(t -> !t.internal()).count();
        stopped =
            (int)
                snap.topics().stream()
                    .filter(
                        t ->
                            t.watched()
                                && t.idleSeconds() != null
                                && t.idleSeconds() >= t.maxIdleSeconds())
                    .count();
        groupCount = snap.groups().size();
        stalled = (int) snap.groups().stream().filter(KafkaSnapshot.Group::stalled).count();
        inactive =
            (int) snap.groups().stream().filter(KafkaSnapshot.Group::inactiveWithLag).count();
        maxLag =
            snap.groups().stream().mapToDouble(KafkaSnapshot.Group::lagSeconds).max().orElse(0);
      }
      return new KafkaDtos.ClusterRow(
          EntityIds.format(v.id()),
          name,
          v.env(),
          sources,
          state,
          reason,
          reason == null ? null : KafkaReasons.hint(reason),
          mskArn != null ? mskArn : registered.cluster().settings().mskClusterArn(),
          snap != null ? snap.kafkaClusterId() : registered.cluster().kafkaClusterId(),
          brokersUp,
          snap == null ? null : snap.expectedBrokers(),
          snap == null ? null : snap.controllerId() >= 0,
          offline,
          urp,
          underMinIsr,
          topicCount,
          stopped,
          groupCount,
          stalled,
          inactive,
          maxLag,
          snap == null ? null : millis(snap.at()));
    }
    // MSK only (the AWS integration's CloudWatch metrics).
    String state = mskActive == null ? "unknown" : mskActive >= 1 ? "up" : "down";
    Double controllers = msk.clusterValue("aws_msk_active_controller_count", name, Aggregation.SUM);
    return new KafkaDtos.ClusterRow(
        EntityIds.format(v.id()),
        name,
        v.env(),
        sources,
        state,
        null,
        null,
        mskArn,
        null,
        null,
        members.brokers.isEmpty() ? null : members.brokers.size(),
        controllers == null ? null : controllers >= 1,
        integer(msk.clusterValue("aws_msk_offline_partitions", name, Aggregation.MAX)),
        integer(msk.clusterValue("aws_msk_under_replicated_partitions", name, Aggregation.SUM)),
        integer(msk.clusterValue("aws_msk_under_min_isr_partitions", name, Aggregation.SUM)),
        integer(msk.clusterValue("aws_msk_global_topics", name, Aggregation.MAX)),
        null,
        members.groups.isEmpty() ? null : members.groups.size(),
        null,
        null,
        msk.clusterValue("aws_msk_consumer_estimated_max_time_lag_seconds", name, Aggregation.MAX),
        null);
  }

  private static KafkaDtos.GroupRow groupRow(KafkaSnapshot.Group g) {
    return new KafkaDtos.GroupRow(
        g.entityId() == null ? null : EntityIds.format(g.entityId()),
        g.groupId(),
        g.state(),
        g.members() < 0 ? null : g.members(),
        g.offsetsUnavailable() ? null : g.lag(),
        g.offsetsUnavailable() ? null : g.lagSeconds(),
        g.stalled(),
        g.inactiveWithLag(),
        g.offsetsUnavailable(),
        g.topics().size());
  }

  /** The visible brokers and consumer groups of a cluster (member_of). */
  private static final class Members {
    final List<EntityView> brokers = new ArrayList<>();
    final List<EntityView> groups = new ArrayList<>();
  }

  private Members countMembers(long clusterEntityId, Predicate<Long> visible) {
    Members m = new Members();
    for (Relation r : catalog.relations(clusterEntityId)) {
      if (r.relation() != RelationKind.MEMBER_OF
          || r.toId() != clusterEntityId
          || !visible.test(r.fromId())) {
        continue;
      }
      catalog
          .find(r.fromId())
          .ifPresent(
              e -> {
                if (e.kind() == EntityKind.KAFKA_BROKER) {
                  m.brokers.add(e);
                } else if (e.kind() == EntityKind.KAFKA_CONSUMER_GROUP) {
                  m.groups.add(e);
                }
              });
    }
    m.brokers.sort(Comparator.comparing(EntityView::name, KafkaQueries::numeric));
    m.groups.sort(Comparator.comparing(EntityView::name));
    return m;
  }

  private @Nullable String hostOf(long brokerEntityId, Predicate<Long> visible) {
    for (Relation r : catalog.relations(brokerEntityId)) {
      if (r.relation() == RelationKind.RUNS_ON
          && r.fromId() == brokerEntityId
          && visible.test(r.toId())) {
        return EntityIds.format(r.toId());
      }
    }
    return null;
  }

  private EntityView visibleEntity(ArgosPrincipal principal, long id, EntityKind kind) {
    return catalog
        .find(id)
        .filter(e -> e.kind() == kind && catalog.canSee(principal, id))
        .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
  }

  /** The latest MSK (CloudWatch) figures of the last 15 minutes. */
  private final class Msk {
    private final ArgosPrincipal principal;
    private final @Nullable String cluster;
    private final Map<String, Map<String, Double>> cache = new HashMap<>();

    Msk(ArgosPrincipal principal, @Nullable String cluster) {
      this.principal = principal;
      this.cluster = cluster;
    }

    /** The latest value of a cluster metric for the cluster named {@code name}. */
    @Nullable Double clusterValue(String metric, String name, Aggregation space) {
      return cache
          .computeIfAbsent(
              metric + "/cluster/" + space,
              k -> latest(metric, space, Map.of(), List.of("kafka_cluster"), "kafka_cluster"))
          .get(name);
    }

    /** The latest value of a broker metric by broker id (one cluster only). */
    @Nullable Double brokerValue(String metric, String brokerId) {
      if (cluster == null) {
        return null;
      }
      return byLabel(metric, "kafka_broker").get(brokerId);
    }

    /** The latest values of a metric of this cluster by a tag or label. */
    Map<String, Double> byLabel(String metric, String key) {
      if (cluster == null) {
        return Map.of();
      }
      return cache.computeIfAbsent(
          metric + "/" + key,
          k ->
              latest(
                  metric,
                  Aggregation.MAX,
                  Map.of("kafka_cluster", List.of(cluster)),
                  List.of(key),
                  key));
    }

    /** The latest values of a consumer metric of one group of this cluster by topic. */
    Map<String, Double> groupTopics(String metric, String groupId) {
      if (cluster == null) {
        return Map.of();
      }
      return cache.computeIfAbsent(
          metric + "/group/" + groupId,
          k ->
              latest(
                  metric,
                  Aggregation.MAX,
                  Map.of("kafka_cluster", List.of(cluster), "consumer_group", List.of(groupId)),
                  List.of("topic"),
                  "topic"));
    }

    private Map<String, Double> latest(
        String metric,
        Aggregation space,
        Map<String, List<String>> filters,
        List<String> groupBy,
        String key) {
      MetricQueryService q = metrics.getIfAvailable();
      Map<String, Double> out = new HashMap<>();
      if (q == null) {
        return out;
      }
      Instant to = clock.instant().truncatedTo(ChronoUnit.MINUTES).plus(Duration.ofMinutes(1));
      Instant from = to.minus(CLOUDWATCH_WINDOW);
      try {
        MetricQueryResult r =
            q.query(
                new MetricQuery(
                    metric, filters, Aggregation.LAST, space, groupBy, from, to, CLOUDWATCH_WINDOW),
                principal);
        if (r == null) {
          return out;
        }
        for (MetricQueryResult.Series s : r.series()) {
          String group = s.group().get(key);
          Double last = null;
          for (Double d : s.values()) {
            if (d != null && !d.isNaN()) {
              last = d;
            }
          }
          if (group != null && last != null) {
            out.put(group, last);
          }
        }
      } catch (RuntimeException e) {
        LOG.debug("The MSK query of {} failed: {}", metric, e.getClass().getSimpleName());
      }
      return out;
    }
  }

  private static @Nullable Integer integer(@Nullable Double d) {
    return d == null ? null : (int) Math.round(d);
  }

  private static int numeric(String a, String b) {
    try {
      return Integer.compare(Integer.parseInt(a), Integer.parseInt(b));
    } catch (NumberFormatException e) {
      return a.compareTo(b);
    }
  }

  private static @Nullable Instant millis(@Nullable Instant instant) {
    return instant == null ? null : instant.truncatedTo(ChronoUnit.MILLIS);
  }
}
