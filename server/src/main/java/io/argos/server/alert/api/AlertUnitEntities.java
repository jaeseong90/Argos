/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.api;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The entities and owning teams of a {@code metric_query} alert unit (ADR-0011 C-337, docs/27
 * section 3.4): the group-by values name a host, a Kafka cluster, broker or consumer group, a
 * network device or interface or a database, and the teams of those entities receive the unit's
 * notifications and its incident like the teams owning an application. Implemented by the entity
 * catalog; the alert engine works without one (no entities, no teams).
 */
public interface AlertUnitEntities {

  /** Nothing known. */
  Resolved NONE = new Resolved(List.of(), Set.of());

  /**
   * The entities a group names, the most specific ones first, and their teams.
   *
   * @param group the group-by values of the unit (reserved tag keys such as {@code host}, {@code
   *     kafka_cluster}, {@code kafka_broker}, {@code consumer_group}, {@code device}, {@code
   *     interface}, {@code db_instance} and {@code db_entity})
   * @return the entities (at most {@link AlertTransition#MAX_ENTITIES}) and their teams; {@link
   *     #NONE} when the group names nothing known
   */
  Resolved resolve(Map<String, String> group);

  /**
   * What a group names.
   *
   * @param entityIds the entities, most specific first
   * @param teamIds the teams of those entities (assigned, of their applications, of their cluster
   *     or device)
   */
  record Resolved(List<Long> entityIds, Set<UUID> teamIds) {

    public Resolved {
      entityIds = List.copyOf(entityIds);
      teamIds = Set.copyOf(teamIds);
    }
  }
}
