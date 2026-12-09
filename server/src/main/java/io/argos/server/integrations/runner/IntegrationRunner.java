/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.runner;

import io.argos.server.integrations.IntegrationTarget;
import io.argos.server.integrations.ItemSetting;
import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.items.ConnectionItem;
import io.argos.server.integrations.jdbc.DriverSupport;
import io.argos.server.integrations.jdbc.FailureClassifier;
import io.argos.server.integrations.spi.Capability;
import io.argos.server.integrations.spi.CollectionContext;
import io.argos.server.integrations.spi.CollectionItem;
import io.argos.server.integrations.spi.ItemResult;
import io.argos.server.integrations.spi.ItemStatus;
import io.argos.server.integrations.spi.SqlSession;
import io.argos.server.integrations.spi.TargetInfo;
import io.argos.server.integrations.spi.dbm.DbRoles;
import io.argos.server.integrations.spi.dbm.DbmSink;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.metricstore.api.MetricSink;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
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
 * The integrations runner (ADR-0011 C-287, C-295 (4), docs/20 section 5, docs/21 section 3.3).
 *
 * <ul>
 *   <li>A timer ({@code argos-integrations-timer}) looks every second for targets that are due and
 *       hands each to a pool of at most {@value #MAX_PARALLEL} workers ({@code
 *       argos-integrations-<n>}): at most eight targets at a time, one cycle per target at a time.
 *   <li>A cycle reuses the target's one connection (opened again when it broke, the target changed,
 *       or the driver choice changed), then runs the due items one after another, each within its
 *       time budget (half its interval, at most 30 seconds).
 *   <li>A failed connection waits {@link Backoff} (5 seconds doubling to 5 minutes) before the next
 *       attempt; the {@code connection} item is critical with the reason and the other items are
 *       unknown ({@code not_connected}).
 *   <li>Each run of an item writes one {@code argos_integration_status} point (0 ok, 1 warning, 2
 *       critical, 3 unknown; label {@code item}; entity: the target's DATABASE entity) and the
 *       target's entities are refreshed ({@link EntityPublisher}).
 *   <li>Targets are read from the {@link TargetSource} at the start, every {@value #RELOAD_SECONDS}
 *       seconds and when the administration calls {@link #refresh}.
 * </ul>
 *
 * <p>Portable (no Spring): the server starts and stops it through its adapter.
 */
public final class IntegrationRunner implements AutoCloseable {

  /** Targets collected at the same time at most. */
  public static final int MAX_PARALLEL = 8;

  /** Seconds between reads of the target list. */
  public static final int RELOAD_SECONDS = 60;

  /** The metric of the item health. */
  public static final String STATUS_METRIC = "argos_integration_status";

  /** The item fact that carries the replication role (ADR-0011 C-323). */
  public static final String ROLE_FACT = "db_role";

  /** The longest budget of one item run. */
  static final Duration MAX_BUDGET = Duration.ofSeconds(30);

  /** Interval of the privilege and feature checks. */
  static final Duration CHECK_INTERVAL = Duration.ofHours(1);

  private static final Logger LOG = LoggerFactory.getLogger(IntegrationRunner.class);

  private final TargetSource source;
  private final Connector connector;
  private final List<CollectionItem> items;
  private final Clock clock;
  private final EntityPublisher entities;
  private final @Nullable MetricSink metrics;
  private final DbmSink dbm;
  private final RandomGenerator random;
  private final Map<UUID, Slot> slots = new ConcurrentHashMap<>();
  private final AtomicBoolean running = new AtomicBoolean();
  private final AtomicInteger busy = new AtomicInteger();
  private final AtomicInteger busyPeak = new AtomicInteger();
  private Executor workers;
  private @Nullable ExecutorService ownWorkers;
  private @Nullable ScheduledExecutorService timer;
  private volatile Instant nextReload = Instant.MIN;

  /**
   * A runner.
   *
   * @param items the collection items (the connection check among them)
   * @param metrics the metric store, or null while it is not available
   */
  public IntegrationRunner(
      TargetSource source,
      Connector connector,
      List<CollectionItem> items,
      Clock clock,
      EntityPublisher entities,
      @Nullable MetricSink metrics,
      RandomGenerator random) {
    this(source, connector, items, clock, entities, metrics, DbmSink.NOOP, random);
  }

  /**
   * A runner with the Database Monitoring core.
   *
   * @param items the collection items (the connection check among them)
   * @param metrics the metric store, or null while it is not available
   * @param dbm the Database Monitoring sink the items write to ({@link DbmSink#NOOP} without it);
   *     told to forget a target when it is deleted, disabled or pointed elsewhere
   */
  public IntegrationRunner(
      TargetSource source,
      Connector connector,
      List<CollectionItem> items,
      Clock clock,
      EntityPublisher entities,
      @Nullable MetricSink metrics,
      DbmSink dbm,
      RandomGenerator random) {
    this.source = Objects.requireNonNull(source, "source");
    this.connector = Objects.requireNonNull(connector, "connector");
    List<CollectionItem> sorted = new ArrayList<>(items);
    // The connection item first: its result decides whether the others run.
    sorted.sort(Comparator.comparing((CollectionItem i) -> !ConnectionItem.ID.equals(i.id())));
    this.items = List.copyOf(sorted);
    this.clock = Objects.requireNonNull(clock, "clock");
    this.entities = Objects.requireNonNull(entities, "entities");
    this.metrics = metrics;
    this.dbm = Objects.requireNonNull(dbm, "dbm");
    this.random = Objects.requireNonNull(random, "random");
    this.workers = Runnable::run;
  }

  /** The collection items. */
  public List<CollectionItem> items() {
    return items;
  }

  /** Starts the timer and the workers. */
  public synchronized void start() {
    if (!running.compareAndSet(false, true)) {
      return;
    }
    ThreadPoolExecutor pool =
        new ThreadPoolExecutor(
            MAX_PARALLEL,
            MAX_PARALLEL,
            60,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(),
            threads("argos-integrations-"));
    ownWorkers = pool;
    workers = pool;
    ScheduledExecutorService t =
        Executors.newSingleThreadScheduledExecutor(threads("argos-integrations-timer"));
    timer = t;
    var unused = t.scheduleWithFixedDelay(this::safeTick, 1, 1, TimeUnit.SECONDS);
    LOG.info("Integrations runner started ({} parallel targets)", MAX_PARALLEL);
  }

  /** Starts with a caller's executor and without the timer (tests call {@link #tick}). */
  synchronized void startManual(Executor executor) {
    workers = executor;
    running.set(true);
  }

  /** Whether the runner runs. */
  public boolean running() {
    return running.get();
  }

  @Override
  public synchronized void close() {
    running.set(false);
    ScheduledExecutorService t = timer;
    if (t != null) {
      t.shutdownNow();
    }
    ExecutorService w = ownWorkers;
    if (w != null) {
      w.shutdown();
      try {
        if (!w.awaitTermination(5, TimeUnit.SECONDS)) {
          w.shutdownNow();
        }
      } catch (InterruptedException e) {
        w.shutdownNow();
        Thread.currentThread().interrupt();
      }
    }
    for (Slot s : slots.values()) {
      s.closeSession();
    }
  }

  /** Reads the target list now (the administration changed a target). */
  public void refresh(@Nullable UUID changed) {
    reload();
    if (changed != null) {
      Slot s = slots.get(changed);
      if (s != null) {
        s.nextRunAt = clock.instant();
        s.failures.set(0);
      }
    }
  }

  /** The health of a target, or empty for an unknown one. */
  public Optional<TargetHealth> health(UUID targetId) {
    Slot s = slots.get(targetId);
    return s == null ? Optional.empty() : Optional.of(s.snapshot(running.get()));
  }

  /** The health of every target. */
  public Map<UUID, TargetHealth> healthAll() {
    Map<UUID, TargetHealth> out = new HashMap<>();
    boolean on = running.get();
    slots.forEach((id, s) -> out.put(id, s.snapshot(on)));
    return out;
  }

  /** The most targets that ran at the same time since the start (tests, self-diagnosis). */
  int peakParallel() {
    return busyPeak.get();
  }

  private void safeTick() {
    try {
      tick();
    } catch (RuntimeException e) {
      LOG.warn("Integrations runner tick failed: {}", e.getClass().getSimpleName());
    }
  }

  /** One scheduling pass: reload when due, then hand every due target to a worker. */
  void tick() {
    if (!running.get()) {
      return;
    }
    Instant now = clock.instant();
    if (!now.isBefore(nextReload)) {
      reload();
    }
    for (Slot s : slots.values()) {
      if (!s.target.enabled() || now.isBefore(s.nextRunAt)) {
        continue;
      }
      if (!s.busy.compareAndSet(false, true)) {
        continue;
      }
      try {
        workers.execute(() -> runCycle(s));
      } catch (RejectedExecutionException e) {
        s.busy.set(false);
      }
    }
  }

  /** Reads the targets from the source and updates the slots. */
  public synchronized void reload() {
    List<IntegrationTarget> all;
    try {
      all = source.targets();
    } catch (RuntimeException e) {
      LOG.warn("Reading the monitored databases failed: {}", e.getClass().getSimpleName());
      nextReload = clock.instant().plusSeconds(10);
      return;
    }
    nextReload = clock.instant().plusSeconds(RELOAD_SECONDS);
    Set<UUID> seen = new java.util.HashSet<>();
    for (IntegrationTarget t : all) {
      seen.add(t.id());
      Slot s = slots.get(t.id());
      if (s == null) {
        s = new Slot(t, clock.instant());
        slots.put(t.id(), s);
        s.aliases = entities.register(t, s.role).aliases();
      } else if (!s.target.updatedAt().equals(t.updatedAt()) || s.target.enabled() != t.enabled()) {
        IntegrationTarget old = s.target;
        s.target = t;
        s.changed = true;
        // A changed target runs every item again now (with a new connection).
        s.itemNext.clear();
        s.checkedAt = null;
        s.nextRunAt = clock.instant();
        s.failures.set(0);
        List<String> before = s.aliases;
        if (!old.spec().equals(t.spec())) {
          // The role belonged to the database the target pointed at.
          s.role = null;
        }
        s.aliases = entities.register(t, s.role).aliases();
        List<String> gone = new ArrayList<>(before);
        gone.removeAll(s.aliases);
        entities.unregisterAliases(gone);
        if (!old.spec().equals(t.spec())) {
          s.serverVersion = t.serverVersion();
        }
        if (!t.enabled() || !old.spec().equals(t.spec())) {
          // Delta baselines and caches belong to the database the target pointed at.
          forgetDbm(t.id());
        }
      } else {
        s.target = t;
      }
    }
    for (UUID id : new ArrayList<>(slots.keySet())) {
      if (!seen.contains(id)) {
        Slot s = slots.remove(id);
        if (s != null) {
          s.deleted = true;
          forgetDbm(id);
          entities.unregisterAliases(s.aliases);
          if (!s.busy.get()) {
            s.closeSession();
          }
        }
      }
    }
  }

  private void runCycle(Slot s) {
    int now = busy.incrementAndGet();
    busyPeak.accumulateAndGet(now, Math::max);
    try {
      cycle(s);
    } catch (RuntimeException e) {
      LOG.warn(
          "A collection cycle of monitored database {} failed: {}",
          s.target.id(),
          e.getClass().getSimpleName());
      s.nextRunAt = clock.instant().plus(Backoff.after(s.failures.incrementAndGet(), random));
    } finally {
      busy.decrementAndGet();
      if (s.deleted) {
        s.closeSession();
      }
      s.busy.set(false);
    }
  }

  /** One cycle of one target (on a worker). */
  void cycle(Slot s) {
    IntegrationTarget target = s.target;
    Instant start = clock.instant();
    TargetInfo info = target.info();
    List<CollectionItem> due = new ArrayList<>();
    for (CollectionItem item : enabledItems(target)) {
      Instant at = s.itemNext.get(item.id());
      if (at == null || !start.isBefore(at)) {
        due.add(item);
      }
    }
    if (due.isEmpty()) {
      s.nextRunAt = nextDue(s, target, start);
      return;
    }
    if (s.changed
        || (s.session != null && !connector.current(s.session, target.spec(), s.serverVersion))) {
      s.closeSession();
      s.changed = false;
    }
    if (s.session != null && !s.session.isValid()) {
      s.closeSession();
    }
    if (s.session == null) {
      String password;
      try {
        password = source.password(target);
      } catch (TargetSource.CredentialUnavailableException e) {
        failConnection(s, target, due, start, failure(Reasons.SECRET_UNAVAILABLE, null), null);
        return;
      }
      try {
        s.session = connector.open(target.id(), target.spec(), password, s.serverVersion);
        s.connectedSince = clock.instant();
        s.failures.set(0);
        s.checkedAt = null;
        s.driverId = s.session.driverId();
        s.driverVersion = s.session.driverVersion();
      } catch (Connector.OpenFailure f) {
        failConnection(s, target, due, start, f.failure(), f.driverId());
        return;
      }
    }
    Connector.Session session = Objects.requireNonNull(s.session);
    if (s.checkedAt == null || !start.isBefore(s.checkedAt.plus(CHECK_INTERVAL))) {
      for (CollectionItem item : enabledItems(target)) {
        s.capabilities.put(item.id(), check(item, session, info));
      }
      s.checkedAt = start;
    }
    List<MetricPoint> points = new ArrayList<>();
    boolean broken = false;
    String roleRead = null;
    for (CollectionItem item : due) {
      Instant itemStart = clock.instant();
      Duration interval = interval(item, target);
      ItemResult result;
      if (broken) {
        result = ItemResult.unknown(Reasons.NOT_CONNECTED, Reasons.hint(Reasons.NOT_CONNECTED));
      } else {
        Capability cap = s.capabilities.getOrDefault(item.id(), Capability.available());
        if (cap.state() == Capability.State.UNAVAILABLE) {
          result =
              ItemResult.warning(
                  Objects.requireNonNullElse(cap.reason(), Reasons.PRIVILEGE_MISSING),
                  Objects.requireNonNullElse(cap.hint(), Reasons.hint(Reasons.PRIVILEGE_MISSING)),
                  null,
                  Map.of("capability", cap.state().key()));
        } else {
          Duration budget = min(MAX_BUDGET, interval.dividedBy(2));
          Instant deadline = itemStart.plus(budget);
          session.deadline(deadline);
          try {
            result =
                item.collect(
                    new Context(info, session, metricsOrNoop(), dbm, clock, budget, deadline));
            if (cap.state() == Capability.State.DEGRADED && result.status() == ItemStatus.OK) {
              result =
                  ItemResult.warning(
                      Objects.requireNonNullElse(cap.reason(), Reasons.PRIVILEGE_MISSING),
                      Objects.requireNonNullElse(
                          cap.hint(), Reasons.hint(Reasons.PRIVILEGE_MISSING)),
                      null,
                      result.facts());
            }
          } catch (SQLException e) {
            FailureClassifier.Failure f =
                FailureClassifier.classify(
                    e, target.spec().vendor(), FailureClassifier.Stage.QUERY, null);
            result = ItemResult.critical(f.reason(), f.hint(), f.detail());
            broken = f.connectionBroken();
          } catch (RuntimeException e) {
            result =
                ItemResult.critical(
                    Reasons.UNKNOWN_ERROR,
                    Reasons.hint(Reasons.UNKNOWN_ERROR),
                    e.getClass().getSimpleName());
          } finally {
            session.deadline(null);
          }
        }
        if (ConnectionItem.ID.equals(item.id())) {
          result = connectionResult(s, target, session, result);
        }
      }
      long durationMs = Duration.between(itemStart, clock.instant()).toMillis();
      String role = DbRoles.normalize(result.facts().get(ROLE_FACT));
      if (role != null) {
        roleRead = role;
      }
      record(s, item.id(), result, itemStart, durationMs, itemStart.plus(interval));
      s.itemNext.put(item.id(), itemStart.plus(interval));
      points.add(point(info.entityId(), item.id(), result.status(), itemStart));
    }
    if (broken) {
      s.closeSession();
      // Every item runs again with the new connection, after the first backoff step.
      s.itemNext.clear();
    }
    if (roleRead != null) {
      s.role = roleRead;
    }
    EntityPublisher.Registration registration = entities.register(target, s.role);
    s.aliases = registration.aliases();
    if (roleRead != null) {
      try {
        dbm.role(info, roleRead, registration.clusterId(), start);
      } catch (RuntimeException e) {
        LOG.debug("Recording the role of a database failed: {}", e.getClass().getSimpleName());
      }
    }
    write(points);
    s.lastCheckAt = clock.instant();
    s.nextRunAt = broken ? clock.instant().plus(Backoff.FIRST) : nextDue(s, target, start);
  }

  /** Adds the driver facts and the session warnings to the {@code connection} result. */
  private ItemResult connectionResult(
      Slot s, IntegrationTarget target, Connector.Session session, ItemResult result) {
    Map<String, String> facts = new LinkedHashMap<>(result.facts());
    String version = facts.get("version");
    String text = facts.get("server_version");
    if (version != null) {
      s.serverVersion = version;
      s.serverVersionText = text;
      if (!version.equals(target.serverVersion())
          || (text != null && !text.equals(target.serverVersionText()))) {
        try {
          source.serverVersionSeen(target.id(), version, text == null ? version : text);
        } catch (RuntimeException e) {
          LOG.debug("Storing the server version failed: {}", e.getClass().getSimpleName());
        }
      }
    }
    DriverSupport.Support support =
        DriverSupport.support(target.spec().vendor(), session.driverVersion(), s.serverVersion);
    facts.put("driver", session.driverId());
    if (session.driverVersion() != null) {
      facts.put("driver_version", session.driverVersion());
    }
    facts.put("driver_support", support.key());
    if (!session.unsupportedSettings().isEmpty()) {
      facts.put("unsupported_settings", String.join("; ", session.unsupportedSettings()));
    }
    if (!session.refusedSettings().isEmpty()) {
      facts.put("refused_settings", String.join("; ", session.refusedSettings()));
    }
    if (result.status() == ItemStatus.OK) {
      if (support == DriverSupport.Support.UNSUPPORTED) {
        return ItemResult.warning(
            Reasons.DRIVER_UNSUPPORTED, Reasons.hint(Reasons.DRIVER_UNSUPPORTED), null, facts);
      }
      if (!session.refusedSettings().isEmpty()) {
        return ItemResult.warning(
            Reasons.SESSION_SETTINGS_PARTIAL,
            Reasons.hint(Reasons.SESSION_SETTINGS_PARTIAL),
            null,
            facts);
      }
      return ItemResult.ok(facts);
    }
    return new ItemResult(result.status(), result.reason(), result.hint(), result.detail(), facts);
  }

  private void failConnection(
      Slot s,
      IntegrationTarget target,
      List<CollectionItem> due,
      Instant start,
      FailureClassifier.Failure f,
      @Nullable String driverId) {
    s.closeSession();
    Duration wait = Backoff.after(s.failures.incrementAndGet(), random);
    Instant next = clock.instant().plus(wait);
    long durationMs = Duration.between(start, clock.instant()).toMillis();
    List<MetricPoint> points = new ArrayList<>();
    long entityId = target.spec().entityId();
    for (CollectionItem item : due) {
      ItemResult r =
          ConnectionItem.ID.equals(item.id())
              ? new ItemResult(
                  ItemStatus.CRITICAL,
                  f.reason(),
                  f.hint(),
                  f.detail(),
                  driverId == null ? Map.of() : Map.of("driver", driverId))
              : ItemResult.unknown(Reasons.NOT_CONNECTED, Reasons.hint(Reasons.NOT_CONNECTED));
      record(s, item.id(), r, start, durationMs, next);
      s.itemNext.remove(item.id());
      points.add(point(entityId, item.id(), r.status(), start));
    }
    if (driverId != null) {
      s.driverId = driverId;
    }
    s.aliases = entities.register(target, s.role).aliases();
    write(points);
    s.lastCheckAt = clock.instant();
    s.nextRunAt = next;
  }

  private Capability check(CollectionItem item, SqlSession session, TargetInfo info) {
    try {
      return item.check(session, info);
    } catch (SQLException e) {
      FailureClassifier.Failure f =
          FailureClassifier.classify(e, info.vendor(), FailureClassifier.Stage.QUERY, null);
      return Capability.unavailable(f.reason(), f.hint());
    } catch (RuntimeException e) {
      return Capability.unavailable(Reasons.UNKNOWN_ERROR, Reasons.hint(Reasons.UNKNOWN_ERROR));
    }
  }

  private void record(
      Slot s, String itemId, ItemResult r, Instant at, long durationMs, @Nullable Instant next) {
    TargetHealth.ItemHealth previous = s.health.get(itemId);
    Instant lastOk =
        r.status() == ItemStatus.OK || r.status() == ItemStatus.WARNING
            ? at
            : previous == null ? null : previous.lastOkAt();
    s.health.put(
        itemId,
        new TargetHealth.ItemHealth(
            itemId,
            r.status(),
            r.reason(),
            r.hint(),
            r.detail(),
            r.facts(),
            at,
            lastOk,
            durationMs,
            next));
  }

  private MetricPoint point(long entityId, String itemId, ItemStatus status, Instant at) {
    return new MetricPoint(
        entityId,
        STATUS_METRIC,
        Map.of("item", itemId),
        MetricKind.GAUGE,
        "1",
        at,
        status.metricValue());
  }

  private void write(List<MetricPoint> points) {
    MetricSink sink = metrics;
    if (sink == null || points.isEmpty()) {
      return;
    }
    try {
      MetricSink.WriteResult r = sink.write(points);
      if (r.droppedInvalid() > 0 || r.droppedByCap() > 0) {
        LOG.debug(
            "{} integration status points were dropped", r.droppedInvalid() + r.droppedByCap());
      }
    } catch (RuntimeException e) {
      LOG.debug("Writing integration status points failed: {}", e.getClass().getSimpleName());
    }
  }

  private void forgetDbm(UUID id) {
    try {
      dbm.forget(id);
    } catch (RuntimeException e) {
      LOG.warn("Dropping the monitoring state of a database failed: {}", e.getClass().getName());
    }
  }

  private MetricSink metricsOrNoop() {
    MetricSink sink = metrics;
    return sink != null ? sink : points -> new MetricSink.WriteResult(0, 0, 0);
  }

  /** The items a target collects, the connection item first. */
  List<CollectionItem> enabledItems(IntegrationTarget target) {
    List<CollectionItem> out = new ArrayList<>();
    for (CollectionItem item : items) {
      if (!item.vendors().contains(target.spec().vendor())) {
        continue;
      }
      ItemSetting setting = target.items().get(item.id());
      boolean on = setting == null ? item.enabledByDefault() : setting.enabled();
      if (on || !item.optional()) {
        out.add(item);
      }
    }
    return out;
  }

  /** The interval of an item on a target (the operator's, never below the item's minimum). */
  static Duration interval(CollectionItem item, IntegrationTarget target) {
    ItemSetting setting = target.items().get(item.id());
    Duration d =
        setting == null || setting.intervalSeconds() == null
            ? item.defaultInterval()
            : Duration.ofSeconds(setting.intervalSeconds());
    return d.compareTo(item.minimumInterval()) < 0 ? item.minimumInterval() : d;
  }

  private Instant nextDue(Slot s, IntegrationTarget target, Instant fallbackBase) {
    Instant next = null;
    for (CollectionItem item : enabledItems(target)) {
      Instant at = s.itemNext.get(item.id());
      if (at == null) {
        at = fallbackBase;
      }
      if (next == null || at.isBefore(next)) {
        next = at;
      }
    }
    return next == null ? fallbackBase.plus(Duration.ofMinutes(1)) : next;
  }

  private static Duration min(Duration a, Duration b) {
    return a.compareTo(b) <= 0 ? a : b;
  }

  private static FailureClassifier.Failure failure(String reason, @Nullable String detail) {
    return new FailureClassifier.Failure(reason, Reasons.hint(reason), detail, true);
  }

  private static java.util.concurrent.ThreadFactory threads(String prefix) {
    AtomicInteger n = new AtomicInteger();
    return r -> {
      Thread t = new Thread(r, prefix.endsWith("-") ? prefix + n.incrementAndGet() : prefix);
      t.setDaemon(true);
      return t;
    };
  }

  /** The state of one target. */
  final class Slot {
    volatile IntegrationTarget target;
    final AtomicBoolean busy = new AtomicBoolean();
    final Map<String, Instant> itemNext = new ConcurrentHashMap<>();
    final Map<String, Capability> capabilities = new ConcurrentHashMap<>();
    final Map<String, TargetHealth.ItemHealth> health = new ConcurrentHashMap<>();
    volatile Instant nextRunAt;
    final AtomicInteger failures = new AtomicInteger();
    volatile boolean changed;
    volatile boolean deleted;
    volatile Connector.@Nullable Session session;
    volatile @Nullable Instant connectedSince;
    volatile @Nullable Instant lastCheckAt;
    volatile @Nullable Instant checkedAt;
    volatile @Nullable String serverVersion;
    volatile @Nullable String serverVersionText;
    volatile @Nullable String driverId;
    volatile @Nullable String driverVersion;
    volatile List<String> aliases = List.of();

    /** The last replication role the metrics item read (ADR-0011 C-323), or null. */
    volatile @Nullable String role;

    Slot(IntegrationTarget target, Instant now) {
      this.target = target;
      this.nextRunAt = now;
      this.serverVersion = target.serverVersion();
      this.serverVersionText = target.serverVersionText();
    }

    void closeSession() {
      Connector.Session open = session;
      session = null;
      connectedSince = null;
      if (open != null) {
        open.close();
      }
    }

    TargetHealth snapshot(boolean on) {
      IntegrationTarget t = target;
      List<TargetHealth.ItemHealth> list = new ArrayList<>();
      ItemStatus overall = ItemStatus.OK;
      String reason = null;
      for (CollectionItem item : enabledItems(t)) {
        TargetHealth.ItemHealth h = health.get(item.id());
        if (h == null || !t.enabled() || !on) {
          String r =
              !on
                  ? Reasons.RUNNER_DISABLED
                  : !t.enabled() ? Reasons.TARGET_DISABLED : Reasons.PENDING;
          h =
              new TargetHealth.ItemHealth(
                  item.id(),
                  ItemStatus.UNKNOWN,
                  r,
                  Reasons.hint(r),
                  null,
                  Map.of(),
                  null,
                  h == null ? null : h.lastOkAt(),
                  0,
                  null);
        }
        list.add(h);
        ItemStatus worse = overall.worse(h.status());
        if (worse != overall || (reason == null && h.status() != ItemStatus.OK)) {
          reason = h.reason();
        }
        overall = worse;
      }
      TargetHealth.State state;
      if (!on) {
        state = TargetHealth.State.RUNNER_DISABLED;
      } else if (!t.enabled()) {
        state = TargetHealth.State.DISABLED;
      } else if (session != null) {
        state = TargetHealth.State.CONNECTED;
      } else if (failures.get() > 0) {
        state = TargetHealth.State.BACKOFF;
      } else {
        state = TargetHealth.State.PENDING;
      }
      if (state != TargetHealth.State.CONNECTED && state != TargetHealth.State.BACKOFF) {
        overall = ItemStatus.UNKNOWN;
      }
      return new TargetHealth(
          t.id(),
          state,
          overall,
          overall == ItemStatus.OK ? null : reason,
          connectedSince,
          lastCheckAt,
          state == TargetHealth.State.DISABLED || state == TargetHealth.State.RUNNER_DISABLED
              ? null
              : nextRunAt,
          failures.get(),
          serverVersion,
          serverVersionText,
          driverId,
          driverVersion,
          DriverSupport.support(t.spec().vendor(), driverVersion, serverVersion).key(),
          list);
    }
  }

  /** The context of one item run. */
  private record Context(
      TargetInfo target,
      SqlSession sql,
      MetricSink metrics,
      DbmSink dbm,
      Clock clock,
      Duration budget,
      Instant deadline)
      implements CollectionContext {}
}
