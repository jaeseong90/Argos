/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.entity;

import io.argos.server.bootstrap.PhaseOrder;
import io.argos.server.bootstrap.StartupPhase;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;

/**
 * Loads the entity catalog before the gRPC listener accepts a Hello (ADR-0011 C-295 (1), a step of
 * {@code LISTENERS} right after the bootstrap applications): the application, instance and team
 * rows, then everything V028 holds; then starts the write-behind and the reconcile, whose first run
 * (the one-time backfill of the rows that existed before V028) works in the background.
 *
 * <p>A failed load never stops the start: the catalog starts empty, logs one WARN line and the
 * reconcile loads it again within {@value EntitySync#RECONCILE_MINUTES} minutes (the producers
 * register what they see meanwhile).
 */
@Component
public class EntityCatalogPhase implements StartupPhase, Ordered {

  /** After {@code bootstrap-apps}, before {@code grpc-collector}. */
  static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 20;

  private static final Logger LOG = LoggerFactory.getLogger(EntityCatalogPhase.class);

  private final EntityCatalog catalog;
  private final EntityStore store;
  private final EntityWriter writer;
  private final EntitySync sync;

  public EntityCatalogPhase(
      EntityCatalog catalog, EntityStore store, EntityWriter writer, EntitySync sync) {
    this.catalog = catalog;
    this.store = store;
    this.writer = writer;
    this.sync = sync;
  }

  @Override
  public PhaseOrder order() {
    return PhaseOrder.LISTENERS;
  }

  @Override
  public String name() {
    return "entity-catalog";
  }

  @Override
  public int getOrder() {
    return ORDER;
  }

  @Override
  public void run() {
    try {
      catalog.context(store.loadContext());
      catalog.load(store.loadCatalog());
      Map<?, Integer> counts = catalog.counts();
      LOG.info(
          "Entity catalog loaded: {} entities ({}), {} relations",
          counts.values().stream().mapToInt(Integer::intValue).sum(),
          counts,
          catalog.relationCount());
    } catch (RuntimeException e) {
      LOG.warn(
          "The entity catalog could not be loaded ({}); it starts empty and the reconcile loads it"
              + " again",
          e.getClass().getSimpleName());
    }
    writer.start();
    sync.start();
  }
}
