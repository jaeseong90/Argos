/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * The read-only AWS calls of one target (one set of credentials, one region). Every method throws
 * {@link AwsFailure} for a failed call (after the client's own retries); none writes anything in
 * AWS. The server's implementation is the AWS SDK for Java v2 ({@code
 * io.argos.server.integrations.embedded.aws}); tests use stubs or the fake AWS endpoint.
 */
public interface AwsGateway extends AutoCloseable {

  /**
   * One metric of a {@code GetMetricData} call.
   *
   * @param id the query id (unique in the call, {@code [a-z][a-zA-Z0-9_]*})
   * @param namespace {@code AWS/RDS}
   * @param metricName the CloudWatch metric name
   * @param dimensions the dimensions (name to value)
   * @param stat the statistic ({@code Average}, {@code Maximum}, {@code Minimum}, {@code Sum})
   * @param periodSeconds the period (60)
   */
  record MetricQuery(
      String id,
      String namespace,
      String metricName,
      Map<String, String> dimensions,
      String stat,
      int periodSeconds) {
    public MetricQuery {
      dimensions = Map.copyOf(dimensions);
    }
  }

  /**
   * The data points of one query: parallel lists, oldest first.
   *
   * @param id the query id
   * @param timestamps the period starts
   * @param values the statistic values
   * @param complete whether CloudWatch returned all points of the window
   */
  record MetricSeries(String id, List<Instant> timestamps, List<Double> values, boolean complete) {
    public MetricSeries {
      timestamps = List.copyOf(timestamps);
      values = List.copyOf(values);
      if (timestamps.size() != values.size()) {
        throw new IllegalArgumentException("timestamps and values differ in length");
      }
    }
  }

  /**
   * The facts of {@code DescribeDBInstances} the collection uses.
   *
   * @param identifier the DB instance identifier
   * @param instanceClass e.g. {@code db.r6g.large}
   * @param engine e.g. {@code postgres}, {@code aurora-postgresql}
   * @param engineVersion the engine version
   * @param status e.g. {@code available}
   * @param allocatedStorageGib the allocated storage (not meaningful for Aurora), or null
   * @param maxAllocatedStorageGib the storage autoscaling limit, or null when off
   * @param storageType gp2, gp3, io1, io2, aurora ..., or null
   * @param iops the provisioned IOPS, or null
   * @param multiAz whether it is a Multi-AZ deployment
   * @param availabilityZone its zone, or null
   * @param secondaryAvailabilityZone the standby's zone (Multi-AZ), or null
   * @param clusterIdentifier the Aurora or Multi-AZ cluster, or null
   * @param replicaSource the source instance of a read replica, or null
   */
  record DbInstanceInfo(
      String identifier,
      @Nullable String instanceClass,
      @Nullable String engine,
      @Nullable String engineVersion,
      @Nullable String status,
      @Nullable Integer allocatedStorageGib,
      @Nullable Integer maxAllocatedStorageGib,
      @Nullable String storageType,
      @Nullable Integer iops,
      boolean multiAz,
      @Nullable String availabilityZone,
      @Nullable String secondaryAvailabilityZone,
      @Nullable String clusterIdentifier,
      @Nullable String replicaSource) {
    public DbInstanceInfo {
      Objects.requireNonNull(identifier, "identifier");
    }

    /** Whether it is an Aurora instance (cluster storage: no allocated storage). */
    public boolean aurora() {
      return engine != null && engine.startsWith("aurora");
    }
  }

  /**
   * One member of a cluster.
   *
   * @param identifier the DB instance identifier
   * @param writer whether it is the writer
   */
  record ClusterMember(String identifier, boolean writer) {}

  /**
   * The facts of {@code DescribeDBClusters} the collection uses.
   *
   * @param identifier the cluster identifier
   * @param engine the engine
   * @param status e.g. {@code available}
   * @param multiAz whether it spans zones
   * @param members the member instances
   */
  record DbClusterInfo(
      String identifier,
      @Nullable String engine,
      @Nullable String status,
      boolean multiAz,
      List<ClusterMember> members) {
    public DbClusterInfo {
      members = List.copyOf(members);
    }

    /** The writer instance, or null. */
    public @Nullable String writer() {
      return members.stream()
          .filter(ClusterMember::writer)
          .map(ClusterMember::identifier)
          .findFirst()
          .orElse(null);
    }
  }

  /**
   * One RDS event.
   *
   * @param sourceIdentifier the instance or cluster
   * @param sourceType {@code db-instance} or {@code db-cluster}
   * @param at the event time
   * @param categories the event categories (e.g. {@code failover})
   * @param message the event message
   */
  record RdsEvent(
      String sourceIdentifier,
      String sourceType,
      Instant at,
      List<String> categories,
      String message) {
    public RdsEvent {
      categories = List.copyOf(categories);
    }
  }

  /**
   * Who the credentials are ({@code GetCallerIdentity}).
   *
   * @param account the AWS account id
   * @param arn the principal
   */
  record CallerIdentity(String account, String arn) {}

  /**
   * The data points of the queries between {@code start} (inclusive) and {@code end} (exclusive),
   * every page of the answer (one call per 500 queries; the caller sends fewer).
   */
  List<MetricSeries> metricData(List<MetricQuery> queries, Instant start, Instant end);

  /** The DB instance, or null when it does not exist. */
  @Nullable DbInstanceInfo describeInstance(String identifier);

  /** The DB cluster, or null when it does not exist. */
  @Nullable DbClusterInfo describeCluster(String identifier);

  /**
   * The events of a source between {@code start} and {@code end}, oldest first, at most {@code
   * max}.
   *
   * @param sourceType {@code db-instance} or {@code db-cluster}
   */
  List<RdsEvent> events(
      String sourceIdentifier, String sourceType, Instant start, Instant end, int max);

  /** Who the credentials are. */
  CallerIdentity callerIdentity();

  /** Releases the clients (never throws). */
  @Override
  void close();
}
