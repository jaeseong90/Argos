/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws;

import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import io.argos.server.integrations.IntegrationTarget;
import io.argos.server.integrations.Placement;
import io.argos.server.integrations.TargetSpec;
import io.argos.server.integrations.TlsMode;
import io.argos.server.integrations.Variant;
import io.argos.server.integrations.aws.AwsGateway.CallerIdentity;
import io.argos.server.integrations.aws.AwsGateway.DbClusterInfo;
import io.argos.server.integrations.aws.AwsGateway.DbInstanceInfo;
import io.argos.server.integrations.aws.AwsGateway.MetricQuery;
import io.argos.server.integrations.aws.AwsGateway.MetricSeries;
import io.argos.server.integrations.aws.AwsGateway.RdsEvent;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.metricstore.api.MetricSink;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.jspecify.annotations.Nullable;

/** In-memory stand-ins for the CloudWatch collection's unit tests (no network). */
final class AwsFakes {

  private AwsFakes() {}

  static final String REGION = "ap-northeast-2";
  static final String KEY_ID = "AKIAIOSFODNN7EXAMPLE";
  static final String SECRET = "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY";

  /** A clock that moves only when told. */
  static final class ManualClock extends Clock {
    private Instant now;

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

  /** An RDS (or Aurora) PostgreSQL target with CloudWatch settings. */
  static CloudWatchTarget target(
      String instance, Variant variant, @Nullable String cluster, AwsAuth auth, Instant at) {
    IntegrationTarget t =
        new IntegrationTarget(
            UUID.randomUUID(),
            instance,
            new TargetSpec(
                Vendor.POSTGRESQL,
                instance + ".abcdefghij12." + REGION + ".rds.amazonaws.com",
                5432,
                null,
                "postgres",
                "mon",
                TlsMode.VERIFY_FULL,
                null,
                null),
            new Placement(variant, REGION, cluster, null, null),
            "v1:envelope",
            Map.of(),
            true,
            null,
            null,
            at,
            "admin",
            at,
            "admin");
    CloudWatchSettings s =
        new CloudWatchSettings(
            t.id(),
            true,
            auth,
            auth == AwsAuth.ACCESS_KEY ? KEY_ID : null,
            auth == AwsAuth.ACCESS_KEY,
            null,
            null,
            null,
            60,
            at);
    return new CloudWatchTarget(t, s, null);
  }

  static DbInstanceInfo rdsInstance(String id) {
    return new DbInstanceInfo(
        id,
        "db.m6g.large",
        "postgres",
        "16.4",
        "available",
        100,
        200,
        "gp3",
        null,
        true,
        REGION + "a",
        REGION + "b",
        null,
        null);
  }

  static DbInstanceInfo auroraInstance(String id, String cluster) {
    return new DbInstanceInfo(
        id,
        "db.r6g.large",
        "aurora-postgresql",
        "16.4",
        "available",
        null,
        null,
        "aurora",
        null,
        false,
        REGION + "a",
        null,
        cluster,
        null);
  }

  /** A scriptable gateway: constant values per CloudWatch metric name, minute points. */
  static final class StubGateway implements AwsGateway {
    final Map<String, DbInstanceInfo> instances = new HashMap<>();
    final Map<String, DbClusterInfo> clusters = new HashMap<>();
    final Map<String, Double> values = new HashMap<>();
    final List<RdsEvent> events = new ArrayList<>();
    final List<List<MetricQuery>> metricCalls = new ArrayList<>();
    final Set<String> fail = new HashSet<>();
    String failReason = AwsReasons.ACCESS_DENIED;
    Duration lag = Duration.ofMinutes(1);
    boolean closed;

    @Override
    public List<MetricSeries> metricData(List<MetricQuery> queries, Instant start, Instant end) {
      check("GetMetricData");
      metricCalls.add(List.copyOf(queries));
      Instant newest = end.minus(lag);
      List<MetricSeries> out = new ArrayList<>();
      for (MetricQuery q : queries) {
        Double v = values.get(q.metricName());
        List<Instant> ts = new ArrayList<>();
        List<Double> vs = new ArrayList<>();
        if (v != null) {
          for (Instant t = start.truncatedTo(ChronoUnit.MINUTES);
              t.isBefore(end);
              t = t.plusSeconds(q.periodSeconds())) {
            if (!t.isBefore(start) && !t.isAfter(newest)) {
              ts.add(t);
              vs.add(v);
            }
          }
        }
        out.add(new MetricSeries(q.id(), ts, vs, true));
      }
      return out;
    }

    @Override
    public @Nullable DbInstanceInfo describeInstance(String identifier) {
      check("DescribeDBInstances");
      return instances.get(identifier);
    }

    @Override
    public @Nullable DbClusterInfo describeCluster(String identifier) {
      check("DescribeDBClusters");
      return clusters.get(identifier);
    }

    @Override
    public List<RdsEvent> events(
        String sourceIdentifier, String sourceType, Instant start, Instant end, int max) {
      check("DescribeEvents");
      return events.stream()
          .filter(e -> e.sourceIdentifier().equals(sourceIdentifier))
          .filter(e -> e.sourceType().equals(sourceType))
          .filter(e -> !e.at().isBefore(start) && e.at().isBefore(end))
          .limit(max)
          .toList();
    }

    @Override
    public CallerIdentity callerIdentity() {
      check("GetCallerIdentity");
      return new CallerIdentity("123456789012", "arn:aws:iam::123456789012:user/argos");
    }

    @Override
    public void close() {
      closed = true;
    }

    private void check(String operation) {
      if (fail.contains(operation)) {
        throw new AwsFailure(failReason, operation + ": rds HTTP 403 AccessDenied");
      }
    }
  }

  /** Targets and events in memory. */
  static final class MemorySource implements CloudWatchSource {
    final List<CloudWatchTarget> targets = new CopyOnWriteArrayList<>();
    final Map<UUID, Instant> written = new HashMap<>();
    final Map<Long, List<RdsEvent>> stored = new HashMap<>();
    final Set<UUID> noSecret = new HashSet<>();

    @Override
    public List<CloudWatchTarget> targets() {
      return List.copyOf(targets);
    }

    @Override
    public AwsGatewayFactory.Access access(CloudWatchTarget target) {
      if (noSecret.contains(target.id())) {
        throw new AwsFailure(AwsReasons.SECRET_UNAVAILABLE, null);
      }
      return new AwsGatewayFactory.Access(
          target.region().orElseThrow(),
          target.settings().auth(),
          target.settings().accessKeyId(),
          target.settings().auth() == AwsAuth.ACCESS_KEY ? SECRET : null,
          target.settings().roleArn(),
          target.settings().externalId());
    }

    @Override
    public synchronized void pointsWritten(UUID targetId, Instant newest) {
      written.put(targetId, newest);
    }

    @Override
    public synchronized @Nullable Instant lastEventAt(long entityId) {
      List<RdsEvent> l = stored.get(entityId);
      return (l == null || l.isEmpty()) ? null : l.get(l.size() - 1).at();
    }

    @Override
    public synchronized List<RdsEvent> storeEvents(
        long entityId, @Nullable Long clusterEntityId, List<RdsEvent> events) {
      List<RdsEvent> l = stored.computeIfAbsent(entityId, k -> new ArrayList<>());
      List<RdsEvent> added = new ArrayList<>();
      for (RdsEvent e : events) {
        if (!l.contains(e)) {
          l.add(e);
          added.add(e);
        }
      }
      return added;
    }
  }

  /** Records written points. */
  static final class RecordingSink implements MetricSink {
    final List<MetricPoint> points = new CopyOnWriteArrayList<>();

    @Override
    public WriteResult write(List<MetricPoint> batch) {
      points.addAll(batch);
      return new WriteResult(batch.size(), 0, 0);
    }

    List<MetricPoint> named(String name) {
      return points.stream().filter(p -> p.name().equals(name)).toList();
    }
  }

  /** Opens one {@link StubGateway} per access (the last one is kept). */
  static final class StubFactory implements AwsGatewayFactory {
    final StubGateway gateway = new StubGateway();
    final List<Access> opened = new CopyOnWriteArrayList<>();
    @Nullable AwsFailure openFailure;

    @Override
    public AwsGateway open(Access access) {
      opened.add(access);
      if (openFailure != null) {
        throw openFailure;
      }
      gateway.closed = false;
      return gateway;
    }
  }
}
