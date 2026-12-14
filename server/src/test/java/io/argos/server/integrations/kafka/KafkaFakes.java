/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.kafka;

import io.argos.server.entity.api.EntityAliases;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityUpsert;
import io.argos.server.entity.api.EntityView;
import io.argos.server.entity.api.RelationKind;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.metricstore.api.MetricSink;
import io.argos.server.metricstore.api.MetricTags;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/** Fakes of the Kafka integration's unit tests: an Admin API, a source, a sink and a clock. */
final class KafkaFakes {

  private KafkaFakes() {}

  /** A cluster of settings with defaults (PLAINTEXT, one bootstrap server). */
  static KafkaSettings settings(String name) {
    return settings(name, List.of(), null);
  }

  static KafkaSettings settings(
      String name, List<KafkaSettings.WatchedTopic> watched, @Nullable String mskArn) {
    return new KafkaSettings(
        name,
        "prod",
        List.of("kafka-1.example.test:9092"),
        KafkaSettings.Security.PLAINTEXT,
        null,
        null,
        null,
        true,
        mskArn,
        null,
        30,
        null,
        null,
        null,
        null,
        watched,
        300,
        null,
        true,
        Set.of());
  }

  static KafkaCluster cluster(KafkaSettings s) {
    Instant t = Instant.parse("2026-12-13T00:00:00Z");
    return new KafkaCluster(
        UUID.fromString("6b61666b-1111-4000-8000-000000000001"),
        s,
        null,
        null,
        null,
        Map.of(),
        t,
        null,
        t,
        null);
  }

  /** A clock tests move by hand. */
  static final class MutableClock extends Clock {
    private Instant now;

    MutableClock(Instant start) {
      this.now = start;
    }

    void advance(Duration d) {
      now = now.plus(d);
    }

    @Override
    public ZoneOffset getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(java.time.ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  /** One partition of the fake cluster. */
  static final class Partition {
    int leader = 1;
    int replicas = 3;
    int inSync = 3;
    long end;
  }

  /** One consumer group of the fake cluster. */
  static final class Group {
    String state = "Stable";
    int members = 1;
    final Map<KafkaAdmin.Tp, Long> committed = new HashMap<>();
  }

  /** An Admin API over in-memory state; every call is recorded. */
  static final class FakeAdmin implements KafkaAdmin {
    @Nullable String clusterId = "fake-cluster-id-1";
    int controller = 1;
    final Map<Integer, BrokerInfo> brokers = new TreeMap<>();
    final Map<String, Map<Integer, Partition>> topics = new TreeMap<>();
    final Set<String> internal = new java.util.HashSet<>();
    final Map<String, Group> groups = new TreeMap<>();
    final Map<String, Integer> minIsr = new HashMap<>();
    final List<String> calls = new CopyOnWriteArrayList<>();
    @Nullable KafkaFailure describeFailure;
    @Nullable KafkaFailure groupsFailure;
    @Nullable KafkaFailure configsFailure;
    boolean closed;

    FakeAdmin() {
      for (int i = 1; i <= 3; i++) {
        brokers.put(i, new BrokerInfo(i, "kafka-" + i + ".example.test", 9092, "az-" + i));
      }
    }

    /** Adds a topic of {@code partitions} healthy partitions. */
    FakeAdmin topic(String name, int partitions) {
      Map<Integer, Partition> p = new TreeMap<>();
      for (int i = 0; i < partitions; i++) {
        p.put(i, new Partition());
      }
      topics.put(name, p);
      return this;
    }

    Partition partition(String topic, int partition) {
      return topics.get(topic).get(partition);
    }

    /** Appends {@code n} records to every partition of {@code topic}. */
    void produce(String topic, long n) {
      topics.get(topic).values().forEach(p -> p.end += n);
    }

    Group group(String id) {
      return groups.computeIfAbsent(id, k -> new Group());
    }

    /** Commits {@code offset} for every partition of {@code topic} in {@code group}. */
    void commit(String group, String topic, long offset) {
      for (Integer p : topics.get(topic).keySet()) {
        group(group).committed.put(new Tp(topic, p), offset);
      }
    }

    @Override
    public ClusterInfo describeCluster() {
      calls.add("describeCluster");
      if (describeFailure != null) {
        throw describeFailure;
      }
      return new ClusterInfo(clusterId, controller, List.copyOf(brokers.values()));
    }

    @Override
    public List<TopicListing> listTopics() {
      calls.add("listTopics");
      List<TopicListing> out = new ArrayList<>();
      for (String t : topics.keySet()) {
        out.add(new TopicListing(t, internal.contains(t)));
      }
      return out;
    }

    @Override
    public Map<String, TopicInfo> describeTopics(Collection<String> names) {
      calls.add("describeTopics");
      Map<String, TopicInfo> out = new LinkedHashMap<>();
      for (String n : names) {
        Map<Integer, Partition> ps = topics.get(n);
        if (ps == null) {
          continue;
        }
        List<PartitionInfo> parts = new ArrayList<>();
        ps.forEach((i, p) -> parts.add(new PartitionInfo(i, p.leader, p.replicas, p.inSync)));
        out.put(n, new TopicInfo(n, internal.contains(n), parts));
      }
      return out;
    }

    @Override
    public Map<Tp, Long> endOffsets(Collection<Tp> partitions) {
      calls.add("endOffsets");
      Map<Tp, Long> out = new HashMap<>();
      for (Tp tp : partitions) {
        Partition p = topics.get(tp.topic()).get(tp.partition());
        if (p != null) {
          out.put(tp, p.end);
        }
      }
      return out;
    }

    @Override
    public List<GroupListing> listConsumerGroups() {
      calls.add("listConsumerGroups");
      if (groupsFailure != null) {
        throw groupsFailure;
      }
      List<GroupListing> out = new ArrayList<>();
      groups.forEach((id, g) -> out.add(new GroupListing(id, g.state)));
      return out;
    }

    @Override
    public GroupOffsets groupOffsets(Collection<String> groupIds) {
      calls.add("groupOffsets");
      Map<String, Map<Tp, Long>> out = new HashMap<>();
      for (String id : groupIds) {
        Group g = groups.get(id);
        if (g != null) {
          out.put(id, Map.copyOf(g.committed));
        }
      }
      return new GroupOffsets(out, Map.of());
    }

    @Override
    public Map<String, GroupDescription> describeGroups(Collection<String> groupIds) {
      calls.add("describeGroups");
      Map<String, GroupDescription> out = new HashMap<>();
      for (String id : groupIds) {
        Group g = groups.get(id);
        if (g != null) {
          out.put(id, new GroupDescription(id, g.state, g.members));
        }
      }
      return out;
    }

    @Override
    public Map<String, Integer> minInSyncReplicas(Collection<String> names) {
      calls.add("minInSyncReplicas");
      if (configsFailure != null) {
        throw configsFailure;
      }
      Map<String, Integer> out = new HashMap<>();
      for (String n : names) {
        Integer m = minIsr.get(n);
        if (m != null) {
          out.put(n, m);
        }
      }
      return out;
    }

    @Override
    public void close() {
      closed = true;
    }
  }

  /** A source of fixed clusters that records what the runner learned. */
  static final class Source implements KafkaSource {
    final List<KafkaCluster> clusters = new CopyOnWriteArrayList<>();
    final Map<UUID, Long> learned = new java.util.concurrent.ConcurrentHashMap<>();
    @Nullable String password;
    @Nullable KafkaFailure passwordFailure;

    @Override
    public List<KafkaCluster> clusters() {
      return List.copyOf(clusters);
    }

    @Override
    public @Nullable String password(KafkaCluster cluster) {
      if (passwordFailure != null) {
        throw passwordFailure;
      }
      return password;
    }

    @Override
    public void learned(
        KafkaCluster cluster,
        long entityId,
        @Nullable String kafkaClusterId,
        Map<Integer, Instant> seenBrokers) {
      learned.put(cluster.id(), entityId);
    }
  }

  /** A catalog that records upserts and aliases (the alias rule of {@code EntityAliasService}). */
  static final class Catalog implements EntityRegistry, EntityAliases {
    final List<EntityUpsert> upserts = new CopyOnWriteArrayList<>();
    final Map<String, Long> aliases = new java.util.concurrent.ConcurrentHashMap<>();

    @Override
    public long upsert(EntityUpsert upsert) {
      upserts.add(upsert);
      return resolve(upsert.kind(), upsert.identityKey());
    }

    @Override
    public void relate(long fromId, RelationKind relation, long toId, String source) {}

    @Override
    public Optional<EntityView> find(long entityId) {
      return Optional.empty();
    }

    @Override
    public Map<Long, EntityView> findAll(Collection<Long> entityIds) {
      return Map.of();
    }

    @Override
    public Set<Long> matching(EntityKind kind, Map<String, List<String>> tagFilters) {
      return Set.of();
    }

    @Override
    public List<Relation> relations(long entityId) {
      return List.of();
    }

    @Override
    public void addAlias(EntityKind kind, String aliasIdentityKey, long entityId, String source) {
      aliases.put(aliasIdentityKey, entityId);
    }

    @Override
    public void removeAlias(EntityKind kind, String aliasIdentityKey, String source) {
      aliases.remove(aliasIdentityKey);
    }

    @Override
    public long resolve(EntityKind kind, String identityKey) {
      Long id = aliases.get(identityKey);
      return id == null ? EntityIds.of(kind, identityKey) : id;
    }

    @Override
    public List<String> aliases(long entityId) {
      List<String> out = new ArrayList<>();
      aliases.forEach(
          (k, v) -> {
            if (v == entityId) {
              out.add(k);
            }
          });
      return out;
    }
  }

  /** A sink that keeps every point. */
  static final class Sink implements MetricSink {
    /**
     * The unit rule of the generic metric store ({@code PointValidation.UNIT}, package-private
     * there): the store drops a point with any other unit, so the fake refuses it too.
     */
    static final Pattern STORE_UNIT = Pattern.compile("[A-Za-z0-9_%/.]{1,32}");

    final List<MetricPoint> points = new CopyOnWriteArrayList<>();

    @Override
    public WriteResult write(List<MetricPoint> batch) {
      for (MetricPoint p : batch) {
        // What the real store would drop (name, label keys, unit) fails the test instead.
        if (!MetricTags.NAME.matcher(p.name()).matches()
            || (p.unit() != null && !STORE_UNIT.matcher(p.unit()).matches())
            || p.labels().keySet().stream()
                .anyMatch(
                    k -> !MetricTags.KEY.matcher(k).matches() || MetricTags.RESERVED.contains(k))) {
          throw new AssertionError("the metric store would drop " + p);
        }
      }
      points.addAll(batch);
      return new WriteResult(batch.size(), 0, 0);
    }

    /** The newest value of {@code name} on {@code entity} with {@code labels}. */
    Optional<Double> last(long entity, String name, Map<String, String> labels) {
      Double v = null;
      for (MetricPoint p : points) {
        if (p.entityId() == entity && p.name().equals(name) && p.labels().equals(labels)) {
          v = p.value();
        }
      }
      return Optional.ofNullable(v);
    }
  }

  /** The value of {@code name} on {@code entity} with {@code labels} in one poll's points. */
  static Optional<Double> value(
      List<MetricPoint> points, long entity, String name, Map<String, String> labels) {
    for (MetricPoint p : points) {
      if (p.entityId() == entity && p.name().equals(name) && p.labels().equals(labels)) {
        return Optional.of(p.value());
      }
    }
    return Optional.empty();
  }

  /** Whether one poll wrote {@code name} at all. */
  static boolean has(List<MetricPoint> points, String name) {
    return points.stream().anyMatch(p -> p.name().equals(name));
  }
}
