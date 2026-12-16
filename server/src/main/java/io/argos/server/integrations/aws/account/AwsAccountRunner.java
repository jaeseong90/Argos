/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws.account;

import io.argos.server.entity.api.EntityAliases;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityUpsert;
import io.argos.server.entity.api.EntityView;
import io.argos.server.entity.api.RelationKind;
import io.argos.server.integrations.aws.AwsFailure;
import io.argos.server.integrations.aws.AwsGateway.MetricQuery;
import io.argos.server.integrations.aws.AwsGateway.MetricSeries;
import io.argos.server.integrations.aws.AwsReasons;
import io.argos.server.integrations.aws.CloudWatchWindow;
import io.argos.server.integrations.aws.account.AwsAccountGateway.Ec2Event;
import io.argos.server.integrations.aws.account.AwsAccountGateway.Ec2Instance;
import io.argos.server.integrations.aws.account.AwsAccountGateway.Ec2Status;
import io.argos.server.integrations.aws.account.AwsAccountGateway.ListedMetric;
import io.argos.server.integrations.aws.account.AwsAccountGateway.MskBroker;
import io.argos.server.integrations.aws.account.AwsAccountGateway.MskCluster;
import io.argos.server.integrations.aws.account.AwsInventory.Ec2Fact;
import io.argos.server.integrations.aws.account.AwsInventory.MskFact;
import io.argos.server.integrations.aws.account.AwsMetricDiscovery.AgentFound;
import io.argos.server.integrations.aws.account.AwsMetricDiscovery.AgentMetric;
import io.argos.server.integrations.aws.account.AwsMetricDiscovery.AgentSeries;
import io.argos.server.integrations.aws.account.AwsMetricDiscovery.ExtraFound;
import io.argos.server.integrations.aws.account.AwsMetricDiscovery.ExtraSeries;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricLastPoints;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.metricstore.api.MetricSink;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongConsumer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The AWS account runner (docs/27 section 3.1, ADR-0011 C-334): polls every enabled account
 * connection in each of its regions on threads of its own ({@code argos-aws-*}, at most {@value
 * #WORKERS} polls at a time), with read-only calls only.
 *
 * <ul>
 *   <li>EC2, every status interval (60 s): {@code DescribeInstances} with the tag filters (host
 *       entities: identity the private DNS name, alias {@code ec2:<instance id>}; an alias that a
 *       host agent registered first wins) and {@code DescribeInstanceStatus} ({@code
 *       aws_ec2_running}, the status checks, the pending scheduled events; free). A terminated
 *       instance keeps {@code aws_ec2_running = 0} for 24 hours, then its entity is archived (tag
 *       {@code ec2_state = archived}) and nothing more is written for it.
 *   <li>MSK, every status interval: {@code ListClustersV2} (provisioned clusters; Serverless is
 *       counted as not supported) and {@code ListNodes}: {@code kafka_cluster} entities (identity
 *       the cluster ARN), {@code kafka_broker} entities ({@code <arn>/<broker id>}, named by the
 *       broker id, member of the cluster) and {@code aws_msk_cluster_active}. Every 15 minutes
 *       {@code ListMetrics} finds the consumer group and topic pairs with lag metrics ({@code
 *       kafka_consumer_group} entities {@code <arn>/<group id>}; at most 200 groups per cluster and
 *       50 topics per group).
 *   <li>CloudWatch, every CloudWatch interval (300 s): the EC2 and MSK metrics of docs/27 section
 *       2.2, the CloudWatch agent metrics and the extra metrics through {@code GetMetricData} (500
 *       per call). The window and which points are written follow {@link CloudWatchWindow}
 *       (ADR-0011 C-347): every completed point after its series' last written time, a period that
 *       has not ended plus the settle time held for a later poll, up to 3 hours filled after a
 *       restart from the metric store's newest points; a Sum per second is divided by the point's
 *       period. The flow-watched clusters get their total {@code aws_msk_messages_in_per_sec} per
 *       minute (the sum of every broker of that minute).
 *   <li>Metric discovery, every 15 minutes per region ({@code ListMetrics}, free, recently active
 *       only): the CloudWatch agent series ({@code cwagent}) of the known instances and the series
 *       of the extra metric entries ({@code extra_metrics}, at most 500 per entry and 5,000 per
 *       account), put on the EC2 host of their {@code InstanceId} or on an {@code aws_resource}
 *       entity that the account's teams see.
 *   <li>{@code aws_collection_ok}, every minute: 1 or 0 per health item of every region on the
 *       account and region's {@code aws_resource} entity (identity {@code aws:<AWS account
 *       id>:<region>}, labels {@code item} and {@code connection}).
 *   <li>The monthly cap (docs/27 section 3.1.5): after every discovery the monthly estimate of what
 *       every region of the account found ({@link AwsCost}) is checked against the cap. Over it,
 *       the CloudWatch requests are trimmed to fit, in a fixed order (the series of the
 *       incident-declaring templates, then those of the other templates, then the rest; within a
 *       tier by region and stable key), and the plan is {@code cost_limited} ({@link #costPlan},
 *       one WARN per change, the {@link CostListener}); the free calls (EC2 and MSK listing, status
 *       checks) go on. Nothing billable is requested before the first discovery of the account.
 *   <li>Failures: the health of the service in the region shows the reason of {@link AwsReasons}
 *       and the IAM action of the failed call; a failed step backs off (5 s doubling to 5 min,
 *       never sooner than its interval); a credentials failure reopens the clients.
 * </ul>
 */
public final class AwsAccountRunner implements AutoCloseable {

  /** The entity source of everything this runner registers. */
  public static final String SOURCE = "integration";

  /** Polls at a time. */
  public static final int WORKERS = 4;

  /** The accounts are read again after this. */
  public static final Duration RELOAD = Duration.ofSeconds(60);

  /** Consumer group and topic pairs are searched again after this. */
  public static final Duration LAG_DISCOVERY = Duration.ofMinutes(15);

  /** A terminated instance is archived this long after it was first seen terminated. */
  public static final Duration TERMINATED_KEEP = Duration.ofHours(24);

  /** The CloudWatch agent series and the extra metric series are searched again after this. */
  public static final Duration METRIC_DISCOVERY = Duration.ofMinutes(15);

  /** How often {@value #COLLECTION_OK} is written. */
  public static final Duration COLLECTION_OK_EVERY = Duration.ofMinutes(1);

  /** The self-written metric of the collection health (ADR-0011 C-347). */
  public static final String COLLECTION_OK = "aws_collection_ok";

  /** At most this many consumer groups per cluster. */
  public static final int MAX_GROUPS = 200;

  /** At most this many topics per consumer group. */
  public static final int MAX_TOPICS_PER_GROUP = 50;

  /** Queries per {@code GetMetricData} call. */
  public static final int QUERIES_PER_CALL = 500;

  /** The health item of the CloudWatch polls. */
  public static final String CLOUDWATCH = "cloudwatch";

  /** The health item of the CloudWatch agent series discovery. */
  public static final String CWAGENT = "cwagent";

  /** The health item of the extra metric series discovery. */
  public static final String EXTRA_METRICS = "extra_metrics";

  /** Cost plan status: no region discovered yet, so nothing billable is requested. */
  public static final String COST_PENDING = "pending";

  /** Cost plan status: everything discovered fits the cap. */
  public static final String COST_OK = "ok";

  /** Cost plan status: the CloudWatch requests are trimmed to fit the cap. */
  public static final String COST_LIMITED = "cost_limited";

  /** Trim tier: the series of the templates that declare incidents (kept first). */
  static final int TIER_OUTAGE = 0;

  /** Trim tier: the series of the other templates. */
  static final int TIER_ALERT = 1;

  /** Trim tier: the remaining detail series. */
  static final int TIER_DETAIL = 2;

  /** Trim tier: the extra metrics (dropped first, ADR-0011 C-347). */
  static final int TIER_EXTRA = 3;

  private static final Logger LOG = LoggerFactory.getLogger(AwsAccountRunner.class);
  private static final String NS_EC2 = "AWS/EC2";
  private static final String NS_KAFKA = "AWS/Kafka";

  /**
   * The health of one service of an account in a region.
   *
   * @param status {@code ok}, {@code warning}, {@code critical} or {@code pending}
   * @param reason a reason code of {@link AwsReasons}, or null when ok
   * @param detail the AWS error code and status, or null
   * @param permission the IAM action of the failed call, or null
   * @param lastOkAt the last success
   * @param checkedAt the last attempt
   */
  public record Health(
      String status,
      @Nullable String reason,
      @Nullable String detail,
      @Nullable String permission,
      @Nullable Instant lastOkAt,
      @Nullable Instant checkedAt) {
    static final Health PENDING = new Health("pending", null, null, null, null, null);
  }

  /**
   * What the runner knows of an account in one region.
   *
   * @param region the region
   * @param health per item ({@code ec2}, {@code msk}, {@code cloudwatch})
   * @param inventory what the CloudWatch polls cover
   * @param serverlessClusters MSK Serverless clusters seen (not supported)
   * @param awsAccount the AWS account id the credentials belong to, or null before the first call
   * @param extraMetrics the series found and polled per extra metric entry
   */
  public record RegionStatus(
      String region,
      Map<String, Health> health,
      AwsCost.Inventory inventory,
      int serverlessClusters,
      @Nullable String awsAccount,
      List<ExtraCount> extraMetrics) {}

  /**
   * The series of one extra metric entry in one region.
   *
   * @param index the entry's index in the settings
   * @param found the series {@code ListMetrics} found that match
   * @param polled those polled (the entry's cap)
   */
  public record ExtraCount(int index, int found, int polled) {}

  /** An extra metric series with the entity it is put on. */
  private record ExtraTarget(ExtraSeries series, long entityId) {}

  /**
   * What the CloudWatch polls of an account may request under its monthly cap (docs/27 section
   * 3.1.5), computed after every discovery from what every region of the account found.
   *
   * @param status {@link #COST_PENDING}, {@link #COST_OK} or {@link #COST_LIMITED}
   * @param estimateUsd the monthly estimate of everything discovered (untrimmed)
   * @param plannedUsd the monthly estimate of what is requested
   * @param limitUsd the cap
   * @param metricsPerPoll the metrics of everything discovered, per poll
   * @param requestedPerPoll the metrics requested per poll
   * @param droppedTargets the instances, clusters, brokers and group-topic pairs that lost at least
   *     one metric
   * @param checkedAt when it was computed, or null before
   */
  public record CostPlan(
      String status,
      double estimateUsd,
      double plannedUsd,
      double limitUsd,
      long metricsPerPoll,
      long requestedPerPoll,
      int droppedTargets,
      @Nullable Instant checkedAt) {

    /** The metrics per poll left out. */
    public long droppedPerPoll() {
      return metricsPerPoll - requestedPerPoll;
    }

    /** Whether the requests are trimmed. */
    public boolean limited() {
      return COST_LIMITED.equals(status);
    }
  }

  /** Told when an account's cost plan changes status or trim; {@code plan} null when it is gone. */
  @FunctionalInterface
  public interface CostListener {
    void changed(UUID accountId, @Nullable CostPlan plan);
  }

  /**
   * A cost plan with the plan ids of the metrics it requests and whether the account's extra metric
   * cap left series out.
   */
  private record PlanState(CostPlan plan, Set<String> allowed, boolean extraCapped) {}

  /** One metric of an account's plan, in its region. */
  private record Planned(String region, Target target) {
    String id() {
      return target.planId(region);
    }
  }

  /** The trim order: tier, then region, then the stable key (metrics of one key keep theirs). */
  private static final Comparator<Planned> PLAN_ORDER =
      Comparator.comparingInt((Planned p) -> p.target().tier())
          .thenComparing(Planned::region)
          .thenComparing(p -> p.target().key());

  private final Map<UUID, PlanState> plans = new ConcurrentHashMap<>();
  private final Object planLock = new Object();
  private volatile CostListener costListener = (id, plan) -> {};
  private final AwsAccountSource source;
  private final AwsAccountGatewayFactory factory;
  private final EntityRegistry entities;
  private final EntityAliases aliases;
  private final @Nullable MetricSink metrics;
  private final Clock clock;
  private final LongConsumer requested;
  private final @Nullable MetricLastPoints lastPoints;
  private final Map<String, Slot> slots = new ConcurrentHashMap<>();
  private final Object reloadLock = new Object();
  private volatile Instant nextReload = Instant.EPOCH;
  private volatile Map<UUID, AwsAccount> accounts = Map.of();
  private @Nullable ScheduledExecutorService scheduler;
  private @Nullable ThreadPoolExecutor workers;

  /** One account in one region. Polls of a slot never overlap ({@link #running}). */
  private static final class Slot {
    final String region;
    volatile AwsAccount account;
    final AtomicBoolean running = new AtomicBoolean();
    @Nullable AwsAccountGateway gateway;
    @Nullable String awsAccount;
    volatile Instant nextStatusAt;
    volatile Instant nextCloudWatchAt;
    Instant nextLagAt = Instant.EPOCH;
    final Map<String, Integer> failures = new HashMap<>();
    final Map<String, Health> health = new ConcurrentHashMap<>();
    final Map<String, Ec2Fact> instances = new ConcurrentHashMap<>();
    final Map<String, Instant> terminatedSince = new HashMap<>();
    final Map<String, MskFact> clusters = new ConcurrentHashMap<>();
    final Map<String, Map<Integer, Long>> brokerIds = new ConcurrentHashMap<>();
    final Map<String, Map<String, List<String>>> lagPairs = new ConcurrentHashMap<>();
    final Map<String, Long> groupIds = new ConcurrentHashMap<>();
    final CloudWatchWindow window;
    final Set<String> seeded = new HashSet<>();
    volatile Instant nextMetricsAt = Instant.EPOCH;
    volatile boolean discoveredMetrics;
    volatile List<AgentSeries> agentSeries = List.of();
    volatile List<ExtraTarget> extraTargets = List.of();
    volatile List<ExtraCount> extraCounts = List.of();
    volatile boolean extraEntryCapped;
    final Map<Long, Set<UUID>> resourceTeams = new ConcurrentHashMap<>();
    volatile @Nullable Long collectionEntity;
    volatile Instant nextOkAt = Instant.EPOCH;
    volatile int serverless;

    Slot(AwsAccount account, String region, Instant now) {
      this.account = account;
      this.region = region;
      this.nextStatusAt = now;
      this.nextCloudWatchAt = now;
      this.window = new CloudWatchWindow(settle(account), null);
    }
  }

  private static Duration settle(AwsAccount a) {
    return Duration.ofMinutes(a.settings().depth().settleMinutes());
  }

  public AwsAccountRunner(
      AwsAccountSource source,
      AwsAccountGatewayFactory factory,
      EntityRegistry entities,
      EntityAliases aliases,
      @Nullable MetricSink metrics,
      Clock clock,
      LongConsumer requested) {
    this(source, factory, entities, aliases, metrics, clock, requested, null);
  }

  /**
   * A runner.
   *
   * @param lastPoints the newest stored point of series (the backfill after a restart), or null
   */
  public AwsAccountRunner(
      AwsAccountSource source,
      AwsAccountGatewayFactory factory,
      EntityRegistry entities,
      EntityAliases aliases,
      @Nullable MetricSink metrics,
      Clock clock,
      LongConsumer requested,
      @Nullable MetricLastPoints lastPoints) {
    this.lastPoints = lastPoints;
    this.source = Objects.requireNonNull(source, "source");
    this.factory = Objects.requireNonNull(factory, "factory");
    this.entities = Objects.requireNonNull(entities, "entities");
    this.aliases = Objects.requireNonNull(aliases, "aliases");
    this.metrics = metrics;
    this.clock = Objects.requireNonNull(clock, "clock");
    this.requested = Objects.requireNonNull(requested, "requested");
  }

  /** Starts the scheduler (one tick a second) and the poll threads. */
  public synchronized void start() {
    if (scheduler != null) {
      return;
    }
    AtomicInteger n = new AtomicInteger();
    workers =
        new ThreadPoolExecutor(
            WORKERS,
            WORKERS,
            60,
            TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(256),
            r -> {
              Thread t = new Thread(r, "argos-aws-" + n.incrementAndGet());
              t.setDaemon(true);
              return t;
            });
    ScheduledExecutorService s =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              Thread t = new Thread(r, "argos-aws-scheduler");
              t.setDaemon(true);
              return t;
            });
    var unused = s.scheduleWithFixedDelay(this::tick, 1, 1, TimeUnit.SECONDS);
    scheduler = s;
  }

  /** Stops the threads and closes the clients. */
  @Override
  public synchronized void close() {
    ScheduledExecutorService s = scheduler;
    if (s != null) {
      s.shutdownNow();
      scheduler = null;
    }
    ThreadPoolExecutor w = workers;
    if (w != null) {
      w.shutdownNow();
      workers = null;
    }
    for (Slot slot : slots.values()) {
      closeGateway(slot);
    }
  }

  /** Reads the accounts again now; with an account id, its regions also poll now. */
  public void refresh(@Nullable UUID accountId) {
    nextReload = Instant.EPOCH;
    reload();
    if (accountId != null) {
      Instant now = clock.instant();
      for (Slot s : slots.values()) {
        if (s.account.id().equals(accountId)) {
          s.nextStatusAt = now;
          s.nextCloudWatchAt = now;
          s.nextMetricsAt = now;
        }
      }
    }
  }

  /** What the runner knows of an account, one entry per region (empty when it is not polled). */
  public List<RegionStatus> status(UUID accountId) {
    List<RegionStatus> out = new ArrayList<>();
    for (Slot s : slots.values()) {
      if (s.account.id().equals(accountId)) {
        Map<String, Health> h = new LinkedHashMap<>();
        for (String item : items(s.account)) {
          h.put(item, s.health.getOrDefault(item, Health.PENDING));
        }
        out.add(
            new RegionStatus(s.region, h, inventory(s), s.serverless, s.awsAccount, s.extraCounts));
      }
    }
    out.sort(Comparator.comparing(RegionStatus::region));
    return out;
  }

  /** Where cost plan changes go (the self metric {@code argos_aws_cost_limited}). */
  public void costListener(@Nullable CostListener listener) {
    this.costListener = listener == null ? (id, plan) -> {} : listener;
  }

  /** The current cost plan of an account ({@link #COST_PENDING} before its first discovery). */
  public CostPlan costPlan(UUID accountId) {
    PlanState ps = plans.get(accountId);
    if (ps != null) {
      return ps.plan();
    }
    AwsAccount a = accounts.get(accountId);
    double cap =
        a == null ? AwsAccount.DEFAULT_MONTHLY_COST_LIMIT : a.settings().monthlyCostLimitUsd();
    return new CostPlan(COST_PENDING, 0, 0, cap, 0, 0, 0, null);
  }

  /**
   * The inventory the runner discovered for {@code settings} of an account, or empty when some of
   * it is not known yet (docs/27 section 3.1.5, the cap on save): every region and service of the
   * settings must have been listed at least once with the same EC2 tag filter.
   */
  public Optional<AwsCost.Inventory> discovered(UUID accountId, AwsAccount.Settings settings) {
    AwsCost.Inventory total = AwsCost.Inventory.EMPTY;
    for (String region : settings.regions()) {
      Slot s = slots.get(key(accountId, region));
      if (s == null) {
        return Optional.empty();
      }
      AwsAccount.Settings known = s.account.settings();
      for (String service : AwsAccount.SERVICES) {
        if (!settings.has(service)) {
          continue;
        }
        Health h = s.health.get(service);
        if (!known.has(service) || h == null || h.lastOkAt() == null) {
          return Optional.empty();
        }
      }
      if (settings.has(AwsAccount.EC2) && !known.ec2TagFilters().equals(settings.ec2TagFilters())) {
        return Optional.empty();
      }
      // The series a discovery found belong to its agent namespace and extra metric entries.
      AwsAccount.Depth kd = known.depth();
      AwsAccount.Depth nd = settings.depth();
      boolean agent = settings.has(AwsAccount.EC2) && nd.cwagent();
      if ((agent && !nd.cwagentNamespace().equals(kd.cwagentNamespace()))
          || !nd.extraMetrics().equals(kd.extraMetrics())
          || ((agent || !nd.extraMetrics().isEmpty()) && !s.discoveredMetrics)) {
        return Optional.empty();
      }
      total = total.plus(inventory(s, settings));
    }
    return Optional.of(total);
  }

  /** What the CloudWatch polls of an account cover now (every region). */
  public AwsCost.Inventory inventory(UUID accountId) {
    AwsCost.Inventory total = AwsCost.Inventory.EMPTY;
    for (Slot s : slots.values()) {
      if (s.account.id().equals(accountId)) {
        total = total.plus(inventory(s));
      }
    }
    return total;
  }

  /** Every EC2 instance known now (archived ones included). */
  public List<Ec2Fact> instances() {
    List<Ec2Fact> out = new ArrayList<>();
    for (Slot s : slots.values()) {
      out.addAll(s.instances.values());
    }
    out.sort(Comparator.comparing(Ec2Fact::name).thenComparing(Ec2Fact::instanceId));
    return out;
  }

  /** The EC2 instance of a host entity. */
  public Optional<Ec2Fact> instance(long entityId) {
    for (Slot s : slots.values()) {
      for (Ec2Fact f : s.instances.values()) {
        if (f.entityId() == entityId) {
          return Optional.of(f);
        }
      }
    }
    return Optional.empty();
  }

  /** The MSK cluster of a kafka_cluster entity. */
  public Optional<MskFact> cluster(long entityId) {
    for (Slot s : slots.values()) {
      for (MskFact f : s.clusters.values()) {
        if (f.entityId() == entityId) {
          return Optional.of(f);
        }
      }
    }
    return Optional.empty();
  }

  /** One scheduler tick: reload when due, then start every due poll. */
  void tick() {
    try {
      if (!clock.instant().isBefore(nextReload)) {
        reload();
      }
      Instant now = clock.instant();
      collectionTick(now);
      ThreadPoolExecutor w = workers;
      for (Slot s : slots.values()) {
        if (w == null || !s.account.enabled() || !due(s, now)) {
          continue;
        }
        if (s.running.compareAndSet(false, true)) {
          try {
            w.execute(() -> runSlot(s));
          } catch (RejectedExecutionException e) {
            s.running.set(false);
          }
        }
      }
    } catch (RuntimeException e) {
      LOG.warn("AWS account scheduler tick failed: {}", e.getClass().getSimpleName());
    }
  }

  /** Polls what is due of an account in a region now, on the caller's thread (tests). */
  public void pollNow(UUID accountId, String region) {
    if (!clock.instant().isBefore(nextReload)) {
      reload();
    }
    Slot s = slots.get(key(accountId, region));
    if (s == null) {
      return;
    }
    while (!s.running.compareAndSet(false, true)) {
      Thread.onSpinWait();
    }
    runSlot(s);
  }

  private static boolean due(Slot s, Instant now) {
    return !now.isBefore(s.nextStatusAt) || !now.isBefore(s.nextCloudWatchAt);
  }

  private void reload() {
    synchronized (reloadLock) {
      Instant now = clock.instant();
      List<AwsAccount> list;
      try {
        list = source.accounts();
      } catch (RuntimeException e) {
        LOG.warn("Reading the AWS account connections failed: {}", e.getClass().getSimpleName());
        nextReload = now.plusSeconds(10);
        return;
      }
      Map<UUID, AwsAccount> byId = new HashMap<>();
      Set<String> live = new HashSet<>();
      for (AwsAccount a : list) {
        byId.put(a.id(), a);
        if (!a.enabled()) {
          continue;
        }
        for (String region : a.settings().regions()) {
          String k = key(a.id(), region);
          live.add(k);
          Slot s = slots.get(k);
          if (s == null) {
            slots.put(k, new Slot(a, region, now));
          } else if (!s.account.updatedAt().equals(a.updatedAt())) {
            s.account = a;
            closeGateway(s);
            s.window.settle(settle(a));
            s.discoveredMetrics = false;
            s.nextStatusAt = now;
            s.nextCloudWatchAt = now;
            s.nextMetricsAt = now;
          }
        }
      }
      for (String k : List.copyOf(slots.keySet())) {
        if (!live.contains(k)) {
          Slot gone = slots.remove(k);
          if (gone != null) {
            closeGateway(gone);
          }
        }
      }
      accounts = Map.copyOf(byId);
      for (UUID id : List.copyOf(plans.keySet())) {
        AwsAccount a = byId.get(id);
        if (a == null || !a.enabled()) {
          dropPlan(id);
        }
      }
      nextReload = now.plus(RELOAD);
    }
  }

  private static String key(UUID id, String region) {
    return id + "/" + region;
  }

  private static List<String> items(AwsAccount a) {
    List<String> out = new ArrayList<>();
    for (String s : AwsAccount.SERVICES) {
      if (a.settings().has(s)) {
        out.add(s);
      }
    }
    out.add(CLOUDWATCH);
    if (a.settings().has(AwsAccount.EC2) && a.settings().depth().cwagent()) {
      out.add(CWAGENT);
    }
    if (!a.settings().depth().extraMetrics().isEmpty()) {
      out.add(EXTRA_METRICS);
    }
    return out;
  }

  /** The endpoint overrides of an account in a region (service to URL). */
  private static Map<String, String> endpoints(AwsAccount a, String region) {
    Map<String, String> out = new LinkedHashMap<>();
    for (String service : AwsAccount.ENDPOINT_SERVICES) {
      String url = a.settings().depth().endpoint(service, region);
      if (url != null) {
        out.put(service, url);
      }
    }
    return out;
  }

  // --- one poll ---------------------------------------------------------------------------------

  private void runSlot(Slot s) {
    try {
      poll(s);
    } catch (RuntimeException e) {
      LOG.warn("AWS account poll of {} failed: {}", s.region, e.getClass().getSimpleName());
    } finally {
      s.running.set(false);
    }
  }

  private void poll(Slot s) {
    AwsAccount a = s.account;
    Instant now = clock.instant();
    AwsAccountGateway g = s.gateway;
    if (g == null) {
      try {
        g = factory.open(source.access(a, s.region), endpoints(a, s.region));
        s.awsAccount = g.callerIdentity().account();
        s.gateway = g;
        collectionEntity(s);
      } catch (AwsFailure f) {
        if (g != null) {
          g.close();
        }
        for (String item : items(a)) {
          fail(s, item, f, "sts:GetCallerIdentity", now);
        }
        Instant next = now.plus(backoff(s, "open", a.settings().statusIntervalSeconds()));
        s.nextStatusAt = next;
        s.nextCloudWatchAt = next;
        return;
      }
      s.failures.remove("open");
    }
    if (!now.isBefore(s.nextStatusAt)) {
      boolean ok = true;
      if (a.settings().has(AwsAccount.EC2)) {
        ok &= ec2(s, g, now);
      }
      if (a.settings().has(AwsAccount.MSK)) {
        ok &= msk(s, g, now);
      }
      int interval = a.settings().statusIntervalSeconds();
      s.nextStatusAt = now.plus(ok ? Duration.ofSeconds(interval) : backoff(s, "status", interval));
      if (!now.isBefore(s.nextMetricsAt) && s.gateway != null) {
        metricDiscovery(s, g, now);
        s.nextMetricsAt = now.plus(METRIC_DISCOVERY);
      }
      // Every discovery checks the account's monthly estimate against its cap (docs/27 3.1.5).
      PlanState ps = plan(a, now);
      extraHealth(s, ps, now);
    }
    if (!now.isBefore(s.nextCloudWatchAt) && s.gateway != null) {
      int interval = a.settings().cloudWatchIntervalSeconds();
      boolean ok = cloudWatch(s, g, now);
      s.nextCloudWatchAt =
          now.plus(ok ? Duration.ofSeconds(interval) : backoff(s, CLOUDWATCH, interval));
    }
  }

  private Duration backoff(Slot s, String step, int intervalSeconds) {
    int n = s.failures.merge(step, 1, Integer::sum);
    long seconds = Math.min(300, 5L << Math.min(6, n - 1));
    return Duration.ofSeconds(Math.max(intervalSeconds, seconds));
  }

  private void ok(Slot s, String item, Instant now) {
    s.health.put(item, new Health("ok", null, null, null, now, now));
    if (!CLOUDWATCH.equals(item)) {
      s.failures.remove("status");
    }
  }

  private void fail(Slot s, String item, AwsFailure f, String permission, Instant now) {
    Health prev = s.health.get(item);
    String status = AwsReasons.status(f.reason()).name().toLowerCase(Locale.ROOT);
    s.health.put(
        item,
        new Health(
            status,
            f.reason(),
            f.detail(),
            permission,
            prev == null ? null : prev.lastOkAt(),
            now));
    if (credentialsFailure(f.reason())) {
      closeGateway(s);
    }
  }

  private static boolean credentialsFailure(String reason) {
    return switch (reason) {
      case AwsReasons.AUTH_FAILED,
          AwsReasons.CREDENTIALS_EXPIRED,
          AwsReasons.CREDENTIALS_UNAVAILABLE,
          AwsReasons.ASSUME_ROLE_FAILED,
          AwsReasons.SECRET_UNAVAILABLE ->
          true;
      default -> false;
    };
  }

  private static void closeGateway(Slot s) {
    AwsAccountGateway g = s.gateway;
    s.gateway = null;
    if (g != null) {
      g.close();
    }
  }

  // --- EC2 --------------------------------------------------------------------------------------

  private boolean ec2(Slot s, AwsAccountGateway g, Instant now) {
    AwsAccount a = s.account;
    String step = "ec2:DescribeInstances";
    try {
      List<Ec2Instance> listed = g.describeInstances(a.settings().ec2TagFilters());
      step = "ec2:DescribeInstanceStatus";
      Map<String, Ec2Status> statuses = new HashMap<>();
      if (!listed.isEmpty()) {
        for (Ec2Status st : g.describeInstanceStatus()) {
          statuses.put(st.instanceId(), st);
        }
      }
      Set<String> seen = new HashSet<>();
      List<MetricPoint> points = new ArrayList<>();
      for (Ec2Instance i : listed) {
        seen.add(i.instanceId());
        Ec2Fact fact = instance(s, i, statuses.get(i.instanceId()), now);
        if (fact == null) {
          continue;
        }
        instancePoints(fact, statuses.get(i.instanceId()), now, points);
      }
      // Instances no longer listed (terminated an hour ago, or out of the filter).
      for (Ec2Fact f : List.copyOf(s.instances.values())) {
        if (seen.contains(f.instanceId()) || "archived".equals(f.state())) {
          continue;
        }
        Instant since = s.terminatedSince.get(f.instanceId());
        if (since != null && !now.isBefore(since.plus(TERMINATED_KEEP))) {
          archive(s, f);
        } else if (since != null) {
          points.add(point(f.entityId(), "aws_ec2_running", Map.of(), "1", now, 0));
        } else {
          s.instances.remove(f.instanceId());
        }
      }
      write(points);
      ok(s, AwsAccount.EC2, now);
      return true;
    } catch (AwsFailure f) {
      fail(s, AwsAccount.EC2, f, step, now);
      return false;
    }
  }

  /** Registers or refreshes the host entity of an instance; null once it is archived. */
  private @Nullable Ec2Fact instance(Slot s, Ec2Instance i, @Nullable Ec2Status st, Instant now) {
    AwsAccount a = s.account;
    String state = i.state();
    if ("terminated".equals(state)) {
      s.terminatedSince.putIfAbsent(i.instanceId(), now);
    } else {
      s.terminatedSince.remove(i.instanceId());
    }
    Ec2Fact prev = s.instances.get(i.instanceId());
    if (prev != null && "archived".equals(prev.state())) {
      return null;
    }
    Instant since = s.terminatedSince.get(i.instanceId());
    String name = mappedName(a, i);
    Map<String, String> mapped = new LinkedHashMap<>();
    String env = mapped(a.settings().envTag(), i, mapped);
    String team = mapped(a.settings().teamTag(), i, mapped);
    mapped(a.settings().nameTag(), i, mapped);
    // ADR-0011 C-347: the instance's other tags, unless the account turned the import off.
    Map<String, String> imported =
        a.settings().depth().importTags()
            ? AwsTagImport.imported(i.tags(), a.settings().depth().excludeTagKeys(), OWN_HOST_TAGS)
            : Map.of();
    Map<String, String> tags = new LinkedHashMap<>(imported);
    tags.putAll(mapped);
    long id = hostEntity(s, i, name, env, state, imported);
    if (since != null && !now.isBefore(since.plus(TERMINATED_KEEP))) {
      Ec2Fact f = fact(s, id, i, name, "archived", st, tags, now);
      archive(s, f);
      return null;
    }
    if (team != null && prev == null) {
      try {
        source.assignTeam(id, team);
      } catch (RuntimeException e) {
        LOG.debug("Team mapping of an EC2 host failed: {}", e.getClass().getSimpleName());
      }
    }
    Ec2Fact f = fact(s, id, i, name, state, st, tags, now);
    s.instances.put(i.instanceId(), f);
    return f;
  }

  /** The entity keys of the runner's own host tags (imported tags never replace them). */
  private static final Set<String> OWN_HOST_TAGS =
      Set.of(
          "cloud_provider",
          "cloud_region",
          "aws_instance_id",
          "aws_account",
          "availability_zone",
          "instance_type",
          "ec2_state");

  /** The CloudWatch period of an instance's metrics (ADR-0011 C-347: {@code period}). */
  static int period(AwsAccount a, boolean detailedMonitoring) {
    String p = a.settings().depth().period();
    if (AwsAccount.PERIOD_AUTO.equals(p)) {
      return detailedMonitoring ? 60 : 300;
    }
    return Integer.parseInt(p);
  }

  private static Ec2Fact fact(
      Slot s,
      long id,
      Ec2Instance i,
      String name,
      String state,
      @Nullable Ec2Status st,
      Map<String, String> tags,
      Instant now) {
    return new Ec2Fact(
        id,
        s.account.id(),
        s.region,
        i.instanceId(),
        name,
        state,
        i.instanceType(),
        i.availabilityZone(),
        i.privateDnsName(),
        i.launchTime(),
        st == null ? null : st.system(),
        st == null ? null : st.instance(),
        st == null ? null : st.ebs(),
        st == null ? List.of() : pending(st.events()),
        tags,
        now,
        period(s.account, i.detailedMonitoring()));
  }

  private void archive(Slot s, Ec2Fact f) {
    Map<String, String> tags =
        new LinkedHashMap<>(hostTags(s, f.instanceId(), f.instanceType(), f.availabilityZone()));
    tags.put("ec2_state", "archived");
    if (s.account.settings().depth().importTags()) {
      tags.putAll(
          AwsTagImport.entityTags(
              AwsTagImport.imported(
                  f.tags(), s.account.settings().depth().excludeTagKeys(), OWN_HOST_TAGS),
              AwsTagImport.ENTITY_TAGS - tags.size()));
    }
    Optional<EntityView> v = entities.find(f.entityId());
    if (v.isPresent()) {
      entities.upsert(
          new EntityUpsert(
              EntityKind.HOST, v.get().identityKey(), f.name(), v.get().env(), tags, SOURCE));
    }
    s.instances.put(
        f.instanceId(),
        new Ec2Fact(
            f.entityId(),
            f.accountId(),
            f.region(),
            f.instanceId(),
            f.name(),
            "archived",
            f.instanceType(),
            f.availabilityZone(),
            f.privateDnsName(),
            f.launchTime(),
            null,
            null,
            null,
            List.of(),
            f.tags(),
            f.seenAt(),
            f.period()));
  }

  private long hostEntity(
      Slot s,
      Ec2Instance i,
      String name,
      @Nullable String env,
      String state,
      Map<String, String> imported) {
    String alias = "ec2:" + i.instanceId();
    long resolved = aliases.resolve(EntityKind.HOST, alias);
    String identity = null;
    if (resolved != EntityIds.of(EntityKind.HOST, alias)) {
      identity = entities.find(resolved).map(EntityView::identityKey).orElse(null);
    }
    boolean registerAlias = identity == null;
    if (identity == null) {
      String dns = hostName(i.privateDnsName());
      identity = dns != null ? dns : alias;
    }
    Map<String, String> tags =
        new LinkedHashMap<>(hostTags(s, i.instanceId(), i.instanceType(), i.availabilityZone()));
    tags.put("ec2_state", state);
    // The imported EC2 tags as entity tags within the producer's 32 (ADR-0011 C-347); a tag gone
    // from the instance is gone from the host with this upsert.
    tags.putAll(AwsTagImport.entityTags(imported, AwsTagImport.ENTITY_TAGS - tags.size()));
    long id = entities.upsert(new EntityUpsert(EntityKind.HOST, identity, name, env, tags, SOURCE));
    if (registerAlias && !identity.equals(alias)) {
      try {
        aliases.addAlias(EntityKind.HOST, alias, id, SOURCE);
      } catch (RuntimeException e) {
        LOG.debug("EC2 host alias not added: {}", e.getClass().getSimpleName());
      }
    }
    return id;
  }

  private Map<String, String> hostTags(
      Slot s, String instanceId, @Nullable String type, @Nullable String zone) {
    Map<String, String> tags = new LinkedHashMap<>();
    tags.put("cloud_provider", "aws");
    tags.put("cloud_region", s.region);
    tags.put("aws_instance_id", instanceId);
    if (s.awsAccount != null && !s.awsAccount.isEmpty()) {
      tags.put("aws_account", s.awsAccount);
    }
    if (zone != null && !zone.isEmpty()) {
      tags.put("availability_zone", zone);
    }
    if (type != null && !type.isEmpty()) {
      tags.put("instance_type", type);
    }
    return tags;
  }

  /** The lower-case host name with no trailing dot, or null when it is not one. */
  static @Nullable String hostName(@Nullable String dns) {
    if (dns == null) {
      return null;
    }
    String h = dns.strip().toLowerCase(Locale.ROOT);
    while (h.endsWith(".")) {
      h = h.substring(0, h.length() - 1);
    }
    return h.isEmpty() || h.length() > 255 || !h.matches("[a-z0-9.\\-_]+") ? null : h;
  }

  private static String mappedName(AwsAccount a, Ec2Instance i) {
    String tag = a.settings().nameTag() == null ? "Name" : a.settings().nameTag();
    String v = i.tags().get(tag);
    if (v != null && !v.isBlank()) {
      return clip(v.strip());
    }
    String dns = hostName(i.privateDnsName());
    return dns != null ? dns : i.instanceId();
  }

  private static @Nullable String mapped(
      @Nullable String key, Ec2Instance i, Map<String, String> out) {
    if (key == null) {
      return null;
    }
    String v = i.tags().get(key);
    if (v == null || v.isBlank()) {
      return null;
    }
    String c = clip(v.strip());
    out.put(key, c);
    return c;
  }

  private static String clip(String v) {
    return v.length() <= 128 ? v : v.substring(0, 128);
  }

  private static List<Ec2Event> pending(List<Ec2Event> events) {
    List<Ec2Event> out = new ArrayList<>();
    for (Ec2Event e : events) {
      if (!e.done()) {
        out.add(e);
      }
    }
    return out;
  }

  private void instancePoints(
      Ec2Fact f, @Nullable Ec2Status st, Instant now, List<MetricPoint> out) {
    long id = f.entityId();
    out.add(point(id, "aws_ec2_running", Map.of(), "1", now, "running".equals(f.state()) ? 1 : 0));
    if (st == null) {
      return;
    }
    Double sys = check(st.system());
    Double inst = check(st.instance());
    Double ebs = check(st.ebs());
    if (sys != null) {
      out.add(point(id, "aws_ec2_status_check_failed_system", Map.of(), "1", now, sys));
    }
    if (inst != null) {
      out.add(point(id, "aws_ec2_status_check_failed_instance", Map.of(), "1", now, inst));
    }
    if (ebs != null) {
      out.add(point(id, "aws_ec2_status_check_failed_ebs", Map.of(), "1", now, ebs));
    }
    if (sys != null || inst != null || ebs != null) {
      boolean failed =
          (sys != null && sys > 0) || (inst != null && inst > 0) || (ebs != null && ebs > 0);
      out.add(point(id, "aws_ec2_status_check_failed", Map.of(), "1", now, failed ? 1 : 0));
    }
    if (!"terminated".equals(f.state())) {
      out.add(
          point(id, "aws_ec2_scheduled_events", Map.of(), "1", now, f.scheduledEvents().size()));
    }
  }

  /** impaired 1, ok 0, anything else (initializing, insufficient-data, not-applicable) none. */
  static @Nullable Double check(@Nullable String status) {
    if ("impaired".equals(status)) {
      return 1.0;
    }
    if ("ok".equals(status)) {
      return 0.0;
    }
    return null;
  }

  // --- MSK --------------------------------------------------------------------------------------

  private boolean msk(Slot s, AwsAccountGateway g, Instant now) {
    AwsAccount a = s.account;
    String step = "kafka:ListClustersV2";
    try {
      List<MskCluster> listed = g.listClusters();
      int serverless = 0;
      Set<String> seen = new HashSet<>();
      List<MetricPoint> points = new ArrayList<>();
      boolean lagDue = !now.isBefore(s.nextLagAt);
      for (MskCluster c : listed) {
        if (!c.provisioned()) {
          serverless++;
          continue;
        }
        seen.add(c.arn());
        boolean watched = a.settings().flowWatchClusters().contains(c.name());
        long clusterId = clusterEntity(s, c, watched);
        String identity = entities.find(clusterId).map(EntityView::identityKey).orElse(c.arn());
        step = "kafka:ListNodes";
        List<MskBroker> brokers = g.listNodes(c.arn());
        Map<Integer, Long> brokerIds = new LinkedHashMap<>();
        for (MskBroker b : brokers) {
          long bid =
              entities.upsert(
                  new EntityUpsert(
                      EntityKind.KAFKA_BROKER,
                      identity + "/" + b.brokerId(),
                      Integer.toString(b.brokerId()),
                      null,
                      brokerTags(s, b),
                      SOURCE));
          entities.relate(bid, RelationKind.MEMBER_OF, clusterId, SOURCE);
          brokerIds.put(b.brokerId(), bid);
        }
        s.brokerIds.put(c.arn(), Collections.unmodifiableMap(brokerIds));
        if (lagDue) {
          step = "cloudwatch:ListMetrics";
          lagPairs(s, g, c, identity, clusterId);
        }
        int groups = s.lagPairs.getOrDefault(c.arn(), Map.of()).size();
        s.clusters.put(
            c.arn(),
            new MskFact(
                clusterId,
                a.id(),
                s.region,
                c,
                List.copyOf(brokerIds.keySet()),
                groups,
                watched,
                now));
        points.add(
            point(
                clusterId,
                "aws_msk_cluster_active",
                Map.of(),
                "1",
                now,
                "ACTIVE".equals(c.state()) ? 1 : 0));
      }
      for (String arn : List.copyOf(s.clusters.keySet())) {
        if (!seen.contains(arn)) {
          s.clusters.remove(arn);
          s.brokerIds.remove(arn);
          s.lagPairs.remove(arn);
        }
      }
      s.serverless = serverless;
      if (lagDue) {
        s.nextLagAt = now.plus(LAG_DISCOVERY);
      }
      write(points);
      ok(s, AwsAccount.MSK, now);
      return true;
    } catch (AwsFailure f) {
      fail(s, AwsAccount.MSK, f, step, now);
      return false;
    }
  }

  private long clusterEntity(Slot s, MskCluster c, boolean watched) {
    long resolved = aliases.resolve(EntityKind.KAFKA_CLUSTER, c.arn());
    String identity = c.arn();
    String name = c.name();
    if (resolved != EntityIds.of(EntityKind.KAFKA_CLUSTER, c.arn())) {
      Optional<EntityView> v = entities.find(resolved);
      if (v.isPresent()) {
        identity = v.get().identityKey();
        name = v.get().name();
      }
    }
    Map<String, String> tags = new LinkedHashMap<>();
    tags.put("cloud_provider", "aws");
    tags.put("cloud_region", s.region);
    if (s.awsAccount != null && !s.awsAccount.isEmpty()) {
      tags.put("aws_account", s.awsAccount);
    }
    if (c.arn().length() <= 128) {
      tags.put("msk_cluster_arn", c.arn());
    }
    if (watched) {
      tags.put(AwsAccount.FLOW_WATCH_TAG, "true");
    }
    return entities.upsert(
        new EntityUpsert(EntityKind.KAFKA_CLUSTER, identity, name, null, tags, SOURCE));
  }

  private static Map<String, String> brokerTags(Slot s, MskBroker b) {
    Map<String, String> tags = new LinkedHashMap<>();
    tags.put("cloud_provider", "aws");
    tags.put("cloud_region", s.region);
    if (b.instanceType() != null && !b.instanceType().isEmpty()) {
      tags.put("instance_type", b.instanceType());
    }
    return tags;
  }

  private void lagPairs(
      Slot s, AwsAccountGateway g, MskCluster c, String identity, long clusterId) {
    List<ListedMetric> listed =
        g.listMetrics(NS_KAFKA, "EstimatedMaxTimeLag", Map.of("Cluster Name", c.name()));
    Map<String, List<String>> pairs = new LinkedHashMap<>();
    for (ListedMetric m : listed) {
      String group = m.dimensions().get("Consumer Group");
      String topic = m.dimensions().get("Topic");
      if (group == null || topic == null || group.isEmpty() || topic.isEmpty()) {
        continue;
      }
      List<String> topics = pairs.get(group);
      if (topics == null) {
        if (pairs.size() >= MAX_GROUPS) {
          continue;
        }
        topics = new ArrayList<>();
        pairs.put(group, topics);
      }
      if (topics.size() < MAX_TOPICS_PER_GROUP && !topics.contains(topic)) {
        topics.add(topic);
      }
    }
    for (String group : pairs.keySet()) {
      long gid =
          entities.upsert(
              new EntityUpsert(
                  EntityKind.KAFKA_CONSUMER_GROUP,
                  identity + "/" + group,
                  group,
                  null,
                  Map.of("cloud_provider", "aws"),
                  SOURCE));
      entities.relate(gid, RelationKind.MEMBER_OF, clusterId, SOURCE);
      s.groupIds.put(c.arn() + "/" + group, gid);
    }
    Map<String, List<String>> frozen = new LinkedHashMap<>();
    pairs.forEach((group, topics) -> frozen.put(group, List.copyOf(topics)));
    s.lagPairs.put(c.arn(), Collections.unmodifiableMap(frozen));
  }

  // --- metric discovery (ADR-0011 C-347)
  // -----------------------------------------------------------

  /**
   * Searches the CloudWatch agent series of the known instances and the series of the extra metric
   * entries ({@code ListMetrics}, recently active only). A failure keeps what was found before and
   * shows on its item.
   */
  private void metricDiscovery(Slot s, AwsAccountGateway g, Instant now) {
    AwsAccount a = s.account;
    AwsAccount.Depth d = a.settings().depth();
    if (a.settings().has(AwsAccount.EC2) && d.cwagent()) {
      try {
        Set<String> known = new HashSet<>();
        for (Ec2Fact f : s.instances.values()) {
          if (!"archived".equals(f.state())) {
            known.add(f.instanceId());
          }
        }
        List<AgentSeries> all = new ArrayList<>();
        int without = 0;
        int found = 0;
        for (AgentMetric m : AwsMetricDiscovery.AGENT_METRICS) {
          AgentFound f =
              AwsMetricDiscovery.agentSeries(
                  m,
                  g.listMetrics(d.cwagentNamespace(), m.cloudWatchName(), Map.of(), true),
                  known);
          all.addAll(f.series());
          without += f.withoutInstanceId();
          found += f.found();
        }
        s.agentSeries = List.copyOf(all);
        if (all.isEmpty() && without > 0) {
          Health prev = s.health.get(CWAGENT);
          s.health.put(
              CWAGENT,
              new Health(
                  "warning",
                  AwsReasons.CWAGENT_NO_INSTANCE_ID,
                  without + " of " + found + " agent series have no InstanceId dimension",
                  null,
                  prev == null ? null : prev.lastOkAt(),
                  now));
        } else {
          ok(s, CWAGENT, now);
        }
      } catch (AwsFailure f) {
        fail(s, CWAGENT, f, "cloudwatch:ListMetrics", now);
      }
    } else {
      s.agentSeries = List.of();
    }
    if (!d.extraMetrics().isEmpty() && s.gateway != null) {
      try {
        List<ExtraTarget> targets = new ArrayList<>();
        List<ExtraCount> counts = new ArrayList<>();
        boolean capped = false;
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < d.extraMetrics().size(); i++) {
          AwsAccount.ExtraMetric e = d.extraMetrics().get(i);
          ExtraFound f =
              AwsMetricDiscovery.extraSeries(
                  i, e, g.listMetrics(e.namespace(), e.metric(), e.dimensions(), true));
          capped |= f.capped();
          int polled = 0;
          for (ExtraSeries x : f.series()) {
            Long entity = extraEntity(s, x);
            if (entity != null
                && seen.add(entity + "|" + AwsExtraMetrics.storedName(e) + "|" + x.labels())) {
              targets.add(new ExtraTarget(x, entity));
              polled++;
            }
          }
          counts.add(new ExtraCount(i, f.found(), polled));
        }
        s.extraTargets = List.copyOf(targets);
        s.extraCounts = List.copyOf(counts);
        s.extraEntryCapped = capped;
        ok(s, EXTRA_METRICS, now);
      } catch (AwsFailure f) {
        fail(s, EXTRA_METRICS, f, "cloudwatch:ListMetrics", now);
      }
    } else {
      s.extraTargets = List.of();
      s.extraCounts = List.of();
      s.extraEntryCapped = false;
    }
    s.discoveredMetrics = true;
  }

  /**
   * The {@code extra_metrics} item after a discovery and a plan: a warning {@code
   * extra_metrics_capped} while an entry or the account found more series than are polled.
   */
  private static void extraHealth(Slot s, PlanState ps, Instant now) {
    Health h = s.health.get(EXTRA_METRICS);
    if (h == null) {
      return;
    }
    boolean capped = s.extraEntryCapped || ps.extraCapped();
    if (capped && ("ok".equals(h.status()) || AwsReasons.EXTRA_METRICS_CAPPED.equals(h.reason()))) {
      int found = 0;
      int polled = 0;
      for (ExtraCount c : s.extraCounts) {
        found += c.found();
        polled += c.polled();
      }
      s.health.put(
          EXTRA_METRICS,
          new Health(
              "warning",
              AwsReasons.EXTRA_METRICS_CAPPED,
              found + " series found, " + polled + " kept in this region",
              null,
              h.lastOkAt() == null ? now : h.lastOkAt(),
              now));
    } else if (!capped && AwsReasons.EXTRA_METRICS_CAPPED.equals(h.reason())) {
      s.health.put(EXTRA_METRICS, new Health("ok", null, null, null, now, now));
    }
  }

  /**
   * The entity an extra metric series goes on: the EC2 host of its {@code InstanceId} (null when
   * the account does not know the instance), else the {@code aws_resource} of its resource
   * dimension's value, else the account and region's resource of its namespace.
   */
  private @Nullable Long extraEntity(Slot s, ExtraSeries x) {
    if (x.instanceId() != null) {
      Ec2Fact f = s.instances.get(x.instanceId());
      return f == null || "archived".equals(f.state()) ? null : f.entityId();
    }
    String ns = x.entry().namespace();
    if (x.resource() != null && x.entry().resourceDimension() != null) {
      return resourceEntity(
          s, ns + ":" + x.entry().resourceDimension() + "=" + x.resource(), x.resource(), ns);
    }
    return resourceEntity(s, ns, ns + " / " + s.region, ns);
  }

  /**
   * Registers an {@code aws_resource} entity {@code aws:<AWS account id>:<region>:<suffix>} with
   * the account's teams; null before the AWS account id is known.
   */
  private @Nullable Long resourceEntity(Slot s, String suffix, String name, String namespace) {
    String acct = s.awsAccount;
    if (acct == null || acct.isEmpty()) {
      return null;
    }
    String identity = resourceIdentity("aws:" + acct + ":" + s.region + ":" + suffix);
    Map<String, String> tags = new LinkedHashMap<>();
    tags.put("cloud_provider", "aws");
    tags.put("cloud_region", s.region);
    tags.put("aws_account", acct);
    tags.put("aws_namespace", clip(namespace));
    long id =
        entities.upsert(
            new EntityUpsert(
                EntityKind.AWS_RESOURCE, identity, clipName(name), null, tags, SOURCE));
    resourceTeams(s, id);
    return id;
  }

  /** An identity within the catalog's 512 characters (a long one ends with a hash of the rest). */
  static String resourceIdentity(String identity) {
    if (identity.length() <= 512) {
      return identity;
    }
    try {
      byte[] h =
          MessageDigest.getInstance("SHA-256").digest(identity.getBytes(StandardCharsets.UTF_8));
      return identity.substring(0, 495) + "#" + HexFormat.of().formatHex(h, 0, 8);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String clipName(String name) {
    return name.length() <= 255 ? name : name.substring(0, 255);
  }

  /** Gives an aws_resource entity the account's teams when they changed. */
  private void resourceTeams(Slot s, long entityId) {
    Set<UUID> teams = Set.copyOf(s.account.settings().depth().teams());
    if (teams.equals(s.resourceTeams.get(entityId))) {
      return;
    }
    try {
      source.assignTeams(entityId, teams);
      s.resourceTeams.put(entityId, teams);
    } catch (RuntimeException e) {
      LOG.debug("Teams of an AWS resource not assigned: {}", e.getClass().getSimpleName());
    }
  }

  /**
   * The account and region's {@code aws_resource} entity (identity {@code aws:<AWS account
   * id>:<region>}, alias {@code aws-conn:<connection id>:<region>}), which carries {@value
   * #COLLECTION_OK}; found by its alias while the AWS account id is not known (credentials that
   * fail since a restart).
   */
  private void collectionEntity(Slot s) {
    String alias = "aws-conn:" + s.account.id() + ":" + s.region;
    String acct = s.awsAccount;
    try {
      if (acct != null && !acct.isEmpty()) {
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("cloud_provider", "aws");
        tags.put("cloud_region", s.region);
        tags.put("aws_account", acct);
        long id =
            entities.upsert(
                new EntityUpsert(
                    EntityKind.AWS_RESOURCE,
                    "aws:" + acct + ":" + s.region,
                    clipName(s.account.name() + " / " + s.region),
                    null,
                    tags,
                    SOURCE));
        if (aliases.resolve(EntityKind.AWS_RESOURCE, alias) != id) {
          aliases.addAlias(EntityKind.AWS_RESOURCE, alias, id, SOURCE);
        }
        resourceTeams(s, id);
        s.collectionEntity = id;
        return;
      }
      long resolved = aliases.resolve(EntityKind.AWS_RESOURCE, alias);
      if (entities.find(resolved).isPresent()) {
        s.collectionEntity = resolved;
      }
    } catch (RuntimeException e) {
      LOG.debug("AWS collection entity not registered: {}", e.getClass().getSimpleName());
    }
  }

  /**
   * Writes {@value #COLLECTION_OK} of every slot whose minute is due: 1 for an item that works, 0
   * for one that fails, that found nothing it can collect, whose CloudWatch polls returned no data
   * point or that the cost cap trims to nothing; nothing for an item not tried yet.
   */
  public void collectionTick(Instant now) {
    List<MetricPoint> points = new ArrayList<>();
    for (Slot s : slots.values()) {
      if (!s.account.enabled() || now.isBefore(s.nextOkAt)) {
        continue;
      }
      Instant minute = now.truncatedTo(ChronoUnit.MINUTES);
      s.nextOkAt = minute.plus(COLLECTION_OK_EVERY);
      if (s.collectionEntity == null) {
        collectionEntity(s);
      }
      Long entity = s.collectionEntity;
      if (entity == null) {
        continue;
      }
      PlanState ps = plans.get(s.account.id());
      for (String item : items(s.account)) {
        Health h = s.health.get(item);
        Double v = collectionValue(item, h, ps == null ? null : ps.plan());
        if (v != null) {
          points.add(
              point(
                  entity,
                  COLLECTION_OK,
                  Map.of("item", item, "connection", s.account.id().toString()),
                  "1",
                  minute,
                  v));
        }
      }
    }
    write(points);
  }

  static @Nullable Double collectionValue(
      String item, @Nullable Health h, @Nullable CostPlan plan) {
    if (h == null || "pending".equals(h.status())) {
      return null;
    }
    if ("ok".equals(h.status())) {
      return 1.0;
    }
    if ("warning".equals(h.status())) {
      if (AwsReasons.EXTRA_METRICS_CAPPED.equals(h.reason())) {
        return 1.0;
      }
      if (AwsReasons.COST_LIMIT.equals(h.reason())) {
        return plan != null && plan.requestedPerPoll() > 0 ? 1.0 : 0.0;
      }
    }
    return 0.0;
  }

  // --- CloudWatch -------------------------------------------------------------------------------

  /**
   * One CloudWatch query and where its value goes.
   *
   * @param key the stable key of what it measures ({@code ec2/<instance id>}, {@code msk/<arn>},
   *     {@code msk/<arn>/b/<broker id>}, {@code msk/<arn>/g/<group>/<topic>}): the trim order
   * @param tier the trim tier ({@link #tier})
   */
  private record Target(
      MetricQuery query,
      long entityId,
      String metric,
      Map<String, String> labels,
      String unit,
      double divisor,
      String key,
      int tier) {

    Target tier(int newTier) {
      return new Target(query, entityId, metric, labels, unit, divisor, key, newTier);
    }

    /** The identity of this metric in a cost plan, stable from poll to poll. */
    String planId(String region) {
      return region + "|" + key + "|" + metric + "|" + labels;
    }
  }

  private boolean cloudWatch(Slot s, AwsAccountGateway g, Instant now) {
    AwsAccount a = s.account;
    PlanState ps = plan(a, now);
    if (COST_PENDING.equals(ps.plan().status())) {
      // Nothing discovered yet: nothing billable is requested before the estimate is checked.
      return true;
    }
    List<Target> targets = new ArrayList<>();
    for (Target t : targets(s, a)) {
      if (ps.allowed().contains(t.planId(s.region))) {
        targets.add(t);
      }
    }
    CloudWatchWindow w = s.window;
    Instant end = CloudWatchWindow.end(now);
    if (targets.isEmpty()) {
      w.succeeded(end);
      cloudWatchDone(s, ps.plan(), now);
      return true;
    }
    Map<Long, Long> inflowOf = inflowClusters(s, ps.allowed());
    seed(s, targets, inflowOf, now);
    int interval = a.settings().cloudWatchIntervalSeconds();
    Instant start = w.start(end, Duration.ofSeconds(2L * interval), true);
    Map<String, Target> byId = new HashMap<>();
    List<MetricQuery> queries = new ArrayList<>();
    for (Target t : targets) {
      byId.put(t.query().id(), t);
      queries.add(t.query());
    }
    List<MetricPoint> points = new ArrayList<>();
    // The total inflow of a watched cluster per minute: the sum and the number of brokers.
    Map<Long, Map<Instant, double[]>> inflow = new HashMap<>();
    int dataPoints = 0;
    try {
      for (int from = 0; from < queries.size(); from += QUERIES_PER_CALL) {
        List<MetricQuery> chunk =
            queries.subList(from, Math.min(queries.size(), from + QUERIES_PER_CALL));
        List<MetricSeries> series = g.metricData(chunk, start, end);
        requested.accept(chunk.size());
        for (MetricSeries ms : series) {
          Target t = byId.get(ms.id());
          if (t == null) {
            continue;
          }
          int period = t.query().periodSeconds();
          String key = seriesKey(t.entityId(), t.metric(), t.labels());
          Long cluster = INFLOW.equals(t.metric()) ? inflowOf.get(t.entityId()) : null;
          for (int i : CloudWatchWindow.oldestFirst(ms.timestamps())) {
            Instant ts = ms.timestamps().get(i).truncatedTo(ChronoUnit.SECONDS);
            Double raw = ms.values().get(i);
            if (raw == null || !Double.isFinite(raw)) {
              continue;
            }
            dataPoints++;
            double value = raw / t.divisor();
            if (cluster != null && !ts.isBefore(start) && w.complete(ts, period, now)) {
              double[] acc =
                  inflow
                      .computeIfAbsent(cluster, k -> new TreeMap<>())
                      .computeIfAbsent(ts, k -> new double[2]);
              acc[0] += value;
              acc[1]++;
            }
            if (w.take(key, ts, period, start, now)) {
              points.add(point(t.entityId(), t.metric(), t.labels(), t.unit(), ts, value));
            }
          }
        }
      }
    } catch (AwsFailure f) {
      write(points);
      fail(s, CLOUDWATCH, f, "cloudwatch:GetMetricData", now);
      return false;
    }
    for (Map.Entry<Long, Map<Instant, double[]>> c : inflow.entrySet()) {
      long cluster = c.getKey();
      long brokers = inflowOf.values().stream().filter(v -> v == cluster).count();
      String key = seriesKey(cluster, INFLOW, Map.of());
      for (Map.Entry<Instant, double[]> e : c.getValue().entrySet()) {
        // Only a minute every broker reported: a partial sum would look like a drop.
        if (e.getValue()[1] >= brokers && w.take(key, e.getKey(), 60, start, now)) {
          points.add(point(cluster, INFLOW, Map.of(), "1/s", e.getKey(), e.getValue()[0]));
        }
      }
    }
    write(points);
    w.succeeded(end);
    if (dataPoints == 0 && !ps.plan().limited()) {
      Health prev = s.health.get(CLOUDWATCH);
      s.health.put(
          CLOUDWATCH,
          new Health(
              "warning",
              AwsReasons.NO_DATA,
              "no data point for " + queries.size() + " metrics",
              null,
              prev == null ? null : prev.lastOkAt(),
              now));
      return true;
    }
    cloudWatchDone(s, ps.plan(), now);
    return true;
  }

  /** The metric of the brokers' inflow and of a watched cluster's total. */
  private static final String INFLOW = "aws_msk_messages_in_per_sec";

  /** The key of a series in the window: entity, name and labels in key order. */
  private static String seriesKey(long entityId, String name, Map<String, String> labels) {
    return entityId + "|" + name + "|" + new TreeMap<>(labels);
  }

  /**
   * Reads the newest stored point of the series not read yet (every series after a restart, then
   * the new ones), so that the window neither writes a stored point again nor leaves a gap.
   */
  private void seed(Slot s, List<Target> targets, Map<Long, Long> inflowOf, Instant now) {
    MetricLastPoints lp = lastPoints;
    if (lp == null) {
      return;
    }
    Map<String, MetricLastPoints.Series> all = new LinkedHashMap<>();
    for (Target t : targets) {
      all.put(
          seriesKey(t.entityId(), t.metric(), t.labels()),
          new MetricLastPoints.Series(t.entityId(), t.metric(), t.labels()));
    }
    for (Long cluster : Set.copyOf(inflowOf.values())) {
      all.put(
          seriesKey(cluster, INFLOW, Map.of()),
          new MetricLastPoints.Series(cluster, INFLOW, Map.of()));
    }
    s.seeded.retainAll(all.keySet());
    List<MetricLastPoints.Series> todo = new ArrayList<>();
    all.forEach(
        (k, v) -> {
          if (!s.seeded.contains(k)) {
            todo.add(v);
          }
        });
    if (todo.isEmpty()) {
      return;
    }
    Instant since = now.minus(CloudWatchWindow.MAX_BACKFILL).minus(CloudWatchWindow.LATE);
    try {
      lp.newest(todo, since)
          .forEach((k, ts) -> s.window.seed(seriesKey(k.entityId(), k.name(), k.labels()), ts));
    } catch (RuntimeException e) {
      LOG.debug("Newest stored AWS points unavailable: {}", e.getClass().getSimpleName());
    }
    s.seeded.addAll(all.keySet());
  }

  /** The health of a CloudWatch poll that went through: ok, or the cap's warning when trimmed. */
  private void cloudWatchDone(Slot s, CostPlan plan, Instant now) {
    if (!plan.limited()) {
      ok(s, CLOUDWATCH, now);
      return;
    }
    s.health.put(
        CLOUDWATCH,
        new Health(
            "warning",
            AwsReasons.COST_LIMIT,
            String.format(
                Locale.ROOT,
                "monthly estimate USD %.2f > cap USD %.2f: %d of %d metrics per poll requested",
                plan.estimateUsd(),
                plan.limitUsd(),
                plan.requestedPerPoll(),
                plan.metricsPerPoll()),
            null,
            now,
            now));
  }

  /**
   * The broker entities of the flow-watched clusters whose every broker inflow is requested, to
   * their cluster entity: only their total is written (a partial sum would look like a drop).
   */
  private static Map<Long, Long> inflowClusters(Slot s, Set<String> allowed) {
    Map<Long, Long> out = new HashMap<>();
    for (MskFact f : s.clusters.values()) {
      if (!f.flowWatched()) {
        continue;
      }
      boolean whole = true;
      String ckey = "msk/" + f.cluster().arn();
      Map<Integer, Long> brokers = s.brokerIds.getOrDefault(f.cluster().arn(), Map.of());
      for (Integer broker : brokers.keySet()) {
        String bkey = String.format(Locale.ROOT, "%s/b/%06d", ckey, broker);
        if (!allowed.contains(s.region + "|" + bkey + "|" + INFLOW + "|" + Map.of())) {
          whole = false;
          break;
        }
      }
      if (whole) {
        for (Long b : brokers.values()) {
          out.put(b, f.entityId());
        }
      }
    }
    return out;
  }

  // --- the monthly cap ---------------------------------------------------------------------------

  /** Whether a slot has listed any of its services at least once. */
  private static boolean discovered(Slot s) {
    for (String service : AwsAccount.SERVICES) {
      Health h = s.health.get(service);
      if (h != null && h.lastOkAt() != null) {
        return true;
      }
    }
    return false;
  }

  /**
   * Computes the cost plan of an account from what every region of it found (docs/27 section
   * 3.1.5): every metric in the trim order ({@link #PLAN_ORDER}), the first ones that fit the cap
   * kept. Logs one WARN when the trim starts, changes or ends.
   */
  private PlanState plan(AwsAccount a, Instant now) {
    synchronized (planLock) {
      List<Slot> mine = new ArrayList<>();
      for (Slot s : slots.values()) {
        if (s.account.id().equals(a.id())) {
          mine.add(s);
        }
      }
      boolean found = false;
      List<Planned> all = new ArrayList<>();
      List<Planned> extra = new ArrayList<>();
      for (Slot s : mine) {
        found |= discovered(s);
        for (Target t : targets(s, s.account)) {
          (t.tier() == TIER_EXTRA ? extra : all).add(new Planned(s.region, t));
        }
      }
      // ADR-0011 C-347: at most 5,000 extra metric series per account, the first in name order.
      extra.sort(
          Comparator.comparing((Planned p) -> p.target().key()).thenComparing(Planned::region));
      boolean extraCapped = extra.size() > AwsExtraMetrics.MAX_SERIES_PER_ACCOUNT;
      all.addAll(extraCapped ? extra.subList(0, AwsExtraMetrics.MAX_SERIES_PER_ACCOUNT) : extra);
      double cap = a.settings().monthlyCostLimitUsd();
      int interval = a.settings().cloudWatchIntervalSeconds();
      CostPlan plan;
      Set<String> allowed = new HashSet<>();
      if (!found) {
        plan = new CostPlan(COST_PENDING, 0, 0, cap, 0, 0, 0, now);
      } else {
        all.sort(PLAN_ORDER);
        long keep = Math.min(all.size(), AwsCost.maxMetricsPerPoll(cap, interval));
        Set<String> droppedTargets = new HashSet<>();
        for (int i = 0; i < all.size(); i++) {
          Planned p = all.get(i);
          if (i < keep) {
            allowed.add(p.id());
          } else {
            droppedTargets.add(p.region() + "|" + p.target().key());
          }
        }
        plan =
            new CostPlan(
                keep < all.size() ? COST_LIMITED : COST_OK,
                AwsCost.monthlyUsd(all.size(), interval),
                AwsCost.monthlyUsd(keep, interval),
                cap,
                all.size(),
                keep,
                droppedTargets.size(),
                now);
      }
      PlanState next = new PlanState(plan, Set.copyOf(allowed), extraCapped);
      PlanState prev = plans.put(a.id(), next);
      planChanged(a.id(), prev == null ? null : prev.plan(), plan);
      return next;
    }
  }

  private void planChanged(UUID id, @Nullable CostPlan prev, CostPlan next) {
    boolean wasLimited = prev != null && prev.limited();
    long wasDropped = prev == null || !prev.limited() ? 0 : prev.droppedPerPoll();
    if (next.limited() && (!wasLimited || wasDropped != next.droppedPerPoll())) {
      LOG.warn(
          "AWS account connection {}: CloudWatch requests are trimmed to fit the monthly cap"
              + " (estimate USD {} > cap USD {}): {} of {} metrics per poll requested, {} targets"
              + " lose metrics",
          id,
          String.format(Locale.ROOT, "%.2f", next.estimateUsd()),
          String.format(Locale.ROOT, "%.2f", next.limitUsd()),
          next.requestedPerPoll(),
          next.metricsPerPoll(),
          next.droppedTargets());
    } else if (wasLimited && !next.limited()) {
      LOG.warn(
          "AWS account connection {}: CloudWatch requests are no longer trimmed (estimate USD {}"
              + " within cap USD {})",
          id,
          String.format(Locale.ROOT, "%.2f", next.estimateUsd()),
          String.format(Locale.ROOT, "%.2f", next.limitUsd()));
    }
    if (prev == null || !prev.status().equals(next.status())) {
      try {
        costListener.changed(id, next);
      } catch (RuntimeException e) {
        LOG.debug("AWS cost listener failed: {}", e.getClass().getSimpleName());
      }
    }
  }

  private void dropPlan(UUID id) {
    synchronized (planLock) {
      if (plans.remove(id) != null) {
        try {
          costListener.changed(id, null);
        } catch (RuntimeException e) {
          LOG.debug("AWS cost listener failed: {}", e.getClass().getSimpleName());
        }
      }
    }
  }

  private static List<Target> targets(Slot s, AwsAccount a) {
    List<Target> out = new ArrayList<>();
    int[] n = {0};
    if (a.settings().has(AwsAccount.EC2)) {
      for (Ec2Fact f : s.instances.values()) {
        if (!"running".equals(f.state())) {
          continue;
        }
        Map<String, String> dims = Map.of("InstanceId", f.instanceId());
        long id = f.entityId();
        String ekey = "ec2/" + f.instanceId();
        int period = f.period();
        for (Ec2Metric m : EC2_METRICS) {
          out.add(
              t(
                  n,
                  ekey,
                  NS_EC2,
                  m.cloudWatchName(),
                  dims,
                  m.stat(),
                  period,
                  id,
                  m.storedName(),
                  m.unit(),
                  m.perSecond() ? period : 1));
        }
        if (AwsCost.burstable(f.instanceType())) {
          for (Ec2Metric m : BURSTABLE_METRICS) {
            // CloudWatch publishes the credit metrics every five minutes only.
            out.add(
                t(
                    n,
                    ekey,
                    NS_EC2,
                    m.cloudWatchName(),
                    dims,
                    m.stat(),
                    300,
                    id,
                    m.storedName(),
                    m.unit(),
                    1));
          }
        }
      }
      if (a.settings().depth().cwagent()) {
        String ns = a.settings().depth().cwagentNamespace();
        for (AgentSeries x : s.agentSeries) {
          Ec2Fact f = s.instances.get(x.instanceId());
          if (f == null || !"running".equals(f.state())) {
            continue;
          }
          String id = "q" + n[0]++;
          out.add(
              new Target(
                  new MetricQuery(
                      id,
                      ns,
                      x.metric().cloudWatchName(),
                      x.dimensions(),
                      x.metric().stat(),
                      f.period()),
                  f.entityId(),
                  x.metric().storedName(),
                  x.labels(),
                  x.metric().unit(),
                  1,
                  "ec2/" + f.instanceId(),
                  tier(x.metric().storedName())));
        }
      }
    }
    if (a.settings().has(AwsAccount.MSK)) {
      for (MskFact f : s.clusters.values()) {
        String name = f.cluster().name();
        Map<String, String> cd = Map.of("Cluster Name", name);
        long cid = f.entityId();
        String ckey = "msk/" + f.cluster().arn();
        out.add(
            t(
                n,
                ckey,
                NS_KAFKA,
                "ActiveControllerCount",
                cd,
                "Maximum",
                60,
                cid,
                "aws_msk_active_controller_count",
                "1",
                1));
        out.add(
            t(
                n,
                ckey,
                NS_KAFKA,
                "OfflinePartitionsCount",
                cd,
                "Maximum",
                60,
                cid,
                "aws_msk_offline_partitions",
                "1",
                1));
        out.add(
            t(
                n,
                ckey,
                NS_KAFKA,
                "GlobalPartitionCount",
                cd,
                "Maximum",
                60,
                cid,
                "aws_msk_global_partitions",
                "1",
                1));
        out.add(
            t(
                n,
                ckey,
                NS_KAFKA,
                "GlobalTopicCount",
                cd,
                "Maximum",
                60,
                cid,
                "aws_msk_global_topics",
                "1",
                1));
        Map<Integer, Long> brokers = s.brokerIds.getOrDefault(f.cluster().arn(), Map.of());
        for (Map.Entry<Integer, Long> b : brokers.entrySet()) {
          Map<String, String> bd =
              Map.of("Cluster Name", name, "Broker ID", Integer.toString(b.getKey()));
          long bid = b.getValue();
          String bkey = String.format(Locale.ROOT, "%s/b/%06d", ckey, b.getKey());
          out.add(
              t(
                  n,
                  bkey,
                  NS_KAFKA,
                  "MessagesInPerSec",
                  bd,
                  "Average",
                  60,
                  bid,
                  "aws_msk_messages_in_per_sec",
                  "1/s",
                  1));
          if (f.flowWatched()) {
            // The stopped-inflow alert of a watched cluster declares incidents (docs/27 3.1.5).
            out.set(out.size() - 1, out.get(out.size() - 1).tier(TIER_OUTAGE));
          }
          out.add(
              t(
                  n,
                  bkey,
                  NS_KAFKA,
                  "BytesInPerSec",
                  bd,
                  "Average",
                  60,
                  bid,
                  "aws_msk_bytes_in_per_sec",
                  "bytes/s",
                  1));
          out.add(
              t(
                  n,
                  bkey,
                  NS_KAFKA,
                  "BytesOutPerSec",
                  bd,
                  "Average",
                  60,
                  bid,
                  "aws_msk_bytes_out_per_sec",
                  "bytes/s",
                  1));
          out.add(
              t(
                  n,
                  bkey,
                  NS_KAFKA,
                  "CpuUser",
                  bd,
                  "Average",
                  60,
                  bid,
                  "aws_msk_cpu_user_percent",
                  "percent",
                  1));
          out.add(
              t(
                  n,
                  bkey,
                  NS_KAFKA,
                  "CpuSystem",
                  bd,
                  "Average",
                  60,
                  bid,
                  "aws_msk_cpu_system_percent",
                  "percent",
                  1));
          out.add(
              t(
                  n,
                  bkey,
                  NS_KAFKA,
                  "KafkaDataLogsDiskUsed",
                  bd,
                  "Maximum",
                  60,
                  bid,
                  "aws_msk_data_logs_disk_used_percent",
                  "percent",
                  1));
          out.add(
              t(
                  n,
                  bkey,
                  NS_KAFKA,
                  "MemoryUsed",
                  bd,
                  "Average",
                  60,
                  bid,
                  "aws_msk_memory_used_bytes",
                  "bytes",
                  1));
          out.add(
              t(
                  n,
                  bkey,
                  NS_KAFKA,
                  "MemoryFree",
                  bd,
                  "Average",
                  60,
                  bid,
                  "aws_msk_memory_free_bytes",
                  "bytes",
                  1));
          out.add(
              t(
                  n,
                  bkey,
                  NS_KAFKA,
                  "HeapMemoryAfterGC",
                  bd,
                  "Maximum",
                  60,
                  bid,
                  "aws_msk_heap_after_gc_percent",
                  "percent",
                  1));
          out.add(
              t(
                  n,
                  bkey,
                  NS_KAFKA,
                  "UnderReplicatedPartitions",
                  bd,
                  "Maximum",
                  60,
                  bid,
                  "aws_msk_under_replicated_partitions",
                  "1",
                  1));
          out.add(
              t(
                  n,
                  bkey,
                  NS_KAFKA,
                  "UnderMinIsrPartitionCount",
                  bd,
                  "Maximum",
                  60,
                  bid,
                  "aws_msk_under_min_isr_partitions",
                  "1",
                  1));
          out.add(
              t(
                  n,
                  bkey,
                  NS_KAFKA,
                  "ConnectionCount",
                  bd,
                  "Maximum",
                  60,
                  bid,
                  "aws_msk_connection_count",
                  "1",
                  1));
        }
        Map<String, List<String>> pairs = s.lagPairs.getOrDefault(f.cluster().arn(), Map.of());
        for (Map.Entry<String, List<String>> p : pairs.entrySet()) {
          Long gid = s.groupIds.get(f.cluster().arn() + "/" + p.getKey());
          if (gid == null) {
            continue;
          }
          for (String topic : p.getValue()) {
            String lkey = ckey + "/g/" + p.getKey() + "/" + topic;
            Map<String, String> ld =
                Map.of("Cluster Name", name, "Consumer Group", p.getKey(), "Topic", topic);
            Map<String, String> labels = Map.of("topic", topic);
            out.add(
                lag(
                    n,
                    lkey,
                    ld,
                    "MaxOffsetLag",
                    gid,
                    "aws_msk_consumer_max_offset_lag",
                    labels,
                    "1"));
            out.add(
                lag(
                    n,
                    lkey,
                    ld,
                    "SumOffsetLag",
                    gid,
                    "aws_msk_consumer_sum_offset_lag",
                    labels,
                    "1"));
            out.add(
                lag(
                    n,
                    lkey,
                    ld,
                    "EstimatedMaxTimeLag",
                    gid,
                    "aws_msk_consumer_estimated_max_time_lag_seconds",
                    labels,
                    "s"));
          }
        }
      }
    }
    for (ExtraTarget x : s.extraTargets) {
      AwsAccount.ExtraMetric e = x.series().entry();
      String id = "q" + n[0]++;
      out.add(
          new Target(
              new MetricQuery(
                  id, e.namespace(), e.metric(), x.series().dimensions(), e.stat(), e.period()),
              x.entityId(),
              AwsExtraMetrics.storedName(e),
              x.series().labels(),
              e.perSecond() ? "1/s" : "1",
              e.perSecond() ? e.period() : 1,
              "extra/" + AwsExtraMetrics.storedName(e) + "/" + x.series().key(),
              TIER_EXTRA));
    }
    return out;
  }

  /**
   * One EC2 metric of docs/27 section 2.2.
   *
   * @param perSecond a Sum divided by the point's period
   */
  record Ec2Metric(
      String cloudWatchName, String stat, String storedName, String unit, boolean perSecond) {}

  /** The EC2 metrics of every running instance, in the order of docs/27 section 2.2. */
  static final List<Ec2Metric> EC2_METRICS =
      List.of(
          new Ec2Metric("CPUUtilization", "Average", "aws_ec2_cpu_utilization", "percent", false),
          new Ec2Metric("NetworkIn", "Sum", "aws_ec2_network_in_bytes", "bytes/s", true),
          new Ec2Metric("NetworkOut", "Sum", "aws_ec2_network_out_bytes", "bytes/s", true),
          new Ec2Metric("NetworkPacketsIn", "Sum", "aws_ec2_network_packets_in", "1/s", true),
          new Ec2Metric("NetworkPacketsOut", "Sum", "aws_ec2_network_packets_out", "1/s", true),
          new Ec2Metric("EBSReadBytes", "Sum", "aws_ec2_ebs_read_bytes", "bytes/s", true),
          new Ec2Metric("EBSWriteBytes", "Sum", "aws_ec2_ebs_write_bytes", "bytes/s", true),
          new Ec2Metric("EBSReadOps", "Sum", "aws_ec2_ebs_read_ops", "1/s", true),
          new Ec2Metric("EBSWriteOps", "Sum", "aws_ec2_ebs_write_ops", "1/s", true),
          new Ec2Metric(
              "EBSIOBalance%", "Minimum", "aws_ec2_ebs_io_balance_percent", "percent", false),
          new Ec2Metric(
              "EBSByteBalance%", "Minimum", "aws_ec2_ebs_byte_balance_percent", "percent", false));

  /** The credit metrics of a burstable (t family) instance. */
  static final List<Ec2Metric> BURSTABLE_METRICS =
      List.of(
          new Ec2Metric("CPUCreditBalance", "Minimum", "aws_ec2_cpu_credit_balance", "1", false),
          new Ec2Metric("CPUCreditUsage", "Sum", "aws_ec2_cpu_credit_usage", "1", false),
          new Ec2Metric(
              "CPUSurplusCreditBalance",
              "Maximum",
              "aws_ec2_cpu_surplus_credit_balance",
              "1",
              false));

  private static Target t(
      int[] n,
      String key,
      String namespace,
      String metricName,
      Map<String, String> dims,
      String stat,
      int period,
      long entityId,
      String metric,
      String unit,
      double divisor) {
    String id = "q" + n[0]++;
    return new Target(
        new MetricQuery(id, namespace, metricName, dims, stat, period),
        entityId,
        metric,
        Map.of(),
        unit,
        divisor,
        key,
        tier(metric));
  }

  private static Target lag(
      int[] n,
      String key,
      Map<String, String> dims,
      String metricName,
      long entityId,
      String metric,
      Map<String, String> labels,
      String unit) {
    String id = "q" + n[0]++;
    return new Target(
        new MetricQuery(id, NS_KAFKA, metricName, dims, "Maximum", 60),
        entityId,
        metric,
        labels,
        unit,
        1,
        key,
        tier(metric));
  }

  /**
   * The trim tier of a metric (docs/27 section 3.1.5): the series of the incident-declaring
   * templates first, then those of the other templates, then the rest.
   */
  static int tier(String metric) {
    return switch (metric) {
      case "aws_msk_active_controller_count",
          "aws_msk_offline_partitions",
          "aws_msk_under_min_isr_partitions",
          "aws_ec2_disk_used_percent" ->
          TIER_OUTAGE;
      case "aws_msk_under_replicated_partitions",
          "aws_msk_data_logs_disk_used_percent",
          "aws_msk_cpu_user_percent",
          "aws_msk_consumer_estimated_max_time_lag_seconds",
          "aws_ec2_cpu_utilization",
          "aws_ec2_cpu_credit_balance",
          "aws_ec2_mem_used_percent" ->
          TIER_ALERT;
      default -> TIER_DETAIL;
    };
  }

  private static AwsCost.Inventory inventory(Slot s) {
    return inventory(s, s.account.settings());
  }

  /** What a slot found of the services of {@code settings}. */
  private static AwsCost.Inventory inventory(Slot s, AwsAccount.Settings settings) {
    AwsCost.Inventory all = inventoryAll(s);
    boolean ec2 = settings.has(AwsAccount.EC2);
    return new AwsCost.Inventory(
        ec2 ? all.instances() : 0,
        ec2 ? all.burstable() : 0,
        settings.has(AwsAccount.MSK) ? all.clusters() : 0,
        settings.has(AwsAccount.MSK) ? all.brokers() : 0,
        settings.has(AwsAccount.MSK) ? all.lagPairs() : 0,
        ec2 && settings.depth().cwagent() ? all.cwagentSeries() : 0,
        settings.depth().extraMetrics().isEmpty() ? 0 : all.extraSeries());
  }

  private static AwsCost.Inventory inventoryAll(Slot s) {
    int instances = 0;
    int burstable = 0;
    for (Ec2Fact f : s.instances.values()) {
      if ("running".equals(f.state())) {
        instances++;
        if (AwsCost.burstable(f.instanceType())) {
          burstable++;
        }
      }
    }
    int brokers = 0;
    int pairs = 0;
    for (MskFact f : s.clusters.values()) {
      brokers += s.brokerIds.getOrDefault(f.cluster().arn(), Map.of()).size();
      for (List<String> topics : s.lagPairs.getOrDefault(f.cluster().arn(), Map.of()).values()) {
        pairs += topics.size();
      }
    }
    int agent = 0;
    for (AgentSeries x : s.agentSeries) {
      Ec2Fact f = s.instances.get(x.instanceId());
      if (f != null && "running".equals(f.state())) {
        agent++;
      }
    }
    return new AwsCost.Inventory(
        instances, burstable, s.clusters.size(), brokers, pairs, agent, s.extraTargets.size());
  }

  // --- writing ----------------------------------------------------------------------------------

  private static MetricPoint point(
      long entityId,
      String name,
      Map<String, String> labels,
      String unit,
      Instant ts,
      double value) {
    return new MetricPoint(entityId, name, labels, MetricKind.GAUGE, unit, ts, value);
  }

  private void write(List<MetricPoint> points) {
    MetricSink sink = metrics;
    if (sink == null || points.isEmpty()) {
      return;
    }
    try {
      sink.write(points);
    } catch (RuntimeException e) {
      LOG.warn("Writing AWS metrics failed: {}", e.getClass().getSimpleName());
    }
  }

  /** The accounts as last read. */
  Map<UUID, AwsAccount> accounts() {
    return accounts;
  }
}
