/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.entity;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.argos.server.entity.EntityStore.InstanceInfo;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityUpsert;
import io.argos.server.entity.api.RelationKind;
import io.argos.server.ingest.api.DbTargetListener;
import io.argos.server.session.api.SessionStartListener;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * Feeds the entity catalog from the agent traffic (ADR-0011 C-295 (1)), memory only, on the calling
 * thread (a few map operations; PostgreSQL is written behind by {@link EntityWriter}):
 *
 * <ul>
 *   <li>an accepted Hello ({@link SessionStartListener}): the {@code service} ({@code app:<id>}),
 *       the {@code instance} ({@code instance:<id>}) and the {@code host} (the normalised host
 *       name, {@link HostNames}) with {@code instance_of} and {@code runs_on}; an instance that now
 *       runs on another host loses its old {@code runs_on};
 *   <li>a {@code DB_TARGET} dictionary text ({@link DbTargetListener}): the {@code database}
 *       ({@link DbTargets}, source {@code discovery}) and {@code service uses database}. The
 *       address is resolved through the aliases first (C-301), so an alias (a second host name, an
 *       Aurora cluster or reader endpoint) always counts as its entity. A loopback database host is
 *       the sending instance's machine. One application uses at most {@value
 *       #MAX_DATABASES_PER_APP} databases (beyond them a new target is dropped and counted: {@code
 *       argos_entity_dropped_total{reason="app_database_limit"}}).
 * </ul>
 */
public final class EntityDiscovery implements SessionStartListener, DbTargetListener {

  /** Databases one application may use. */
  public static final int MAX_DATABASES_PER_APP = 200;

  /** Machine host names remembered per instance (twice the sessions of a server). */
  static final int MAX_MACHINES = 10_000;

  private final EntityCatalog catalog;
  private final EntityMetrics metrics;
  private final Clock clock;
  private final Cache<Integer, String> machines =
      Caffeine.newBuilder().maximumSize(MAX_MACHINES).build();
  private volatile Runnable contextStale = () -> {};

  public EntityDiscovery(EntityCatalog catalog, EntityMetrics metrics, Clock clock) {
    this.catalog = Objects.requireNonNull(catalog, "catalog");
    this.metrics = Objects.requireNonNull(metrics, "metrics");
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  /**
   * Sets what to run when a Hello names an instance the catalog's context does not hold yet (a new
   * application or instance: the computed tags then need the rows soon).
   */
  public void contextStale(Runnable action) {
    this.contextStale = Objects.requireNonNull(action, "action");
  }

  /** The id of the service entity of an application. */
  public static long serviceId(int appId) {
    return EntityIds.of(EntityKind.SERVICE, serviceKey(appId));
  }

  /** The identity of the service entity of an application. */
  public static String serviceKey(int appId) {
    return "app:" + appId;
  }

  /** The id of the instance entity of an instance. */
  public static long instanceId(int instanceId) {
    return EntityIds.of(EntityKind.INSTANCE, instanceKey(instanceId));
  }

  /** The identity of the instance entity of an instance. */
  public static String instanceKey(int instanceId) {
    return "instance:" + instanceId;
  }

  @Override
  public void onSessionStart(Started started) {
    register(
        started.appId(),
        started.appName(),
        started.env(),
        started.instanceId(),
        started.instanceName(),
        started.host(),
        clock.instant());
  }

  /**
   * Registers an application's instance with its service and host as seen at {@code seen} (a Hello
   * now, or a row of the reconcile).
   */
  void register(
      int appId,
      String appName,
      String env,
      int instanceId,
      String instanceName,
      @Nullable String rawHost,
      Instant seen) {
    long service =
        catalog.upsertSeen(
            new EntityUpsert(
                EntityKind.SERVICE, serviceKey(appId), appName, env, Map.of(), EntitySources.AGENT),
            seen);
    long instance =
        catalog.upsertSeen(
            new EntityUpsert(
                EntityKind.INSTANCE,
                instanceKey(instanceId),
                instanceName,
                env,
                Map.of(),
                EntitySources.AGENT),
            seen);
    catalog.replaceRelations(
        instance, RelationKind.INSTANCE_OF, EntitySources.AGENT, Set.of(service), seen);
    if (!catalog.contextIndex().instances.containsKey(instanceId)) {
      contextStale.run();
    }
    String host = HostNames.normalize(rawHost);
    if (host == null) {
      catalog.replaceRelations(instance, RelationKind.RUNS_ON, EntitySources.AGENT, Set.of(), seen);
      return;
    }
    machines.put(instanceId, host);
    long hostId =
        catalog.upsertSeen(
            new EntityUpsert(EntityKind.HOST, host, host, null, Map.of(), EntitySources.AGENT),
            seen);
    catalog.replaceRelations(
        instance, RelationKind.RUNS_ON, EntitySources.AGENT, Set.of(hostId), seen);
  }

  @Override
  public void onDbTarget(int appId, int instanceId, String text) {
    discover(appId, text, () -> machine(instanceId), clock.instant());
  }

  /**
   * Registers the database of a {@code db_target} text of {@code appId} seen at {@code seen}.
   *
   * @return the database entity, or empty when the text names none the catalog keeps
   */
  Optional<Long> discover(
      int appId, String text, Supplier<@Nullable String> machine, Instant seen) {
    Optional<DbTargets.Target> target = DbTargets.parse(text, machine);
    if (target.isEmpty()) {
      return Optional.empty();
    }
    String key = target.get().identityKey();
    long service = serviceId(appId);
    long resolved = catalog.resolveId(EntityKind.DATABASE, key);
    boolean serviceKnown = catalog.kindOf(service).isPresent();
    if (serviceKnown && !catalog.targets(service, RelationKind.USES).contains(resolved)) {
      if (catalog.targets(service, RelationKind.USES).size() >= MAX_DATABASES_PER_APP) {
        metrics.dropped("app_database_limit");
        return Optional.empty();
      }
    }
    long db =
        catalog.upsertSeen(
            new EntityUpsert(
                EntityKind.DATABASE, key, null, null, Map.of(), EntitySources.DISCOVERY),
            seen);
    if (serviceKnown) {
      catalog.relateSeen(service, RelationKind.USES, db, EntitySources.DISCOVERY, seen);
    }
    return Optional.of(db);
  }

  /** The machine of an instance: from its Hello, else from the catalog's instance rows. */
  private @Nullable String machine(int instanceId) {
    String known = machines.getIfPresent(instanceId);
    if (known != null) {
      return known;
    }
    InstanceInfo row = catalog.contextIndex().instances.get(instanceId);
    return row == null ? null : HostNames.normalize(row.host());
  }
}
