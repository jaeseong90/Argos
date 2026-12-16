/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws.account;

import io.argos.server.entity.api.EntityAliases;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityUpsert;
import io.argos.server.entity.api.EntityView;
import io.argos.server.entity.api.RelationKind;
import io.argos.server.integrations.aws.AwsAuth;
import io.argos.server.integrations.aws.AwsFailure;
import io.argos.server.integrations.aws.AwsGateway.CallerIdentity;
import io.argos.server.integrations.aws.AwsGateway.MetricQuery;
import io.argos.server.integrations.aws.AwsGateway.MetricSeries;
import io.argos.server.integrations.aws.AwsGatewayFactory.Access;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.metricstore.api.MetricSink;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.jspecify.annotations.Nullable;

/** In-memory stand-ins for the AWS account runner's unit tests (no network, no database). */
final class AccountFakes {

  private AccountFakes() {}

  static final String REGION = "ap-northeast-2";
  static final String AWS_ACCOUNT = "123456789012";

  /** A clock that moves only when told. */
  static final class ManualClock extends Clock {
    private volatile Instant now;

    ManualClock(Instant start) {
      this.now = start;
    }

    void advance(Duration d) {
      now = now.plus(d);
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  /** An account connection. */
  static AwsAccount account(
      List<String> services,
      Map<String, String> filters,
      @Nullable String envTag,
      @Nullable String teamTag,
      List<String> flowWatch,
      double costLimit,
      Instant at) {
    return new AwsAccount(
        UUID.randomUUID(),
        "prod-account",
        true,
        AwsAuth.INSTANCE_ROLE,
        null,
        false,
        null,
        null,
        new AwsAccount.Settings(
            List.of(REGION),
            new LinkedHashSet<>(services),
            filters,
            envTag,
            teamTag,
            null,
            flowWatch,
            60,
            300,
            costLimit),
        at);
  }

  /** The same connection with another monthly cap, saved a second later. */
  static AwsAccount withCap(AwsAccount a, double costLimit) {
    AwsAccount.Settings s = a.settings();
    return new AwsAccount(
        a.id(),
        a.name(),
        a.enabled(),
        a.auth(),
        a.accessKeyId(),
        a.secretStored(),
        a.roleArn(),
        a.externalId(),
        new AwsAccount.Settings(
            s.regions(),
            new LinkedHashSet<>(s.services()),
            s.ec2TagFilters(),
            s.envTag(),
            s.teamTag(),
            s.nameTag(),
            s.flowWatchClusters(),
            s.statusIntervalSeconds(),
            s.cloudWatchIntervalSeconds(),
            costLimit),
        // A saved change has a new update time (the runner reloads on it).
        a.updatedAt().plusSeconds(1));
  }

  /** The same connection with another CloudWatch depth, saved a second later. */
  static AwsAccount withDepth(AwsAccount a, AwsAccount.Depth depth) {
    return new AwsAccount(
        a.id(),
        a.name(),
        a.enabled(),
        a.auth(),
        a.accessKeyId(),
        a.secretStored(),
        a.roleArn(),
        a.externalId(),
        a.settings().withDepth(depth),
        a.updatedAt().plusSeconds(1));
  }

  /** The runner's source over a fixed list; records team assignments. */
  static final class Source implements AwsAccountSource {
    final List<AwsAccount> accounts = new CopyOnWriteArrayList<>();
    final List<String> teams = new CopyOnWriteArrayList<>();
    final Map<Long, Set<UUID>> resourceTeams = new ConcurrentHashMap<>();

    @Override
    public List<AwsAccount> accounts() {
      return List.copyOf(accounts);
    }

    @Override
    public Access access(AwsAccount account, String region) {
      return new Access(region, account.auth(), null, null, null, null);
    }

    @Override
    public boolean assignTeam(long entityId, String teamName) {
      teams.add(entityId + "=" + teamName);
      return true;
    }

    @Override
    public boolean assignTeams(long entityId, Set<UUID> teamIds) {
      return !teamIds.equals(resourceTeams.put(entityId, Set.copyOf(teamIds)));
    }
  }

  /** A scriptable account gateway. */
  static final class Gateway implements AwsAccountGateway {
    final Map<String, Ec2Instance> instances = new LinkedHashMap<>();
    final Map<String, Ec2Status> statuses = new LinkedHashMap<>();
    final Map<String, MskCluster> clusters = new LinkedHashMap<>();
    final Map<String, List<MskBroker>> nodes = new HashMap<>();
    final List<ListedMetric> listed = new ArrayList<>();
    final Map<String, Double> values = new HashMap<>();
    final Map<String, Double> dimensionValues = new HashMap<>();
    final Map<String, String> fail = new ConcurrentHashMap<>();
    final List<Map<String, String>> filtersSeen = new CopyOnWriteArrayList<>();
    final List<List<MetricQuery>> metricCalls = new CopyOnWriteArrayList<>();
    final List<Instant[]> windows = new CopyOnWriteArrayList<>();
    final List<String> listCalls = new CopyOnWriteArrayList<>();
    final Clock clock;
    @Nullable Instant pointAt;

    /**
     * Several points per series at these times (instead of {@link #pointAt}); the value of a time
     * is {@link #timedValues} {@code <metric>|<time>} when set.
     */
    @Nullable List<Instant> times;

    final Map<String, Double> timedValues = new HashMap<>();
    int opened;
    boolean closed;

    Gateway(Clock clock) {
      this.clock = clock;
    }

    void ec2(String id, String state, String type, Map<String, String> tags) {
      ec2(id, state, type, tags, false);
    }

    void ec2(String id, String state, String type, Map<String, String> tags, boolean detailed) {
      instances.put(
          id,
          new Ec2Instance(
              id,
              state,
              type,
              REGION + "a",
              "IP-10-0-0-" + id.substring(2) + "." + REGION + ".compute.internal.",
              Instant.parse("2026-12-01T00:00:00Z"),
              tags,
              detailed));
      statuses.put(id, new Ec2Status(id, state, "ok", "ok", "ok", List.of()));
    }

    void msk(String name, String state, int brokers) {
      String arn = "arn:aws:kafka:" + REGION + ":" + AWS_ACCOUNT + ":cluster/" + name + "/abc-1";
      clusters.put(
          arn,
          new MskCluster(
              arn, name, "PROVISIONED", state, "3.6.0", "kafka.m5.large", brokers, 1000));
      List<MskBroker> b = new ArrayList<>();
      for (int i = 1; i <= brokers; i++) {
        b.add(new MskBroker(i, "kafka.m5.large", List.of("b-" + i + "." + name + ".example")));
      }
      nodes.put(arn, b);
    }

    static String arn(String name) {
      return "arn:aws:kafka:" + REGION + ":" + AWS_ACCOUNT + ":cluster/" + name + "/abc-1";
    }

    private void check(String op) {
      String reason = fail.get(op);
      if (reason != null) {
        throw new AwsFailure(reason, op + " HTTP 403 AccessDenied");
      }
    }

    @Override
    public List<Ec2Instance> describeInstances(Map<String, String> tagFilters) {
      check("DescribeInstances");
      filtersSeen.add(Map.copyOf(tagFilters));
      List<Ec2Instance> out = new ArrayList<>();
      for (Ec2Instance i : instances.values()) {
        boolean match = true;
        for (Map.Entry<String, String> f : tagFilters.entrySet()) {
          match &= f.getValue().equals(i.tags().get(f.getKey()));
        }
        if (match) {
          out.add(i);
        }
      }
      return out;
    }

    @Override
    public List<Ec2Status> describeInstanceStatus() {
      check("DescribeInstanceStatus");
      return List.copyOf(statuses.values());
    }

    @Override
    public List<MskCluster> listClusters() {
      check("ListClustersV2");
      return List.copyOf(clusters.values());
    }

    @Override
    public List<MskBroker> listNodes(String clusterArn) {
      check("ListNodes");
      return nodes.getOrDefault(clusterArn, List.of());
    }

    @Override
    public List<ListedMetric> listMetrics(
        String namespace, String metricName, Map<String, String> dimensions) {
      return listMetrics(namespace, metricName, dimensions, false);
    }

    @Override
    public List<ListedMetric> listMetrics(
        String namespace, String metricName, Map<String, String> dimensions, boolean recent) {
      check("ListMetrics");
      check("ListMetrics:" + namespace);
      listCalls.add(namespace + "/" + metricName + (recent ? " recent" : ""));
      List<ListedMetric> out = new ArrayList<>();
      for (ListedMetric m : listed) {
        boolean match = m.namespace().equals(namespace) && m.metricName().equals(metricName);
        for (Map.Entry<String, String> d : dimensions.entrySet()) {
          // "*": any value of the dimension (a ListMetrics filter with the name only).
          match &=
              ANY_VALUE.equals(d.getValue())
                  ? m.dimensions().containsKey(d.getKey())
                  : d.getValue().equals(m.dimensions().get(d.getKey()));
        }
        if (match) {
          out.add(m);
        }
      }
      return out;
    }

    @Override
    public List<MetricSeries> metricData(List<MetricQuery> queries, Instant start, Instant end) {
      check("GetMetricData");
      metricCalls.add(List.copyOf(queries));
      windows.add(new Instant[] {start, end});
      // A complete point by default: ten minutes old (the runner holds a period that has not
      // ended plus the settle time).
      List<Instant> at =
          times != null
              ? times
              : List.of(
                  pointAt != null
                      ? pointAt
                      : clock
                          .instant()
                          .minus(Duration.ofMinutes(10))
                          .truncatedTo(ChronoUnit.MINUTES));
      List<MetricSeries> out = new ArrayList<>();
      for (MetricQuery q : queries) {
        Double v = dimensionValues.get(q.metricName() + "|" + new TreeMap<>(q.dimensions()));
        if (v == null) {
          v = values.get(q.metricName());
        }
        List<Instant> ts = new ArrayList<>();
        List<Double> vs = new ArrayList<>();
        // Newest first, inside [start, end) only, like CloudWatch.
        for (int i = at.size() - 1; i >= 0; i--) {
          Instant t = at.get(i);
          Double tv = timedValues.getOrDefault(q.metricName() + "|" + t, v);
          if (tv != null && !t.isBefore(start) && t.isBefore(end)) {
            ts.add(t);
            vs.add(tv);
          }
        }
        out.add(new MetricSeries(q.id(), ts, vs, true));
      }
      return out;
    }

    @Override
    public CallerIdentity callerIdentity() {
      check("GetCallerIdentity");
      return new CallerIdentity(AWS_ACCOUNT, "arn:aws:iam::" + AWS_ACCOUNT + ":user/argos");
    }

    @Override
    public void close() {
      closed = true;
    }
  }

  /** An entity catalog and alias table in memory, with the relations it was told. */
  static final class Catalog implements EntityRegistry, EntityAliases {
    final Map<Long, EntityView> views = new ConcurrentHashMap<>();
    final Map<String, Long> aliases = new ConcurrentHashMap<>();
    final List<String> relations = new CopyOnWriteArrayList<>();

    @Override
    public long upsert(EntityUpsert u) {
      long id = EntityIds.of(u.kind(), u.identityKey());
      EntityView prev = views.get(id);
      views.put(
          id,
          new EntityView(
              id,
              u.kind(),
              u.identityKey(),
              u.name(),
              u.env(),
              Map.copyOf(u.tags()),
              null,
              null,
              prev == null ? Instant.EPOCH : prev.firstSeen(),
              Instant.EPOCH));
      return id;
    }

    @Override
    public void relate(long fromId, RelationKind relation, long toId, String source) {
      String r = fromId + " " + relation + " " + toId;
      if (!relations.contains(r)) {
        relations.add(r);
      }
    }

    @Override
    public Optional<EntityView> find(long entityId) {
      return Optional.ofNullable(views.get(entityId));
    }

    @Override
    public Map<Long, EntityView> findAll(Collection<Long> entityIds) {
      Map<Long, EntityView> out = new HashMap<>();
      for (Long id : entityIds) {
        EntityView v = views.get(id);
        if (v != null) {
          out.put(id, v);
        }
      }
      return out;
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
      aliases.put(kind.key() + "|" + aliasIdentityKey, entityId);
    }

    @Override
    public void removeAlias(EntityKind kind, String aliasIdentityKey, String source) {
      aliases.remove(kind.key() + "|" + aliasIdentityKey);
    }

    @Override
    public long resolve(EntityKind kind, String identityKey) {
      Long id = aliases.get(kind.key() + "|" + identityKey);
      return id != null ? id : EntityIds.of(kind, identityKey);
    }

    @Override
    public List<String> aliases(long entityId) {
      List<String> out = new ArrayList<>();
      aliases.forEach(
          (k, v) -> {
            if (v == entityId) {
              out.add(k.substring(k.indexOf('|') + 1));
            }
          });
      return out;
    }

    EntityView one(EntityKind kind, String identity) {
      return views.get(EntityIds.of(kind, identity));
    }
  }

  /** A metric sink that keeps every point. */
  static final class Sink implements MetricSink {
    final List<MetricPoint> points = new CopyOnWriteArrayList<>();

    @Override
    public WriteResult write(List<MetricPoint> batch) {
      points.addAll(batch);
      return new WriteResult(batch.size(), 0, 0);
    }

    List<MetricPoint> named(String name) {
      return points.stream().filter(p -> p.name().equals(name)).toList();
    }

    List<MetricPoint> of(long entityId, String name) {
      return points.stream()
          .filter(p -> p.entityId() == entityId && p.name().equals(name))
          .toList();
    }

    @Nullable Double last(long entityId, String name) {
      List<MetricPoint> l = of(entityId, name);
      return l.isEmpty() ? null : l.get(l.size() - 1).value();
    }
  }
}
