/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.entity;

import io.argos.server.entity.EntityStore.AppInfo;
import io.argos.server.entity.EntityStore.Context;
import io.argos.server.entity.EntityStore.DbTargetEntry;
import io.argos.server.entity.EntityStore.InstanceInfo;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityUpsert;
import io.argos.server.entity.api.EntityView;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Keeps the entity catalog in line with the rows it mirrors (ADR-0011 C-295 (1), 12 §4.6), on its
 * own thread {@code argos-entity-sync}:
 *
 * <ul>
 *   <li>every {@value #CONTEXT_SECONDS} s the application, instance and team rows behind the
 *       computed tags and the visibility ({@link EntityCatalog#context});
 *   <li>at start-up (the one-time backfill of the applications, instances and {@code db_target}
 *       dictionary rows that existed before V028) and then every {@value #RECONCILE_MINUTES}
 *       minutes the reconcile: the catalog is reloaded from PostgreSQL (what another server node
 *       wrote), every live application is a {@code service}, every instance an {@code instance}
 *       with its {@code host}, {@code instance_of} and {@code runs_on} (with the time the row was
 *       last seen, so an old row does not look fresh), every {@code db_target} row (at most {@value
 *       #MAX_DB_TARGETS}, the most recent first) a {@code database} with {@code uses}; the service
 *       of a deleted application and the instance of a deleted instance row are removed with their
 *       relations;
 *   <li>once a day the 90-day clean-up of the host and database entities and the relations that
 *       only agents and discovery know ({@link EntityCatalog#cleanup}).
 * </ul>
 *
 * Every step catches its failure (one WARN line with the error class, at most one a minute) and the
 * next period tries again.
 */
public final class EntitySync implements AutoCloseable {

  private static final Logger LOG = LoggerFactory.getLogger(EntitySync.class);

  /** Seconds between two context loads. */
  public static final long CONTEXT_SECONDS = 15;

  /** Minutes between two reconciles. */
  public static final long RECONCILE_MINUTES = 10;

  /** Days an aging entity or relation may stay unseen (C-295 (1)). */
  public static final long UNSEEN_DAYS = 90;

  /** {@code db_target} rows read by one reconcile at most. */
  public static final int MAX_DB_TARGETS = 20_000;

  private static final Duration CLEANUP_EVERY = Duration.ofDays(1);

  private static final long WARN_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(1);

  private final EntityCatalog catalog;
  private final EntityStore store;
  private final EntityWriter writer;
  private final EntityDiscovery discovery;
  private final Clock clock;
  private final AtomicBoolean running = new AtomicBoolean();
  private final AtomicBoolean refreshPending = new AtomicBoolean();
  private ScheduledExecutorService scheduler;
  private volatile Instant lastCleanup;
  private volatile Instant lastReconcile;
  private volatile long lastWarnNanos = Long.MIN_VALUE;

  public EntitySync(
      EntityCatalog catalog,
      EntityStore store,
      EntityWriter writer,
      EntityDiscovery discovery,
      Clock clock) {
    this.catalog = Objects.requireNonNull(catalog, "catalog");
    this.store = Objects.requireNonNull(store, "store");
    this.writer = Objects.requireNonNull(writer, "writer");
    this.discovery = Objects.requireNonNull(discovery, "discovery");
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  /** Schedules the context loads and the reconciles; the first reconcile (the backfill) at once. */
  public synchronized void start() {
    if (scheduler != null) {
      return;
    }
    ScheduledExecutorService s =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              Thread t = new Thread(r, "argos-entity-sync");
              t.setDaemon(true);
              return t;
            });
    var unusedContext =
        s.scheduleWithFixedDelay(
            this::refreshContext, CONTEXT_SECONDS, CONTEXT_SECONDS, TimeUnit.SECONDS);
    var unusedReconcile =
        s.scheduleWithFixedDelay(
            () -> reconcile(lastReconcile != null || !catalog.loaded()),
            0,
            RECONCILE_MINUTES * 60,
            TimeUnit.SECONDS);
    scheduler = s;
  }

  /**
   * Loads the context about a second from now on the sync thread, once however often it is asked
   * meanwhile (a Hello of a new application or instance).
   */
  public synchronized void requestRefresh() {
    ScheduledExecutorService s = scheduler;
    if (s == null || !refreshPending.compareAndSet(false, true)) {
      return;
    }
    var unused =
        s.schedule(
            () -> {
              refreshPending.set(false);
              refreshContext();
            },
            1,
            TimeUnit.SECONDS);
  }

  /** Loads the context now (after an administration change; tests). */
  public void refreshContext() {
    try {
      catalog.context(store.loadContext());
    } catch (RuntimeException e) {
      warn("The entity catalog could not read the applications and teams", e);
    }
  }

  /**
   * What one reconcile did.
   *
   * @param services service entities registered or refreshed
   * @param instances instance entities registered or refreshed
   * @param databases database targets read
   * @param removed entities removed (deleted applications and instances)
   * @param cleanup what the clean-up removed, or null when it did not run
   */
  public record Result(
      int services, int instances, int databases, int removed, EntityCatalog.Cleanup cleanup) {}

  /**
   * One reconcile now (the scheduler; tests).
   *
   * @param reload whether to reload the catalog from PostgreSQL first (not at start-up: the start
   *     step has just loaded it)
   * @return what it did; empty when another run was in progress or a step failed (logged)
   */
  public Optional<Result> reconcile(boolean reload) {
    if (!running.compareAndSet(false, true)) {
      return Optional.empty();
    }
    try {
      Instant now = clock.instant();
      if (reload) {
        writer.flushNow();
        catalog.load(store.loadCatalog());
      }
      Context context = store.loadContext();
      catalog.context(context);
      int[] counts = mirror(context);
      int databases = backfillDatabases(context);
      EntityCatalog.Cleanup cleanup = null;
      if (lastCleanup == null || !now.isBefore(lastCleanup.plus(CLEANUP_EVERY))) {
        cleanup = cleanupNow();
      }
      lastReconcile = now;
      return Optional.of(new Result(counts[0], counts[1], databases, counts[2], cleanup));
    } catch (RuntimeException e) {
      warn(
          "The entity catalog reconcile failed; it runs again in " + RECONCILE_MINUTES + " min", e);
      return Optional.empty();
    } finally {
      running.set(false);
    }
  }

  /** The 90-day clean-up now (the daily run; tests). */
  public EntityCatalog.Cleanup cleanupNow() {
    Instant now = clock.instant();
    EntityCatalog.Cleanup c = catalog.cleanup(now.minus(Duration.ofDays(UNSEEN_DAYS)));
    lastCleanup = now;
    if (c.entities() > 0 || c.relations() > 0) {
      LOG.info(
          "Entity clean-up: {} entities and {} relations not seen for {} days removed",
          c.entities(),
          c.relations(),
          UNSEEN_DAYS);
    }
    return c;
  }

  /** Services and instances of the live rows; removes those of deleted rows. */
  private int[] mirror(Context context) {
    Map<Integer, AppInfo> apps = new HashMap<>();
    Set<Integer> deletedApps = new HashSet<>();
    for (AppInfo a : context.apps()) {
      if (a.deleted()) {
        deletedApps.add(a.id());
      } else {
        apps.put(a.id(), a);
      }
    }
    Map<Integer, Instant> appSeen = new HashMap<>();
    Set<Integer> liveInstances = new HashSet<>();
    int instances = 0;
    for (InstanceInfo i : context.instances()) {
      AppInfo app = apps.get(i.appId());
      if (app == null) {
        continue;
      }
      liveInstances.add(i.id());
      Instant seen = i.lastSeen() == null ? i.firstSeen() : i.lastSeen();
      appSeen.merge(i.appId(), seen, (a, b) -> a.isAfter(b) ? a : b);
      discovery.register(app.id(), app.name(), app.env(), i.id(), i.name(), i.host(), seen);
      instances++;
    }
    int services = 0;
    for (AppInfo a : apps.values()) {
      if (appSeen.containsKey(a.id())) {
        services++;
        continue;
      }
      catalog.upsertSeen(
          new EntityUpsert(
              EntityKind.SERVICE,
              EntityDiscovery.serviceKey(a.id()),
              a.name(),
              a.env(),
              Map.of(),
              EntitySources.AGENT),
          a.createdAt());
      services++;
    }
    int removed = 0;
    for (long id : catalog.idsOf(EntityKind.SERVICE)) {
      EntityView v = catalog.find(id).orElse(null);
      if (v != null && v.appId() != null && !apps.containsKey(v.appId())) {
        catalog.remove(id);
        removed++;
      }
    }
    for (long id : catalog.idsOf(EntityKind.INSTANCE)) {
      EntityView v = catalog.find(id).orElse(null);
      if (v != null && v.instanceId() != null && !liveInstances.contains(v.instanceId())) {
        catalog.remove(id);
        removed++;
      }
    }
    if (!deletedApps.isEmpty() && LOG.isDebugEnabled()) {
      LOG.debug("{} deleted applications have no service entity", deletedApps.size());
    }
    return new int[] {services, instances, removed};
  }

  /** Databases of the stored {@code db_target} rows. */
  private int backfillDatabases(Context context) {
    Map<Integer, Set<String>> hostsOfApp = new HashMap<>();
    for (InstanceInfo i : context.instances()) {
      String h = HostNames.normalize(i.host());
      if (h != null) {
        hostsOfApp.computeIfAbsent(i.appId(), k -> new HashSet<>()).add(h);
      }
    }
    int n = 0;
    for (DbTargetEntry t : store.dbTargets(MAX_DB_TARGETS)) {
      Set<String> hosts = hostsOfApp.getOrDefault(t.appId(), Set.of());
      // A loopback target is the machine of the instance that sent it; the dictionary does not
      // keep the instance, so only an application on one machine resolves it.
      String machine = hosts.size() == 1 ? hosts.iterator().next() : null;
      if (discovery.discover(t.appId(), t.text(), () -> machine, t.lastSeen()).isPresent()) {
        n++;
      }
    }
    return n;
  }

  private void warn(String message, RuntimeException e) {
    long now = System.nanoTime();
    if (lastWarnNanos == Long.MIN_VALUE || now - lastWarnNanos >= WARN_INTERVAL_NANOS) {
      lastWarnNanos = now;
      LOG.warn("{}: {}", message, e.getClass().getSimpleName());
    }
  }

  @Override
  public synchronized void close() {
    if (scheduler != null) {
      scheduler.shutdownNow();
      scheduler = null;
    }
  }
}
