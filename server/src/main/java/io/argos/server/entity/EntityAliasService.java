/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.entity;

import io.argos.server.entity.api.EntityAliases;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * The one {@link EntityAliases} of the server (ADR-0011 C-301): alternative identity keys of an
 * entity, stored in {@code entity_aliases} (V028) and held by the catalog.
 *
 * <ul>
 *   <li>{@link #addAlias} writes synchronously (the catalog's pending changes first, then one
 *       transaction): when an entity already existed under the alias key (a database discovered
 *       from an agent's {@code db_target} before an operator or the integrations runner named it an
 *       alias) it is merged into the target: its relations, team rows and aliases move, it is
 *       deleted. An entity that an operator or the integrations runner registered itself is never
 *       merged away ({@link IllegalStateException}); a discovered one assigned to a team is merged
 *       and its team rows move.
 *   <li>A database alias key is normalised like an identity ({@link DbTargets}); a key equal to the
 *       target's own identity changes nothing. At most {@value EntityCatalog#MAX_ALIASES} aliases
 *       per entity.
 *   <li>{@link #resolve} and {@link #aliases} read memory only.
 * </ul>
 */
public final class EntityAliasService implements EntityAliases {

  private final EntityCatalog catalog;
  private final EntityStore store;
  private final EntityWriter writer;
  private final Clock clock;

  public EntityAliasService(
      EntityCatalog catalog, EntityStore store, EntityWriter writer, Clock clock) {
    this.catalog = Objects.requireNonNull(catalog, "catalog");
    this.store = Objects.requireNonNull(store, "store");
    this.writer = Objects.requireNonNull(writer, "writer");
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  /** Why an alias cannot be added (the administration maps it to its answer). */
  public enum Refusal {
    /** The source is not {@code admin} or {@code integration}. */
    INVALID_SOURCE,
    /** The key is not an identity of the kind. */
    INVALID_KEY,
    /** The target does not exist or is of another kind. */
    UNKNOWN_TARGET,
    /** The target has {@value EntityCatalog#MAX_ALIASES} aliases. */
    TOO_MANY,
    /** An entity of its own (operator or integration registered) has the alias key. */
    CURATED_ENTITY
  }

  /** An alias that cannot be added. */
  public static final class AliasRefusedException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    /** Why. */
    private final Refusal refusal;

    AliasRefusedException(Refusal refusal, String message) {
      super(message);
      this.refusal = refusal;
    }

    /** Why the alias was refused. */
    public Refusal refusal() {
      return refusal;
    }
  }

  /**
   * The normalised form of an alias key of {@code kind}, or empty when it is not one: a database
   * key is {@code vendor://host:port[/SERVICE]} ({@link DbTargets}, loopback refused); other keys
   * are taken as given (1 to 512 characters).
   */
  public static Optional<String> normalize(EntityKind kind, @Nullable String key) {
    if (key == null || key.isBlank() || key.length() > EntityCatalog.MAX_IDENTITY_CHARS) {
      return Optional.empty();
    }
    if (kind == EntityKind.DATABASE) {
      return DbTargets.parse(key, () -> null).map(DbTargets.Target::identityKey);
    }
    if (kind == EntityKind.HOST) {
      return Optional.ofNullable(HostNames.normalize(key));
    }
    return Optional.of(key.strip());
  }

  @Override
  public void addAlias(EntityKind kind, String aliasIdentityKey, long entityId, String source) {
    add(kind, aliasIdentityKey, entityId, source, null);
  }

  /**
   * {@link #addAlias} by an administrator ({@code created_by}).
   *
   * @return the entity merged into the target, or empty
   * @throws AliasRefusedException when the alias cannot be added
   */
  public Optional<Long> add(
      EntityKind kind,
      String aliasIdentityKey,
      long entityId,
      String source,
      @Nullable UUID actor) {
    if (!EntitySources.ADMIN.equals(source) && !EntitySources.INTEGRATION.equals(source)) {
      throw new AliasRefusedException(
          Refusal.INVALID_SOURCE, "alias source must be admin or integration");
    }
    String key =
        normalize(kind, aliasIdentityKey)
            .orElseThrow(
                () ->
                    new AliasRefusedException(
                        Refusal.INVALID_KEY, "not an identity of " + kind.key()));
    if (catalog.kindOf(entityId).filter(k -> k == kind).isEmpty()) {
      throw new AliasRefusedException(Refusal.UNKNOWN_TARGET, "no such entity of that kind");
    }
    long own = EntityIds.of(kind, key);
    if (own == entityId) {
      return Optional.empty();
    }
    Optional<EntityCatalog.AliasTarget> existing = catalog.alias(kind, key);
    if (existing.isPresent() && existing.get().entityId() == entityId) {
      return Optional.empty();
    }
    if (catalog.aliasCount(entityId) >= EntityCatalog.MAX_ALIASES) {
      throw new AliasRefusedException(
          Refusal.TOO_MANY, "at most " + EntityCatalog.MAX_ALIASES + " aliases per entity");
    }
    Long merged = null;
    if (catalog.kindOf(own).isPresent()) {
      if (catalog.registeredEntity(own)) {
        throw new AliasRefusedException(
            Refusal.CURATED_ENTITY,
            "an entity registered by an operator or an integration has that identity");
      }
      merged = own;
    }
    writer.flushNow();
    Instant now = clock.instant();
    store.addAlias(kind, key, entityId, source, merged, actor, now);
    catalog.aliasAdded(kind, key, entityId, source, merged, now);
    return Optional.ofNullable(merged);
  }

  @Override
  public void removeAlias(EntityKind kind, String aliasIdentityKey, String source) {
    Optional<String> key = normalize(kind, aliasIdentityKey);
    if (key.isEmpty()) {
      return;
    }
    if (store.removeAlias(kind, key.get(), source)) {
      catalog.aliasRemoved(kind, key.get());
    }
  }

  @Override
  public long resolve(EntityKind kind, String identityKey) {
    String key = normalize(kind, identityKey).orElse(identityKey);
    return catalog.resolveId(kind, key);
  }

  @Override
  public List<String> aliases(long entityId) {
    return catalog.aliasesOf(entityId).stream().map(EntityCatalog.AliasView::identityKey).toList();
  }
}
