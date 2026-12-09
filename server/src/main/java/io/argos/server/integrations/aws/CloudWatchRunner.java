/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws;

import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.runner.Backoff;
import io.argos.server.integrations.runner.IntegrationRunner;
import io.argos.server.integrations.runner.TargetHealth.ItemHealth;
import io.argos.server.integrations.spi.ItemStatus;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.metricstore.api.MetricSink;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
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
import java.util.random.RandomGenerator;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The CloudWatch runner (docs/21 section 5.4, ADR-0011 C-301): polls every target with enabled
 * CloudWatch settings at its interval, on threads of its own ({@code argos-cloudwatch-*}, at most
 * {@value #WORKERS} polls at a time), independent of the JDBC runner.
 *
 * <ul>
 *   <li>Health: the collection item {@value #ITEM} of the target, with a reason of {@link
 *       AwsReasons} and its hint; the {@code argos_integration_status{item=cloudwatch}} gauge of
 *       the instance entity after every poll.
 *   <li>Failures back off like the JDBC runner (5 seconds doubling to 5 minutes, never sooner than
 *       the interval); a credentials failure reopens the clients for the next poll, so a corrected
 *       secret or role is used at once.
 *   <li>Cost cap: CloudWatch bills {@code GetMetricData} per metric requested. A server-wide and a
 *       per-target daily cap (UTC days) stop the polls with {@code aws_cost_limit} until the next
 *       day.
 *   <li>Aurora: the cluster metrics and cluster events of a cluster are requested by one of its
 *       member targets only (the smallest target id), so they are not bought twice.
 * </ul>
 */
public final class CloudWatchRunner implements AutoCloseable {

  /** The collection item id. */
  public static final String ITEM = "cloudwatch";

  /** Polls at a time. */
  public static final int WORKERS = 4;

  /** The settings are read again after this. */
  public static final Duration RELOAD = Duration.ofSeconds(60);

  /**
   * The daily caps of metrics requested.
   *
   * @param perDay the whole server
   * @param perTargetPerDay one target
   */
  public record Limits(long perDay, long perTargetPerDay) {
    public Limits {
      if (perDay < 1 || perTargetPerDay < 1) {
        throw new IllegalArgumentException("caps must be positive");
      }
    }
  }

  private static final Logger LOG = LoggerFactory.getLogger(CloudWatchRunner.class);

  private final CloudWatchSource source;
  private final AwsGatewayFactory factory;
  private final @Nullable MetricSink metrics;
  private final Clock clock;
  private final Limits limits;
  private final RandomGenerator random;
  private final Map<UUID, Slot> slots = new ConcurrentHashMap<>();
  private final Object budgetLock = new Object();
  private final Object reloadLock = new Object();
  private @Nullable LocalDate budgetDay;
  private long budgetUsed;
  private volatile Instant nextReload = Instant.EPOCH;
  private @Nullable ScheduledExecutorService scheduler;
  private @Nullable ThreadPoolExecutor workers;

  /** One target's state. Polls of a slot never overlap ({@link #running}). */
  private static final class Slot {
    final CloudWatchPoller poller;
    final AtomicBoolean running = new AtomicBoolean();
    @Nullable AwsGateway gateway;
    volatile Instant nextRunAt;
    int failures;
    @Nullable LocalDate day;
    long requestedToday;
    volatile @Nullable ItemHealth health;
    @Nullable Instant lastOkAt;
    @Nullable String lastReason;

    Slot(CloudWatchTarget target, Instant now) {
      this.poller = new CloudWatchPoller(target);
      this.nextRunAt = now;
    }
  }

  public CloudWatchRunner(
      CloudWatchSource source,
      AwsGatewayFactory factory,
      @Nullable MetricSink metrics,
      Clock clock,
      Limits limits,
      RandomGenerator random) {
    this.source = Objects.requireNonNull(source, "source");
    this.factory = Objects.requireNonNull(factory, "factory");
    this.metrics = metrics;
    this.clock = Objects.requireNonNull(clock, "clock");
    this.limits = Objects.requireNonNull(limits, "limits");
    this.random = Objects.requireNonNull(random, "random");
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
            new ArrayBlockingQueue<>(512),
            r -> {
              Thread t = new Thread(r, "argos-cloudwatch-" + n.incrementAndGet());
              t.setDaemon(true);
              return t;
            });
    ScheduledExecutorService s =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              Thread t = new Thread(r, "argos-cloudwatch-scheduler");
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

  /** Whether {@link #start()} ran (and {@link #close()} did not). */
  public synchronized boolean started() {
    return scheduler != null;
  }

  /** Reads the settings again now; with a target id, that target also polls now. */
  public void refresh(@Nullable UUID targetId) {
    nextReload = Instant.EPOCH;
    reload();
    if (targetId != null) {
      Slot s = slots.get(targetId);
      if (s != null) {
        s.nextRunAt = clock.instant();
      }
    }
  }

  /** The health of a target's {@value #ITEM} item, or empty when CloudWatch is off for it. */
  public Optional<ItemHealth> health(UUID targetId) {
    Slot s = slots.get(targetId);
    if (s == null || !s.poller.target().active()) {
      return Optional.empty();
    }
    ItemHealth h = s.health;
    return Optional.of(h != null ? h : pending(s));
  }

  /** The health of every target with active CloudWatch settings. */
  public Map<UUID, ItemHealth> healthAll() {
    Map<UUID, ItemHealth> out = new HashMap<>();
    for (Map.Entry<UUID, Slot> e : slots.entrySet()) {
      health(e.getKey()).ifPresent(h -> out.put(e.getKey(), h));
    }
    return out;
  }

  /** The metrics requested today (UTC) by the whole server. */
  public long requestedToday() {
    synchronized (budgetLock) {
      return (budgetDay != null && budgetDay.equals(today(clock.instant()))) ? budgetUsed : 0;
    }
  }

  /** One scheduler tick: reload when due, then start every due poll. */
  void tick() {
    try {
      if (!clock.instant().isBefore(nextReload)) {
        reload();
      }
      Instant now = clock.instant();
      ThreadPoolExecutor w = workers;
      for (Slot s : slots.values()) {
        if (w == null || !s.poller.target().active() || now.isBefore(s.nextRunAt)) {
          continue;
        }
        if (!s.running.compareAndSet(false, true)) {
          continue;
        }
        try {
          w.execute(
              () -> {
                try {
                  run(s);
                } finally {
                  s.running.set(false);
                }
              });
        } catch (RejectedExecutionException e) {
          s.running.set(false);
        }
      }
    } catch (RuntimeException e) {
      LOG.warn("The CloudWatch scheduler tick failed: {}", e.getClass().getSimpleName());
    }
  }

  /** Runs every due poll on the calling thread (tests). */
  public void runDue() {
    reload();
    Instant now = clock.instant();
    for (Slot s : slots.values()) {
      if (s.poller.target().active()
          && !now.isBefore(s.nextRunAt)
          && s.running.compareAndSet(false, true)) {
        try {
          run(s);
        } finally {
          s.running.set(false);
        }
      }
    }
  }

  private void reload() {
    synchronized (reloadLock) {
      Instant now = clock.instant();
      if (now.isBefore(nextReload)) {
        return;
      }
      List<CloudWatchTarget> all;
      try {
        all = source.targets();
      } catch (RuntimeException e) {
        LOG.warn("Reading the CloudWatch settings failed: {}", e.getClass().getSimpleName());
        nextReload = now.plusSeconds(10);
        return;
      }
      nextReload = now.plus(RELOAD);
      Set<UUID> seen = new HashSet<>();
      for (CloudWatchTarget t : all) {
        seen.add(t.id());
        Slot s = slots.get(t.id());
        if (s == null) {
          slots.put(t.id(), new Slot(t, now));
        } else if (changed(s.poller.target(), t)) {
          s.poller.update(t);
          closeGateway(s);
          s.failures = 0;
          s.health = null;
          s.nextRunAt = now;
        }
      }
      for (UUID id : new ArrayList<>(slots.keySet())) {
        if (!seen.contains(id)) {
          Slot gone = slots.remove(id);
          if (gone != null) {
            closeGateway(gone);
          }
        }
      }
      assignClusterPollers();
    }
  }

  private static boolean changed(CloudWatchTarget before, CloudWatchTarget after) {
    return !before.settings().updatedAt().equals(after.settings().updatedAt())
        || before.settings().enabled() != after.settings().enabled()
        || !before.target().updatedAt().equals(after.target().updatedAt())
        || before.target().enabled() != after.target().enabled();
  }

  /** One poller per Aurora cluster requests the cluster metrics and events. */
  private void assignClusterPollers() {
    Map<String, UUID> leader = new HashMap<>();
    slots.values().stream()
        .map(s -> s.poller.target())
        .filter(CloudWatchTarget::active)
        .filter(t -> t.clusterKey() != null)
        .sorted(Comparator.comparing(t -> t.id().toString()))
        .forEach(t -> leader.putIfAbsent(Objects.requireNonNull(t.clusterKey()), t.id()));
    for (Slot s : slots.values()) {
      CloudWatchTarget t = s.poller.target();
      String key = t.clusterKey();
      s.poller.clusterPoller(key != null && t.id().equals(leader.get(key)));
    }
  }

  private void run(Slot s) {
    CloudWatchTarget t = s.poller.target();
    Instant started = clock.instant();
    Duration interval = Duration.ofSeconds(t.settings().intervalSeconds());
    int planned = s.poller.plannedMetrics();
    if (!reserve(s, planned, started)) {
      Instant next = today(started).plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
      finish(
          s,
          ItemStatus.WARNING,
          AwsReasons.COST_LIMIT,
          "requested today " + s.requestedToday + " (server " + requestedToday() + ")",
          Map.of(),
          started,
          next,
          false);
      return;
    }
    try {
      AwsGateway g = s.gateway;
      if (g == null) {
        g = factory.open(source.access(t));
        s.gateway = g;
      }
      CloudWatchPoller.Outcome o = s.poller.poll(g, source, started);
      write(o.points());
      if (o.newestPoint() != null) {
        try {
          source.pointsWritten(t.id(), o.newestPoint());
        } catch (RuntimeException e) {
          LOG.debug("Storing the newest CloudWatch point failed: {}", e.getClass().getSimpleName());
        }
      }
      s.failures = 0;
      Map<String, String> facts = new LinkedHashMap<>(o.facts());
      facts.put("metrics_today", Long.toString(s.requestedToday));
      finish(s, o.status(), o.reason(), o.detail(), facts, started, started.plus(interval), true);
    } catch (AwsFailure f) {
      fail(s, f.reason(), f.detail(), started, interval);
    } catch (RuntimeException e) {
      fail(s, AwsReasons.SERVICE_ERROR, e.getClass().getSimpleName(), started, interval);
    }
  }

  private void fail(
      Slot s, String reason, @Nullable String detail, Instant started, Duration interval) {
    s.failures++;
    if (!reason.equals(AwsReasons.THROTTLED) && !reason.equals(AwsReasons.NO_DATA)) {
      // Credentials, roles and endpoints are resolved again by the next poll.
      closeGateway(s);
    }
    Duration wait = Backoff.after(s.failures, random);
    if (wait.compareTo(interval) < 0) {
      wait = interval;
    }
    finish(
        s,
        AwsReasons.status(reason),
        reason,
        detail,
        Map.of("consecutive_failures", Integer.toString(s.failures)),
        started,
        started.plus(wait),
        false);
  }

  private void finish(
      Slot s,
      ItemStatus status,
      @Nullable String reason,
      @Nullable String detail,
      Map<String, String> facts,
      Instant started,
      Instant next,
      boolean ok) {
    Instant now = clock.instant();
    if (ok) {
      s.lastOkAt = now;
    }
    s.nextRunAt = next;
    s.health =
        new ItemHealth(
            ITEM,
            status,
            reason,
            reason == null ? null : AwsReasons.hint(reason),
            detail,
            Collections.unmodifiableMap(new LinkedHashMap<>(facts)),
            now,
            s.lastOkAt,
            Duration.between(started, now).toMillis(),
            next);
    CloudWatchTarget t = s.poller.target();
    if (!Objects.equals(reason, s.lastReason)) {
      if (reason != null && status == ItemStatus.CRITICAL) {
        LOG.warn("CloudWatch collection of monitored database {} failed: {}", t.id(), reason);
      } else if (reason == null && s.lastReason != null) {
        LOG.info("CloudWatch collection of monitored database {} recovered", t.id());
      }
      s.lastReason = reason;
    }
    write(
        List.of(
            new MetricPoint(
                t.entityId(),
                IntegrationRunner.STATUS_METRIC,
                Map.of("item", ITEM),
                MetricKind.GAUGE,
                "1",
                now,
                status.metricValue())));
  }

  private boolean reserve(Slot s, int n, Instant now) {
    LocalDate day = today(now);
    synchronized (budgetLock) {
      if (!day.equals(budgetDay)) {
        budgetDay = day;
        budgetUsed = 0;
      }
      if (!day.equals(s.day)) {
        s.day = day;
        s.requestedToday = 0;
      }
      if (budgetUsed + n > limits.perDay() || s.requestedToday + n > limits.perTargetPerDay()) {
        return false;
      }
      budgetUsed += n;
      s.requestedToday += n;
      return true;
    }
  }

  private static LocalDate today(Instant now) {
    return LocalDate.ofInstant(now, ZoneOffset.UTC);
  }

  private ItemHealth pending(Slot s) {
    return new ItemHealth(
        ITEM,
        ItemStatus.UNKNOWN,
        Reasons.PENDING,
        Reasons.hint(Reasons.PENDING),
        null,
        Map.of(),
        null,
        null,
        0,
        s.nextRunAt);
  }

  private void write(List<MetricPoint> points) {
    MetricSink sink = metrics;
    if (sink == null || points.isEmpty()) {
      return;
    }
    try {
      MetricSink.WriteResult r = sink.write(points);
      if (r.droppedInvalid() > 0 || r.droppedByCap() > 0) {
        LOG.debug("{} CloudWatch points were dropped", r.droppedInvalid() + r.droppedByCap());
      }
    } catch (RuntimeException e) {
      LOG.debug("Writing CloudWatch points failed: {}", e.getClass().getSimpleName());
    }
  }

  private static void closeGateway(Slot s) {
    AwsGateway g = s.gateway;
    s.gateway = null;
    if (g != null) {
      try {
        g.close();
      } catch (RuntimeException e) {
        LOG.debug("Closing the AWS clients failed: {}", e.getClass().getSimpleName());
      }
    }
  }
}
