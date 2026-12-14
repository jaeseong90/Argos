/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.kafka;

import io.argos.server.integrations.kafka.KafkaAdmin.BrokerInfo;
import io.argos.server.integrations.kafka.KafkaAdmin.ClusterInfo;
import io.argos.server.integrations.kafka.KafkaAdmin.GroupDescription;
import io.argos.server.integrations.kafka.KafkaAdmin.GroupListing;
import io.argos.server.integrations.kafka.KafkaAdmin.GroupOffsets;
import io.argos.server.integrations.kafka.KafkaAdmin.PartitionInfo;
import io.argos.server.integrations.kafka.KafkaAdmin.TopicInfo;
import io.argos.server.integrations.kafka.KafkaAdmin.TopicListing;
import io.argos.server.integrations.kafka.KafkaAdmin.Tp;
import io.argos.server.integrations.kafka.KafkaSettings.WatchedTopic;
import io.argos.server.integrations.spi.ItemStatus;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricPoint;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import org.jspecify.annotations.Nullable;

/**
 * One cluster's collection (docs/27 section 3.2.2 to 3.2.4): the Admin calls of a poll in order,
 * the caps, and the state kept between polls (end offset histories, committed offsets with the time
 * they last moved, the inflow of watched topics, the brokers seen in the last 24 hours, the topics'
 * {@code min.insync.replicas}). Not thread-safe: the runner polls a cluster on one thread at a
 * time.
 */
final class KafkaPoller {

  /** How long the brokers seen are remembered for the expected count (docs/27 section 2.2). */
  static final Duration BROKER_MEMORY = Duration.ofHours(24);

  /** How often the topics' {@code min.insync.replicas} are read again (docs/27 section 2.2). */
  static final Duration MIN_ISR_REFRESH = Duration.ofHours(1);

  /** Topics per describe call. */
  static final int DESCRIBE_BATCH = 200;

  private static final Set<String> NO_MEMBER_STATES = Set.of("empty", "dead");

  /**
   * What one poll did.
   *
   * @param status the health of the {@code kafka} item
   * @param reason the reason of a warning or failure, or null
   * @param detail a short detail, or null
   * @param facts what the poll learnt (counts, the Kafka cluster id)
   * @param points the metric points to write
   * @param snapshot the state for the views
   * @param clusterEntityId the cluster entity
   * @param brokersChanged whether the brokers seen changed (to be stored)
   */
  record Outcome(
      ItemStatus status,
      @Nullable String reason,
      @Nullable String detail,
      Map<String, String> facts,
      List<MetricPoint> points,
      KafkaSnapshot snapshot,
      long clusterEntityId,
      boolean brokersChanged) {}

  /** The committed offset of one partition of a group and when it last moved. */
  private static final class Progress {
    long committed;
    Instant movedAt;

    Progress(long committed, Instant movedAt) {
      this.committed = committed;
      this.movedAt = movedAt;
    }
  }

  /** The inflow of a watched topic. */
  private static final class Flow {
    long ends;
    Instant grewAt;

    Flow(long ends, Instant grewAt) {
      this.ends = ends;
      this.grewAt = grewAt;
    }
  }

  private KafkaCluster cluster;
  private final KafkaEntities entities;
  private @Nullable Pattern groupInclude;
  private @Nullable Pattern groupExclude;
  private @Nullable Pattern topicInclude;
  private @Nullable Pattern topicExclude;
  private List<Map.Entry<WatchedTopic, @Nullable Pattern>> watchedPatterns = List.of();
  private final Map<Tp, OffsetHistory> histories = new HashMap<>();
  private final Map<String, Map<Tp, Progress>> progress = new HashMap<>();
  private final Map<String, Flow> flows = new HashMap<>();
  private final Map<Integer, Instant> seenBrokers = new TreeMap<>();
  private final Map<String, Integer> minIsr = new HashMap<>();
  private @Nullable Instant minIsrAt;
  private @Nullable String kafkaClusterId;
  private @Nullable Instant lastPollAt;

  KafkaPoller(KafkaCluster cluster, KafkaEntities entities) {
    this.entities = Objects.requireNonNull(entities, "entities");
    this.cluster = cluster;
    this.kafkaClusterId = cluster.kafkaClusterId();
    this.seenBrokers.putAll(cluster.seenBrokers());
    compile();
  }

  /** The cluster as last loaded. */
  KafkaCluster cluster() {
    return cluster;
  }

  /**
   * Takes new settings; the state of topics and groups is kept unless the destination changed
   * (other bootstrap servers or MSK ARN: possibly another cluster).
   */
  void update(KafkaCluster next) {
    KafkaSettings before = cluster.settings();
    this.cluster = next;
    if (!before.bootstrapServers().equals(next.settings().bootstrapServers())
        || !Objects.equals(before.mskClusterArn(), next.settings().mskClusterArn())) {
      forgetState();
      kafkaClusterId = next.kafkaClusterId();
      seenBrokers.putAll(next.seenBrokers());
    } else if (next.kafkaClusterId() != null && kafkaClusterId == null) {
      kafkaClusterId = next.kafkaClusterId();
    }
    compile();
    entities.reset();
  }

  /** Forgets offsets, progress, flows, brokers and min ISR (another cluster). */
  private void forgetState() {
    histories.clear();
    progress.clear();
    flows.clear();
    seenBrokers.clear();
    minIsr.clear();
    minIsrAt = null;
  }

  /** The Kafka cluster id last seen, or null. */
  @Nullable String kafkaClusterId() {
    return kafkaClusterId;
  }

  /** The brokers seen in the last 24 hours. */
  Map<Integer, Instant> seenBrokers() {
    return Map.copyOf(seenBrokers);
  }

  /**
   * Registers the cluster entity without polling and returns its id: at registration and for a
   * failed poll (to write {@code kafka_cluster_up} 0). The identity does not depend on the cluster
   * answering ({@link KafkaEntities#clusterIdentity}), so a cluster that never answered alerts too.
   */
  long clusterEntity(Instant now) {
    return entities.cluster(
        cluster.settings(), KafkaEntities.clusterIdentity(cluster), kafkaClusterId, now);
  }

  /** One poll. Throws {@link KafkaFailure} when the cluster cannot be described at all. */
  Outcome poll(KafkaAdmin admin, Instant now) {
    KafkaSettings s = cluster.settings();
    ClusterInfo info = admin.describeCluster();
    if (info.clusterId() != null && !info.clusterId().isBlank()) {
      if (kafkaClusterId != null && !kafkaClusterId.equals(info.clusterId())) {
        // Another cluster answers at these addresses: nothing learnt so far applies to it.
        forgetState();
      }
      kafkaClusterId = info.clusterId();
    }
    String identity = KafkaEntities.clusterIdentity(cluster);
    long clusterEntity = entities.cluster(s, identity, kafkaClusterId, now);
    Points points = new Points(now);
    Problems problems = new Problems();
    Map<String, String> facts = new LinkedHashMap<>();
    if (kafkaClusterId != null) {
      facts.put("cluster_id", kafkaClusterId);
    }

    // Brokers and controller (docs/27 section 2.2).
    boolean brokersChanged = rememberBrokers(info, now);
    int expected = s.expectedBrokers() != null ? s.expectedBrokers() : seenBrokers.size();
    points.gauge(clusterEntity, KafkaMetrics.CLUSTER_UP, Map.of(), "1", 1);
    points.gauge(clusterEntity, KafkaMetrics.BROKERS, Map.of(), "1", info.brokers().size());
    points.gauge(clusterEntity, KafkaMetrics.BROKERS_EXPECTED, Map.of(), "1", expected);
    points.gauge(
        clusterEntity,
        KafkaMetrics.CONTROLLER_PRESENT,
        Map.of(),
        "1",
        info.controllerId() >= 0 ? 1 : 0);
    Map<Integer, BrokerInfo> current = new TreeMap<>();
    for (BrokerInfo b : info.brokers()) {
      current.put(b.id(), b);
    }
    List<KafkaSnapshot.Broker> brokerViews = new ArrayList<>();
    for (Map.Entry<Integer, Instant> e : seenBrokers.entrySet()) {
      BrokerInfo b = current.get(e.getKey());
      long brokerEntity =
          b != null
              ? entities.broker(identity, clusterEntity, b, s.env(), now)
              : entities.brokerId(identity, e.getKey());
      points.gauge(brokerEntity, KafkaMetrics.BROKER_UP, Map.of(), "1", b != null ? 1 : 0);
      brokerViews.add(
          new KafkaSnapshot.Broker(
              e.getKey(),
              brokerEntity,
              b == null ? null : b.host(),
              b == null ? 0 : b.port(),
              b == null ? null : b.rack(),
              b != null,
              e.getValue()));
    }
    facts.put("brokers", Integer.toString(info.brokers().size()));

    // Topics and partitions.
    List<TopicInfo> topics;
    try {
      topics = describeTopics(admin, problems);
    } catch (KafkaFailure f) {
      problems.add(f.reason(), f.detail());
      return finish(
          points,
          problems,
          facts,
          new KafkaSnapshot(
              now,
              kafkaClusterId,
              info.controllerId(),
              brokerViews,
              expected,
              List.of(),
              List.of(),
              problems.limit),
          clusterEntity,
          brokersChanged);
    }
    refreshMinIsr(admin, topics, problems, now);
    Map<Tp, Long> ends = endOffsets(admin, topics, problems);
    List<KafkaSnapshot.Topic> topicViews = topicMetrics(topics, ends, points, clusterEntity, now);
    facts.put("topics", Integer.toString(topics.size()));

    // Consumer groups.
    List<KafkaSnapshot.Group> groupViews =
        groups(admin, identity, clusterEntity, topics, problems, points, now);
    facts.put("groups", Integer.toString(groupViews.size()));
    lastPollAt = now;
    return finish(
        points,
        problems,
        facts,
        new KafkaSnapshot(
            now,
            kafkaClusterId,
            info.controllerId(),
            brokerViews,
            expected,
            topicViews,
            groupViews,
            problems.limit),
        clusterEntity,
        brokersChanged);
  }

  private Outcome finish(
      Points points,
      Problems problems,
      Map<String, String> facts,
      KafkaSnapshot snapshot,
      long clusterEntity,
      boolean brokersChanged) {
    if (problems.limit) {
      facts.put("limit_exceeded", "true");
    }
    return new Outcome(
        problems.status(),
        problems.reason,
        problems.detail,
        facts,
        points.list,
        snapshot,
        clusterEntity,
        brokersChanged);
  }

  private boolean rememberBrokers(ClusterInfo info, Instant now) {
    Set<Integer> before = new TreeSet<>(seenBrokers.keySet());
    for (BrokerInfo b : info.brokers()) {
      seenBrokers.put(b.id(), now);
    }
    seenBrokers.values().removeIf(at -> at.isBefore(now.minus(BROKER_MEMORY)));
    return !before.equals(seenBrokers.keySet());
  }

  private List<TopicInfo> describeTopics(KafkaAdmin admin, Problems problems) {
    List<TopicListing> listed = admin.listTopics();
    List<String> internal = new ArrayList<>();
    TreeSet<String> chosen = new TreeSet<>();
    for (TopicListing t : listed) {
      if (t.internal()) {
        internal.add(t.name());
      } else if (topicIncluded(t.name())) {
        chosen.add(t.name());
      }
    }
    List<String> names = new ArrayList<>(internal);
    int taken = 0;
    for (String name : chosen) {
      if (taken >= KafkaRules.MAX_TOPICS) {
        problems.limit("topics " + chosen.size() + " > " + KafkaRules.MAX_TOPICS);
        break;
      }
      names.add(name);
      taken++;
    }
    List<TopicInfo> out = new ArrayList<>();
    int partitions = 0;
    for (int i = 0; i < names.size(); i += DESCRIBE_BATCH) {
      List<String> batch = names.subList(i, Math.min(names.size(), i + DESCRIBE_BATCH));
      Map<String, TopicInfo> described = admin.describeTopics(batch);
      for (String name : batch) {
        TopicInfo t = described.get(name);
        if (t == null) {
          continue;
        }
        if (!t.internal() && partitions + t.partitions().size() > KafkaRules.MAX_PARTITIONS) {
          problems.limit("partitions > " + KafkaRules.MAX_PARTITIONS);
          return out;
        }
        partitions += t.partitions().size();
        out.add(t);
      }
    }
    return out;
  }

  private void refreshMinIsr(
      KafkaAdmin admin, List<TopicInfo> topics, Problems problems, Instant now) {
    List<String> wanted = new ArrayList<>();
    boolean due = minIsrAt == null || !now.isBefore(minIsrAt.plus(MIN_ISR_REFRESH));
    Set<String> present = new HashSet<>();
    for (TopicInfo t : topics) {
      present.add(t.name());
      if (due || !minIsr.containsKey(t.name())) {
        wanted.add(t.name());
      }
    }
    minIsr.keySet().retainAll(present);
    if (wanted.isEmpty()) {
      return;
    }
    try {
      for (int i = 0; i < wanted.size(); i += DESCRIBE_BATCH) {
        minIsr.putAll(
            admin.minInSyncReplicas(
                wanted.subList(i, Math.min(wanted.size(), i + DESCRIBE_BATCH))));
      }
      if (due) {
        minIsrAt = now;
      }
    } catch (KafkaFailure f) {
      // Without DESCRIBE_CONFIGS the count is not written; the rest of the poll goes on.
      problems.add(
          f.reason().equals(KafkaReasons.NOT_AUTHORIZED)
              ? KafkaReasons.CONFIGS_NOT_AUTHORIZED
              : f.reason(),
          f.detail());
      if (due) {
        minIsrAt = now;
      }
    }
  }

  private Map<Tp, Long> endOffsets(KafkaAdmin admin, List<TopicInfo> topics, Problems problems) {
    List<Tp> wanted = new ArrayList<>();
    Set<Tp> present = new HashSet<>();
    for (TopicInfo t : topics) {
      if (t.internal()) {
        continue;
      }
      for (PartitionInfo p : t.partitions()) {
        Tp tp = new Tp(t.name(), p.partition());
        present.add(tp);
        if (p.leader() >= 0) {
          wanted.add(tp);
        }
      }
    }
    histories.keySet().retainAll(present);
    if (wanted.isEmpty()) {
      return Map.of();
    }
    Map<Tp, Long> ends;
    try {
      ends = admin.endOffsets(wanted);
    } catch (KafkaFailure f) {
      problems.add(f.reason(), f.detail());
      return Map.of();
    }
    for (Map.Entry<Tp, Long> e : ends.entrySet()) {
      histories.computeIfAbsent(e.getKey(), k -> new OffsetHistory());
    }
    return ends;
  }

  private List<KafkaSnapshot.Topic> topicMetrics(
      List<TopicInfo> topics, Map<Tp, Long> ends, Points points, long clusterEntity, Instant now) {
    int offline = 0;
    int underReplicated = 0;
    int underMinIsr = 0;
    boolean minIsrKnown = false;
    double seconds =
        lastPollAt == null
            ? 0
            : Math.max(0.001, Duration.between(lastPollAt, now).toMillis() / 1e3);
    Set<String> watchedNow = new HashSet<>();
    List<KafkaSnapshot.Topic> views = new ArrayList<>();
    for (TopicInfo t : topics) {
      int tOffline = 0;
      int tUnder = 0;
      int tUnderMin = 0;
      Integer min = minIsr.get(t.name());
      for (PartitionInfo p : t.partitions()) {
        if (p.leader() < 0) {
          tOffline++;
        }
        if (p.inSync() < p.replicas()) {
          tUnder++;
        }
        if (min != null && p.inSync() < min) {
          tUnderMin++;
        }
      }
      offline += tOffline;
      underReplicated += tUnder;
      if (min != null) {
        minIsrKnown = true;
        underMinIsr += tUnderMin;
      }
      Double rate = null;
      Double idle = null;
      WatchedTopic watch = null;
      if (!t.internal()) {
        long increase = 0;
        boolean baseline = false;
        long sumEnds = 0;
        for (PartitionInfo p : t.partitions()) {
          Tp tp = new Tp(t.name(), p.partition());
          OffsetHistory h = histories.get(tp);
          Long end = ends.get(tp);
          if (h != null && end != null) {
            long before = h.newestEnd();
            if (before >= 0) {
              baseline = true;
              increase += Math.max(0, end - before);
            }
            h.add(now, end);
          }
          if (h != null && h.newestEnd() >= 0) {
            sumEnds += h.newestEnd();
          }
        }
        if (baseline) {
          points.counter(
              clusterEntity,
              KafkaMetrics.TOPIC_MESSAGES_IN,
              Map.of(KafkaMetrics.TOPIC, t.name()),
              "1",
              (double) increase);
          rate = (double) increase / seconds;
        }
        watch = watched(t.name());
        if (watch != null) {
          watchedNow.add(t.name());
          Flow f = flows.get(t.name());
          if (f == null) {
            // The count starts with the first observation (docs/27 section 3.2.4).
            f = new Flow(sumEnds, now);
            flows.put(t.name(), f);
          } else if (sumEnds != f.ends) {
            if (sumEnds > f.ends) {
              f.grewAt = now;
            }
            f.ends = sumEnds;
          }
          double idleSeconds = Math.max(0, Duration.between(f.grewAt, now).toMillis() / 1e3);
          idle = idleSeconds;
          Map<String, String> labels = Map.of(KafkaMetrics.TOPIC, t.name());
          points.gauge(clusterEntity, KafkaMetrics.TOPIC_IDLE_SECONDS, labels, "s", idleSeconds);
          points.gauge(
              clusterEntity,
              KafkaMetrics.TOPIC_INFLOW_STOPPED,
              labels,
              "1",
              idleSeconds >= watch.maxIdleSeconds() ? 1 : 0);
        }
      }
      views.add(
          new KafkaSnapshot.Topic(
              t.name(),
              t.internal(),
              t.partitions().size(),
              tOffline,
              tUnder,
              min == null ? -1 : tUnderMin,
              rate,
              watch != null,
              idle,
              watch == null ? 0 : watch.maxIdleSeconds()));
    }
    flows.keySet().retainAll(watchedNow);
    points.gauge(clusterEntity, KafkaMetrics.PARTITIONS_OFFLINE, Map.of(), "1", offline);
    points.gauge(
        clusterEntity, KafkaMetrics.PARTITIONS_UNDER_REPLICATED, Map.of(), "1", underReplicated);
    if (minIsrKnown) {
      points.gauge(
          clusterEntity, KafkaMetrics.PARTITIONS_UNDER_MIN_ISR, Map.of(), "1", underMinIsr);
    }
    return views;
  }

  private List<KafkaSnapshot.Group> groups(
      KafkaAdmin admin,
      String identity,
      long clusterEntity,
      List<TopicInfo> topics,
      Problems problems,
      Points points,
      Instant now) {
    List<GroupListing> listed;
    try {
      listed = admin.listConsumerGroups();
    } catch (KafkaFailure f) {
      problems.add(groupReason(f.reason()), f.detail());
      progress.clear();
      return List.of();
    }
    TreeMap<String, GroupListing> chosen = new TreeMap<>();
    for (GroupListing g : listed) {
      if (groupIncluded(g.groupId())) {
        chosen.put(g.groupId(), g);
      }
    }
    List<String> ids = new ArrayList<>();
    for (String id : chosen.keySet()) {
      if (ids.size() >= KafkaRules.MAX_GROUPS) {
        problems.limit("groups " + chosen.size() + " > " + KafkaRules.MAX_GROUPS);
        break;
      }
      ids.add(id);
    }
    progress.keySet().retainAll(new HashSet<>(ids));
    if (ids.isEmpty()) {
      return List.of();
    }
    GroupOffsets offsets;
    try {
      offsets = admin.groupOffsets(ids);
    } catch (KafkaFailure f) {
      problems.add(groupReason(f.reason()), f.detail());
      offsets = new GroupOffsets(Map.of(), Map.of());
    }
    if (!offsets.failed().isEmpty()) {
      String first = offsets.failed().values().iterator().next();
      problems.add(
          groupReason(first), offsets.failed().size() + " groups' offsets could not be read");
    }
    Map<String, GroupDescription> described;
    try {
      described = admin.describeGroups(ids);
    } catch (KafkaFailure f) {
      problems.add(groupReason(f.reason()), f.detail());
      described = Map.of();
    }
    Set<String> readTopics = new HashSet<>();
    for (TopicInfo t : topics) {
      if (!t.internal()) {
        readTopics.add(t.name());
      }
    }
    Duration window = Duration.ofSeconds(cluster.settings().stallWindowSeconds());
    List<KafkaSnapshot.Group> views = new ArrayList<>();
    for (String id : ids) {
      GroupDescription d = described.get(id);
      String state = d != null ? d.state() : chosen.get(id).state();
      int members = d != null ? d.members() : -1;
      boolean noMembers =
          (d != null && d.members() == 0)
              || (state != null && NO_MEMBER_STATES.contains(state.toLowerCase(Locale.ROOT)));
      Long groupEntity = entities.group(identity, clusterEntity, id, cluster.settings().env(), now);
      Map<Tp, Long> committed = offsets.offsets().get(id);
      boolean unavailable = committed == null && offsets.failed().containsKey(id);
      Map<Tp, Progress> state0 = progress.computeIfAbsent(id, k -> new HashMap<>());
      Map<String, TopicLag> byTopic = new TreeMap<>();
      Set<Tp> seen = new HashSet<>();
      if (committed != null) {
        for (Map.Entry<Tp, Long> e : committed.entrySet()) {
          Tp tp = e.getKey();
          if (!readTopics.contains(tp.topic())) {
            continue;
          }
          OffsetHistory h = histories.get(tp);
          if (h == null || h.newestEnd() < 0) {
            continue;
          }
          seen.add(tp);
          long c = e.getValue();
          long end = h.newestEnd();
          long lag = Math.max(0, end - c);
          TopicLag tl = byTopic.computeIfAbsent(tp.topic(), k -> new TopicLag());
          tl.partitions++;
          tl.lag += lag;
          tl.lagMax = Math.max(tl.lagMax, lag);
          OffsetHistory.Estimate est = lag == 0 ? null : h.estimate(c, now);
          if (est != null && est.seconds() >= tl.lagSeconds) {
            tl.lagSeconds = est.seconds();
            tl.lowerBound = est.lowerBound();
          }
          Progress p = state0.get(tp);
          if (p == null) {
            state0.put(tp, new Progress(c, now));
          } else {
            if (c > p.committed) {
              tl.consumed += c - p.committed;
              tl.consumedBaseline = true;
            } else if (c == p.committed) {
              tl.consumedBaseline = true;
            }
            if (c != p.committed || lag == 0) {
              p.committed = c;
              p.movedAt = now;
            } else if (!noMembers && !Duration.between(p.movedAt, now).minus(window).isNegative()) {
              // The stall rule (docs/27 section 2.2) applies while the group has members; a group
              // without members reports kafka_consumer_inactive_with_lag instead.
              tl.stalled = true;
            }
          }
        }
      }
      state0.keySet().retainAll(seen);
      long totalLag = 0;
      double maxSeconds = 0;
      List<KafkaSnapshot.GroupTopic> topicViews = new ArrayList<>();
      for (Map.Entry<String, TopicLag> e : byTopic.entrySet()) {
        TopicLag tl = e.getValue();
        totalLag += tl.lag;
        maxSeconds = Math.max(maxSeconds, tl.lagSeconds);
        if (groupEntity != null) {
          Map<String, String> labels = Map.of(KafkaMetrics.TOPIC, e.getKey());
          points.gauge(groupEntity, KafkaMetrics.CONSUMER_LAG, labels, "1", (double) tl.lag);
          points.gauge(groupEntity, KafkaMetrics.CONSUMER_LAG_MAX, labels, "1", (double) tl.lagMax);
          points.gauge(groupEntity, KafkaMetrics.CONSUMER_LAG_SECONDS, labels, "s", tl.lagSeconds);
          points.gauge(groupEntity, KafkaMetrics.CONSUMER_STALLED, labels, "1", tl.stalled ? 1 : 0);
          if (tl.consumedBaseline) {
            points.counter(
                groupEntity,
                KafkaMetrics.CONSUMER_MESSAGES_CONSUMED,
                labels,
                "1",
                (double) tl.consumed);
          }
        }
        topicViews.add(
            new KafkaSnapshot.GroupTopic(
                e.getKey(),
                tl.partitions,
                tl.lag,
                tl.lagMax,
                tl.lagSeconds,
                tl.lowerBound,
                tl.stalled));
      }
      boolean inactiveWithLag = noMembers && totalLag > 0;
      if (groupEntity != null) {
        if (members >= 0) {
          points.gauge(groupEntity, KafkaMetrics.CONSUMER_GROUP_MEMBERS, Map.of(), "1", members);
        }
        if (!unavailable) {
          points.gauge(
              groupEntity,
              KafkaMetrics.CONSUMER_INACTIVE_WITH_LAG,
              Map.of(),
              "1",
              inactiveWithLag ? 1 : 0);
        }
      }
      views.add(
          new KafkaSnapshot.Group(
              id,
              groupEntity,
              state,
              members,
              totalLag,
              maxSeconds,
              inactiveWithLag,
              unavailable,
              topicViews));
    }
    return views;
  }

  private static String groupReason(String reason) {
    return reason.equals(KafkaReasons.NOT_AUTHORIZED) ? KafkaReasons.GROUPS_NOT_AUTHORIZED : reason;
  }

  private @Nullable WatchedTopic watched(String topic) {
    for (Map.Entry<WatchedTopic, @Nullable Pattern> e : watchedPatterns) {
      WatchedTopic w = e.getKey();
      Pattern p = e.getValue();
      if (w.regex() ? p != null && p.matcher(topic).matches() : w.pattern().equals(topic)) {
        return w;
      }
    }
    return null;
  }

  private boolean topicIncluded(String topic) {
    return included(topic, topicInclude, topicExclude);
  }

  private boolean groupIncluded(String group) {
    return included(group, groupInclude, groupExclude);
  }

  private static boolean included(
      String name, @Nullable Pattern include, @Nullable Pattern exclude) {
    if (include != null && !include.matcher(name).matches()) {
      return false;
    }
    return exclude == null || !exclude.matcher(name).matches();
  }

  private void compile() {
    KafkaSettings s = cluster.settings();
    groupInclude = pattern(s.groupInclude());
    groupExclude = pattern(s.groupExclude());
    topicInclude = pattern(s.topicInclude());
    topicExclude = pattern(s.topicExclude());
    // Validated on save; a stored pattern that no longer compiles watches nothing.
    List<Map.Entry<WatchedTopic, @Nullable Pattern>> w = new ArrayList<>();
    for (WatchedTopic topic : s.watchedTopics()) {
      w.add(
          new java.util.AbstractMap.SimpleImmutableEntry<>(
              topic, topic.regex() ? pattern(topic.pattern()) : null));
    }
    watchedPatterns = List.copyOf(w);
  }

  private static @Nullable Pattern pattern(@Nullable String regex) {
    if (regex == null) {
      return null;
    }
    try {
      return Pattern.compile(regex);
    } catch (PatternSyntaxException e) {
      return null;
    }
  }

  /** The lag of one topic of a group (accumulated over its partitions). */
  private static final class TopicLag {
    int partitions;
    long lag;
    long lagMax;
    double lagSeconds;
    boolean lowerBound;
    boolean stalled;
    long consumed;
    boolean consumedBaseline;
  }

  /** The worst problem of a poll. */
  private static final class Problems {
    @Nullable String reason;
    @Nullable String detail;
    boolean limit;
    private ItemStatus status = ItemStatus.OK;

    void add(String code, @Nullable String text) {
      ItemStatus s = KafkaReasons.status(code);
      if (reason == null || status.worse(s) != status) {
        reason = code;
        detail = text;
        status = s;
      }
    }

    void limit(String text) {
      limit = true;
      add(KafkaReasons.LIMIT_EXCEEDED, text);
    }

    ItemStatus status() {
      return status;
    }
  }

  /** The points of one poll. */
  private static final class Points {
    final List<MetricPoint> list = new ArrayList<>();
    final Instant at;

    Points(Instant at) {
      this.at = at;
    }

    void gauge(long entity, String name, Map<String, String> labels, String unit, double value) {
      list.add(new MetricPoint(entity, name, labels, MetricKind.GAUGE, unit, at, value));
    }

    void counter(long entity, String name, Map<String, String> labels, String unit, double value) {
      list.add(new MetricPoint(entity, name, labels, MetricKind.COUNTER, unit, at, value));
    }
  }
}
