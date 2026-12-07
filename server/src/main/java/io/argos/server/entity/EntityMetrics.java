/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.entity;

import io.argos.server.entity.api.EntityKind;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The self metrics of the entity catalog (12 §9.4, ADR-0011 C-295 (1)):
 *
 * <ul>
 *   <li>{@code argos_entity_catalog_entities{kind}}: entities in the catalog;
 *   <li>{@code argos_entity_catalog_relations}: relations;
 *   <li>{@code argos_entity_catalog_pending}: changes waiting for PostgreSQL;
 *   <li>{@code argos_entity_dropped_total{reason}}: what the catalog did not keep ({@code
 *       entity_limit}, {@code relation_limit}, {@code relation_unknown_entity}, {@code
 *       write_backlog}); every first drop of a reason in a minute is one WARN line;
 *   <li>{@code argos_entity_tags_dropped_total{reason}}: producer tags not kept ({@code
 *       invalid_key}, {@code invalid_value}, {@code reserved}, {@code too_many});
 *   <li>{@code argos_entity_write_failures_total}: write-behind batches PostgreSQL refused.
 * </ul>
 */
public final class EntityMetrics {

  private static final Logger LOG = LoggerFactory.getLogger(EntityMetrics.class);

  private static final long WARN_INTERVAL_MS = 60_000;

  private final MeterRegistry registry;
  private final AtomicLong lastWarnMs = new AtomicLong(Long.MIN_VALUE);
  private final AtomicLong lastDrainedRows = new AtomicLong();
  private volatile @Nullable Instant lastDrain;

  /** Meters in {@code registry} (a private registry when null: tests). */
  public EntityMetrics(@Nullable MeterRegistry registry) {
    this.registry = registry == null ? new SimpleMeterRegistry() : registry;
  }

  /** Registers the gauges that read the catalog. */
  void bind(EntityCatalog catalog) {
    for (EntityKind kind : EntityKind.values()) {
      Gauge.builder("argos.entity.catalog.entities", catalog, c -> c.counts().getOrDefault(kind, 0))
          .description("Entities in the catalog (ADR-0011 C-295 (1))")
          .tag("kind", kind.key())
          .register(registry);
    }
    Gauge.builder("argos.entity.catalog.relations", catalog, EntityCatalog::relationCount)
        .description("Relations in the entity catalog")
        .register(registry);
    Gauge.builder("argos.entity.catalog.pending", catalog, EntityCatalog::pendingSize)
        .description("Entity catalog changes waiting for PostgreSQL")
        .register(registry);
  }

  /** Something the catalog did not keep. */
  void dropped(String reason) {
    Counter.builder("argos.entity.dropped")
        .description("Entities, relations and changes the catalog did not keep")
        .tag("reason", reason)
        .register(registry)
        .increment();
    long now = System.currentTimeMillis();
    long last = lastWarnMs.get();
    if ((last == Long.MIN_VALUE || now - last >= WARN_INTERVAL_MS)
        && lastWarnMs.compareAndSet(last, now)) {
      LOG.warn(
          "The entity catalog did not keep an item ({}); limits: {} entities, {} relations"
              + " (argos_entity_dropped_total)",
          reason,
          EntityCatalog.MAX_ENTITIES,
          EntityCatalog.MAX_RELATIONS);
    }
  }

  /** Producer tags not kept. */
  void tagsDropped(EntityTagRules.Dropped why, int count) {
    Counter.builder("argos.entity.tags.dropped")
        .description("Producer tags the entity catalog did not keep")
        .tag("reason", why.name().toLowerCase(Locale.ROOT))
        .register(registry)
        .increment(count);
  }

  /** A write-behind batch failed. */
  void writeFailed() {
    Counter.builder("argos.entity.write.failures")
        .description("Entity catalog write-behind batches PostgreSQL refused")
        .register(registry)
        .increment();
  }

  /** The writer took {@code rows} pending rows at {@code at}. */
  void drained(int rows, Instant at) {
    lastDrainedRows.set(rows);
    lastDrain = at;
  }

  /** Rows of the last drain (tests). */
  long lastDrainedRows() {
    return lastDrainedRows.get();
  }

  /** The count of a dropped reason so far (tests). */
  public double droppedCount(String reason) {
    Counter c = registry.find("argos.entity.dropped").tag("reason", reason).counter();
    return c == null ? 0 : c.count();
  }

  /** The time of the last drain, or null (tests). */
  @Nullable Instant lastDrain() {
    return lastDrain;
  }
}
