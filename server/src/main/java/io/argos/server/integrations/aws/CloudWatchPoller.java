/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws;

import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import io.argos.server.integrations.aws.AwsGateway.DbClusterInfo;
import io.argos.server.integrations.aws.AwsGateway.DbInstanceInfo;
import io.argos.server.integrations.aws.AwsGateway.MetricQuery;
import io.argos.server.integrations.aws.AwsGateway.MetricSeries;
import io.argos.server.integrations.aws.AwsGateway.RdsEvent;
import io.argos.server.integrations.spi.ItemStatus;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricPoint;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Objects;
import java.util.TreeSet;
import org.jspecify.annotations.Nullable;

/**
 * What one CloudWatch poll of one target does (docs/21 section 5.4). Not thread-safe: the runner
 * runs one poll of a target at a time.
 *
 * <ol>
 *   <li>Every 15 minutes, {@code DescribeDBInstances} (and {@code DescribeDBClusters} for Aurora):
 *       engine, class, storage, Multi-AZ and cluster facts, and which metrics apply.
 *   <li>One {@code GetMetricData} call for the window from {@code interval + 10 minutes} ago to the
 *       current minute (period 60 seconds): late data points are picked up by the next polls, and a
 *       point is written once (the timestamps written per series are kept for the window). After a
 *       restart the first window reaches back to the newest point written before, at most 3 hours.
 *   <li>Derived points: free storage and freeable memory as percent of the allocated storage and of
 *       the instance class's memory, and the allocated storage, its autoscaling limit and the class
 *       memory as gauges.
 *   <li>Every 5 minutes, {@code DescribeEvents} of the instance (and of the cluster for its cluster
 *       poller): new events are stored as Database Monitoring events and counted in {@code
 *       aws_rds_events{category}}.
 * </ol>
 *
 * A failed describe or events call that the policy denies makes the poll a warning and the poll
 * goes on (the metrics alone are useful); a failed {@code GetMetricData} fails the poll.
 */
public final class CloudWatchPoller {

  /** Instance and cluster facts are read again after this. */
  public static final Duration DESCRIBE_EVERY = Duration.ofMinutes(15);

  /** Events are read this often. */
  public static final Duration EVENTS_EVERY = Duration.ofMinutes(5);

  /** How far back every window reaches beyond the interval: late data points. */
  public static final Duration LATE_WINDOW = Duration.ofMinutes(10);

  /** The longest gap a first poll after a restart fills. */
  public static final Duration MAX_BACKFILL = Duration.ofHours(3);

  /** The first events read reach back this far when none is stored. */
  public static final Duration FIRST_EVENTS = Duration.ofHours(1);

  /** Events read at most this far back. */
  public static final Duration MAX_EVENT_BACKFILL = Duration.ofDays(1);

  /**
   * The label with the database entity id on every point (unsigned decimal): alerts grouped by it
   * link to the database screen (ADR-0011 C-323), like {@code db_role_changes}.
   */
  public static final String ENTITY_LABEL = "db_entity";

  /** Events per call at most (the RDS page size limit). */
  public static final int MAX_EVENTS = 100;

  /**
   * The result of a poll.
   *
   * @param status ok, or warning with {@link #reason}
   * @param reason the warning's reason, or null
   * @param detail the warning's detail, or null
   * @param facts what the poll saw (the health facts)
   * @param metricsRequested the metrics requested from CloudWatch (billed)
   * @param points the points to write
   * @param newestPoint the newest CloudWatch data point among them, or null
   * @param newEvents the RDS events stored now
   */
  public record Outcome(
      ItemStatus status,
      @Nullable String reason,
      @Nullable String detail,
      Map<String, String> facts,
      int metricsRequested,
      List<MetricPoint> points,
      @Nullable Instant newestPoint,
      int newEvents) {}

  /** A requested metric with the entity its points go to. */
  private record Planned(MetricQuery query, RdsMetric metric, long entityId) {}

  private CloudWatchTarget target;
  private boolean clusterPoller;
  private @Nullable DbInstanceInfo instance;
  private @Nullable Instant instanceAt;
  private @Nullable DbClusterInfo cluster;
  private @Nullable Instant clusterAt;
  private @Nullable AwsFailure describeProblem;
  private final Map<String, NavigableSet<Instant>> written = new HashMap<>();
  private @Nullable Instant floor;
  private @Nullable Instant newestWritten;
  private @Nullable Instant eventsUntil;
  private @Nullable Instant eventsDueAt;

  public CloudWatchPoller(CloudWatchTarget target) {
    this.target = Objects.requireNonNull(target, "target");
    this.floor = target.lastPointAt();
    this.newestWritten = target.lastPointAt();
  }

  /** The target. */
  public CloudWatchTarget target() {
    return target;
  }

  /**
   * Takes changed settings; a change of the instance or region forgets what was read about the old
   * one.
   */
  public void update(CloudWatchTarget changed) {
    boolean sameInstance =
        changed.instanceIdentifier().equals(target.instanceIdentifier())
            && changed.region().equals(target.region());
    target = changed;
    if (!sameInstance) {
      instance = null;
      instanceAt = null;
      cluster = null;
      clusterAt = null;
      written.clear();
      eventsUntil = null;
      eventsDueAt = null;
    }
  }

  /** Whether this poller also requests the cluster metrics and events of its Aurora cluster. */
  public void clusterPoller(boolean value) {
    this.clusterPoller = value;
  }

  /** Whether this poller requests the cluster metrics. */
  public boolean clusterPoller() {
    return clusterPoller;
  }

  /** The instance facts last read, or null. */
  public @Nullable DbInstanceInfo instance() {
    return instance;
  }

  /** The metrics the next poll requests (for the daily budget). */
  public int plannedMetrics() {
    return plan(clusterIdentifier()).size();
  }

  /**
   * Runs one poll.
   *
   * @throws AwsFailure when the instance identifier is missing, the instance does not exist or
   *     {@code GetMetricData} failed
   */
  public Outcome poll(AwsGateway gateway, CloudWatchSource source, Instant now) {
    String instanceId =
        target
            .instanceIdentifier()
            .orElseThrow(
                () -> new AwsFailure(AwsReasons.CONFIGURATION, "no DB instance identifier"));
    describe(gateway, instanceId, now);
    String clusterId = clusterIdentifier();
    List<Planned> planned = plan(clusterId);
    Instant end = now.truncatedTo(ChronoUnit.MINUTES);
    Instant start = windowStart(end);
    List<MetricQuery> queries = planned.stream().map(Planned::query).toList();
    List<MetricSeries> series = gateway.metricData(queries, start, end);
    Map<String, MetricSeries> byId = new HashMap<>();
    for (MetricSeries s : series) {
      byId.put(s.id(), s);
    }
    List<MetricPoint> points = new ArrayList<>();
    int dataPoints = 0;
    Instant newest = null;
    for (Planned p : planned) {
      MetricSeries s = byId.get(p.query().id());
      if (s == null) {
        continue;
      }
      dataPoints += s.values().size();
      for (int i = 0; i < s.timestamps().size(); i++) {
        Instant ts = s.timestamps().get(i).truncatedTo(ChronoUnit.SECONDS);
        double raw = s.values().get(i);
        if (!Double.isFinite(raw) || !fresh(p.entityId(), p.metric().name(), ts, start)) {
          continue;
        }
        double value = raw * p.metric().scale();
        points.add(gauge(p.entityId(), p.metric().name(), p.metric().unit(), ts, value));
        derived(points, p, ts, value, start);
        if (newest == null || ts.isAfter(newest)) {
          newest = ts;
        }
      }
    }
    prune(start);
    if (newest != null && (newestWritten == null || newest.isAfter(newestWritten))) {
      newestWritten = newest;
    }
    capacityGauges(points, end.minus(Duration.ofMinutes(1)), start);
    String reason = null;
    String detail = null;
    if (describeProblem != null) {
      reason = describeProblem.reason();
      detail = describeProblem.detail();
    }
    int newEvents = 0;
    if (eventsDueAt == null || !now.isBefore(eventsDueAt)) {
      try {
        newEvents = events(gateway, source, instanceId, clusterId, now, points);
      } catch (AwsFailure f) {
        if (reason == null) {
          reason = f.reason();
          detail = "DescribeEvents: " + f.detail();
        }
      }
      eventsDueAt = now.plus(EVENTS_EVERY);
    }
    if (reason == null && dataPoints == 0) {
      reason = AwsReasons.NO_DATA;
      DbInstanceInfo i = instance;
      detail = (i == null || i.status() == null) ? null : "instance status " + i.status();
    }
    // GetMetricData answered: every reason left is partial (a describe or events call, no data).
    return new Outcome(
        reason == null ? ItemStatus.OK : ItemStatus.WARNING,
        reason,
        detail,
        facts(planned.size()),
        planned.size(),
        points,
        newest,
        newEvents);
  }

  private void describe(AwsGateway gateway, String instanceId, Instant now) {
    if (instance == null || instanceAt == null || !now.isBefore(instanceAt.plus(DESCRIBE_EVERY))) {
      try {
        DbInstanceInfo info = gateway.describeInstance(instanceId);
        if (info == null) {
          throw new AwsFailure(AwsReasons.INSTANCE_NOT_FOUND, instanceId);
        }
        instance = info;
        describeProblem = null;
      } catch (AwsFailure f) {
        if (!f.reason().equals(AwsReasons.ACCESS_DENIED)
            && !f.reason().equals(AwsReasons.THROTTLED)) {
          throw f;
        }
        describeProblem = new AwsFailure(f.reason(), "DescribeDBInstances: " + f.detail());
      }
      instanceAt = now;
    }
    String clusterId = clusterIdentifier();
    if (clusterPoller
        && clusterId != null
        && aurora()
        && (cluster == null
            || clusterAt == null
            || !now.isBefore(clusterAt.plus(DESCRIBE_EVERY)))) {
      try {
        cluster = gateway.describeCluster(clusterId);
      } catch (AwsFailure f) {
        if (!f.reason().equals(AwsReasons.ACCESS_DENIED)
            && !f.reason().equals(AwsReasons.THROTTLED)) {
          throw f;
        }
        if (describeProblem == null) {
          describeProblem = new AwsFailure(f.reason(), "DescribeDBClusters: " + f.detail());
        }
      }
      clusterAt = now;
    }
  }

  private @Nullable String clusterIdentifier() {
    DbInstanceInfo i = instance;
    if (i != null && i.clusterIdentifier() != null) {
      return i.clusterIdentifier().toLowerCase(Locale.ROOT);
    }
    return target.clusterIdentifier();
  }

  private boolean aurora() {
    DbInstanceInfo i = instance;
    return (i == null || i.engine() == null) ? target.aurora() : i.aurora();
  }

  private List<Planned> plan(@Nullable String clusterId) {
    DbInstanceInfo i = instance;
    String instanceId = target.instanceIdentifier().orElse("");
    List<Planned> out = new ArrayList<>();
    boolean postgres = target.vendor() == Vendor.POSTGRESQL;
    for (RdsMetric m :
        RdsMetric.instanceMetrics(
            i == null ? null : i.engine(),
            target.aurora(),
            postgres,
            i == null ? null : i.instanceClass())) {
      out.add(
          new Planned(
              query("m" + out.size(), m, Map.of("DBInstanceIdentifier", instanceId)),
              m,
              target.entityId()));
    }
    Long clusterEntity = target.clusterEntityId();
    if (clusterPoller && clusterId != null && aurora() && clusterEntity != null) {
      for (RdsMetric m : RdsMetric.clusterMetrics()) {
        out.add(
            new Planned(
                query("m" + out.size(), m, Map.of("DBClusterIdentifier", clusterId)),
                m,
                clusterEntity));
      }
    }
    return out;
  }

  private static MetricQuery query(String id, RdsMetric m, Map<String, String> dimensions) {
    return new MetricQuery(
        id,
        RdsMetric.NAMESPACE,
        m.cloudWatchName(),
        dimensions,
        m.stat(),
        RdsMetric.PERIOD_SECONDS);
  }

  private Instant windowStart(Instant end) {
    Duration usual = Duration.ofSeconds(target.settings().intervalSeconds()).plus(LATE_WINDOW);
    Instant start = end.minus(usual);
    Instant f = floor;
    if (written.isEmpty() && f != null && f.isBefore(start)) {
      start = f.truncatedTo(ChronoUnit.MINUTES);
    }
    Instant oldest = end.minus(MAX_BACKFILL);
    return start.isBefore(oldest) ? oldest : start;
  }

  /** Whether a point is new: inside the window, after the restart floor and not written yet. */
  private boolean fresh(long entityId, String name, Instant ts, Instant start) {
    if (ts.isBefore(start)) {
      return false;
    }
    Instant f = floor;
    if (f != null && !ts.isAfter(f)) {
      return false;
    }
    return written.computeIfAbsent(entityId + "/" + name, k -> new TreeSet<>()).add(ts);
  }

  private void prune(Instant start) {
    for (NavigableSet<Instant> s : written.values()) {
      s.headSet(start, false).clear();
    }
  }

  private void derived(
      List<MetricPoint> points, Planned p, Instant ts, double value, Instant start) {
    DbInstanceInfo i = instance;
    if (i == null) {
      return;
    }
    if (p.metric().name().equals(RdsMetric.FREE_STORAGE)
        && i.allocatedStorageGib() != null
        && i.allocatedStorageGib() > 0
        && fresh(p.entityId(), RdsMetric.FREE_STORAGE_PERCENT, ts, start)) {
      double total = i.allocatedStorageGib() * RdsMetric.GIB;
      points.add(
          gauge(
              p.entityId(),
              RdsMetric.FREE_STORAGE_PERCENT,
              "percent",
              ts,
              clampPercent(value / total * 100)));
    }
    Double memory = RdsMetric.classMemoryBytes(i.instanceClass());
    if (p.metric().name().equals(RdsMetric.FREEABLE_MEMORY)
        && memory != null
        && fresh(p.entityId(), RdsMetric.FREEABLE_MEMORY_PERCENT, ts, start)) {
      points.add(
          gauge(
              p.entityId(),
              RdsMetric.FREEABLE_MEMORY_PERCENT,
              "percent",
              ts,
              clampPercent(value / memory * 100)));
    }
  }

  private void capacityGauges(List<MetricPoint> points, Instant ts, Instant start) {
    DbInstanceInfo i = instance;
    if (i == null) {
      return;
    }
    long entity = target.entityId();
    Integer allocated = i.allocatedStorageGib();
    if (!i.aurora()
        && allocated != null
        && allocated > 0
        && fresh(entity, RdsMetric.STORAGE_TOTAL, ts, start)) {
      points.add(gauge(entity, RdsMetric.STORAGE_TOTAL, "bytes", ts, allocated * RdsMetric.GIB));
      Integer max = i.maxAllocatedStorageGib();
      points.add(
          gauge(entity, RdsMetric.STORAGE_MAX, "bytes", ts, max == null ? 0 : max * RdsMetric.GIB));
    }
    Double memory = RdsMetric.classMemoryBytes(i.instanceClass());
    if (memory != null && fresh(entity, RdsMetric.MEMORY_TOTAL, ts, start)) {
      points.add(gauge(entity, RdsMetric.MEMORY_TOTAL, "bytes", ts, memory));
    }
  }

  private int events(
      AwsGateway gateway,
      CloudWatchSource source,
      String instanceId,
      @Nullable String clusterId,
      Instant now,
      List<MetricPoint> points) {
    Instant since = eventsUntil;
    if (since == null) {
      Instant stored = source.lastEventAt(target.entityId());
      since = stored != null ? stored : now.minus(FIRST_EVENTS);
    } else {
      // Events become visible with a small delay: read the last minutes again (stored once).
      since = since.minus(Duration.ofMinutes(2));
    }
    Instant oldest = now.minus(MAX_EVENT_BACKFILL);
    if (since.isBefore(oldest)) {
      since = oldest;
    }
    Long clusterEntity = target.clusterEntityId();
    int count = 0;
    List<RdsEvent> instanceEvents =
        gateway.events(instanceId, "db-instance", since, now, MAX_EVENTS);
    for (RdsEvent e : source.storeEvents(target.entityId(), clusterEntity, instanceEvents)) {
      points.add(eventPoint(target.entityId(), e));
      count++;
    }
    if (clusterPoller && clusterId != null && clusterEntity != null) {
      List<RdsEvent> clusterEvents =
          gateway.events(clusterId, "db-cluster", since, now, MAX_EVENTS);
      for (RdsEvent e : source.storeEvents(clusterEntity, null, clusterEvents)) {
        points.add(eventPoint(clusterEntity, e));
        count++;
      }
    }
    eventsUntil = now;
    return count;
  }

  /** The label value of an event's first category ({@code other} without one). */
  public static String category(RdsEvent e) {
    String c = e.categories().isEmpty() ? "other" : e.categories().get(0);
    String v = c.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "_").replaceAll("^_|_$", "");
    if (v.isEmpty()) {
      return "other";
    }
    return v.length() > 32 ? v.substring(0, 32) : v;
  }

  private static MetricPoint eventPoint(long entityId, RdsEvent e) {
    return new MetricPoint(
        entityId,
        RdsMetric.EVENTS,
        Map.of("category", category(e), ENTITY_LABEL, Long.toUnsignedString(entityId)),
        MetricKind.COUNTER,
        "1",
        e.at().truncatedTo(ChronoUnit.SECONDS),
        1);
  }

  private Map<String, String> facts(int metricsPerPoll) {
    Map<String, String> f = new LinkedHashMap<>();
    DbInstanceInfo i = instance;
    if (i != null) {
      put(f, "instance_class", i.instanceClass());
      put(
          f,
          "engine",
          i.engine() == null ? null : i.engine() + " " + Objects.toString(i.engineVersion(), ""));
      put(f, "instance_status", i.status());
      f.put("multi_az", Boolean.toString(i.multiAz()));
      put(f, "storage_type", i.storageType());
      if (i.allocatedStorageGib() != null && !i.aurora()) {
        f.put("allocated_storage_gib", Integer.toString(i.allocatedStorageGib()));
      }
      if (i.maxAllocatedStorageGib() != null) {
        f.put("max_allocated_storage_gib", Integer.toString(i.maxAllocatedStorageGib()));
      }
      put(f, "availability_zone", i.availabilityZone());
    }
    DbClusterInfo c = cluster;
    if (c != null) {
      f.put("cluster", c.identifier());
      put(f, "cluster_writer", c.writer());
    }
    f.put("metrics_per_poll", Integer.toString(metricsPerPoll));
    Instant n = newestWritten;
    if (n != null) {
      f.put("newest_point", n.toString());
    }
    return f;
  }

  private static void put(Map<String, String> f, String key, @Nullable String value) {
    if (value != null && !value.isBlank()) {
      f.put(key, value.length() > 256 ? value.substring(0, 256) : value);
    }
  }

  private static double clampPercent(double v) {
    return Math.max(0, Math.min(100, v));
  }

  private static MetricPoint gauge(long entityId, String name, String unit, Instant ts, double v) {
    return new MetricPoint(
        entityId,
        name,
        Map.of(ENTITY_LABEL, Long.toUnsignedString(entityId)),
        MetricKind.GAUGE,
        unit,
        ts,
        v);
  }
}
