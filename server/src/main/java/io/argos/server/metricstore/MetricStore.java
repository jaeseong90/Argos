/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.metricstore;

import com.google.protobuf.ByteString;
import io.argos.server.config.ArgosProperties;
import io.argos.server.config.TestingHooks;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityView;
import io.argos.server.metricstore.PointValidation.DropReason;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.metricstore.api.MetricSink;
import io.argos.server.storage.api.BlockToken;
import io.argos.server.storage.api.Table;
import io.argos.server.storage.clickhouse.BlockInserter;
import io.argos.server.storage.clickhouse.ClickHouseBlockInserter;
import io.argos.server.storage.clickhouse.RowBinaryBuffer;
import io.argos.server.storage.postgres.metricstore.MetricSeriesRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * The write side of the generic metric store (ADR-0011 C-290, C-295 (2); 12 §3.11): {@link
 * MetricSink} for the server's own producers (the integrations runner, later collectors).
 *
 * <ul>
 *   <li>{@link #write} (the producer's thread, never waits for ClickHouse or PostgreSQL): checks
 *       every point ({@link PointValidation}), computes its series id ({@link MetricSeriesIds}),
 *       admits a new series against the kind of its name, the entity catalog and the cardinality
 *       caps ({@link SeriesRegistry}: 2,000 active series per entity, 50,000 per name, 200,000 in
 *       all), then queues the point. A refused point is dropped and counted ({@code
 *       argos_metricstore_dropped_total{reason}}) and remembered for the UI ({@link DropLog}).
 *   <li>The writer thread {@value #THREAD}: every {@link MetricStoreLimits#FLUSH_INTERVAL} (or at
 *       {@link MetricStoreLimits#FLUSH_POINTS} points) it writes the new dictionary rows to
 *       PostgreSQL ({@code metric_names}, {@code metric_series}; a failure keeps them for the next
 *       round), then one {@code RowBinaryWithNamesAndTypes} block into {@code metric_point} as
 *       {@code argos_writer} with an {@code insert_deduplication_token} of this process, so a retry
 *       of the same block never duplicates points (1 s doubling to 30 s, at most {@value
 *       #MAX_ATTEMPTS} attempts, then the block is dropped and counted {@code write_failed}). Every
 *       minute it persists {@code last_seen} of the active series that moved an hour or more since
 *       it was last written (a failed write is retried next minute), every 10 minutes it expires
 *       the series not seen for 24 hours from the caps, and once a day it deletes dictionary rows
 *       older than the hour rollup retention.
 * </ul>
 *
 * <p>No WAL (C-295 (2)): the buffer is memory, so the points not yet inserted when the server dies
 * are lost (a graceful stop flushes them first, at most {@value #STOP_FLUSH_MS} ms); the producers
 * collect again at their next cycle. Every other loss is counted.
 */
@Component
public class MetricStore implements MetricSink, SmartLifecycle {

  /** The writer thread. */
  static final String THREAD = "argos-metric-writer";

  /** Insert attempts of one block before it is dropped. */
  static final int MAX_ATTEMPTS = 10;

  static final long BACKOFF_MIN_MS = 1_000;
  static final long BACKOFF_MAX_MS = 30_000;

  /** Budget of the last flush at stop. */
  static final long STOP_FLUSH_MS = 5_000;

  /** How often inactive series leave the caps. */
  static final Duration EXPIRE_INTERVAL = Duration.ofMinutes(10);

  /** How often the dictionary cleanup runs (the first run 10 minutes after the start). */
  static final Duration CLEANUP_INTERVAL = Duration.ofDays(1);

  /** Wait before the dictionary is read again after a failed read. */
  static final Duration LOAD_RETRY = Duration.ofSeconds(10);

  /** Dictionary rows deleted per cleanup statement. */
  static final int CLEANUP_BATCH = 50_000;

  private static final Logger LOG = LoggerFactory.getLogger(MetricStore.class);

  /** One queued point. */
  record Row(long entityId, String name, long seriesId, long tsSeconds, double value) {}

  private final ObjectProvider<EntityRegistry> entities;
  private final MetricSeriesRepository repository;
  private final ApmMetricCatalog apm;
  private final ArgosProperties.ClickHouse clickhouse;
  private final ArgosProperties.Retention retention;
  private final Clock clock;
  private final SeriesRegistry registry;
  private final DropLog drops = new DropLog();
  private final ArrayBlockingQueue<Row> queue =
      new ArrayBlockingQueue<>(MetricStoreLimits.QUEUE_POINTS);
  private final String tokenId;
  private final long tokenEpoch;
  private final AtomicLong blockSeq = new AtomicLong();
  private final Object lifecycle = new Object();

  private final Counter received;
  private final Counter written;
  private final Counter insertErrors;
  private final EnumMap<DropReason, Counter> dropped = new EnumMap<>(DropReason.class);

  private volatile BlockInserter inserter;
  private volatile boolean running;
  private volatile boolean paused;
  private volatile boolean loaded;
  private long nextLoadNanos; // guarded by lifecycle
  private volatile long backoffMinMs = BACKOFF_MIN_MS;
  private Thread writer; // guarded by lifecycle
  private AutoCloseable ownedInserter; // guarded by lifecycle

  /** A store with the default total cap (tests). */
  public MetricStore(
      ObjectProvider<EntityRegistry> entities,
      MetricSeriesRepository repository,
      ApmMetricCatalog apm,
      ArgosProperties properties,
      MeterRegistry meters,
      Clock clock) {
    this(entities, repository, apm, properties, meters, clock, null);
  }

  /**
   * The bean of the server.
   *
   * @param hooks the test hooks: {@code argos.testing.metric-series-total} replaces the total cap
   *     in development builds (ADR-0011 C-339 (3) tests), or null
   */
  @Autowired
  public MetricStore(
      ObjectProvider<EntityRegistry> entities,
      MetricSeriesRepository repository,
      ApmMetricCatalog apm,
      ArgosProperties properties,
      MeterRegistry meters,
      Clock clock,
      @Nullable TestingHooks hooks) {
    int total =
        hooks == null
            ? 0
            : hooks.active().map(ArgosProperties.Testing::metricSeriesTotal).orElse(0);
    this.registry =
        SeriesRegistry.withLimits(
            total > 0 ? total : MetricStoreLimits.MAX_SERIES_TOTAL,
            properties.hostAgent().maxSeriesPerHost(),
            properties.hostAgent().maxCustomSeriesPerHost());
    this.entities = entities;
    this.repository = repository;
    this.apm = apm;
    this.clickhouse = properties.clickhouse();
    this.retention = properties.retention();
    this.clock = clock;
    byte[] random = new byte[4];
    new SecureRandom().nextBytes(random);
    this.tokenId = "metrics-" + HexFormat.of().formatHex(random);
    this.tokenEpoch = Math.max(1, System.currentTimeMillis());
    this.received =
        Counter.builder("argos.metricstore.points.received")
            .description("Points handed to the generic metric store (ADR-0011 C-290)")
            .register(meters);
    this.written =
        Counter.builder("argos.metricstore.points.written")
            .description("Points of the generic metric store inserted into ClickHouse")
            .register(meters);
    this.insertErrors =
        Counter.builder("argos.metricstore.insert.errors")
            .description("Failed inserts of metric store blocks (retried with the same token)")
            .register(meters);
    for (DropReason reason : DropReason.values()) {
      dropped.put(
          reason,
          Counter.builder("argos.metricstore.dropped")
              .description(
                  "Points the generic metric store did not store, by reason (ADR-0011 C-290)")
              .tag("reason", reason.label())
              .register(meters));
    }
    Gauge.builder("argos.metricstore.queue.points", queue, ArrayBlockingQueue::size)
        .description("Points waiting for the metric store writer")
        .register(meters);
    Gauge.builder("argos.metricstore.series.active", registry, SeriesRegistry::activeCount)
        .description("Active series of the generic metric store (seen in the last 24 hours)")
        .register(meters);
    Gauge.builder(
            "argos.metricstore.series.host.agent",
            registry,
            r -> r.activeOfOrigin(MetricOrigins.HOST_AGENT))
        .description(
            "Active host_, nginx_ and custom_ series of the host agent (at most half of the"
                + " total cap, ADR-0011 C-339 (3), C-343 (3))")
        .register(meters);
  }

  // --- MetricSink ------------------------------------------------------------------------------

  @Override
  public WriteResult write(List<MetricPoint> points) {
    int count = points == null ? 0 : points.size();
    if (count == 0) {
      return new WriteResult(0, 0, 0);
    }
    received.increment(count);
    if (!ensureLoaded()) {
      // Without the stored names and active series the kinds and caps would be wrong.
      long nowMs = clock.millis();
      for (MetricPoint p : points) {
        drop(p, DropReason.STORE_UNAVAILABLE, nowMs);
      }
      return new WriteResult(0, 0, 0);
    }
    Instant now = clock.instant();
    long nowMs = now.toEpochMilli();
    int accepted = 0;
    int invalid = 0;
    int capped = 0;
    Map<Long, Optional<EntityKind>> kinds = new HashMap<>();
    for (MetricPoint p : points) {
      DropReason reason = p == null ? DropReason.INVALID_NAME : admit(p, now, nowMs, kinds);
      if (reason == null) {
        long seriesId = MetricSeriesIds.of(p.entityId(), p.name(), p.labels());
        Row row = new Row(p.entityId(), p.name(), seriesId, p.ts().getEpochSecond(), p.value());
        if (queue.offer(row)) {
          accepted++;
          continue;
        }
        reason = DropReason.QUEUE_FULL;
      }
      drop(p, reason, nowMs);
      if (reason.cap()) {
        capped++;
      } else if (reason.invalid()) {
        invalid++;
      }
    }
    return new WriteResult(accepted, invalid, capped);
  }

  private @Nullable DropReason admit(
      MetricPoint p, Instant now, long nowMs, Map<Long, Optional<EntityKind>> kinds) {
    DropReason invalid = PointValidation.check(p, now);
    if (invalid != null) {
      return invalid;
    }
    long seriesId = MetricSeriesIds.of(p.entityId(), p.name(), p.labels());
    if (registry.known(seriesId, nowMs)) {
      SeriesRegistry.NameInfo info = registry.name(p.name());
      return info != null && info.kind() != p.kind() ? DropReason.KIND_CONFLICT : null;
    }
    if (!registry.hasName(p.name()) && apm.isApmName(p.name())) {
      return DropReason.APM_NAME;
    }
    EntityKind kind = kinds.computeIfAbsent(p.entityId(), id -> entityKind(id)).orElse(null);
    return registry.admit(
        seriesId,
        p.entityId(),
        kind,
        p.name(),
        p.labels(),
        p.kind(),
        p.unit(),
        nowMs,
        p.ts().toEpochMilli());
  }

  private Optional<EntityKind> entityKind(long entityId) {
    EntityRegistry catalog = entities.getIfAvailable();
    if (catalog == null) {
      return Optional.empty();
    }
    try {
      return catalog.find(entityId).map(EntityView::kind);
    } catch (RuntimeException e) {
      LOG.debug("Entity lookup failed: {}", e.getClass().getSimpleName());
      return Optional.empty();
    }
  }

  private void drop(@Nullable MetricPoint p, DropReason reason, long nowMs) {
    dropped.get(reason).increment();
    if (p != null) {
      drops.record(p.name(), p.entityId(), reason, 1, nowMs);
    }
  }

  /** The points dropped in the last 24 hours, for the API's warnings. */
  public DropLog drops() {
    return drops;
  }

  /** The kind and unit of a stored name, or null (the query side asks first, without a read). */
  SeriesRegistry.@Nullable NameInfo nameInfo(String name) {
    return registry.name(name);
  }

  /** The registry (tests). */
  SeriesRegistry registry() {
    return registry;
  }

  /** Points waiting for the writer. */
  public int queuedPoints() {
    return queue.size();
  }

  // --- start, load -----------------------------------------------------------------------------

  /**
   * Loads the names and the active series from PostgreSQL once (the first write); a failed read is
   * tried again after {@link #LOAD_RETRY}.
   *
   * @return whether the state is loaded
   */
  private boolean ensureLoaded() {
    if (loaded) {
      return true;
    }
    synchronized (lifecycle) {
      if (loaded) {
        return true;
      }
      long now = System.nanoTime();
      if (now < nextLoadNanos) {
        return false;
      }
      try {
        registry.loadNames(repository.names(MetricStoreLimits.MAX_NAMES));
        registry.loadActive(
            repository.active(
                clock.instant().minus(MetricStoreLimits.ACTIVE_WINDOW),
                MetricStoreLimits.MAX_SERIES_TOTAL));
        loaded = true;
        LOG.info(
            "Metric store: {} names, {} active series",
            registry.nameCount(),
            registry.activeCount());
        return true;
      } catch (RuntimeException e) {
        nextLoadNanos = now + LOAD_RETRY.toNanos();
        LOG.warn(
            "The metric store could not read its series dictionary ({}); points are dropped"
                + " (store_unavailable) until it can",
            e.getClass().getSimpleName());
        return false;
      }
    }
  }

  /** Starts {@value #THREAD}; the ClickHouse client opens at the first insert. */
  @Override
  public void start() {
    synchronized (lifecycle) {
      if (running) {
        return;
      }
      running = true;
      Thread t = new Thread(this::loop, THREAD);
      t.setDaemon(true);
      writer = t;
      t.start();
    }
  }

  /** Starts the writer with {@code value} (tests: a fake or a direct client). */
  void start(BlockInserter value) {
    this.inserter = Objects.requireNonNull(value, "inserter");
    start();
  }

  /** Test hook: the shortest retry wait. */
  void backoffMinMs(long ms) {
    backoffMinMs = Math.max(1, ms);
  }

  /** Pauses inserts (the emergency retention at 0.95 disk use, 13 §8); the buffer still fills. */
  public void pauseInserts() {
    paused = true;
  }

  /** Resumes inserts. */
  public void resumeInserts() {
    paused = false;
  }

  // --- writer ----------------------------------------------------------------------------------

  private void loop() {
    long flushNanos = MetricStoreLimits.FLUSH_INTERVAL.toNanos();
    long nextPersist = System.nanoTime() + MetricStoreLimits.LAST_SEEN_PERSIST_CHECK.toNanos();
    long nextExpire = System.nanoTime() + EXPIRE_INTERVAL.toNanos();
    long nextCleanup = System.nanoTime() + Duration.ofMinutes(10).toNanos();
    long nextCatalog = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    List<Row> batch = new ArrayList<>();
    while (running || !queue.isEmpty()) {
      try {
        Row first = queue.poll(200, TimeUnit.MILLISECONDS);
        if (first != null) {
          batch.add(first);
          long deadline = System.nanoTime() + flushNanos;
          while (batch.size() < MetricStoreLimits.FLUSH_POINTS) {
            long wait = deadline - System.nanoTime();
            if (wait <= 0 || !running) {
              queue.drainTo(batch, MetricStoreLimits.FLUSH_POINTS - batch.size());
              break;
            }
            Row next = queue.poll(wait, TimeUnit.NANOSECONDS);
            if (next == null) {
              break;
            }
            batch.add(next);
          }
        }
        writeDictionary();
        if (!batch.isEmpty()) {
          insert(batch);
        }
        long now = System.nanoTime();
        if (now >= nextPersist) {
          nextPersist = now + MetricStoreLimits.LAST_SEEN_PERSIST_CHECK.toNanos();
          persistLastSeen();
        }
        if (now >= nextExpire) {
          nextExpire = now + EXPIRE_INTERVAL.toNanos();
          expire();
        }
        if (now >= nextCleanup) {
          nextCleanup = now + CLEANUP_INTERVAL.toNanos();
          cleanup();
        }
        if (now >= nextCatalog) {
          // The agents' metric names (apm_name drops) stay known without a read per write.
          nextCatalog = now + ApmMetricCatalog.REFRESH.toNanos();
          apm.refreshQuietly();
        }
      } catch (InterruptedException e) {
        countWriteFailed(batch);
        if (!running) {
          return;
        }
      } catch (RuntimeException e) {
        LOG.error("The metric writer failed on a block; its points are dropped: {}", e.toString());
        countWriteFailed(batch);
      } finally {
        batch.clear();
      }
    }
  }

  private void countWriteFailed(List<Row> batch) {
    if (!batch.isEmpty()) {
      dropped.get(DropReason.WRITE_FAILED).increment(batch.size());
    }
  }

  /** Writes the pending names and series; on a failure they wait for the next round. */
  void writeDictionary() {
    SeriesRegistry.Pending pending = registry.drainPending();
    if (pending.isEmpty()) {
      return;
    }
    try {
      repository.insertNames(pending.names());
      repository.upsertSeries(pending.series());
    } catch (RuntimeException e) {
      LOG.warn(
          "Writing {} new metric series to PostgreSQL failed ({}); retrying",
          pending.series().size(),
          e.getClass().getSimpleName());
      registry.requeue(pending);
    }
  }

  /** Encodes and inserts one block, retrying with the same token. */
  private void insert(List<Row> batch) throws InterruptedException {
    RowBinaryBuffer rows = new RowBinaryBuffer(Math.min(1 << 22, batch.size() * 48));
    for (Row r : batch) {
      rows.i64(r.entityId());
      rows.string(r.name());
      rows.i64(r.seriesId());
      rows.i32((int) r.tsSeconds());
      rows.f64(r.value());
    }
    ByteString block = RowBinaryBuffer.header(Table.METRIC_POINT).concat(rows.toByteString());
    long seq = blockSeq.incrementAndGet();
    BlockToken token = new BlockToken(tokenId, tokenEpoch, seq, seq);
    long backoff = backoffMinMs;
    for (int attempt = 1; ; attempt++) {
      while (paused && running) {
        Thread.sleep(200);
      }
      try {
        inserter().insert(Table.METRIC_POINT, token, block);
        written.increment(batch.size());
        return;
      } catch (InterruptedException e) {
        throw e;
      } catch (Exception e) {
        insertErrors.increment();
        if (attempt >= MAX_ATTEMPTS || (!running && attempt >= 2)) {
          LOG.warn(
              "Dropping a block of {} metric points after {} failed inserts into metric_point: {}",
              batch.size(),
              attempt,
              e.getClass().getName());
          dropped.get(DropReason.WRITE_FAILED).increment(batch.size());
          long nowMs = clock.millis();
          for (Row r : batch) {
            drops.record(r.name(), r.entityId(), DropReason.WRITE_FAILED, 1, nowMs);
          }
          return;
        }
        if (attempt == 1) {
          LOG.warn(
              "An insert into metric_point failed ({}); retrying with the same token",
              e.getClass().getName());
        }
        Thread.sleep(backoff);
        backoff = Math.min(BACKOFF_MAX_MS, backoff * 2);
      }
    }
  }

  private void persistLastSeen() {
    if (!loaded) {
      return;
    }
    List<Long> ids = registry.toPersist(MetricStoreLimits.LAST_SEEN_PERSIST.toMillis());
    if (ids.isEmpty()) {
      return;
    }
    try {
      repository.touch(ids, clock.instant());
    } catch (RuntimeException e) {
      registry.persistFailed(ids);
      LOG.warn(
          "Persisting last_seen of {} metric series failed: {}",
          ids.size(),
          e.getClass().getSimpleName());
    }
  }

  private void expire() {
    int removed = registry.expire(clock.millis() - MetricStoreLimits.ACTIVE_WINDOW.toMillis());
    if (removed > 0) {
      LOG.info("Metric store: {} series inactive for 24 hours left the caps", removed);
    }
  }

  /** Deletes dictionary rows older than the hour rollup retention (their points are gone). */
  void cleanup() {
    Instant before = clock.instant().minus(retention.rollup1h()).minus(Duration.ofDays(1));
    try {
      int deleted = repository.cleanup(before, CLEANUP_BATCH);
      if (deleted > 0) {
        LOG.info("Metric store: {} series older than the 1h retention deleted", deleted);
      }
    } catch (RuntimeException e) {
      LOG.warn("The metric series cleanup failed: {}", e.getClass().getSimpleName());
    }
  }

  private BlockInserter inserter() {
    BlockInserter i = inserter;
    if (i == null) {
      synchronized (lifecycle) {
        if (inserter == null) {
          ClickHouseBlockInserter opened = ClickHouseBlockInserter.open(clickhouse);
          ownedInserter = opened;
          inserter = opened;
        }
        i = inserter;
      }
    }
    return i;
  }

  /** Waits until the queue is empty and the last block inserted (tests). */
  boolean awaitDrained(Duration timeout) throws InterruptedException {
    long deadline = System.nanoTime() + timeout.toNanos();
    while (System.nanoTime() < deadline) {
      if (queue.isEmpty()) {
        Thread.sleep(MetricStoreLimits.FLUSH_INTERVAL.toMillis() + 500);
        if (queue.isEmpty()) {
          return true;
        }
      }
      Thread.sleep(100);
    }
    return queue.isEmpty();
  }

  @Override
  public void stop() {
    Thread t;
    synchronized (lifecycle) {
      if (!running) {
        return;
      }
      running = false;
      t = writer;
    }
    if (t != null) {
      try {
        t.join(STOP_FLUSH_MS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      if (t.isAlive()) {
        t.interrupt();
      }
    }
    int left = queue.size();
    if (left > 0) {
      dropped.get(DropReason.WRITE_FAILED).increment(left);
      LOG.info("{} metric points not inserted at stop", left);
      queue.clear();
    }
    synchronized (lifecycle) {
      if (ownedInserter != null) {
        try {
          ownedInserter.close();
        } catch (Exception e) {
          LOG.debug("Closing the metric writer's client failed: {}", e.toString());
        }
        ownedInserter = null;
        inserter = null;
      }
    }
  }

  @Override
  public boolean isRunning() {
    return running;
  }
}
