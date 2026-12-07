/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.metricstore;

import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.Role;
import io.argos.server.entity.api.EntityAccess;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityUpsert;
import io.argos.server.entity.api.EntityView;
import io.argos.server.entity.api.RelationKind;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/**
 * A small in-memory entity catalog and access policy for the metric store's unit tests (the ENTITY
 * lane implements the real ones; ADR-0011 C-295 (1)). Visibility: a principal named in {@link
 * #allow} sees the listed entities, an administrator every entity.
 */
final class FakeEntities implements EntityRegistry, EntityAccess {

  final Map<Long, EntityView> views = new ConcurrentHashMap<>();
  final Map<String, Set<Long>> allow = new ConcurrentHashMap<>();

  /** Adds an entity with tags. */
  long add(EntityKind kind, String identity, Map<String, String> tags) {
    long id = EntityIds.of(kind, identity);
    Integer instance = null;
    Integer app = null;
    if (kind == EntityKind.INSTANCE) {
      instance = Integer.parseInt(identity.substring("instance:".length()));
      app = Integer.parseInt(tags.getOrDefault("app_id", "1"));
    }
    Map<String, String> t = new LinkedHashMap<>(tags);
    t.remove("app_id");
    views.put(
        id,
        new EntityView(
            id,
            kind,
            identity,
            identity,
            t.get("env"),
            Map.copyOf(t),
            app,
            instance,
            Instant.EPOCH,
            Instant.EPOCH));
    return id;
  }

  static ArgosPrincipal principal(String name, Role role) {
    return new ArgosPrincipal(
        UUID.nameUUIDFromBytes(name.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
        name,
        UUID.randomUUID(),
        role,
        Set.of(),
        false);
  }

  ObjectProvider<EntityRegistry> registryProvider() {
    StaticListableBeanFactory f = new StaticListableBeanFactory();
    f.addBean("registry", this);
    return f.getBeanProvider(EntityRegistry.class);
  }

  ObjectProvider<EntityAccess> accessProvider() {
    StaticListableBeanFactory f = new StaticListableBeanFactory();
    f.addBean("access", this);
    return f.getBeanProvider(EntityAccess.class);
  }

  @Override
  public long upsert(EntityUpsert upsert) {
    return add(upsert.kind(), upsert.identityKey(), upsert.tags());
  }

  @Override
  public void relate(long fromId, RelationKind relation, long toId, String source) {}

  @Override
  public Optional<EntityView> find(long entityId) {
    return Optional.ofNullable(views.get(entityId));
  }

  @Override
  public Map<Long, EntityView> findAll(Collection<Long> entityIds) {
    Map<Long, EntityView> out = new HashMap<>();
    for (Long id : entityIds) {
      EntityView v = views.get(id);
      if (v != null) {
        out.put(id, v);
      }
    }
    return out;
  }

  @Override
  public Set<Long> matching(EntityKind kind, Map<String, List<String>> tagFilters) {
    Set<Long> out = new LinkedHashSet<>();
    for (EntityView v : views.values()) {
      if (kind != null && v.kind() != kind) {
        continue;
      }
      boolean ok = true;
      for (Map.Entry<String, List<String>> f : tagFilters.entrySet()) {
        String value = v.tags().get(f.getKey());
        if (value == null || !f.getValue().contains(value)) {
          ok = false;
          break;
        }
      }
      if (ok) {
        out.add(v.id());
      }
    }
    return out;
  }

  @Override
  public List<Relation> relations(long entityId) {
    return List.of();
  }

  @Override
  public boolean canSee(ArgosPrincipal principal, long entityId) {
    return visible(principal, List.of(entityId)).contains(entityId);
  }

  @Override
  public Set<Long> visible(ArgosPrincipal principal, Collection<Long> entityIds) {
    if (principal.hasRole(Role.ADMIN)) {
      Set<Long> out = new LinkedHashSet<>();
      for (Long id : entityIds) {
        if (views.containsKey(id)) {
          out.add(id);
        }
      }
      return out;
    }
    Set<Long> allowed = allow.getOrDefault(principal.username(), Set.of());
    Set<Long> out = new HashSet<>(entityIds);
    out.retainAll(allowed);
    return out;
  }
}
