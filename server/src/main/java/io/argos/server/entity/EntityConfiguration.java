/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.entity;

import io.argos.server.audit.AuditService;
import io.argos.server.auth.AppAccessPolicy;
import io.argos.server.ingest.DictionaryResolver;
import io.argos.server.session.HelloService;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The entity catalog's beans (ADR-0011 C-295 (1)): the one {@link
 * io.argos.server.entity.api.EntityRegistry} and {@link io.argos.server.entity.api.EntityAccess}
 * ({@link EntityCatalog}), the one {@link io.argos.server.entity.api.EntityAliases} ({@link
 * EntityAliasService}), the write-behind, the agent-traffic hooks, the reconcile and the
 * administration. Nothing here touches PostgreSQL before the start step {@link EntityCatalogPhase}.
 */
@Configuration(proxyBeanMethods = false)
public class EntityConfiguration {

  private static Clock clock(ObjectProvider<Clock> clock) {
    return clock.getIfAvailable(Clock::systemUTC);
  }

  /** The meters. */
  @Bean
  public EntityMetrics entityMetrics(ObjectProvider<MeterRegistry> registry) {
    return new EntityMetrics(registry.getIfAvailable());
  }

  /** The catalog: {@code EntityRegistry} and {@code EntityAccess}. */
  @Bean
  public EntityCatalog entityCatalog(
      AppAccessPolicy apps, EntityMetrics metrics, ObjectProvider<Clock> clock) {
    return new EntityCatalog(apps, metrics, clock(clock));
  }

  /** The write-behind (started by {@link EntityCatalogPhase}). */
  @Bean(destroyMethod = "close")
  public EntityWriter entityWriter(
      EntityCatalog catalog, EntityStore store, EntityMetrics metrics) {
    return new EntityWriter(catalog, store, metrics);
  }

  /**
   * The hooks on the agent traffic: connected to the Hello and the dictionary of the collector when
   * the context has them.
   */
  @Bean
  public EntityDiscovery entityDiscovery(
      EntityCatalog catalog,
      EntityMetrics metrics,
      ObjectProvider<Clock> clock,
      ObjectProvider<HelloService> hellos,
      ObjectProvider<DictionaryResolver> dictionary) {
    EntityDiscovery discovery = new EntityDiscovery(catalog, metrics, clock(clock));
    HelloService hello = hellos.getIfAvailable();
    if (hello != null) {
      hello.sessionStartListener(discovery);
    }
    DictionaryResolver resolver = dictionary.getIfAvailable();
    if (resolver != null) {
      resolver.dbTargetListener(discovery);
    }
    return discovery;
  }

  /** The context loads, the reconcile and the clean-up (started by {@link EntityCatalogPhase}). */
  @Bean(destroyMethod = "close")
  public EntitySync entitySync(
      EntityCatalog catalog,
      EntityStore store,
      EntityWriter writer,
      EntityDiscovery discovery,
      ObjectProvider<Clock> clock) {
    EntitySync sync = new EntitySync(catalog, store, writer, discovery, clock(clock));
    discovery.contextStale(sync::requestRefresh);
    return sync;
  }

  /** {@code EntityAliases}. */
  @Bean
  public EntityAliasService entityAliasService(
      EntityCatalog catalog, EntityStore store, EntityWriter writer, ObjectProvider<Clock> clock) {
    return new EntityAliasService(catalog, store, writer, clock(clock));
  }

  /** The administration. */
  @Bean
  public EntityAdministration entityAdministration(
      EntityCatalog catalog,
      EntityStore store,
      EntityWriter writer,
      EntityAliasService aliases,
      AuditService audit,
      EntitySync sync,
      ObjectProvider<Clock> clock) {
    return new EntityAdministration(
        catalog, store, writer, aliases, audit, clock(clock), sync::refreshContext);
  }
}
