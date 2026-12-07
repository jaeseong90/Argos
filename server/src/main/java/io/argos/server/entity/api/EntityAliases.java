/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.entity.api;

import java.util.List;

/**
 * Alternative identities of an entity (ADR-0011 C-288, C-301): a second host name or IP of the same
 * database server, or an AWS Aurora/RDS cluster endpoint and reader endpoint that stand for the
 * cluster entity. Producers that only know an address (the agent's {@code db_target}) resolve it
 * through {@link #resolve} before registering, so an alias always wins over a new discovered
 * entity. Implemented by the ENTITY lane.
 */
public interface EntityAliases {

  /**
   * Maps an identity key to an existing entity of the same kind ({@code source}: admin,
   * integration).
   */
  void addAlias(EntityKind kind, String aliasIdentityKey, long entityId, String source);

  /** Removes an alias that {@code source} added. */
  void removeAlias(EntityKind kind, String aliasIdentityKey, String source);

  /** The entity an identity resolves to: the alias target, else {@code EntityIds.of(kind, key)}. */
  long resolve(EntityKind kind, String identityKey);

  /** The aliases of an entity (identity keys). */
  List<String> aliases(long entityId);
}
