/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.kafka;

import io.argos.server.entity.api.EntityAliases;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityUpsert;
import io.argos.server.entity.api.RelationKind;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Registers the entities of a Kafka cluster (docs/27 section 2.1, ADR-0011 C-333) through the
 * entity catalog, source {@value #SOURCE}:
 *
 * <ul>
 *   <li>the cluster: {@code kafka_cluster} with identity the MSK cluster ARN when the operator gave
 *       one, else {@code kafka-reg:<registration uuid>} (permanent: the entity exists from the
 *       registration on, so a cluster that never answers still gets {@code kafka_cluster_up} 0);
 *       once the Kafka cluster id is known, {@code kafka:<cluster.id>} becomes its alias. Name the
 *       operator's name, the operator's environment, tag {@code msk_cluster_arn};
 *   <li>each broker: {@code kafka_broker} {@code <cluster identity>/<broker id>} named by its
 *       broker id, {@code member_of} the cluster, and {@code runs_on} the host entity its
 *       advertised host name resolves to (when that host is known, e.g. from a host agent);
 *   <li>each consumer group: {@code kafka_consumer_group} {@code <cluster identity>/<group id>}
 *       named by its group id, {@code member_of} the cluster.
 * </ul>
 *
 * The catalog resolves aliases first, so an MSK cluster that the AWS integration registered by its
 * ARN is the same entity. An entity is refreshed at most every {@value #REFRESH_MINUTES} minutes.
 * Both catalogs may be absent (tests, a server without the entity lane): ids are then computed
 * ({@link EntityIds}) and nothing is registered. A catalog failure never fails a poll.
 */
public final class KafkaEntities {

  /** The producer name of these entities. */
  public static final String SOURCE = "integration";

  /** Minutes between refreshes of one entity. */
  static final int REFRESH_MINUTES = 10;

  private static final Duration REFRESH = Duration.ofMinutes(REFRESH_MINUTES);

  /** Longest identity key the catalog keeps. */
  static final int MAX_IDENTITY = 512;

  private static final Logger LOG = LoggerFactory.getLogger(KafkaEntities.class);

  private final @Nullable EntityRegistry registry;
  private final @Nullable EntityAliases aliases;
  private final Map<String, Instant> refreshed = new ConcurrentHashMap<>();

  public KafkaEntities(@Nullable EntityRegistry registry, @Nullable EntityAliases aliases) {
    this.registry = registry;
    this.aliases = aliases;
  }

  /** The identity prefix of a registration without an MSK ARN. */
  public static final String REGISTRATION_PREFIX = "kafka-reg:";

  /** The prefix of the alias a cluster entity gets once its Kafka cluster id is known. */
  public static final String CLUSTER_ID_PREFIX = "kafka:";

  /**
   * The identity of the cluster entity of a registration: the MSK ARN when the operator gave one,
   * else {@code kafka-reg:<registration uuid>} (permanent, whatever cluster id the brokers report).
   */
  public static String clusterIdentity(KafkaCluster cluster) {
    String arn = cluster.settings().mskClusterArn();
    return arn != null ? arn : REGISTRATION_PREFIX + cluster.id();
  }

  /** The identity of a broker entity. */
  public static String brokerIdentity(String clusterIdentity, int brokerId) {
    return clusterIdentity + "/" + brokerId;
  }

  /** The identity of a consumer group entity. */
  public static String groupIdentity(String clusterIdentity, String groupId) {
    return clusterIdentity + "/" + groupId;
  }

  /**
   * Registers the cluster and returns its entity id; with a Kafka cluster id, {@code
   * kafka:<cluster.id>} becomes its alias.
   */
  public long cluster(
      KafkaSettings settings, String identity, @Nullable String kafkaClusterId, Instant now) {
    long id = resolve(EntityKind.KAFKA_CLUSTER, identity);
    EntityRegistry r = registry;
    String key = identity + "|" + settings.name() + "|" + kafkaClusterId;
    if (r == null || !due(EntityKind.KAFKA_CLUSTER, key, now)) {
      return id;
    }
    Map<String, String> tags = new LinkedHashMap<>();
    if (settings.mskClusterArn() != null) {
      tags.put("msk_cluster_arn", settings.mskClusterArn());
      tags.put("cloud_provider", "aws");
      settings.awsRegion().ifPresent(region -> tags.put("cloud_region", region));
    }
    try {
      id =
          r.upsert(
              new EntityUpsert(
                  EntityKind.KAFKA_CLUSTER,
                  identity,
                  settings.name(),
                  settings.env(),
                  tags,
                  SOURCE));
      EntityAliases a = aliases;
      if (a != null && kafkaClusterId != null && !kafkaClusterId.isBlank()) {
        String alias = CLUSTER_ID_PREFIX + kafkaClusterId;
        try {
          // Added once; when another registration of the same cluster holds it, it stays there
          // (two registrations would otherwise take it from each other at every refresh).
          if (a.resolve(EntityKind.KAFKA_CLUSTER, alias)
              == EntityIds.of(EntityKind.KAFKA_CLUSTER, alias)) {
            a.addAlias(EntityKind.KAFKA_CLUSTER, alias, id, SOURCE);
          }
        } catch (RuntimeException e) {
          LOG.debug("The cluster id alias was not added: {}", e.getClass().getSimpleName());
        }
      }
    } catch (RuntimeException e) {
      forget(EntityKind.KAFKA_CLUSTER, key);
      LOG.warn("Registering a Kafka cluster entity failed: {}", e.getClass().getSimpleName());
    }
    return id;
  }

  /** Registers a broker (member of the cluster, on its host when known) and returns its id. */
  public long broker(
      String clusterIdentity,
      long clusterEntityId,
      KafkaAdmin.BrokerInfo broker,
      @Nullable String env,
      Instant now) {
    String identity = brokerIdentity(clusterIdentity, broker.id());
    long id = resolve(EntityKind.KAFKA_BROKER, identity);
    EntityRegistry r = registry;
    String key = identity + "|" + broker.host() + "|" + broker.rack();
    if (r == null || !due(EntityKind.KAFKA_BROKER, key, now)) {
      return id;
    }
    Map<String, String> tags = new LinkedHashMap<>();
    if (broker.rack() != null && !broker.rack().isBlank()) {
      tags.put("rack", broker.rack());
    }
    try {
      id =
          r.upsert(
              new EntityUpsert(
                  EntityKind.KAFKA_BROKER,
                  identity,
                  Integer.toString(broker.id()),
                  env,
                  tags,
                  SOURCE));
      r.relate(id, RelationKind.MEMBER_OF, clusterEntityId, SOURCE);
      String host = hostIdentity(broker.host());
      if (host != null) {
        long hostId = resolve(EntityKind.HOST, host);
        if (r.find(hostId).isPresent()) {
          r.relate(id, RelationKind.RUNS_ON, hostId, SOURCE);
        }
      }
    } catch (RuntimeException e) {
      forget(EntityKind.KAFKA_BROKER, key);
      LOG.warn("Registering a Kafka broker entity failed: {}", e.getClass().getSimpleName());
    }
    return id;
  }

  /** The id of a broker entity (no registration). */
  public long brokerId(String clusterIdentity, int brokerId) {
    return resolve(EntityKind.KAFKA_BROKER, brokerIdentity(clusterIdentity, brokerId));
  }

  /**
   * Registers a consumer group (member of the cluster) and returns its id, or null when its
   * identity is too long for the catalog.
   */
  public @Nullable Long group(
      String clusterIdentity,
      long clusterEntityId,
      String groupId,
      @Nullable String env,
      Instant now) {
    String identity = groupIdentity(clusterIdentity, groupId);
    if (identity.length() > MAX_IDENTITY) {
      return null;
    }
    long id = resolve(EntityKind.KAFKA_CONSUMER_GROUP, identity);
    EntityRegistry r = registry;
    if (r == null || !due(EntityKind.KAFKA_CONSUMER_GROUP, identity, now)) {
      return id;
    }
    try {
      id =
          r.upsert(
              new EntityUpsert(
                  EntityKind.KAFKA_CONSUMER_GROUP, identity, groupId, env, Map.of(), SOURCE));
      r.relate(id, RelationKind.MEMBER_OF, clusterEntityId, SOURCE);
    } catch (RuntimeException e) {
      forget(EntityKind.KAFKA_CONSUMER_GROUP, identity);
      LOG.warn(
          "Registering a Kafka consumer group entity failed: {}", e.getClass().getSimpleName());
    }
    return id;
  }

  /** Forgets the refresh times (the settings changed: names, tags and teams register again). */
  public void reset() {
    refreshed.clear();
  }

  /** The host entity identity of a broker's advertised host (as the catalog's host rule). */
  static @Nullable String hostIdentity(@Nullable String host) {
    if (host == null) {
      return null;
    }
    String h = host.strip().toLowerCase(Locale.ROOT);
    while (h.endsWith(".")) {
      h = h.substring(0, h.length() - 1);
    }
    if (h.isEmpty() || h.length() > 255 || h.equals("localhost")) {
      return null;
    }
    for (int i = 0; i < h.length(); i++) {
      char c = h.charAt(i);
      boolean ok =
          (c >= 'a' && c <= 'z')
              || (c >= '0' && c <= '9')
              || c == '.'
              || c == '-'
              || c == '_'
              || c == ':'
              || c == '['
              || c == ']';
      if (!ok) {
        return null;
      }
    }
    return h;
  }

  private long resolve(EntityKind kind, String identity) {
    EntityAliases a = aliases;
    if (a != null) {
      try {
        return a.resolve(kind, identity);
      } catch (RuntimeException e) {
        LOG.debug("Resolving an alias failed: {}", e.getClass().getSimpleName());
      }
    }
    return EntityIds.of(kind, identity);
  }

  private boolean due(EntityKind kind, String key, Instant now) {
    String k = kind.key() + "|" + key;
    Instant last = refreshed.get(k);
    if (last != null && now.isBefore(last.plus(REFRESH))) {
      return false;
    }
    if (refreshed.size() > 100_000) {
      refreshed.clear();
    }
    refreshed.put(k, now);
    return true;
  }

  private void forget(EntityKind kind, String key) {
    refreshed.remove(kind.key() + "|" + key);
  }
}
