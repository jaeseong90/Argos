/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.entity;

import io.argos.server.alert.api.AlertTransition;
import io.argos.server.alert.api.AlertUnitEntities;
import io.argos.server.entity.api.EntityKind;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The entities and teams of a {@code metric_query} alert unit from the entity catalog (ADR-0011
 * C-337, docs/27 section 3.4). The group-by values name, most specific first:
 *
 * <ul>
 *   <li>{@code db_entity}: the entity id itself;
 *   <li>{@code consumer_group} and {@code kafka_broker} (with {@code kafka_cluster}): the group or
 *       broker of that cluster; {@code kafka_cluster}: the cluster;
 *   <li>{@code interface} (with {@code device}): the interface; {@code device} (with {@code
 *       device_namespace}): the network device;
 *   <li>{@code db_instance}: the database;
 *   <li>{@code host}: the host (its identity, else an alias such as {@code ec2:<instance-id>}).
 * </ul>
 *
 * A key that names a more specific entity hides the less specific one (a broker alert is about the
 * broker, not the cluster); a value matching several entities names none of them. The teams are
 * those of the entities ({@link EntityCatalog#teamsOf}). Results are cached for a minute per group.
 */
@Component
public final class AlertEntityResolver implements AlertUnitEntities {

  /** How long one group's answer is reused. */
  static final long CACHE_MS = 60_000;

  /** The most groups cached (a full cache is cleared). */
  static final int CACHE_MAX = 10_000;

  private final EntityCatalog catalog;
  private final Clock clock;
  private final Map<Map<String, String>, Cached> cache = new ConcurrentHashMap<>();

  private record Cached(Resolved value, long atMs) {}

  @Autowired
  public AlertEntityResolver(EntityCatalog catalog, ObjectProvider<Clock> clock) {
    this(catalog, clock.getIfAvailable(Clock::systemUTC));
  }

  AlertEntityResolver(EntityCatalog catalog, Clock clock) {
    this.catalog = catalog;
    this.clock = clock;
  }

  @Override
  public Resolved resolve(Map<String, String> group) {
    if (group == null || group.isEmpty() || !catalog.loaded()) {
      return NONE;
    }
    long now = clock.millis();
    Map<String, String> key = Map.copyOf(group);
    Cached c = cache.get(key);
    if (c != null && now - c.atMs() < CACHE_MS) {
      return c.value();
    }
    Resolved r = compute(key);
    if (cache.size() >= CACHE_MAX) {
      cache.clear();
    }
    cache.put(key, new Cached(r, now));
    return r;
  }

  private Resolved compute(Map<String, String> group) {
    Set<Long> ids = new LinkedHashSet<>();
    String dbEntity = group.get("db_entity");
    if (dbEntity != null) {
      try {
        long id = Long.parseUnsignedLong(dbEntity);
        if (catalog.kindOf(id).isPresent()) {
          ids.add(id);
        }
      } catch (NumberFormatException e) {
        // not an entity id
      }
    }
    String cluster = group.get("kafka_cluster");
    String broker = group.get("kafka_broker");
    String consumer = group.get("consumer_group");
    boolean kafkaLeaf = false;
    if (consumer != null) {
      kafkaLeaf |=
          one(
              ids,
              EntityKind.KAFKA_CONSUMER_GROUP,
              filters("consumer_group", consumer, "kafka_cluster", cluster));
    }
    if (broker != null) {
      kafkaLeaf |=
          one(
              ids,
              EntityKind.KAFKA_BROKER,
              filters("kafka_broker", broker, "kafka_cluster", cluster));
    }
    if (cluster != null && !kafkaLeaf) {
      one(ids, EntityKind.KAFKA_CLUSTER, filters("kafka_cluster", cluster, null, null));
    }
    String device = group.get("device");
    String iface = group.get("interface");
    boolean ifaceFound = false;
    if (iface != null && device != null) {
      ifaceFound =
          one(ids, EntityKind.NETWORK_INTERFACE, filters("interface", iface, "device", device));
    }
    if (device != null && !ifaceFound) {
      one(
          ids,
          EntityKind.NETWORK_DEVICE,
          filters("device", device, "device_namespace", group.get("device_namespace")));
    }
    // ADR-0011 C-347: a CloudWatch resource of an AWS account connection (its region narrows the
    // name, since two regions may hold a queue or a load balancer of the same name).
    String awsResource = group.get("aws_resource");
    if (awsResource != null) {
      one(
          ids,
          EntityKind.AWS_RESOURCE,
          filters("aws_resource", awsResource, "cloud_region", group.get("cloud_region")));
    }
    String db = group.get("db_instance");
    if (db != null && dbEntity == null) {
      one(ids, EntityKind.DATABASE, filters("db_instance", db, null, null));
    }
    String host = group.get("host");
    if (host != null && ids.isEmpty()) {
      Long h = host(host);
      if (h != null) {
        ids.add(h);
      }
    }
    if (ids.isEmpty()) {
      return NONE;
    }
    List<Long> list = new ArrayList<>(ids);
    if (list.size() > AlertTransition.MAX_ENTITIES) {
      list = list.subList(0, AlertTransition.MAX_ENTITIES);
    }
    Set<UUID> teams = new LinkedHashSet<>();
    for (long id : list) {
      teams.addAll(catalog.teamsOf(id));
    }
    return new Resolved(list, teams);
  }

  /**
   * The host a group value names: its identity, else an alias (for example the EC2 instance id).
   */
  private @Nullable Long host(String value) {
    String normalized = HostNames.normalize(value);
    if (normalized != null) {
      Optional<Long> id = catalog.existing(EntityKind.HOST, normalized);
      if (id.isPresent()) {
        return id.get();
      }
    }
    Optional<EntityCatalog.AliasTarget> alias = catalog.alias(EntityKind.HOST, value);
    return alias.map(EntityCatalog.AliasTarget::entityId).orElse(null);
  }

  /** Adds the one entity of {@code kind} that matches, if exactly one does. */
  private boolean one(Set<Long> ids, EntityKind kind, Map<String, List<String>> filters) {
    Set<Long> found = catalog.matching(kind, filters);
    if (found.size() != 1) {
      return false;
    }
    ids.add(found.iterator().next());
    return true;
  }

  private static Map<String, List<String>> filters(
      String key, String value, @Nullable String key2, @Nullable String value2) {
    Map<String, List<String>> out = new LinkedHashMap<>();
    out.put(key, List.of(value));
    if (key2 != null && value2 != null) {
      out.put(key2, List.of(value2));
    }
    return out;
  }
}
