/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.embedded;

import io.argos.server.config.ArgosProperties;
import io.argos.server.entity.api.EntityAliases;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.integrations.items.ItemCatalog;
import io.argos.server.integrations.jdbc.DriverRegistry;
import io.argos.server.integrations.jdbc.TrustFiles;
import io.argos.server.integrations.runner.ConnectionTester;
import io.argos.server.integrations.runner.EntityPublisher;
import io.argos.server.integrations.runner.IntegrationRunner;
import io.argos.server.integrations.runner.JdbcConnector;
import io.argos.server.integrations.spi.dbm.DbmSink;
import io.argos.server.metricstore.api.MetricSink;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires the portable integrations core into the server (ADR-0011 C-295 (4)): the driver registry of
 * {@code argos.integrations.driver-dir}, the CA bundle files under {@code
 * argos.integrations.work-dir}, the JDBC connector, the connection tester and the runner with the
 * built-in collection items, the entity catalog and the metric store of the other stage 1 lanes
 * (each optional: absent beans skip registration or points), the Database Monitoring core (ADR-0011
 * C-306, optional the same way), and the lifecycle that starts the runner when {@code
 * argos.integrations.enabled} is true.
 */
@Configuration(proxyBeanMethods = false)
public class IntegrationsConfiguration {

  /** Lifecycle phase: after the alert engine (it reads PostgreSQL at the start like the engine). */
  public static final int PHASE = SmartLifecycle.DEFAULT_PHASE - 600;

  private static final Logger LOG = LoggerFactory.getLogger(IntegrationsConfiguration.class);

  @Bean(destroyMethod = "close")
  public DriverRegistry integrationDriverRegistry(ArgosProperties properties, Clock clock) {
    return new DriverRegistry(
        Path.of(properties.integrations().driverDir()),
        clock,
        IntegrationsConfiguration.class.getClassLoader());
  }

  @Bean
  public TrustFiles integrationTrustFiles(ArgosProperties properties) {
    return new TrustFiles(Path.of(properties.integrations().workDir()));
  }

  @Bean
  public JdbcConnector integrationConnector(DriverRegistry drivers, TrustFiles trust, Clock clock) {
    return new JdbcConnector(drivers, trust, clock);
  }

  @Bean
  public ConnectionTester integrationConnectionTester(JdbcConnector connector, Clock clock) {
    return new ConnectionTester(connector, clock);
  }

  @Bean(destroyMethod = "close")
  public IntegrationRunner integrationRunner(
      PostgresTargetSource source,
      JdbcConnector connector,
      Clock clock,
      ObjectProvider<EntityRegistry> entities,
      ObjectProvider<EntityAliases> aliases,
      ObjectProvider<MetricSink> metrics,
      ObjectProvider<DbmSink> dbm) {
    EntityRegistry registry = entities.getIfAvailable();
    MetricSink sink = metrics.getIfAvailable();
    if (registry == null || sink == null) {
      LOG.info(
          "Integrations runner without {}{}: those parts are skipped",
          registry == null ? "the entity catalog" : "",
          sink == null ? (registry == null ? " and the metric store" : "the metric store") : "");
    }
    return new IntegrationRunner(
        source,
        connector,
        ItemCatalog.builtIn(),
        clock,
        new EntityPublisher(registry, aliases.getIfAvailable()),
        sink,
        dbm.getIfAvailable(() -> DbmSink.NOOP),
        new SecureRandom());
  }

  @Bean
  public SmartLifecycle integrationRunnerLifecycle(
      IntegrationRunner runner, ArgosProperties properties) {
    boolean enabled = properties.integrations().enabled();
    return new SmartLifecycle() {
      private volatile boolean started;

      @Override
      public void start() {
        started = true;
        try {
          runner.reload();
        } catch (RuntimeException e) {
          LOG.warn("Reading the monitored databases failed: {}", e.getClass().getSimpleName());
        }
        if (enabled) {
          runner.start();
        } else {
          LOG.info("Integrations runner is turned off (argos.integrations.enabled=false)");
        }
      }

      @Override
      public void stop() {
        started = false;
        runner.close();
      }

      @Override
      public boolean isRunning() {
        return started;
      }

      @Override
      public int getPhase() {
        return PHASE;
      }
    };
  }
}
