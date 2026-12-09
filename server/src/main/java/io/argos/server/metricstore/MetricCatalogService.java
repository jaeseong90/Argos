/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.metricstore;

import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.Role;
import io.argos.server.entity.api.EntityAccess;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityView;
import io.argos.server.metricstore.ApmMetricCatalog.BaseName;
import io.argos.server.metricstore.ApmMetricCatalog.StoredSeries;
import io.argos.server.metricstore.api.MetricCatalog;
import io.argos.server.metricstore.api.MetricTags;
import io.argos.server.storage.postgres.metricstore.MetricSeriesRepository;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Names, tag keys and tag values for the metric pickers (ADR-0011 C-290; 14 §4.24): the names
 * written through the metric store (PostgreSQL dictionary) and the agents' metrics of the read
 * adapter ({@link ApmMetricCatalog}, entity kind {@code instance}), only of entities the principal
 * may see ({@link EntityAccess}; every entity for a null principal). Every list is sorted and
 * bounded ({@value MetricStoreLimits#MAX_CATALOG_NAMES} names, {@value
 * MetricStoreLimits#MAX_CATALOG_VALUES} values).
 */
@Component
public class MetricCatalogService implements MetricCatalog {

  /** A catalog prefix: the characters of names and label values a picker may type. */
  static final Pattern NAME_PREFIX = Pattern.compile("[a-z0-9_]{0,128}");

  /**
   * Visible entities a list considers at most for a principal who does not see every entity: every
   * entity the catalog can hold (50,000 plus 100,000 network interfaces, ADR-0011 C-307 (13) PD-3),
   * so a principal's entities count however many others exist. Principals who see every entity are
   * not filtered at all.
   */
  static final int MAX_ENTITIES = 150_000;

  private final ObjectProvider<EntityRegistry> entities;
  private final ObjectProvider<EntityAccess> access;
  private final MetricSeriesRepository repository;
  private final ApmMetricCatalog apm;

  public MetricCatalogService(
      ObjectProvider<EntityRegistry> entities,
      ObjectProvider<EntityAccess> access,
      MetricSeriesRepository repository,
      ApmMetricCatalog apm) {
    this.entities = entities;
    this.access = access;
    this.repository = repository;
    this.apm = apm;
  }

  @Override
  public List<MetricName> names(
      String prefix, @Nullable EntityKind kind, int limit, @Nullable ArgosPrincipal principal) {
    String p = prefix == null ? "" : prefix.strip();
    if (!NAME_PREFIX.matcher(p).matches()) {
      throw MetricQueryException.invalid("The name prefix is not valid", "prefix", "invalid");
    }
    int max = Math.max(1, Math.min(MetricStoreLimits.MAX_CATALOG_NAMES, limit));
    Map<String, MetricName> out = new TreeMap<>();
    Collection<Long> visibleEntities = unrestricted(principal) ? null : scoped(principal);
    if (visibleEntities == null || !visibleEntities.isEmpty()) {
      for (MetricSeriesRepository.NameCount n :
          repository.nameCounts(p, kind == null ? null : kind.key(), visibleEntities, max)) {
        out.put(
            n.name(),
            new MetricName(
                n.name(),
                SeriesRegistry.kindOf(n.kind()),
                n.unit(),
                EntityKind.of(n.entityKind()),
                n.series()));
      }
    }
    if (kind == null || kind == EntityKind.INSTANCE) {
      Set<Integer> instances = principal == null ? null : visibleInstances(principal);
      if (instances == null || !instances.isEmpty()) {
        for (BaseName base : apm.snapshot().names().values()) {
          if (!base.name().startsWith(p) || out.containsKey(base.name())) {
            continue;
          }
          long count = 0;
          for (StoredSeries s : base.series()) {
            count += s.countIn(instances);
          }
          if (count > 0) {
            out.put(
                base.name(),
                new MetricName(base.name(), base.kind(), base.unit(), EntityKind.INSTANCE, count));
          }
        }
      }
    }
    return out.values().stream().limit(max).toList();
  }

  @Override
  public List<String> tagKeys(String name, @Nullable ArgosPrincipal principal) {
    checkName(name);
    Set<String> reserved = new TreeSet<>();
    Set<String> labels = new TreeSet<>();
    if (repository.name(name).isPresent()) {
      Collection<Long> ids = entitiesOf(name, principal);
      if (ids.isEmpty()) {
        return List.of();
      }
      labels.addAll(
          repository.labelKeys(
              name, unrestricted(principal) ? null : ids, MetricStoreLimits.MAX_CATALOG_VALUES));
      reserved.addAll(reservedKeys(findAll(ids).values()));
    } else {
      BaseName base = apm.snapshot().names().get(name);
      if (base == null) {
        return List.of();
      }
      Set<Integer> instances = principal == null ? null : visibleInstances(principal);
      Set<Integer> reporting = new HashSet<>();
      for (StoredSeries s : ApmMetricCatalog.visibleSeries(base, instances)) {
        labels.addAll(MetricQueryEngine.adapterLabels(s.stored()).keySet());
        for (int id : s.instances()) {
          if (instances == null || instances.contains(id)) {
            reporting.add(id);
          }
        }
      }
      if (reporting.isEmpty()) {
        return List.of();
      }
      reserved.addAll(reservedKeys(instanceViews(reporting)));
    }
    List<String> out = new ArrayList<>(reserved);
    labels.removeAll(reserved);
    out.addAll(labels);
    return out.stream().limit(MetricStoreLimits.MAX_CATALOG_VALUES).toList();
  }

  @Override
  public List<String> tagValues(
      String name, String key, String prefix, int limit, @Nullable ArgosPrincipal principal) {
    checkName(name);
    if (key == null || !MetricTags.KEY.matcher(key).matches()) {
      throw MetricQueryException.invalid("The tag key is not valid", "key", "invalid");
    }
    String p = prefix == null ? "" : prefix;
    if (p.length() > MetricStoreLimits.MAX_PREFIX_CHARS || PointValidation.hasControl(p)) {
      throw MetricQueryException.invalid("The value prefix is not valid", "prefix", "invalid");
    }
    int max = Math.max(1, Math.min(MetricStoreLimits.MAX_CATALOG_VALUES, limit));
    boolean reservedKey = MetricTags.RESERVED.contains(key);
    Set<String> values = new TreeSet<>();
    if (repository.name(name).isPresent()) {
      Collection<Long> ids = entitiesOf(name, principal);
      if (ids.isEmpty()) {
        return List.of();
      }
      if (reservedKey) {
        for (EntityView v : findAll(ids).values()) {
          addPrefixed(values, MetricQueryEngine.tag(v, key), p);
        }
      } else {
        values.addAll(
            repository.labelValues(name, key, p, unrestricted(principal) ? null : ids, max));
      }
    } else {
      BaseName base = apm.snapshot().names().get(name);
      if (base == null) {
        return List.of();
      }
      Set<Integer> instances = principal == null ? null : visibleInstances(principal);
      Set<Integer> reporting = new HashSet<>();
      for (StoredSeries s : ApmMetricCatalog.visibleSeries(base, instances)) {
        if (reservedKey) {
          for (int id : s.instances()) {
            if (instances == null || instances.contains(id)) {
              reporting.add(id);
            }
          }
        } else {
          addPrefixed(values, MetricQueryEngine.adapterLabels(s.stored()).get(key), p);
        }
      }
      if (reservedKey) {
        for (EntityView v : instanceViews(reporting)) {
          addPrefixed(values, MetricQueryEngine.tag(v, key), p);
        }
      }
    }
    return values.stream().limit(max).toList();
  }

  // --- helpers ---------------------------------------------------------------------------------

  private static void checkName(String name) {
    if (name == null || !MetricTags.NAME.matcher(name).matches()) {
      throw MetricQueryException.invalid("The metric name is not valid", "name", "invalid");
    }
  }

  private static void addPrefixed(Set<String> values, @Nullable String value, String prefix) {
    if (value != null && !value.isEmpty() && value.startsWith(prefix)) {
      values.add(value);
    }
  }

  private static Set<String> reservedKeys(Collection<EntityView> views) {
    Set<String> keys = new TreeSet<>();
    for (EntityView v : views) {
      for (String key : MetricTags.RESERVED) {
        if (!MetricQueryEngine.tag(v, key).isEmpty()) {
          keys.add(key);
        }
      }
    }
    return keys;
  }

  /**
   * The visible entities with series of a stored name: for a principal who sees every entity the
   * first {@value MetricStoreLimits#MAX_QUERY_ENTITIES} (their reserved tags; labels are read
   * without a filter), for another the first that many of its own among all of them.
   */
  private Collection<Long> entitiesOf(String name, @Nullable ArgosPrincipal principal) {
    if (unrestricted(principal)) {
      return repository.entitiesOf(name, MetricStoreLimits.MAX_QUERY_ENTITIES);
    }
    return visible(principal, repository.entitiesOf(name, MAX_ENTITIES)).stream()
        .limit(MetricStoreLimits.MAX_QUERY_ENTITIES)
        .toList();
  }

  /** Whether the lists of {@code principal} need no entity filter (null: an internal caller). */
  private boolean unrestricted(@Nullable ArgosPrincipal principal) {
    if (principal == null) {
      return true;
    }
    EntityAccess a = access.getIfAvailable();
    return a == null ? principal.hasRole(Role.ADMIN) : a.seesAll(principal);
  }

  /** The entities a principal who does not see every entity may see (at most MAX_ENTITIES). */
  private Collection<Long> scoped(ArgosPrincipal principal) {
    EntityAccess a = access.getIfAvailable();
    if (a == null) {
      return Set.of();
    }
    Set<Long> ids = a.visibleIds(principal, MAX_ENTITIES);
    return ids != null ? ids : visible(principal, repository.entities(MAX_ENTITIES));
  }

  private Set<Long> visible(ArgosPrincipal principal, Collection<Long> ids) {
    if (ids.isEmpty()) {
      return Set.of();
    }
    EntityAccess a = access.getIfAvailable();
    if (a == null) {
      return principal.hasRole(Role.ADMIN) ? new LinkedHashSet<>(ids) : Set.of();
    }
    Set<Long> v = a.visible(principal, ids);
    return v == null ? Set.of() : v;
  }

  /** The instance ids the principal may see. */
  private Set<Integer> visibleInstances(ArgosPrincipal principal) {
    EntityRegistry registry = entities.getIfAvailable();
    if (registry == null) {
      return Set.of();
    }
    Set<Long> ids = visible(principal, registry.matching(EntityKind.INSTANCE, Map.of()));
    Set<Integer> out = new HashSet<>();
    for (EntityView v : findAll(ids).values()) {
      if (v.instanceId() != null) {
        out.add(v.instanceId());
      }
    }
    return out;
  }

  private Collection<EntityView> instanceViews(Set<Integer> instanceIds) {
    List<Long> ids = new ArrayList<>();
    for (int id : instanceIds) {
      ids.add(io.argos.server.entity.api.EntityIds.of(EntityKind.INSTANCE, "instance:" + id));
    }
    return findAll(ids).values();
  }

  private Map<Long, EntityView> findAll(Collection<Long> ids) {
    EntityRegistry registry = entities.getIfAvailable();
    if (registry == null || ids.isEmpty()) {
      return Map.of();
    }
    Map<Long, EntityView> found = registry.findAll(ids);
    return found == null ? Map.of() : found;
  }
}
