/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.kafka;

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
import java.util.ArrayList;
import java.util.Collections;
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
 * The Kafka runner (docs/27 section 3.2, ADR-0011 C-335): polls every enabled cluster at its
 * interval on threads of its own ({@code argos-kafka-*}, at most {@value #WORKERS} polls at a time,
 * one poll per cluster at a time), independent of the JDBC and CloudWatch runners.
 *
 * <ul>
 *   <li>Health: the collection item {@value #ITEM} of the cluster with a reason of {@link
 *       KafkaReasons} and its hint, and the {@code argos_integration_status{item=kafka}} gauge of
 *       the cluster entity after every poll.
 *   <li>The cluster entity exists from the registration on ({@link #refresh}), also for a cluster
 *       that never answers. A failed poll writes {@code kafka_cluster_up} 0 on it, closes the Admin
 *       client and backs off like the other runners (5 seconds doubling to 5 minutes, never sooner
 *       than the interval). A deleted or disabled registration is not polled, so nothing more is
 *       written for it.
 *   <li>The Admin client of a cluster stays open between polls (its connections are reused) and is
 *       reopened when the settings change.
 * </ul>
 */
public final class KafkaRunner implements AutoCloseable {

  /** The collection item id. */
  public static final String ITEM = "kafka";

  /** Polls at a time. */
  public static final int WORKERS = 4;

  /** The settings are read again after this. */
  public static final Duration RELOAD = Duration.ofSeconds(60);

  private static final Logger LOG = LoggerFactory.getLogger(KafkaRunner.class);

  private final KafkaSource source;
  private final KafkaAdminFactory factory;
  private final KafkaEntities entities;
  private final @Nullable MetricSink metrics;
  private final Clock clock;
  private final RandomGenerator random;
  private final Map<UUID, Slot> slots = new ConcurrentHashMap<>();
  private final Object reloadLock = new Object();
  private volatile Instant nextReload = Instant.EPOCH;
  private @Nullable ScheduledExecutorService scheduler;
  private @Nullable ThreadPoolExecutor workers;

  /** One cluster's state. Polls of a slot never overlap ({@link #running}). */
  private static final class Slot {
    final KafkaPoller poller;
    final AtomicBoolean running = new AtomicBoolean();
    @Nullable KafkaAdmin admin;
    volatile Instant nextRunAt;
    int failures;
    volatile @Nullable ItemHealth health;
    volatile @Nullable KafkaSnapshot snapshot;
    volatile @Nullable Long entityId;
    @Nullable Instant lastOkAt;
    @Nullable String lastReason;

    Slot(KafkaCluster cluster, KafkaEntities entities, Instant now) {
      this.poller = new KafkaPoller(cluster, entities);
      this.nextRunAt = now;
      this.entityId = cluster.entityId();
    }
  }

  public KafkaRunner(
      KafkaSource source,
      KafkaAdminFactory factory,
      KafkaEntities entities,
      @Nullable MetricSink metrics,
      Clock clock,
      RandomGenerator random) {
    this.source = Objects.requireNonNull(source, "source");
    this.factory = Objects.requireNonNull(factory, "factory");
    this.entities = Objects.requireNonNull(entities, "entities");
    this.metrics = metrics;
    this.clock = Objects.requireNonNull(clock, "clock");
    this.random = Objects.requireNonNull(random, "random");
  }

  /** The connection of a cluster with its opened password. */
  public static KafkaAdminFactory.Connection connection(
      UUID id, KafkaSettings s, @Nullable String password) {
    return new KafkaAdminFactory.Connection(
        "argos-monitor-" + id.toString().substring(0, 8),
        s.bootstrapServers(),
        s.security(),
        s.saslMechanism(),
        s.username(),
        s.needsPassword() ? password : null,
        s.caBundle() == null ? null : s.caBundle().pem(),
        s.verifyHostname(),
        s.awsRoleArn(),
        s.awsRegion().orElse(null));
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
              Thread t = new Thread(r, "argos-kafka-" + n.incrementAndGet());
              t.setDaemon(true);
              return t;
            });
    ScheduledExecutorService s =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              Thread t = new Thread(r, "argos-kafka-scheduler");
              t.setDaemon(true);
              return t;
            });
    var unused = s.scheduleWithFixedDelay(this::tick, 1, 1, TimeUnit.SECONDS);
    scheduler = s;
  }

  /** Stops the threads and closes the Admin clients. */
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
      closeAdmin(slot);
    }
  }

  /** Whether {@link #start()} ran (and {@link #close()} did not). */
  public synchronized boolean started() {
    return scheduler != null;
  }

  /**
   * Reads the settings again now; with a cluster id, that cluster's entity is registered at once
   * (with the cluster's teams, so a cluster that never answers is visible and alerts) and the
   * cluster polls now.
   */
  public void refresh(@Nullable UUID clusterId) {
    nextReload = Instant.EPOCH;
    reload();
    if (clusterId != null) {
      Slot s = slots.get(clusterId);
      if (s != null) {
        register(s, clock.instant());
        s.nextRunAt = clock.instant();
      }
    }
  }

  /** Registers the cluster entity of a slot and stores it with the teams (best effort). */
  private @Nullable Long register(Slot s, Instant now) {
    Long entity = null;
    try {
      entity = s.poller.clusterEntity(now);
      s.entityId = entity;
      KafkaCluster c = s.poller.cluster();
      source.learned(c, entity, s.poller.kafkaClusterId(), s.poller.seenBrokers());
    } catch (RuntimeException e) {
      LOG.debug("Registering the Kafka cluster entity failed: {}", e.getClass().getSimpleName());
    }
    return entity;
  }

  /** The health of a cluster's {@value #ITEM} item, or empty when it is unknown or disabled. */
  public Optional<ItemHealth> health(UUID clusterId) {
    Slot s = slots.get(clusterId);
    if (s == null || !s.poller.cluster().active()) {
      return Optional.empty();
    }
    ItemHealth h = s.health;
    return Optional.of(h != null ? h : pending(s));
  }

  /** The last snapshot of a cluster, or empty before its first successful poll. */
  public Optional<KafkaSnapshot> snapshot(UUID clusterId) {
    Slot s = slots.get(clusterId);
    return s == null ? Optional.empty() : Optional.ofNullable(s.snapshot);
  }

  /** The registered cluster whose entity is {@code entityId}, if one is known. */
  public Optional<UUID> clusterOfEntity(long entityId) {
    for (Map.Entry<UUID, Slot> e : slots.entrySet()) {
      Long id = e.getValue().entityId;
      if (id != null && id == entityId) {
        return Optional.of(e.getKey());
      }
    }
    return Optional.empty();
  }

  /** The cluster entity of each registered cluster that has one. */
  public Map<UUID, Long> entities() {
    Map<UUID, Long> out = new HashMap<>();
    for (Map.Entry<UUID, Slot> e : slots.entrySet()) {
      Long id = e.getValue().entityId;
      if (id != null) {
        out.put(e.getKey(), id);
      }
    }
    return out;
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
        if (w == null || !s.poller.cluster().active() || now.isBefore(s.nextRunAt)) {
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
      LOG.warn("The Kafka scheduler tick failed: {}", e.getClass().getSimpleName());
    }
  }

  /** Runs every due poll on the calling thread (tests). */
  public void runDue() {
    reload();
    Instant now = clock.instant();
    for (Slot s : slots.values()) {
      if (s.poller.cluster().active()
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
      List<KafkaCluster> all;
      try {
        all = source.clusters();
      } catch (RuntimeException e) {
        LOG.warn("Reading the Kafka clusters failed: {}", e.getClass().getSimpleName());
        nextReload = now.plusSeconds(10);
        return;
      }
      nextReload = now.plus(RELOAD);
      Set<UUID> seen = new HashSet<>();
      for (KafkaCluster c : all) {
        seen.add(c.id());
        Slot s = slots.get(c.id());
        if (s == null) {
          slots.put(c.id(), new Slot(c, entities, now));
        } else if (!s.poller.cluster().updatedAt().equals(c.updatedAt())
            || s.poller.cluster().active() != c.active()) {
          s.poller.update(c);
          closeAdmin(s);
          s.failures = 0;
          s.health = null;
          s.nextRunAt = now;
        }
      }
      for (UUID id : new ArrayList<>(slots.keySet())) {
        if (!seen.contains(id)) {
          Slot gone = slots.remove(id);
          if (gone != null) {
            closeAdmin(gone);
          }
        }
      }
    }
  }

  private void run(Slot s) {
    KafkaCluster c = s.poller.cluster();
    Instant started = clock.instant();
    Duration interval = Duration.ofSeconds(c.settings().intervalSeconds());
    try {
      KafkaAdmin a = s.admin;
      if (a == null) {
        a = factory.open(connection(c.id(), c.settings(), source.password(c)));
        s.admin = a;
      }
      KafkaPoller.Outcome o = s.poller.poll(a, started);
      s.entityId = o.clusterEntityId();
      s.snapshot = o.snapshot();
      write(o.points());
      try {
        source.learned(c, o.clusterEntityId(), s.poller.kafkaClusterId(), s.poller.seenBrokers());
      } catch (RuntimeException e) {
        LOG.debug("Storing what the Kafka poll learnt failed: {}", e.getClass().getSimpleName());
      }
      s.failures = 0;
      finish(
          s, o.status(), o.reason(), o.detail(), o.facts(), started, started.plus(interval), true);
    } catch (KafkaFailure f) {
      fail(s, f.reason(), f.detail(), started, interval);
    } catch (RuntimeException e) {
      fail(s, KafkaReasons.ERROR, e.getClass().getSimpleName(), started, interval);
    }
  }

  private void fail(
      Slot s, String reason, @Nullable String detail, Instant started, Duration interval) {
    s.failures++;
    closeAdmin(s);
    Duration wait = Backoff.after(s.failures, random);
    if (wait.compareTo(interval) < 0) {
      wait = interval;
    }
    // The registration's entity exists whether or not the cluster ever answered (docs/27 2.1).
    Long entity = register(s, started);
    if (entity != null) {
      write(
          List.of(
              new MetricPoint(
                  entity,
                  KafkaMetrics.CLUSTER_UP,
                  Map.of(),
                  MetricKind.GAUGE,
                  "1",
                  clock.instant(),
                  0)));
    }
    finish(
        s,
        KafkaReasons.status(reason),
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
            reason == null ? null : KafkaReasons.hint(reason),
            detail,
            Collections.unmodifiableMap(new LinkedHashMap<>(facts)),
            now,
            s.lastOkAt,
            Duration.between(started, now).toMillis(),
            next);
    KafkaCluster c = s.poller.cluster();
    if (!Objects.equals(reason, s.lastReason)) {
      if (reason != null && status == ItemStatus.CRITICAL) {
        LOG.warn("Kafka collection of cluster {} failed: {}", c.id(), reason);
      } else if (reason == null && s.lastReason != null) {
        LOG.info("Kafka collection of cluster {} recovered", c.id());
      }
      s.lastReason = reason;
    }
    Long entity = s.entityId;
    if (entity != null) {
      write(
          List.of(
              new MetricPoint(
                  entity,
                  IntegrationRunner.STATUS_METRIC,
                  Map.of("item", ITEM),
                  MetricKind.GAUGE,
                  "1",
                  now,
                  status.metricValue())));
    }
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
        LOG.debug("{} Kafka points were dropped", r.droppedInvalid() + r.droppedByCap());
      }
    } catch (RuntimeException e) {
      LOG.debug("Writing Kafka points failed: {}", e.getClass().getSimpleName());
    }
  }

  private static void closeAdmin(Slot s) {
    KafkaAdmin a = s.admin;
    s.admin = null;
    if (a != null) {
      try {
        a.close();
      } catch (RuntimeException e) {
        LOG.debug("Closing the Kafka Admin client failed: {}", e.getClass().getSimpleName());
      }
    }
  }
}
