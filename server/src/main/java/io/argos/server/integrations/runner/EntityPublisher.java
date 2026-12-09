/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.runner;

import io.argos.server.entity.api.EntityAliases;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityUpsert;
import io.argos.server.entity.api.RelationKind;
import io.argos.server.integrations.IntegrationTarget;
import io.argos.server.integrations.Placement;
import io.argos.server.integrations.TargetSpec;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Registers the entities of a monitored database (ADR-0011 C-288, C-301, C-295 (4)) through the
 * entity catalog, source {@value #SOURCE}:
 *
 * <ul>
 *   <li>the instance: a DATABASE entity with the target's identity ({@code TargetSpec#identityKey},
 *       the same as an auto-discovered {@code db_target}), the target's name, the producer tags
 *       {@code db_variant} and, for AWS, {@code aws_region} and {@code db_cluster} (the reserved
 *       {@code db_vendor} and {@code db_instance} are computed by the catalog from the identity,
 *       never sent by a producer);
 *   <li>for an Aurora or RDS target with a cluster identifier and region: the cluster (a DATABASE
 *       entity of {@link Placement#clusterIdentityKey}), the relation instance {@code member_of}
 *       cluster, and the cluster and reader endpoints as aliases of the cluster, so an
 *       application's {@code db_target} that names the cluster endpoint resolves to the cluster.
 * </ul>
 *
 * Both catalogs may be absent (null) while the entity lane's beans are not there; registration is
 * then skipped. A failure of the catalog never fails a collection cycle: it is logged once per
 * target and kind.
 */
public final class EntityPublisher {

  /** The producer name of these entities. */
  public static final String SOURCE = "integration";

  private static final Logger LOG = LoggerFactory.getLogger(EntityPublisher.class);

  private final @Nullable EntityRegistry registry;
  private final @Nullable EntityAliases aliases;

  public EntityPublisher(@Nullable EntityRegistry registry, @Nullable EntityAliases aliases) {
    this.registry = registry;
    this.aliases = aliases;
  }

  /** The upsert of the instance entity. */
  public static EntityUpsert instance(IntegrationTarget target) {
    return instance(target, null);
  }

  /**
   * The upsert of the instance entity with its replication role tag {@code db_role} (ADR-0011
   * C-323: primary, replica, writer, reader or mixed, the last role the metrics item read; none
   * before the first read).
   */
  public static EntityUpsert instance(IntegrationTarget target, @Nullable String role) {
    TargetSpec spec = target.spec();
    Placement p = target.placement();
    Map<String, String> tags = new LinkedHashMap<>();
    tags.put("db_variant", p.variant().key());
    if (p.awsRegion() != null) {
      tags.put("aws_region", p.awsRegion());
    }
    if (p.clusterIdentifier() != null) {
      tags.put("db_cluster", p.clusterIdentifier());
    }
    if (role != null) {
      tags.put("db_role", role);
    }
    return new EntityUpsert(
        EntityKind.DATABASE, spec.identityKey(), target.name(), null, tags, SOURCE);
  }

  /** The upsert of the cluster entity, or null without a cluster. */
  public static @Nullable EntityUpsert cluster(IntegrationTarget target) {
    TargetSpec spec = target.spec();
    Placement p = target.placement();
    String key = p.clusterIdentityKey(spec.vendor());
    if (key == null) {
      return null;
    }
    Map<String, String> tags = new LinkedHashMap<>();
    tags.put("db_variant", p.variant().key());
    tags.put("aws_region", Objects.requireNonNull(p.awsRegion()));
    tags.put("db_cluster", p.clusterIdentifier());
    return new EntityUpsert(EntityKind.DATABASE, key, p.clusterIdentifier(), null, tags, SOURCE);
  }

  /**
   * Registers (or refreshes) the target's entities, relation and aliases.
   *
   * @return the alias identities registered (for {@link #unregisterAliases} later)
   */
  public List<String> register(IntegrationTarget target) {
    return register(target, null).aliases();
  }

  /**
   * What a registration did.
   *
   * @param aliases the alias identities registered
   * @param clusterId the cluster entity of the instance, or null
   */
  public record Registration(List<String> aliases, @Nullable Long clusterId) {}

  /**
   * Registers (or refreshes) the target's entities with its last replication role ({@link
   * #instance(IntegrationTarget, String)}).
   */
  public Registration register(IntegrationTarget target, @Nullable String role) {
    List<String> added = new ArrayList<>();
    Long clusterEntity = null;
    EntityRegistry r = registry;
    if (r == null) {
      return new Registration(added, null);
    }
    try {
      long instanceId = r.upsert(instance(target, role));
      EntityUpsert cluster = cluster(target);
      if (cluster != null) {
        long clusterId = r.upsert(cluster);
        clusterEntity = clusterId;
        r.relate(instanceId, RelationKind.MEMBER_OF, clusterId, SOURCE);
        EntityAliases a = aliases;
        if (a != null) {
          for (String key :
              target.placement().aliasKeys(target.spec().vendor(), target.spec().port())) {
            a.addAlias(EntityKind.DATABASE, key, clusterId, SOURCE);
            added.add(key);
          }
        }
      }
    } catch (RuntimeException e) {
      LOG.warn(
          "Registering the entities of monitored database {} failed: {}",
          target.id(),
          e.getClass().getSimpleName());
    }
    return new Registration(added, clusterEntity);
  }

  /** Removes aliases this producer added (the endpoints changed or the target was deleted). */
  public void unregisterAliases(List<String> keys) {
    EntityAliases a = aliases;
    if (a == null) {
      return;
    }
    for (String key : keys) {
      try {
        a.removeAlias(EntityKind.DATABASE, key, SOURCE);
      } catch (RuntimeException e) {
        LOG.warn("Removing an endpoint alias failed: {}", e.getClass().getSimpleName());
      }
    }
  }
}
