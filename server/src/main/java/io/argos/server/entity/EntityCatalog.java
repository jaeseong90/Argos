/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.entity;

import io.argos.server.auth.AppAccessPolicy;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.VisibleApps;
import io.argos.server.entity.EntityStore.AppInfo;
import io.argos.server.entity.EntityStore.Catalog;
import io.argos.server.entity.EntityStore.Context;
import io.argos.server.entity.EntityStore.InstanceInfo;
import io.argos.server.entity.EntityStore.RelationKey;
import io.argos.server.entity.EntityStore.StoredAlias;
import io.argos.server.entity.EntityStore.StoredEntity;
import io.argos.server.entity.EntityStore.StoredRelation;
import io.argos.server.entity.EntityStore.StoredSource;
import io.argos.server.entity.EntityStore.StoredTag;
import io.argos.server.entity.EntityStore.TagReplacement;
import io.argos.server.entity.EntityStore.TeamAssignment;
import io.argos.server.entity.EntityStore.TeamInfo;
import io.argos.server.entity.EntityStore.TeamMember;
import io.argos.server.entity.EntityStore.TeamService;
import io.argos.server.entity.EntityStore.Writes;
import io.argos.server.entity.api.EntityAccess;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityUpsert;
import io.argos.server.entity.api.EntityView;
import io.argos.server.entity.api.RelationKind;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Predicate;
import org.jspecify.annotations.Nullable;

/**
 * The entity catalog in memory (ADR-0011 C-288, C-289, C-295 (1); 12 §4.6): the one {@link
 * EntityRegistry} and {@link EntityAccess} of the server.
 *
 * <ul>
 *   <li>Everything lives in memory behind one read-write lock: entities with their producers'
 *       sources and tags, relations in both directions, database aliases and team assignments. A
 *       read never touches PostgreSQL. The catalog is loaded at start-up ({@link #load}) and
 *       written behind: every change is queued and {@link EntityWriter} writes the queue in one
 *       transaction about every second ({@link #drainWrites}, {@link #restoreWrites} after a
 *       failure). A refresh that changes nothing but the time is written at most every {@value
 *       #TOUCH_MINUTES} minutes per entity, source and relation, so producers may call {@link
 *       #upsert} on every Hello or collection cycle.
 *   <li>Limits: {@value #MAX_ENTITIES} entities and {@value #MAX_RELATIONS} relations; a new entity
 *       or relation beyond them is not kept (counted, {@link EntityMetrics}).
 *   <li>Views ({@link EntityView}) carry the current computed tags: {@code env}, {@code service},
 *       {@code instance}, {@code host}, {@code version}, {@code db_vendor}, {@code db_instance}
 *       from the applications and instances, {@code team} from {@code team_apps} (services,
 *       instances, and the hosts they run on) and {@code team_entities} (databases assigned on the
 *       team, network devices assigned on the device, C-307 PD-5; interfaces follow their device).
 *       Several teams are joined with {@code ", "} in name order in the view; {@link #matching}
 *       matches any of them. The context (applications, instances, teams) is reloaded every {@value
 *       EntitySync#CONTEXT_SECONDS} seconds and after every catalog administration.
 *   <li>Visibility ({@link EntityAccess}, C-289): an {@code all} user (every administrator) sees
 *       every entity; a {@code listed} user sees a service or instance of an application it may
 *       see, a host one of whose instances it sees, a database used by a service it sees or
 *       assigned to one of its teams, and a network device (with its interfaces) assigned to one of
 *       its teams.
 * </ul>
 */
public final class EntityCatalog implements EntityRegistry, EntityAccess {

  /**
   * Entities at most (C-295 (1), 12 §4.6), not counting network interfaces, which have their own
   * limit {@link #MAX_INTERFACE_ENTITIES}.
   */
  public static final int MAX_ENTITIES = 50_000;

  /**
   * Network interface entities at most (ADR-0011 C-307 (13) PD-3): about 1,000 devices with a
   * monitored average of 24 interfaces each, with room to spare.
   */
  public static final int MAX_INTERFACE_ENTITIES = 100_000;

  /**
   * Relations at most: 200,000 for the other kinds plus two per interface entity ({@code
   * interface_of} and a {@code connected_to} neighbour, PD-3).
   */
  public static final int MAX_RELATIONS = 200_000 + 2 * MAX_INTERFACE_ENTITIES;

  /** Database aliases of one entity at most. */
  public static final int MAX_ALIASES = 20;

  /** Entities assigned to one team at most. */
  public static final int MAX_TEAM_ENTITIES = 200;

  /** Longest identity key. */
  public static final int MAX_IDENTITY_CHARS = 512;

  /** Longest stored name. */
  public static final int MAX_NAME_CHARS = 255;

  /** Longest environment. */
  public static final int MAX_ENV_CHARS = 32;

  /** A refresh that changes nothing but the time is written at most this often. */
  static final long TOUCH_MINUTES = 5;

  private static final Duration TOUCH = Duration.ofMinutes(TOUCH_MINUTES);

  /** Pending writes kept at most while PostgreSQL fails (beyond them the oldest batch is lost). */
  static final int MAX_PENDING = 2 * (MAX_ENTITIES + MAX_INTERFACE_ENTITIES);

  /** Separator of several teams in the {@code team} tag of a view. */
  public static final String TEAM_SEPARATOR = ", ";

  private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
  private final AppAccessPolicy apps;
  private final EntityMetrics metrics;
  private final Clock clock;

  // --- model (guarded by lock) ---------------------------------------------------------------
  private final Map<Long, Node> nodes = new HashMap<>();
  private final Map<RelationKey, Rel> relations = new HashMap<>();
  private final Map<Long, Set<RelationKey>> outgoing = new HashMap<>();
  private final Map<Long, Set<RelationKey>> incoming = new HashMap<>();
  private final Map<AliasKey, AliasEntry> aliases = new HashMap<>();
  private final Map<Long, Set<UUID>> teamsByEntity = new HashMap<>();
  private final Map<UUID, Set<Long>> entitiesByTeam = new HashMap<>();
  private final EnumMap<EntityKind, Integer> counts = new EnumMap<>(EntityKind.class);

  // --- pending writes (guarded by lock) --------------------------------------------------------
  private final Set<Long> pendingDeletes = new LinkedHashSet<>();
  private final Map<Long, StoredEntity> pendingEntities = new LinkedHashMap<>();
  private final Map<SourceKey, StoredSource> pendingSources = new LinkedHashMap<>();
  private final Map<SourceKey, Map<String, String>> pendingTags = new LinkedHashMap<>();
  private final Set<RelationKey> pendingRelationDeletes = new LinkedHashSet<>();
  private final Map<RelationKey, StoredRelation> pendingRelations = new LinkedHashMap<>();

  // --- views ----------------------------------------------------------------------------------
  private volatile ContextIndex context = ContextIndex.of(Context.EMPTY);
  private final AtomicLong viewGeneration = new AtomicLong(1);
  private volatile boolean loaded;

  /**
   * @param apps the application access policy (C-276) the visibility builds on
   * @param metrics the catalog's meters
   * @param clock the clock of first and last seen
   */
  public EntityCatalog(AppAccessPolicy apps, EntityMetrics metrics, Clock clock) {
    this.apps = Objects.requireNonNull(apps, "apps");
    this.metrics = Objects.requireNonNull(metrics, "metrics");
    this.clock = Objects.requireNonNull(clock, "clock");
    metrics.bind(this);
  }

  // =============================================================================================
  // EntityRegistry
  // =============================================================================================

  @Override
  public long upsert(EntityUpsert upsert) {
    return upsertSeen(upsert, clock.instant());
  }

  /**
   * {@link #upsert} with an explicit time of the observation (the start-up backfill and the
   * reconcile pass the time the row was last seen, so an old row does not look fresh): the stored
   * last seen keeps the later value.
   *
   * @throws IllegalArgumentException for an unknown source, an empty or too long identity key
   */
  public long upsertSeen(EntityUpsert upsert, Instant seen) {
    Objects.requireNonNull(upsert, "upsert");
    Objects.requireNonNull(seen, "seen");
    String source = upsert.source();
    if (!EntitySources.known(source)) {
      throw new IllegalArgumentException("unknown entity source: " + source);
    }
    String identity = upsert.identityKey();
    if (identity.isBlank() || identity.length() > MAX_IDENTITY_CHARS) {
      throw new IllegalArgumentException("identity key must be 1 to 512 characters");
    }
    EntityTagRules.Cleaned cleaned = EntityTagRules.clean(upsert.kind(), upsert.tags());
    cleaned.dropped().forEach(metrics::tagsDropped);
    String name = cut(upsert.name(), MAX_NAME_CHARS);
    String env =
        upsert.env() == null || upsert.env().isBlank()
            ? null
            : cut(upsert.env().strip(), MAX_ENV_CHARS);
    lock.writeLock().lock();
    try {
      long id = resolveAlias(upsert.kind(), identity, upsert.id());
      Node n = nodes.get(id);
      if (n == null) {
        if (full(upsert.kind())) {
          metrics.dropped("entity_limit");
          return id;
        }
        n = new Node(id, upsert.kind(), identity, name, env, seen);
        derivedIds(n);
        nodes.put(id, n);
        counts.merge(n.kind, 1, Integer::sum);
        markEntity(n);
        bumpGeneration();
      } else {
        boolean changed = false;
        if (n.kind == upsert.kind() && n.identityKey.equals(identity) && !n.name.equals(name)) {
          n.name = name;
          changed = true;
        }
        if (env != null && !env.equals(n.env)) {
          n.env = env;
          changed = true;
        }
        if (seen.isAfter(n.lastSeen)) {
          n.lastSeen = seen;
        }
        if (changed || touchDue(n.persistedLastSeen, n.lastSeen)) {
          markEntity(n);
        }
        if (changed) {
          n.version++;
        }
      }
      SourceState s = n.sources.get(source);
      if (s == null) {
        s = new SourceState(seen);
        n.sources.put(source, s);
        markSource(n.id, source, s);
        n.version++;
      } else {
        if (seen.isAfter(s.lastSeen)) {
          s.lastSeen = seen;
        }
        if (touchDue(s.persistedLastSeen, s.lastSeen)) {
          markSource(n.id, source, s);
        }
      }
      if (!EntitySources.ADMIN.equals(source) && !s.tags.equals(cleaned.tags())) {
        s.tags = cleaned.tags();
        pendingTags.put(new SourceKey(n.id, source), s.tags);
        n.version++;
      }
      return id;
    } finally {
      lock.writeLock().unlock();
    }
  }

  @Override
  public void relate(long fromId, RelationKind relation, long toId, String source) {
    relateSeen(fromId, relation, toId, source, clock.instant());
  }

  /** {@link #relate} with an explicit time of the observation (see {@link #upsertSeen}). */
  public void relateSeen(
      long fromId, RelationKind relation, long toId, String source, Instant seen) {
    Objects.requireNonNull(relation, "relation");
    if (!EntitySources.known(source)) {
      throw new IllegalArgumentException("unknown entity source: " + source);
    }
    if (fromId == toId) {
      return;
    }
    lock.writeLock().lock();
    try {
      if (!nodes.containsKey(fromId) || !nodes.containsKey(toId)) {
        metrics.dropped("relation_unknown_entity");
        return;
      }
      RelationKey key = new RelationKey(fromId, relation, toId, source);
      Rel r = relations.get(key);
      if (r == null) {
        if (relations.size() >= MAX_RELATIONS) {
          metrics.dropped("relation_limit");
          return;
        }
        r = new Rel(key, seen);
        relations.put(key, r);
        outgoing.computeIfAbsent(fromId, k -> new LinkedHashSet<>()).add(key);
        incoming.computeIfAbsent(toId, k -> new LinkedHashSet<>()).add(key);
        markRelation(r);
        bumpGeneration();
      } else {
        if (seen.isAfter(r.lastSeen)) {
          r.lastSeen = seen;
        }
        if (touchDue(r.persistedLastSeen, r.lastSeen)) {
          markRelation(r);
        }
      }
    } finally {
      lock.writeLock().unlock();
    }
  }

  /**
   * Makes {@code toIds} the only targets of {@code relation} from {@code fromId} recorded by {@code
   * source} (an instance runs on one host, belongs to one service): other such relations go.
   */
  public void replaceRelations(
      long fromId, RelationKind relation, String source, Set<Long> toIds, Instant seen) {
    lock.writeLock().lock();
    try {
      Set<RelationKey> out = outgoing.get(fromId);
      if (out != null) {
        for (RelationKey key : List.copyOf(out)) {
          if (key.relation() == relation
              && key.source().equals(source)
              && !toIds.contains(key.toId())) {
            removeRelation(key);
          }
        }
      }
      for (long to : toIds) {
        relateSeen(fromId, relation, to, source, seen);
      }
    } finally {
      lock.writeLock().unlock();
    }
  }

  @Override
  public Optional<EntityView> find(long entityId) {
    lock.readLock().lock();
    try {
      Node n = nodes.get(entityId);
      return n == null ? Optional.empty() : Optional.of(view(n));
    } finally {
      lock.readLock().unlock();
    }
  }

  @Override
  public Map<Long, EntityView> findAll(Collection<Long> entityIds) {
    Map<Long, EntityView> out = new LinkedHashMap<>();
    if (entityIds == null || entityIds.isEmpty()) {
      return out;
    }
    lock.readLock().lock();
    try {
      for (Long id : entityIds) {
        if (id == null) {
          continue;
        }
        Node n = nodes.get(id);
        if (n != null) {
          out.put(id, view(n));
        }
      }
      return out;
    } finally {
      lock.readLock().unlock();
    }
  }

  @Override
  public Set<Long> matching(EntityKind kind, Map<String, List<String>> tagFilters) {
    Map<String, List<String>> filters = tagFilters == null ? Map.of() : tagFilters;
    Set<Long> out = new LinkedHashSet<>();
    lock.readLock().lock();
    try {
      for (Node n : nodes.values()) {
        if (kind != null && n.kind != kind) {
          continue;
        }
        if (matches(view(n), filters)) {
          out.add(n.id);
        }
      }
      return out;
    } finally {
      lock.readLock().unlock();
    }
  }

  @Override
  public List<Relation> relations(long entityId) {
    List<Relation> out = new ArrayList<>();
    lock.readLock().lock();
    try {
      for (Rel r : relationsOf(entityId)) {
        RelationKey k = r.key;
        out.add(new Relation(k.fromId(), k.relation(), k.toId(), k.source()));
      }
      return out;
    } finally {
      lock.readLock().unlock();
    }
  }

  // =============================================================================================
  // EntityAccess
  // =============================================================================================

  @Override
  public boolean canSee(ArgosPrincipal principal, long entityId) {
    return !visible(principal, List.of(entityId)).isEmpty();
  }

  @Override
  public Set<Long> visible(ArgosPrincipal principal, Collection<Long> entityIds) {
    Set<Long> out = new LinkedHashSet<>();
    if (principal == null || entityIds == null || entityIds.isEmpty()) {
      return out;
    }
    Visibility v = visibility(principal);
    for (Long id : entityIds) {
      if (id != null && v.test(id)) {
        out.add(id);
      }
    }
    return out;
  }

  @Override
  public boolean seesAll(ArgosPrincipal principal) {
    return principal != null && apps.seesAll(principal);
  }

  @Override
  public Set<Long> visibleIds(ArgosPrincipal principal, int max) {
    Set<Long> out = new LinkedHashSet<>();
    if (principal == null || max <= 0) {
      return out;
    }
    Visibility v = visibility(principal);
    List<Long> ids;
    lock.readLock().lock();
    try {
      ids = new ArrayList<>(nodes.keySet());
    } finally {
      lock.readLock().unlock();
    }
    for (Long id : ids) {
      if (out.size() >= max) {
        break;
      }
      if (v.test(id)) {
        out.add(id);
      }
    }
    return out;
  }

  /**
   * The visibility of a principal as a predicate on entity ids, for filtering a list (C-289). Call
   * it under no lock; the predicate takes the read lock itself on each test.
   */
  public Visibility visibility(ArgosPrincipal principal) {
    if (principal == null) {
      return new Visibility(this, null, VisibleApps.only(Set.of()), Set.of());
    }
    if (apps.seesAll(principal)) {
      return new Visibility(this, principal, VisibleApps.ALL, Set.of());
    }
    Set<UUID> teams = context.teamsByUser.getOrDefault(principal.userId(), Set.of());
    return new Visibility(this, principal, apps.visibility(principal), teams);
  }

  /** What one principal sees (a snapshot of its applications and teams). */
  public static final class Visibility implements Predicate<Long> {
    private final EntityCatalog catalog;
    private final VisibleApps visibleApps;
    private final Set<UUID> teams;
    private final boolean none;

    Visibility(
        EntityCatalog catalog,
        @Nullable ArgosPrincipal principal,
        VisibleApps visibleApps,
        Set<UUID> teams) {
      this.catalog = catalog;
      this.visibleApps = visibleApps;
      this.teams = teams;
      this.none = principal == null;
    }

    /** Whether every entity is visible. */
    public boolean all() {
      return !none && visibleApps.all();
    }

    @Override
    public boolean test(Long entityId) {
      if (none || entityId == null) {
        return false;
      }
      catalog.lock.readLock().lock();
      try {
        Node n = catalog.nodes.get(entityId);
        if (n == null) {
          return false;
        }
        if (visibleApps.all()) {
          return true;
        }
        return catalog.visibleTo(n, visibleApps, teams);
      } finally {
        catalog.lock.readLock().unlock();
      }
    }
  }

  private boolean visibleTo(Node n, VisibleApps visible, Set<UUID> userTeams) {
    return switch (n.kind) {
      case SERVICE, INSTANCE -> {
        Integer app = appOf(n);
        yield app != null && visible.contains(app);
      }
      case HOST ->
          // Hosts of visible applications, and hosts assigned to the user's teams (host agent and
          // EC2 hosts without an application, ADR-0011 C-336).
          usedFromVisibleApp(n, RelationKind.RUNS_ON, visible) || assignedToAny(n, userTeams);
      case DATABASE -> databaseVisible(n, visible, userTeams, true);
      // AWS resources: the teams of their account connection (ADR-0011 C-347); none = admins and
      // all-entity viewers only.
      case NETWORK_DEVICE, KAFKA_CLUSTER, AWS_RESOURCE -> assignedToAny(n, userTeams);
      case NETWORK_INTERFACE -> {
        // Interfaces follow their device (ADR-0011 C-307 (13) PD-5).
        Node device = deviceOf(n);
        yield device != null && assignedToAny(device, userTeams);
      }
      case KAFKA_BROKER, KAFKA_CONSUMER_GROUP -> {
        // Brokers and consumer groups follow their cluster (ADR-0011 C-333).
        Node cluster = kafkaClusterOf(n);
        yield cluster != null && assignedToAny(cluster, userTeams);
      }
    };
  }

  /** The reserved tag of a Kafka broker: its broker id (ADR-0011 C-333). */
  private static final String KAFKA_BROKER_TAG = "kafka_broker";

  /** The reserved tag of a Kafka consumer group: its group id (ADR-0011 C-333). */
  private static final String KAFKA_CONSUMER_GROUP_TAG = "consumer_group";

  /** The reserved tag of an AWS resource: its name (ADR-0011 C-347). */
  private static final String AWS_RESOURCE_TAG = "aws_resource";

  /** The Kafka cluster a broker or consumer group is a member of, or null. */
  private @Nullable Node kafkaClusterOf(Node n) {
    for (RelationKey k : outgoing.getOrDefault(n.id, Set.of())) {
      if (k.relation() == RelationKind.MEMBER_OF) {
        Node c = nodes.get(k.toId());
        if (c != null && c.kind == EntityKind.KAFKA_CLUSTER) {
          return c;
        }
      }
    }
    return null;
  }

  /** Whether the entity is assigned to one of {@code userTeams} ({@code team_entities}). */
  private boolean assignedToAny(Node n, Set<UUID> userTeams) {
    for (UUID t : teamsByEntity.getOrDefault(n.id, Set.of())) {
      if (userTeams.contains(t)) {
        return true;
      }
    }
    return false;
  }

  /** The network device of a network interface ({@code interface_of}), or null. */
  private @Nullable Node deviceOf(Node n) {
    for (RelationKey k : outgoing.getOrDefault(n.id, Set.of())) {
      if (k.relation() == RelationKind.INTERFACE_OF) {
        Node d = nodes.get(k.toId());
        if (d != null && d.kind == EntityKind.NETWORK_DEVICE) {
          return d;
        }
      }
    }
    return null;
  }

  /**
   * C-289 for a database: used by a service of a visible application, or assigned to one of the
   * user's teams; with {@code followCluster} also a member of such a cluster or a cluster with such
   * a member ({@code member_of}, one hop, C-301).
   */
  private boolean databaseVisible(
      Node n, VisibleApps visible, Set<UUID> userTeams, boolean followCluster) {
    if (usedFromVisibleApp(n, RelationKind.USES, visible)) {
      return true;
    }
    for (UUID t : teamsByEntity.getOrDefault(n.id, Set.of())) {
      if (userTeams.contains(t)) {
        return true;
      }
    }
    if (!followCluster) {
      return false;
    }
    for (RelationKey k : outgoing.getOrDefault(n.id, Set.of())) {
      Node cluster = k.relation() == RelationKind.MEMBER_OF ? nodes.get(k.toId()) : null;
      if (cluster != null && databaseVisible(cluster, visible, userTeams, false)) {
        return true;
      }
    }
    for (RelationKey k : incoming.getOrDefault(n.id, Set.of())) {
      Node member = k.relation() == RelationKind.MEMBER_OF ? nodes.get(k.fromId()) : null;
      if (member != null && databaseVisible(member, visible, userTeams, false)) {
        return true;
      }
    }
    return false;
  }

  /** Whether an incoming {@code relation} comes from an entity of a visible application. */
  private boolean usedFromVisibleApp(Node n, RelationKind relation, VisibleApps visible) {
    for (RelationKey k : incoming.getOrDefault(n.id, Set.of())) {
      if (k.relation() != relation) {
        continue;
      }
      Node from = nodes.get(k.fromId());
      Integer app = from == null ? null : appOf(from);
      if (app != null && visible.contains(app)) {
        return true;
      }
    }
    return false;
  }

  // =============================================================================================
  // Queries of the API
  // =============================================================================================

  /**
   * One relation of an entity as the API shows it.
   *
   * @param relation the relation
   * @param outgoing whether the entity is its source
   * @param other the entity at the other end
   * @param source the producer
   * @param firstSeen first registration
   * @param lastSeen last refresh
   */
  public record RelationView(
      RelationKind relation,
      boolean outgoing,
      EntityView other,
      String source,
      Instant firstSeen,
      Instant lastSeen) {}

  /**
   * The details of an entity beyond its view.
   *
   * @param view the view
   * @param sources its producers with their last refresh
   * @param adminTags its operator tags
   * @param teams the teams it belongs to (assigned or through its applications), by name
   * @param assignedTeams the teams it is assigned to directly ({@code team_entities})
   * @param aliases its aliases (C-301) by identity key
   */
  public record Details(
      EntityView view,
      Map<String, Instant> sources,
      Map<String, String> adminTags,
      List<TeamInfo> teams,
      List<TeamInfo> assignedTeams,
      List<AliasView> aliases) {}

  /**
   * One alias of an entity (ADR-0011 C-301).
   *
   * @param identityKey the other identity key
   * @param source the producer that added it ({@code admin} or {@code integration})
   */
  public record AliasView(String identityKey, String source) {}

  /**
   * What a list row shows besides the view.
   *
   * @param teams the teams by name
   * @param sources the producers
   * @param aliases the aliases (C-301)
   * @param memberOf the clusters a database instance is a member of ({@code member_of} targets)
   * @param memberCount the members of a database cluster ({@code member_of} sources)
   */
  public record RowInfo(
      List<TeamInfo> teams,
      List<String> sources,
      List<AliasView> aliases,
      List<ClusterRef> memberOf,
      int memberCount) {}

  /**
   * A cluster a database instance belongs to.
   *
   * @param id the cluster entity
   * @param name its name
   */
  public record ClusterRef(long id, String name) {}

  /** The row details of several entities; unknown ids are left out. */
  public Map<Long, RowInfo> rowInfo(Collection<Long> entityIds) {
    Map<Long, RowInfo> out = new HashMap<>();
    lock.readLock().lock();
    try {
      for (Long id : entityIds) {
        Node n = id == null ? null : nodes.get(id);
        if (n != null) {
          List<ClusterRef> clusters = new ArrayList<>();
          for (RelationKey k : outgoing.getOrDefault(n.id, Set.of())) {
            Node c = k.relation() == RelationKind.MEMBER_OF ? nodes.get(k.toId()) : null;
            if (c != null && clusters.stream().noneMatch(x -> x.id() == c.id)) {
              clusters.add(new ClusterRef(c.id, view(c).name()));
            }
          }
          Set<Long> members = new HashSet<>();
          for (RelationKey k : incoming.getOrDefault(n.id, Set.of())) {
            if (k.relation() == RelationKind.MEMBER_OF) {
              members.add(k.fromId());
            }
          }
          out.put(
              id,
              new RowInfo(
                  teamInfos(teamIds(n)),
                  List.copyOf(n.sources.keySet()),
                  aliasViews(n.id),
                  List.copyOf(clusters),
                  members.size()));
        }
      }
      return out;
    } finally {
      lock.readLock().unlock();
    }
  }

  /**
   * The services that use a database, as one caller sees them.
   *
   * @param count the visible services that use it
   * @param services the first of them by name (at most the asked number)
   */
  public record UsedBy(int count, List<EntityView> services) {}

  /**
   * The services that use each database of {@code entityIds} ({@code uses} relations from services)
   * and that pass {@code visible}; entities of other kinds are left out.
   *
   * @param max the services listed per database at most
   */
  public Map<Long, UsedBy> usedBy(Collection<Long> entityIds, Predicate<Long> visible, int max) {
    Map<Long, List<EntityView>> candidates = new LinkedHashMap<>();
    lock.readLock().lock();
    try {
      for (Long id : entityIds) {
        Node n = id == null ? null : nodes.get(id);
        if (n == null || n.kind != EntityKind.DATABASE || candidates.containsKey(id)) {
          continue;
        }
        Map<Long, EntityView> services = new LinkedHashMap<>();
        for (RelationKey k : incoming.getOrDefault(n.id, Set.of())) {
          Node s = k.relation() == RelationKind.USES ? nodes.get(k.fromId()) : null;
          if (s != null && s.kind == EntityKind.SERVICE) {
            services.putIfAbsent(s.id, view(s));
          }
        }
        candidates.put(id, new ArrayList<>(services.values()));
      }
    } finally {
      lock.readLock().unlock();
    }
    Map<Long, UsedBy> out = new LinkedHashMap<>();
    candidates.forEach(
        (id, services) -> {
          List<EntityView> shown = new ArrayList<>();
          for (EntityView s : services) {
            if (visible.test(s.id())) {
              shown.add(s);
            }
          }
          shown.sort((a, b) -> ListKey.of(a).compareTo(ListKey.of(b)));
          out.put(
              id,
              new UsedBy(shown.size(), List.copyOf(shown.subList(0, Math.min(max, shown.size())))));
        });
    return out;
  }

  /** The details of an entity, or empty. */
  public Optional<Details> details(long entityId) {
    lock.readLock().lock();
    try {
      Node n = nodes.get(entityId);
      if (n == null) {
        return Optional.empty();
      }
      Map<String, Instant> sources = new TreeMap<>();
      n.sources.forEach((k, s) -> sources.put(k, s.lastSeen));
      SourceState admin = n.sources.get(EntitySources.ADMIN);
      List<TeamInfo> teams = teamInfos(teamIds(n));
      List<TeamInfo> assigned = teamInfos(teamsByEntity.getOrDefault(n.id, Set.of()));
      List<AliasView> aliasKeys = aliasViews(n.id);
      return Optional.of(
          new Details(
              view(n),
              sources,
              admin == null ? Map.of() : new TreeMap<>(admin.tags),
              teams,
              assigned,
              aliasKeys));
    } finally {
      lock.readLock().unlock();
    }
  }

  /**
   * The relations of an entity whose other end passes {@code visible}, sorted by relation, other
   * kind and name; at most {@code max}.
   *
   * @return the relations and whether more were left out by the bound
   */
  public Page<RelationView> relationViews(long entityId, Predicate<Long> visible, int max) {
    List<RelationView> out = new ArrayList<>();
    List<Rel> rels;
    lock.readLock().lock();
    try {
      rels = relationsOf(entityId);
      // Keep one row per (relation, other end): the most recent of its producers.
      Map<String, RelationView> best = new LinkedHashMap<>();
      for (Rel r : rels) {
        boolean out1 = r.key.fromId() == entityId;
        long otherId = out1 ? r.key.toId() : r.key.fromId();
        Node other = nodes.get(otherId);
        if (other == null) {
          continue;
        }
        String k = r.key.relation().key() + (out1 ? ">" : "<") + otherId;
        RelationView v =
            new RelationView(
                r.key.relation(), out1, view(other), r.key.source(), r.firstSeen, r.lastSeen);
        RelationView prev = best.get(k);
        if (prev == null || v.lastSeen().isAfter(prev.lastSeen())) {
          best.put(k, v);
        }
      }
      out.addAll(best.values());
    } finally {
      lock.readLock().unlock();
    }
    List<RelationView> shown = new ArrayList<>();
    for (RelationView v : out) {
      if (visible.test(v.other().id())) {
        shown.add(v);
      }
    }
    shown.sort(
        (a, b) -> {
          int c = a.relation().compareTo(b.relation());
          if (c != 0) {
            return c;
          }
          c = Boolean.compare(b.outgoing(), a.outgoing());
          if (c != 0) {
            return c;
          }
          c = a.other().kind().compareTo(b.other().kind());
          if (c != 0) {
            return c;
          }
          c = a.other().name().compareToIgnoreCase(b.other().name());
          return c != 0 ? c : Long.compareUnsigned(a.other().id(), b.other().id());
        });
    boolean more = shown.size() > max;
    return new Page<>(more ? List.copyOf(shown.subList(0, max)) : List.copyOf(shown), more);
  }

  /**
   * A page of a list.
   *
   * @param items the items
   * @param more whether items were left out
   */
  public record Page<T>(List<T> items, boolean more) {}

  /**
   * The position of a list row ({@code kind}, lower-case name, id) for the cursor.
   *
   * @param kind kind
   * @param name lower-case name
   * @param id id
   */
  public record ListKey(EntityKind kind, String name, long id) implements Comparable<ListKey> {

    @Override
    public int compareTo(ListKey o) {
      int c = kind.compareTo(o.kind);
      if (c != 0) {
        return c;
      }
      c = name.compareTo(o.name);
      return c != 0 ? c : Long.compareUnsigned(id, o.id);
    }

    /** The key of a view. */
    public static ListKey of(EntityView v) {
      return new ListKey(v.kind(), v.name().toLowerCase(Locale.ROOT), v.id());
    }
  }

  /**
   * The entities of a list page: of {@code kind} (null: every kind), whose name or identity
   * contains {@code q} ignoring case (null: any), whose tags match {@code filters}, that belong to
   * one of {@code teams} (null: any; assigned or through their applications), of application {@code
   * appId} and instance {@code instanceId} (null: any), visible to {@code visible}, after {@code
   * after} (null: from the start) in (kind, name, id) order; at most {@code limit}.
   */
  public Page<EntityView> list(
      @Nullable EntityKind kind,
      @Nullable String q,
      Map<String, List<String>> filters,
      @Nullable Set<UUID> teams,
      @Nullable Integer appId,
      @Nullable Integer instanceId,
      Predicate<Long> visible,
      @Nullable ListKey after,
      int limit) {
    String needle = q == null || q.isBlank() ? null : q.strip().toLowerCase(Locale.ROOT);
    List<EntityView> candidates = new ArrayList<>();
    lock.readLock().lock();
    try {
      for (Node n : nodes.values()) {
        if (kind != null && n.kind != kind) {
          continue;
        }
        EntityView v = view(n);
        if (needle != null
            && !v.name().toLowerCase(Locale.ROOT).contains(needle)
            && !v.identityKey().toLowerCase(Locale.ROOT).contains(needle)) {
          continue;
        }
        if (!matches(v, filters)) {
          continue;
        }
        if (teams != null && Collections.disjoint(teamIds(n), teams)) {
          continue;
        }
        if (appId != null && !appId.equals(v.appId())) {
          continue;
        }
        if (instanceId != null && !instanceId.equals(v.instanceId())) {
          continue;
        }
        if (after != null && ListKey.of(v).compareTo(after) <= 0) {
          continue;
        }
        candidates.add(v);
      }
    } finally {
      lock.readLock().unlock();
    }
    candidates.sort((a, b) -> ListKey.of(a).compareTo(ListKey.of(b)));
    List<EntityView> page = new ArrayList<>();
    boolean more = false;
    for (EntityView v : candidates) {
      if (!visible.test(v.id())) {
        continue;
      }
      if (page.size() == limit) {
        more = true;
        break;
      }
      page.add(v);
    }
    return new Page<>(List.copyOf(page), more);
  }

  /** The entities assigned to a team ({@code team_entities}), as views. */
  public List<EntityView> teamEntities(UUID teamId) {
    return teamEntities(teamId, null);
  }

  /**
   * The entities of one kind assigned to a team ({@code team_entities}), as views.
   *
   * @param kind the kind, or null for every kind
   */
  public List<EntityView> teamEntities(UUID teamId, @Nullable EntityKind kind) {
    lock.readLock().lock();
    try {
      List<EntityView> out = new ArrayList<>();
      for (long id : entitiesByTeam.getOrDefault(teamId, Set.of())) {
        Node n = nodes.get(id);
        if (n != null && (kind == null || n.kind == kind)) {
          out.add(view(n));
        }
      }
      out.sort((a, b) -> ListKey.of(a).compareTo(ListKey.of(b)));
      return out;
    } finally {
      lock.readLock().unlock();
    }
  }

  /** The kind of an entity, or empty. */
  public Optional<EntityKind> kindOf(long entityId) {
    lock.readLock().lock();
    try {
      Node n = nodes.get(entityId);
      return n == null ? Optional.empty() : Optional.of(n.kind);
    } finally {
      lock.readLock().unlock();
    }
  }

  /** The entity an identity key of {@code kind} names now (aliases followed), or empty. */
  public Optional<Long> existing(EntityKind kind, String identityKey) {
    lock.readLock().lock();
    try {
      long id = resolveAlias(kind, identityKey, EntityIds.of(kind, identityKey));
      return nodes.containsKey(id) ? Optional.of(id) : Optional.empty();
    } finally {
      lock.readLock().unlock();
    }
  }

  /**
   * The entity an identity resolves to: the target of an alias of that key, else {@code
   * EntityIds.of(kind, identityKey)} (whether or not it exists).
   */
  public long resolveId(EntityKind kind, String identityKey) {
    lock.readLock().lock();
    try {
      return resolveAlias(kind, identityKey, EntityIds.of(kind, identityKey));
    } finally {
      lock.readLock().unlock();
    }
  }

  /** The alias of {@code kind} and {@code identityKey}, or empty. */
  public Optional<AliasTarget> alias(EntityKind kind, String identityKey) {
    lock.readLock().lock();
    try {
      AliasEntry e = aliases.get(new AliasKey(kind, identityKey));
      return e == null ? Optional.empty() : Optional.of(new AliasTarget(e.entityId(), e.source()));
    } finally {
      lock.readLock().unlock();
    }
  }

  /**
   * Where an alias points.
   *
   * @param entityId the entity
   * @param source the producer that added it
   */
  public record AliasTarget(long entityId, String source) {}

  /** Entities of each kind. */
  public Map<EntityKind, Integer> counts() {
    lock.readLock().lock();
    try {
      EnumMap<EntityKind, Integer> out = new EnumMap<>(EntityKind.class);
      for (EntityKind k : EntityKind.values()) {
        out.put(k, counts.getOrDefault(k, 0));
      }
      return out;
    } finally {
      lock.readLock().unlock();
    }
  }

  /** Relations in the catalog. */
  public int relationCount() {
    lock.readLock().lock();
    try {
      return relations.size();
    } finally {
      lock.readLock().unlock();
    }
  }

  /** Whether the start-up load has run. */
  public boolean loaded() {
    return loaded;
  }

  // =============================================================================================
  // Administration (memory side: the store has already committed)
  // =============================================================================================

  /** Sets the operator tags of an entity after the store committed them. */
  void adminTagsCommitted(long entityId, Map<String, String> tags, Instant now) {
    lock.writeLock().lock();
    try {
      Node n = nodes.get(entityId);
      if (n == null) {
        return;
      }
      SourceState s = n.sources.get(EntitySources.ADMIN);
      if (s == null) {
        s = new SourceState(now);
        n.sources.put(EntitySources.ADMIN, s);
      }
      s.lastSeen = now;
      s.persistedLastSeen = now;
      s.tags = Map.copyOf(tags);
      n.version++;
      bumpGeneration();
    } finally {
      lock.writeLock().unlock();
    }
  }

  /**
   * Sets the database entities of a team after the store committed them. The team's other
   * assignments (network devices, assigned on the device: ADR-0011 C-307 PD-5) stay.
   */
  void teamEntitiesCommitted(UUID teamId, Set<Long> entityIds) {
    teamEntitiesCommitted(teamId, EntityKind.DATABASE, entityIds);
  }

  /**
   * Sets the entities of one kind assigned to a team after the store committed them (databases,
   * hosts: ADR-0011 C-341 (1)). The team's other assignments stay.
   */
  void teamEntitiesCommitted(UUID teamId, EntityKind kind, Set<Long> entityIds) {
    lock.writeLock().lock();
    try {
      Set<Long> current = entitiesByTeam.get(teamId);
      if (current != null) {
        for (Iterator<Long> it = current.iterator(); it.hasNext(); ) {
          long id = it.next();
          Node n = nodes.get(id);
          if (n != null && n.kind != kind) {
            continue;
          }
          it.remove();
          unassign(id, teamId);
        }
        if (current.isEmpty()) {
          entitiesByTeam.remove(teamId);
        }
      }
      for (long id : entityIds) {
        entitiesByTeam.computeIfAbsent(teamId, k -> new LinkedHashSet<>()).add(id);
        teamsByEntity.computeIfAbsent(id, k -> new LinkedHashSet<>()).add(teamId);
      }
      bumpGeneration();
    } finally {
      lock.writeLock().unlock();
    }
  }

  /**
   * Sets the teams of one entity (a network device, ADR-0011 C-307 PD-5) after the store committed
   * them; nothing for an entity the catalog does not hold (the store wrote no row for it either).
   */
  void entityTeamsCommitted(long entityId, Set<UUID> teamIds) {
    lock.writeLock().lock();
    try {
      if (!nodes.containsKey(entityId)) {
        return;
      }
      Set<UUID> before = teamsByEntity.remove(entityId);
      if (before != null) {
        for (UUID team : before) {
          Set<Long> members = entitiesByTeam.get(team);
          if (members != null) {
            members.remove(entityId);
            if (members.isEmpty()) {
              entitiesByTeam.remove(team);
            }
          }
        }
      }
      for (UUID team : teamIds) {
        entitiesByTeam.computeIfAbsent(team, k -> new LinkedHashSet<>()).add(entityId);
        teamsByEntity.computeIfAbsent(entityId, k -> new LinkedHashSet<>()).add(team);
      }
      // The views of the entity and its interfaces carry the team tag: recompute them.
      bumpGeneration();
    } finally {
      lock.writeLock().unlock();
    }
  }

  private void unassign(long entityId, UUID teamId) {
    Set<UUID> teams = teamsByEntity.get(entityId);
    if (teams != null) {
      teams.remove(teamId);
      if (teams.isEmpty()) {
        teamsByEntity.remove(entityId);
      }
    }
  }

  /** The team ids an entity is assigned to directly. */
  public Set<UUID> assignedTeams(long entityId) {
    lock.readLock().lock();
    try {
      return Set.copyOf(teamsByEntity.getOrDefault(entityId, Set.of()));
    } finally {
      lock.readLock().unlock();
    }
  }

  /**
   * The teams of an entity as its {@code team} tag counts them: assigned ones plus those of its
   * applications, its cluster or its device (ADR-0011 C-337: the owning teams of an alert unit
   * about it); empty for an unknown entity.
   */
  public Set<UUID> teamsOf(long entityId) {
    lock.readLock().lock();
    try {
      Node n = nodes.get(entityId);
      return n == null ? Set.of() : Set.copyOf(teamIds(n));
    } finally {
      lock.readLock().unlock();
    }
  }

  /**
   * The teams an entity is assigned to directly ({@code team_entities}), with their names, by name;
   * a team the context does not know yet is left out.
   */
  public List<TeamInfo> assignedTeamInfos(long entityId) {
    lock.readLock().lock();
    try {
      return teamInfos(teamsByEntity.getOrDefault(entityId, Set.of()));
    } finally {
      lock.readLock().unlock();
    }
  }

  /** The aliases of an entity by identity key. */
  public List<AliasView> aliasesOf(long entityId) {
    lock.readLock().lock();
    try {
      return aliasViews(entityId);
    } finally {
      lock.readLock().unlock();
    }
  }

  /** Aliases of one entity (caller holds a lock). */
  private List<AliasView> aliasViews(long entityId) {
    List<AliasView> out = new ArrayList<>();
    aliases.forEach(
        (k, e) -> {
          if (e.entityId() == entityId) {
            out.add(new AliasView(k.identityKey(), e.source()));
          }
        });
    out.sort((a, b) -> a.identityKey().compareTo(b.identityKey()));
    return out;
  }

  /** Aliases of one entity. */
  public int aliasCount(long entityId) {
    lock.readLock().lock();
    try {
      int n = 0;
      for (AliasEntry e : aliases.values()) {
        if (e.entityId() == entityId) {
          n++;
        }
      }
      return n;
    } finally {
      lock.readLock().unlock();
    }
  }

  /**
   * Records an alias after the store committed it: the entity that existed under the alias key
   * ({@code merged}, may be absent) is gone, its relations, team rows and aliases now point at
   * {@code entityId}.
   */
  void aliasAdded(
      EntityKind kind,
      String aliasKey,
      long entityId,
      String source,
      @Nullable Long merged,
      Instant now) {
    lock.writeLock().lock();
    try {
      if (merged != null && merged != entityId && nodes.containsKey(merged)) {
        long m = merged;
        for (Rel r : relationsOf(m)) {
          RelationKey k = r.key;
          long from = k.fromId() == m ? entityId : k.fromId();
          long to = k.toId() == m ? entityId : k.toId();
          removeRelationMemory(k);
          pendingRelations.remove(k);
          if (from != to && nodes.containsKey(from) && nodes.containsKey(to)) {
            RelationKey moved = new RelationKey(from, k.relation(), to, k.source());
            Rel existing = relations.get(moved);
            if (existing == null) {
              Rel nr = new Rel(moved, r.firstSeen);
              nr.lastSeen = r.lastSeen;
              nr.persistedLastSeen = r.lastSeen;
              relations.put(moved, nr);
              outgoing.computeIfAbsent(from, x -> new LinkedHashSet<>()).add(moved);
              incoming.computeIfAbsent(to, x -> new LinkedHashSet<>()).add(moved);
            } else if (r.lastSeen.isAfter(existing.lastSeen)) {
              existing.lastSeen = r.lastSeen;
            }
          }
        }
        for (UUID t : teamsByEntity.getOrDefault(m, Set.of())) {
          entitiesByTeam.computeIfAbsent(t, x -> new LinkedHashSet<>()).add(entityId);
          teamsByEntity.computeIfAbsent(entityId, x -> new LinkedHashSet<>()).add(t);
        }
        aliases.replaceAll((k, e) -> e.entityId() == m ? new AliasEntry(entityId, e.source()) : e);
        removeNodeMemory(m);
        pendingEntities.remove(m);
        pendingSources.keySet().removeIf(k -> k.entityId() == m);
        pendingTags.keySet().removeIf(k -> k.entityId() == m);
      }
      aliases.put(new AliasKey(kind, aliasKey), new AliasEntry(entityId, source));
      Node n = nodes.get(entityId);
      if (n != null) {
        SourceState st = n.sources.get(source);
        if (st == null) {
          st = new SourceState(now);
          st.persistedLastSeen = now;
          n.sources.put(source, st);
        }
        n.version++;
      }
      bumpGeneration();
    } finally {
      lock.writeLock().unlock();
    }
  }

  /** Forgets an alias after the store removed it. */
  void aliasRemoved(EntityKind kind, String aliasKey) {
    lock.writeLock().lock();
    try {
      if (aliases.remove(new AliasKey(kind, aliasKey)) != null) {
        bumpGeneration();
      }
    } finally {
      lock.writeLock().unlock();
    }
  }

  // =============================================================================================
  // Removal and clean-up
  // =============================================================================================

  /** Removes an entity with its relations, tags and team rows (memory now, PostgreSQL behind). */
  public void remove(long entityId) {
    lock.writeLock().lock();
    try {
      if (!nodes.containsKey(entityId)) {
        return;
      }
      for (Rel r : relationsOf(entityId)) {
        removeRelationMemory(r.key);
        pendingRelations.remove(r.key);
      }
      removeNodeMemory(entityId);
      pendingEntities.remove(entityId);
      pendingSources.keySet().removeIf(k -> k.entityId() == entityId);
      pendingTags.keySet().removeIf(k -> k.entityId() == entityId);
      pendingRelations.keySet().removeIf(k -> k.fromId() == entityId || k.toId() == entityId);
      pendingDeletes.add(entityId);
      bumpGeneration();
    } finally {
      lock.writeLock().unlock();
    }
  }

  /**
   * What one clean-up removed.
   *
   * @param entities entities removed
   * @param relations relations removed
   */
  public record Cleanup(int entities, int relations) {}

  /**
   * Removes the host and database entities that only aging producers (agent, discovery) know and
   * that none of them refreshed since {@code cutoff}, unless an operator curated them (an admin or
   * integration source, operator tags, a team assignment, an alias); and the relations of aging
   * producers not refreshed since {@code cutoff} (C-295 (1)). Services and instances follow their
   * application and instance rows instead ({@link EntitySync}).
   */
  public Cleanup cleanup(Instant cutoff) {
    lock.writeLock().lock();
    try {
      int rels = 0;
      for (Rel r : List.copyOf(relations.values())) {
        if (EntitySources.AGING.contains(r.key.source()) && r.lastSeen.isBefore(cutoff)) {
          removeRelation(r.key);
          rels++;
        }
      }
      List<Long> gone = new ArrayList<>();
      for (Node n : nodes.values()) {
        if (n.kind != EntityKind.HOST && n.kind != EntityKind.DATABASE) {
          continue;
        }
        if (curated(n)) {
          continue;
        }
        boolean fresh = false;
        for (Map.Entry<String, SourceState> s : n.sources.entrySet()) {
          if (!EntitySources.AGING.contains(s.getKey())
              || !s.getValue().lastSeen.isBefore(cutoff)) {
            fresh = true;
            break;
          }
        }
        if (!fresh) {
          gone.add(n.id);
        }
      }
      for (long id : gone) {
        rels += relationsOf(id).size();
        remove(id);
      }
      return new Cleanup(gone.size(), rels);
    } finally {
      lock.writeLock().unlock();
    }
  }

  /**
   * Whether an administrator or the integrations runner registered the entity (an {@code admin} or
   * {@code integration} source): such an entity is never merged into another by an alias.
   */
  public boolean registeredEntity(long entityId) {
    lock.readLock().lock();
    try {
      Node n = nodes.get(entityId);
      return n != null
          && (n.sources.containsKey(EntitySources.ADMIN)
              || n.sources.containsKey(EntitySources.INTEGRATION));
    } finally {
      lock.readLock().unlock();
    }
  }

  /**
   * Whether an operator curated the entity (an admin or integration source, a team assignment or an
   * alias): such an entity is never cleaned up nor merged away.
   */
  public boolean curatedEntity(long entityId) {
    lock.readLock().lock();
    try {
      Node n = nodes.get(entityId);
      return n != null && curated(n);
    } finally {
      lock.readLock().unlock();
    }
  }

  private boolean curated(Node n) {
    if (n.sources.containsKey(EntitySources.ADMIN)
        || n.sources.containsKey(EntitySources.INTEGRATION)) {
      return true;
    }
    if (teamsByEntity.containsKey(n.id)) {
      return true;
    }
    for (AliasEntry e : aliases.values()) {
      if (e.entityId() == n.id) {
        return true;
      }
    }
    return false;
  }

  /** The ids of the entities of {@code kind}. */
  public Set<Long> idsOf(EntityKind kind) {
    lock.readLock().lock();
    try {
      Set<Long> out = new HashSet<>();
      for (Node n : nodes.values()) {
        if (n.kind == kind) {
          out.add(n.id);
        }
      }
      return out;
    } finally {
      lock.readLock().unlock();
    }
  }

  /** The targets of the outgoing relations of {@code fromId} of {@code relation}. */
  public Set<Long> targets(long fromId, RelationKind relation) {
    lock.readLock().lock();
    try {
      Set<Long> out = new LinkedHashSet<>();
      for (RelationKey k : outgoing.getOrDefault(fromId, Set.of())) {
        if (k.relation() == relation) {
          out.add(k.toId());
        }
      }
      return out;
    } finally {
      lock.readLock().unlock();
    }
  }

  // =============================================================================================
  // Loading, context and write-behind
  // =============================================================================================

  /**
   * Replaces the model with what PostgreSQL holds, keeping the changes not written yet on top (the
   * start-up load and the reconcile of several server nodes).
   */
  public void load(Catalog catalog) {
    lock.writeLock().lock();
    try {
      Map<Long, Node> pendingNodes = new HashMap<>();
      for (long id : pendingEntities.keySet()) {
        Node n = nodes.get(id);
        if (n != null) {
          pendingNodes.put(id, n);
        }
      }
      nodes.clear();
      relations.clear();
      outgoing.clear();
      incoming.clear();
      aliases.clear();
      teamsByEntity.clear();
      entitiesByTeam.clear();
      counts.clear();
      for (StoredEntity e : catalog.entities()) {
        if (pendingDeletes.contains(e.id())) {
          continue;
        }
        if (full(e.kind())) {
          metrics.dropped("entity_limit");
          continue;
        }
        Node n = new Node(e.id(), e.kind(), e.identityKey(), e.name(), e.env(), e.firstSeen());
        n.lastSeen = e.lastSeen();
        n.persistedLastSeen = e.lastSeen();
        derivedIds(n);
        nodes.put(n.id, n);
        counts.merge(n.kind, 1, Integer::sum);
      }
      for (Node p : pendingNodes.values()) {
        if (!nodes.containsKey(p.id) && !full(p.kind)) {
          nodes.put(p.id, p);
          counts.merge(p.kind, 1, Integer::sum);
        }
      }
      for (StoredSource s : catalog.sources()) {
        Node n = nodes.get(s.entityId());
        if (n == null || n.sources.containsKey(s.source())) {
          continue;
        }
        SourceState st = new SourceState(s.firstSeen());
        st.lastSeen = s.lastSeen();
        st.persistedLastSeen = s.lastSeen();
        n.sources.put(s.source(), st);
      }
      // Sources not written yet (the next batch writes them).
      for (StoredSource s : pendingSources.values()) {
        Node n = nodes.get(s.entityId());
        if (n != null && !n.sources.containsKey(s.source())) {
          SourceState st = new SourceState(s.firstSeen());
          st.lastSeen = s.lastSeen();
          n.sources.put(s.source(), st);
        }
      }
      Map<SourceKey, Map<String, String>> tags = new HashMap<>();
      for (StoredTag t : catalog.tags()) {
        tags.computeIfAbsent(new SourceKey(t.entityId(), t.source()), k -> new TreeMap<>())
            .put(t.key(), t.value());
      }
      tags.forEach(
          (k, v) -> {
            Node n = nodes.get(k.entityId());
            if (n == null) {
              return;
            }
            SourceState st =
                n.sources.computeIfAbsent(k.source(), x -> new SourceState(n.firstSeen));
            if (!pendingTags.containsKey(k)) {
              st.tags = Map.copyOf(v);
            }
          });
      pendingTags.forEach(
          (k, v) -> {
            Node n = nodes.get(k.entityId());
            if (n != null) {
              n.sources.computeIfAbsent(k.source(), x -> new SourceState(n.firstSeen)).tags = v;
            }
          });
      for (StoredRelation r : catalog.relations()) {
        RelationKey key = new RelationKey(r.fromId(), r.relation(), r.toId(), r.source());
        if (pendingRelationDeletes.contains(key)
            || !nodes.containsKey(r.fromId())
            || !nodes.containsKey(r.toId())) {
          continue;
        }
        if (relations.size() >= MAX_RELATIONS) {
          metrics.dropped("relation_limit");
          break;
        }
        Rel rel = new Rel(key, r.firstSeen());
        rel.lastSeen = r.lastSeen();
        rel.persistedLastSeen = r.lastSeen();
        relations.put(key, rel);
        outgoing.computeIfAbsent(key.fromId(), k -> new LinkedHashSet<>()).add(key);
        incoming.computeIfAbsent(key.toId(), k -> new LinkedHashSet<>()).add(key);
      }
      for (StoredRelation r : pendingRelations.values()) {
        RelationKey key = new RelationKey(r.fromId(), r.relation(), r.toId(), r.source());
        if (relations.containsKey(key)
            || !nodes.containsKey(r.fromId())
            || !nodes.containsKey(r.toId())) {
          continue;
        }
        Rel rel = new Rel(key, r.firstSeen());
        rel.lastSeen = r.lastSeen();
        relations.put(key, rel);
        outgoing.computeIfAbsent(key.fromId(), k -> new LinkedHashSet<>()).add(key);
        incoming.computeIfAbsent(key.toId(), k -> new LinkedHashSet<>()).add(key);
      }
      for (StoredAlias a : catalog.aliases()) {
        if (nodes.containsKey(a.entityId())) {
          aliases.put(
              new AliasKey(a.kind(), a.aliasKey()), new AliasEntry(a.entityId(), a.source()));
        }
      }
      for (TeamAssignment t : catalog.teams()) {
        if (nodes.containsKey(t.entityId())) {
          entitiesByTeam.computeIfAbsent(t.teamId(), k -> new LinkedHashSet<>()).add(t.entityId());
          teamsByEntity.computeIfAbsent(t.entityId(), k -> new LinkedHashSet<>()).add(t.teamId());
        }
      }
      for (Node n : nodes.values()) {
        n.version++;
      }
      loaded = true;
      bumpGeneration();
    } finally {
      lock.writeLock().unlock();
    }
  }

  /** Replaces the application, instance and team rows behind the computed tags and visibility. */
  public void context(Context loaded) {
    ContextIndex next = ContextIndex.of(loaded);
    if (next.fingerprint == context.fingerprint) {
      return;
    }
    lock.writeLock().lock();
    try {
      context = next;
      for (Node n : nodes.values()) {
        derivedIds(n);
      }
      bumpGeneration();
    } finally {
      lock.writeLock().unlock();
    }
  }

  /** The teams a user belongs to now (the context's {@code team_members}). */
  public Set<UUID> teamsOfUser(UUID userId) {
    return Set.copyOf(context.teamsByUser.getOrDefault(userId, Set.of()));
  }

  /** The current context (the reconcile reads the applications and instances from it). */
  ContextIndex contextIndex() {
    return context;
  }

  /** Takes the pending writes (the writer applies them; {@link #restoreWrites} on failure). */
  public Writes drainWrites() {
    lock.writeLock().lock();
    try {
      Instant now = clock.instant();
      List<TagReplacement> tags = new ArrayList<>();
      pendingTags.forEach((k, v) -> tags.add(new TagReplacement(k.entityId(), k.source(), v)));
      Writes w =
          new Writes(
              Set.copyOf(pendingDeletes),
              List.copyOf(pendingEntities.values()),
              List.copyOf(pendingSources.values()),
              tags,
              Set.copyOf(pendingRelationDeletes),
              List.copyOf(pendingRelations.values()));
      for (StoredEntity e : w.entities()) {
        Node n = nodes.get(e.id());
        if (n != null) {
          n.persistedLastSeen = e.lastSeen();
        }
      }
      for (StoredSource s : w.sources()) {
        Node n = nodes.get(s.entityId());
        SourceState st = n == null ? null : n.sources.get(s.source());
        if (st != null) {
          st.persistedLastSeen = s.lastSeen();
        }
      }
      for (StoredRelation r : w.relations()) {
        Rel rel = relations.get(new RelationKey(r.fromId(), r.relation(), r.toId(), r.source()));
        if (rel != null) {
          rel.persistedLastSeen = r.lastSeen();
        }
      }
      pendingDeletes.clear();
      pendingEntities.clear();
      pendingSources.clear();
      pendingTags.clear();
      pendingRelationDeletes.clear();
      pendingRelations.clear();
      metrics.drained(w.size(), now);
      return w;
    } finally {
      lock.writeLock().unlock();
    }
  }

  /**
   * Puts a batch that PostgreSQL refused back under the newer pending changes; beyond {@value
   * #MAX_PENDING} pending rows the batch is lost (counted) and the next reconcile rewrites what the
   * memory holds.
   */
  public void restoreWrites(Writes w) {
    lock.writeLock().lock();
    try {
      if (pendingSize() + w.size() > MAX_PENDING) {
        metrics.dropped("write_backlog");
        for (Node n : nodes.values()) {
          n.persistedLastSeen = Instant.EPOCH;
          for (SourceState st : n.sources.values()) {
            st.persistedLastSeen = Instant.EPOCH;
          }
        }
        for (Rel r : relations.values()) {
          r.persistedLastSeen = Instant.EPOCH;
        }
        return;
      }
      pendingDeletes.addAll(w.entityDeletes());
      for (StoredEntity e : w.entities()) {
        Node n = nodes.get(e.id());
        if (n != null) {
          pendingEntities.putIfAbsent(e.id(), snapshot(n));
          n.persistedLastSeen = Instant.EPOCH;
        }
      }
      for (StoredSource s : w.sources()) {
        Node n = nodes.get(s.entityId());
        SourceState st = n == null ? null : n.sources.get(s.source());
        if (st != null) {
          pendingSources.putIfAbsent(
              new SourceKey(s.entityId(), s.source()),
              new StoredSource(s.entityId(), s.source(), st.firstSeen, st.lastSeen));
          st.persistedLastSeen = Instant.EPOCH;
        }
      }
      for (TagReplacement t : w.tags()) {
        if (nodes.containsKey(t.entityId())) {
          pendingTags.putIfAbsent(new SourceKey(t.entityId(), t.source()), t.tags());
        }
      }
      pendingRelationDeletes.addAll(w.relationDeletes());
      for (StoredRelation r : w.relations()) {
        RelationKey k = new RelationKey(r.fromId(), r.relation(), r.toId(), r.source());
        Rel rel = relations.get(k);
        if (rel != null) {
          pendingRelations.putIfAbsent(
              k,
              new StoredRelation(
                  k.fromId(), k.relation(), k.toId(), k.source(), rel.firstSeen, rel.lastSeen));
          rel.persistedLastSeen = Instant.EPOCH;
        }
      }
    } finally {
      lock.writeLock().unlock();
    }
  }

  /** Rows waiting for the writer. */
  public int pendingSize() {
    lock.readLock().lock();
    try {
      return pendingDeletes.size()
          + pendingEntities.size()
          + pendingSources.size()
          + pendingTags.size()
          + pendingRelationDeletes.size()
          + pendingRelations.size();
    } finally {
      lock.readLock().unlock();
    }
  }

  // =============================================================================================
  // Internals
  // =============================================================================================

  private long resolveAlias(EntityKind kind, String identity, long id) {
    if (!aliases.isEmpty()) {
      AliasEntry target = aliases.get(new AliasKey(kind, identity));
      if (target != null && nodes.containsKey(target.entityId())) {
        return target.entityId();
      }
    }
    return id;
  }

  private static boolean touchDue(Instant persisted, Instant last) {
    return persisted == null || !last.isBefore(persisted.plus(TOUCH));
  }

  private void markEntity(Node n) {
    pendingEntities.put(n.id, snapshot(n));
  }

  private static StoredEntity snapshot(Node n) {
    return new StoredEntity(
        n.id, n.kind, n.identityKey, n.name, n.env, n.appId, n.instanceId, n.firstSeen, n.lastSeen);
  }

  private void markSource(long id, String source, SourceState s) {
    pendingSources.put(
        new SourceKey(id, source), new StoredSource(id, source, s.firstSeen, s.lastSeen));
  }

  private void markRelation(Rel r) {
    RelationKey k = r.key;
    pendingRelations.put(
        k,
        new StoredRelation(
            k.fromId(), k.relation(), k.toId(), k.source(), r.firstSeen, r.lastSeen));
  }

  private void removeRelation(RelationKey key) {
    if (removeRelationMemory(key)) {
      pendingRelations.remove(key);
      pendingRelationDeletes.add(key);
      bumpGeneration();
    }
  }

  private boolean removeRelationMemory(RelationKey key) {
    if (relations.remove(key) == null) {
      return false;
    }
    Set<RelationKey> out = outgoing.get(key.fromId());
    if (out != null) {
      out.remove(key);
      if (out.isEmpty()) {
        outgoing.remove(key.fromId());
      }
    }
    Set<RelationKey> in = incoming.get(key.toId());
    if (in != null) {
      in.remove(key);
      if (in.isEmpty()) {
        incoming.remove(key.toId());
      }
    }
    return true;
  }

  private void removeNodeMemory(long id) {
    Node n = nodes.remove(id);
    if (n == null) {
      return;
    }
    counts.merge(n.kind, -1, Integer::sum);
    aliases.values().removeIf(v -> v.entityId() == id);
    Set<UUID> teams = teamsByEntity.remove(id);
    if (teams != null) {
      for (UUID t : teams) {
        Set<Long> ids = entitiesByTeam.get(t);
        if (ids != null) {
          ids.remove(id);
          if (ids.isEmpty()) {
            entitiesByTeam.remove(t);
          }
        }
      }
    }
  }

  private List<Rel> relationsOf(long entityId) {
    List<Rel> out = new ArrayList<>();
    for (RelationKey k : outgoing.getOrDefault(entityId, Set.of())) {
      Rel r = relations.get(k);
      if (r != null) {
        out.add(r);
      }
    }
    for (RelationKey k : incoming.getOrDefault(entityId, Set.of())) {
      Rel r = relations.get(k);
      if (r != null) {
        out.add(r);
      }
    }
    return out;
  }

  private void bumpGeneration() {
    viewGeneration.incrementAndGet();
  }

  /**
   * Whether a new entity of {@code kind} is over its limit: network interfaces count against {@link
   * #MAX_INTERFACE_ENTITIES}, every other kind against {@link #MAX_ENTITIES} (PD-3).
   */
  private boolean full(EntityKind kind) {
    int interfaces = counts.getOrDefault(EntityKind.NETWORK_INTERFACE, 0);
    if (kind == EntityKind.NETWORK_INTERFACE) {
      return interfaces >= MAX_INTERFACE_ENTITIES;
    }
    return nodes.size() - interfaces >= MAX_ENTITIES;
  }

  private static String cut(String value, int max) {
    String v = value.strip();
    if (v.isEmpty()) {
      v = value.isEmpty() ? "?" : value;
    }
    return v.length() <= max ? v : v.substring(0, max);
  }

  /** The application and instance ids a service or instance identity names. */
  private void derivedIds(Node n) {
    if (n.kind == EntityKind.SERVICE && n.identityKey.startsWith("app:")) {
      n.appId = parseInt(n.identityKey.substring(4));
    } else if (n.kind == EntityKind.INSTANCE && n.identityKey.startsWith("instance:")) {
      n.instanceId = parseInt(n.identityKey.substring(9));
      InstanceInfo inst = n.instanceId == null ? null : context.instances.get(n.instanceId);
      if (inst != null) {
        n.appId = inst.appId();
      }
    }
  }

  private static @Nullable Integer parseInt(String text) {
    try {
      int v = Integer.parseInt(text);
      return v > 0 ? v : null;
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private @Nullable Integer appOf(Node n) {
    if (n.kind == EntityKind.SERVICE) {
      return n.appId;
    }
    if (n.kind == EntityKind.INSTANCE) {
      if (n.appId != null) {
        return n.appId;
      }
      for (RelationKey k : outgoing.getOrDefault(n.id, Set.of())) {
        if (k.relation() == RelationKind.INSTANCE_OF) {
          Node s = nodes.get(k.toId());
          if (s != null && s.appId != null) {
            return s.appId;
          }
        }
      }
    }
    return null;
  }

  /** The teams of an entity: assigned ones plus those of its applications (C-295 (1)). */
  private Set<UUID> teamIds(Node n) {
    ContextIndex ctx = context;
    Set<UUID> out = new TreeSet<>(teamsByEntity.getOrDefault(n.id, Set.of()));
    switch (n.kind) {
      case SERVICE, INSTANCE -> {
        Integer app = appOf(n);
        if (app != null) {
          out.addAll(ctx.teamsByApp.getOrDefault(app, Set.of()));
        }
      }
      case HOST -> {
        for (RelationKey k : incoming.getOrDefault(n.id, Set.of())) {
          if (k.relation() == RelationKind.RUNS_ON) {
            Node inst = nodes.get(k.fromId());
            Integer app = inst == null ? null : appOf(inst);
            if (app != null) {
              out.addAll(ctx.teamsByApp.getOrDefault(app, Set.of()));
            }
          }
        }
      }
      case DATABASE -> {
        // Assigned teams, and those of the clusters it is a member of (C-301).
        for (RelationKey k : outgoing.getOrDefault(n.id, Set.of())) {
          if (k.relation() == RelationKind.MEMBER_OF) {
            out.addAll(teamsByEntity.getOrDefault(k.toId(), Set.of()));
          }
        }
      }
      case NETWORK_DEVICE, KAFKA_CLUSTER, AWS_RESOURCE -> {
        // Assigned teams only (ADR-0011 C-307 (13) PD-5, C-333, C-347).
      }
      case NETWORK_INTERFACE -> {
        Node device = deviceOf(n);
        if (device != null) {
          out.addAll(teamsByEntity.getOrDefault(device.id, Set.of()));
        }
      }
      case KAFKA_BROKER, KAFKA_CONSUMER_GROUP -> {
        Node cluster = kafkaClusterOf(n);
        if (cluster != null) {
          out.addAll(teamsByEntity.getOrDefault(cluster.id, Set.of()));
        }
      }
    }
    return out;
  }

  private List<TeamInfo> teamInfos(Collection<UUID> ids) {
    ContextIndex ctx = context;
    List<TeamInfo> out = new ArrayList<>();
    for (UUID id : ids) {
      String name = ctx.teamNames.get(id);
      if (name != null) {
        out.add(new TeamInfo(id, name));
      }
    }
    out.sort((a, b) -> a.name().compareToIgnoreCase(b.name()));
    return out;
  }

  private static boolean matches(EntityView v, Map<String, List<String>> filters) {
    for (Map.Entry<String, List<String>> f : filters.entrySet()) {
      String key = f.getKey();
      List<String> accepted = f.getValue() == null ? List.of() : f.getValue();
      if ("team".equals(key)) {
        String joined = v.tags().get("team");
        if (joined == null) {
          return false;
        }
        if (accepted.isEmpty()) {
          continue;
        }
        boolean any = false;
        for (String team : joined.split(TEAM_SEPARATOR, -1)) {
          if (accepted.contains(team)) {
            any = true;
            break;
          }
        }
        if (!any) {
          return false;
        }
        continue;
      }
      String value = v.tags().get(key);
      if (value == null || (!accepted.isEmpty() && !accepted.contains(value))) {
        return false;
      }
    }
    return true;
  }

  /** The view of a node, computed once per change of the node or of the catalog. */
  private EntityView view(Node n) {
    long gen = viewGeneration.get();
    EntityView cached = n.view;
    if (cached != null && n.viewVersion == n.version && n.viewGeneration == gen) {
      return cached;
    }
    EntityView v = computeView(n);
    n.view = v;
    n.viewVersion = n.version;
    n.viewGeneration = gen;
    return v;
  }

  private EntityView computeView(Node n) {
    ContextIndex ctx = context;
    TreeMap<String, String> tags = new TreeMap<>();
    for (String source : EntitySources.PRECEDENCE) {
      SourceState s = n.sources.get(source);
      if (s != null) {
        s.tags.forEach(
            (k, val) -> {
              if (!EntityTagRules.reserved(k) || EntityTagRules.producerReserved(n.kind, k)) {
                tags.put(k, val);
              }
            });
      }
    }
    String name = n.name;
    String env = n.env;
    Integer appId = appOf(n);
    Integer instanceId = n.instanceId;
    switch (n.kind) {
      case SERVICE -> {
        AppInfo app = appId == null ? null : ctx.apps.get(appId);
        if (app != null) {
          name = app.name();
          env = app.env();
          tags.put("service", app.name());
        } else {
          tags.put("service", n.name);
        }
      }
      case INSTANCE -> {
        InstanceInfo inst = instanceId == null ? null : ctx.instances.get(instanceId);
        AppInfo app = appId == null ? null : ctx.apps.get(appId);
        if (inst != null) {
          name = inst.name();
          String host = HostNames.normalize(inst.host());
          if (host != null) {
            tags.put("host", host);
          }
          if (inst.versionTag() != null && EntityTagRules.validValue(inst.versionTag())) {
            tags.put("version", inst.versionTag());
          }
        }
        tags.put("instance", name);
        if (app != null) {
          env = app.env();
          tags.put("service", app.name());
        } else {
          // A new application not in the context yet (loaded every 15 s): the service entity
          // the Hello registered has its name and environment.
          for (RelationKey k : outgoing.getOrDefault(n.id, Set.of())) {
            Node service = k.relation() == RelationKind.INSTANCE_OF ? nodes.get(k.toId()) : null;
            if (service != null) {
              tags.put("service", service.name);
              if (env == null) {
                env = service.env;
              }
              break;
            }
          }
        }
        if (!tags.containsKey("host")) {
          for (RelationKey k : outgoing.getOrDefault(n.id, Set.of())) {
            if (k.relation() == RelationKind.RUNS_ON) {
              Node h = nodes.get(k.toId());
              if (h != null) {
                tags.put("host", h.identityKey);
                break;
              }
            }
          }
        }
      }
      case HOST -> {
        tags.put("host", n.identityKey);
        Set<String> envs = new TreeSet<>();
        for (RelationKey k : incoming.getOrDefault(n.id, Set.of())) {
          if (k.relation() == RelationKind.RUNS_ON) {
            Node inst = nodes.get(k.fromId());
            Integer app = inst == null ? null : appOf(inst);
            AppInfo info = app == null ? null : ctx.apps.get(app);
            if (info != null) {
              envs.add(info.env());
            }
          }
        }
        // ADR-0011 C-336: a host without application instances keeps the environment its own
        // producer gave (the host agent's --env); one with instances takes their single env.
        env = envs.size() == 1 ? envs.iterator().next() : envs.isEmpty() ? n.env : null;
      }
      case NETWORK_DEVICE -> {
        // C-307 (13) PD-2: device and device_namespace from the identity and name; device_vendor
        // and device_type come from the SNMP producer (EntityTagRules.producerReserved).
        tags.put("device", name);
        int slash = n.identityKey.indexOf('/');
        if (slash > 0) {
          tags.put("device_namespace", n.identityKey.substring(0, slash));
        }
      }
      case NETWORK_INTERFACE -> {
        tags.put("interface", name);
        Node device = deviceOf(n);
        if (device != null) {
          // Interfaces inherit the device's tags (docs/24 section 9.1); their own win.
          EntityView dv = view(device);
          for (Map.Entry<String, String> e : dv.tags().entrySet()) {
            if (!e.getKey().equals("team") && !e.getKey().equals("interface")) {
              tags.putIfAbsent(e.getKey(), e.getValue());
            }
          }
          tags.put("device", dv.name());
          if (env == null) {
            env = dv.env();
          }
        }
      }
      case DATABASE -> {
        DbTargets.ofIdentity(n.identityKey)
            .ifPresent(
                t -> {
                  tags.put("db_vendor", t.vendor().key());
                  tags.put("host", t.host());
                  String instance = n.identityKey.substring(t.vendor().key().length() + 3);
                  tags.put("db_instance", cutValue(instance));
                });
      }
      case KAFKA_CLUSTER -> tags.put("kafka_cluster", cutValue(name));
      // ADR-0011 C-347 (docs/27 section 2.1): a CloudWatch resource is named by its resource
      // dimension's value (or "<namespace>" / "<connection> / <region>").
      case AWS_RESOURCE -> tags.put(AWS_RESOURCE_TAG, cutValue(name));
      case KAFKA_BROKER, KAFKA_CONSUMER_GROUP -> {
        // ADR-0011 C-333 (docs/27 section 2.1): the producer names a broker by its broker id and a
        // group by its group id; both inherit the cluster's tags (their own win) and environment.
        String ownKey = KAFKA_CONSUMER_GROUP_TAG;
        if (n.kind == EntityKind.KAFKA_BROKER) {
          ownKey = KAFKA_BROKER_TAG;
        }
        tags.put(ownKey, cutValue(name));
        Node cluster = kafkaClusterOf(n);
        if (cluster != null) {
          EntityView cv = view(cluster);
          for (Map.Entry<String, String> e : cv.tags().entrySet()) {
            if (!e.getKey().equals("team")) {
              tags.putIfAbsent(e.getKey(), e.getValue());
            }
          }
          tags.put("kafka_cluster", cutValue(cv.name()));
          if (env == null) {
            env = cv.env();
          }
        }
      }
    }
    if (env != null && EntityTagRules.validValue(env)) {
      tags.put("env", env);
    }
    List<TeamInfo> teams = teamInfos(teamIds(n));
    if (!teams.isEmpty()) {
      StringBuilder joined = new StringBuilder();
      for (TeamInfo t : teams) {
        if (joined.length() > 0) {
          joined.append(TEAM_SEPARATOR);
        }
        joined.append(t.name());
      }
      tags.put("team", joined.toString());
    }
    tags.replaceAll((k, val) -> k.equals("team") ? val : cutValue(val));
    return new EntityView(
        n.id,
        n.kind,
        n.identityKey,
        name,
        env,
        Collections.unmodifiableMap(tags),
        appId,
        instanceId,
        n.firstSeen,
        n.lastSeen);
  }

  private static String cutValue(String value) {
    return value.length() <= EntityTagRules.MAX_VALUE_CHARS
        ? value
        : value.substring(0, EntityTagRules.MAX_VALUE_CHARS);
  }

  /** The key of a producer's state of an entity. */
  private record SourceKey(long entityId, String source) {}

  /** The key of an alias. */
  private record AliasKey(EntityKind kind, String identityKey) {}

  /** Where an alias points and who added it. */
  private record AliasEntry(long entityId, String source) {}

  /** One entity in memory. */
  private static final class Node {
    final long id;
    final EntityKind kind;
    final String identityKey;
    final Instant firstSeen;
    final Map<String, SourceState> sources = new TreeMap<>();
    String name;
    @Nullable String env;
    @Nullable Integer appId;
    @Nullable Integer instanceId;
    Instant lastSeen;
    @Nullable Instant persistedLastSeen;
    int version;
    volatile @Nullable EntityView view;
    volatile int viewVersion = -1;
    volatile long viewGeneration = -1;

    Node(
        long id,
        EntityKind kind,
        String identityKey,
        String name,
        @Nullable String env,
        Instant seen) {
      this.id = id;
      this.kind = kind;
      this.identityKey = identityKey;
      this.name = name;
      this.env = env;
      this.firstSeen = seen;
      this.lastSeen = seen;
    }
  }

  /** One producer's state of an entity. */
  private static final class SourceState {
    final Instant firstSeen;
    Instant lastSeen;
    @Nullable Instant persistedLastSeen;
    Map<String, String> tags = Map.of();

    SourceState(Instant seen) {
      this.firstSeen = seen;
      this.lastSeen = seen;
    }
  }

  /** One relation in memory. */
  private static final class Rel {
    final RelationKey key;
    final Instant firstSeen;
    Instant lastSeen;
    @Nullable Instant persistedLastSeen;

    Rel(RelationKey key, Instant seen) {
      this.key = key;
      this.firstSeen = seen;
      this.lastSeen = seen;
    }
  }

  /** The application, instance and team rows, indexed. */
  static final class ContextIndex {
    final Map<Integer, AppInfo> apps;
    final Map<Integer, InstanceInfo> instances;
    final Map<UUID, String> teamNames;
    final Map<Integer, Set<UUID>> teamsByApp;
    final Map<UUID, Set<UUID>> teamsByUser;
    final int fingerprint;

    private ContextIndex(
        Map<Integer, AppInfo> apps,
        Map<Integer, InstanceInfo> instances,
        Map<UUID, String> teamNames,
        Map<Integer, Set<UUID>> teamsByApp,
        Map<UUID, Set<UUID>> teamsByUser,
        int fingerprint) {
      this.apps = apps;
      this.instances = instances;
      this.teamNames = teamNames;
      this.teamsByApp = teamsByApp;
      this.teamsByUser = teamsByUser;
      this.fingerprint = fingerprint;
    }

    static ContextIndex of(Context c) {
      Map<Integer, AppInfo> apps = new HashMap<>();
      Map<String, Set<Integer>> byGroup = new HashMap<>();
      for (AppInfo a : c.apps()) {
        if (a.deleted()) {
          continue;
        }
        apps.put(a.id(), a);
        if (a.group() != null) {
          byGroup.computeIfAbsent(a.group(), k -> new HashSet<>()).add(a.id());
        }
      }
      Map<Integer, InstanceInfo> instances = new HashMap<>();
      for (InstanceInfo i : c.instances()) {
        instances.put(i.id(), i);
      }
      Map<UUID, String> names = new HashMap<>();
      for (TeamInfo t : c.teams()) {
        names.put(t.id(), t.name());
      }
      Map<Integer, Set<UUID>> teamsByApp = new HashMap<>();
      for (TeamService s : c.services()) {
        if (!names.containsKey(s.teamId())) {
          continue;
        }
        if (s.appId() != null) {
          teamsByApp.computeIfAbsent(s.appId(), k -> new TreeSet<>()).add(s.teamId());
        } else if (s.group() != null) {
          for (int app : byGroup.getOrDefault(s.group(), Set.of())) {
            teamsByApp.computeIfAbsent(app, k -> new TreeSet<>()).add(s.teamId());
          }
        }
      }
      Map<UUID, Set<UUID>> teamsByUser = new HashMap<>();
      for (TeamMember m : c.members()) {
        teamsByUser.computeIfAbsent(m.userId(), k -> new HashSet<>()).add(m.teamId());
      }
      return new ContextIndex(
          Map.copyOf(apps),
          Map.copyOf(instances),
          Map.copyOf(names),
          Map.copyOf(teamsByApp),
          Map.copyOf(teamsByUser),
          c.hashCode());
    }
  }
}
