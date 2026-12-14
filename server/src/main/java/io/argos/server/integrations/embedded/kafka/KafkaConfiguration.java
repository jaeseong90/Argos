/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.embedded.kafka;

import io.argos.server.config.ArgosProperties;
import io.argos.server.entity.api.EntityAliases;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.integrations.embedded.IntegrationsConfiguration;
import io.argos.server.integrations.embedded.kafka.client.ClientKafkaAdminFactory;
import io.argos.server.integrations.kafka.KafkaAdminFactory;
import io.argos.server.integrations.kafka.KafkaEntities;
import io.argos.server.integrations.kafka.KafkaRunner;
import io.argos.server.metricstore.api.MetricSink;
import java.security.SecureRandom;
import java.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires the Kafka integration (docs/27 section 3.2, ADR-0011 C-335): the Admin client factory, the
 * runner on the entity catalog and the metric store, and the lifecycle that starts it when both
 * {@code argos.integrations.enabled} and {@code argos.integrations.kafka.enabled} are true.
 * Clusters can be managed and tested either way.
 */
@Configuration(proxyBeanMethods = false)
public class KafkaConfiguration {

  private static final Logger LOG = LoggerFactory.getLogger(KafkaConfiguration.class);

  @Bean
  public KafkaAdminFactory kafkaAdminFactory() {
    return new ClientKafkaAdminFactory();
  }

  @Bean(destroyMethod = "close")
  public KafkaRunner kafkaRunner(
      PostgresKafkaSource source,
      KafkaAdminFactory factory,
      Clock clock,
      ObjectProvider<EntityRegistry> entities,
      ObjectProvider<EntityAliases> aliases,
      ObjectProvider<MetricSink> metrics) {
    return new KafkaRunner(
        source,
        factory,
        new KafkaEntities(entities.getIfAvailable(), aliases.getIfAvailable()),
        metrics.getIfAvailable(),
        clock,
        new SecureRandom());
  }

  @Bean
  public SmartLifecycle kafkaRunnerLifecycle(KafkaRunner runner, ArgosProperties properties) {
    boolean enabled =
        properties.integrations().enabled() && properties.integrations().kafka().enabled();
    return new SmartLifecycle() {
      private volatile boolean started;

      @Override
      public void start() {
        started = true;
        if (enabled) {
          runner.start();
        } else {
          LOG.info(
              "Kafka collection is turned off (argos.integrations.enabled or"
                  + " argos.integrations.kafka.enabled is false)");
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
        return IntegrationsConfiguration.PHASE;
      }
    };
  }
}
