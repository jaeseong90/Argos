/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent;

import io.argos.server.audit.AuditService;
import io.argos.server.collector.CollectorMetrics;
import io.argos.server.collector.api.CollectorServiceProvider;
import io.argos.server.collector.auth.IpAuthFailureLimiter;
import io.argos.server.config.ArgosProperties;
import io.argos.server.entity.EntityAliasService;
import io.argos.server.entity.EntityCatalog;
import io.argos.server.hostagent.otlp.HostIntake;
import io.argos.server.hostagent.otlp.HostMetricsConverter;
import io.argos.server.hostagent.otlp.HostTokenAuthInterceptor;
import io.argos.server.hostagent.otlp.OtlpMetricsServiceDefinition;
import io.argos.server.metricstore.api.MetricSink;
import io.argos.server.storage.postgres.hostagent.HostAgentRepository;
import io.grpc.ServerInterceptors;
import java.time.Clock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * The host agent on the server (docs/27 section 3.3, ADR-0011 C-336): the OTLP metrics service on
 * the collector port with its own token authentication, the host liveness tracker and its 15 s job.
 */
@Configuration(proxyBeanMethods = false)
public class HostAgentConfiguration {

  @Bean
  public HostEntityResolver hostEntityResolver(
      EntityCatalog catalog, ObjectProvider<EntityAliasService> aliases) {
    return new HostEntityResolver(catalog, aliases.getIfAvailable());
  }

  @Bean
  public HostAgentTracker hostAgentTracker(
      HostAgentRepository repository,
      EntityCatalog catalog,
      ObjectProvider<MetricSink> sink,
      AuditService audit,
      Clock clock) {
    return new HostAgentTracker(repository, catalog, sink.getIfAvailable(), audit, clock);
  }

  @Bean
  public HostIntake hostIntake(
      HostEntityResolver entities,
      HostAgentTracker tracker,
      ObjectProvider<MetricSink> sink,
      CollectorMetrics metrics,
      Clock clock) {
    return new HostIntake(
        entities, new HostMetricsConverter(), tracker, sink.getIfAvailable(), metrics, clock);
  }

  /**
   * The OTLP metrics service for the collector listener: the address failure limiter first (it also
   * puts the caller address into the context), then the host token check.
   */
  @Bean
  public CollectorServiceProvider otlpMetricsService(
      ArgosProperties properties,
      HostIntake intake,
      HostTokenService tokens,
      IpAuthFailureLimiter limiter,
      CollectorMetrics metrics,
      Clock clock) {
    long max = properties.collector().maxMessageBytes();
    return () ->
        ServerInterceptors.interceptForward(
            OtlpMetricsServiceDefinition.of(intake, max),
            limiter,
            new HostTokenAuthInterceptor(tokens, limiter, metrics, clock));
  }

  /** The 15 s job of {@code host_agent_up} and {@code nginx_up}. */
  @Bean
  public HostAgentUpJob hostAgentUpJob(HostAgentTracker tracker) {
    return new HostAgentUpJob(tracker);
  }

  /** Runs {@link HostAgentTracker#tick} every 15 s. */
  public static final class HostAgentUpJob {
    private final HostAgentTracker tracker;

    HostAgentUpJob(HostAgentTracker tracker) {
      this.tracker = tracker;
    }

    @Scheduled(fixedRate = HostAgentTracker.TICK_SECONDS * 1000, initialDelay = 15_000)
    public void run() {
      tracker.tick();
    }
  }
}
