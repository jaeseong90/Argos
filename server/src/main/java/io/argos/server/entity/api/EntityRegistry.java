/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.entity.api;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The entity catalog (ADR-0011 C-288). Implemented by the ENTITY lane; thread-safe; cheap for
 * repeated calls with unchanged data (an in-memory cache in front of PostgreSQL), so producers may
 * call it on every Hello or collection cycle.
 */
public interface EntityRegistry {

  /** Creates or refreshes an entity and returns its id; never throws for a valid upsert. */
  long upsert(EntityUpsert upsert);

  /** Records (or refreshes) a relation; both entities must exist. */
  void relate(long fromId, RelationKind relation, long toId, String source);

  /** One entity. */
  Optional<EntityView> find(long entityId);

  /** Several entities; unknown ids are left out. */
  Map<Long, EntityView> findAll(Collection<Long> entityIds);

  /**
   * The entities (of {@code kind}, or of every kind for null) whose current tags match every
   * filter: a filter maps a tag key to the accepted values (any of). The reserved keys of {@code
   * io.argos.server.metricstore.api.MetricTags#RESERVED} work for every kind that has them (C-288
   * unified tags); {@code team} follows the current team assignments.
   */
  Set<Long> matching(EntityKind kind, Map<String, List<String>> tagFilters);

  /** The relations of an entity in both directions. */
  List<Relation> relations(long entityId);

  /**
   * One stored relation.
   *
   * @param fromId the source entity
   * @param relation the relation
   * @param toId the target entity
   * @param source the producer that recorded it
   */
  record Relation(long fromId, RelationKind relation, long toId, String source) {}
}
