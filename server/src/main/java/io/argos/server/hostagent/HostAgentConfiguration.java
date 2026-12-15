/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent;

import io.argos.server.api.error.ApiException;
import io.argos.server.audit.AgentAuditEvents;
import io.argos.server.audit.AsyncAuditDispatcher;
import io.argos.server.audit.AuditService;
import io.argos.server.collector.CollectorMetrics;
import io.argos.server.collector.api.CollectorServiceProvider;
import io.argos.server.config.ArgosProperties;
import io.argos.server.entity.EntityAdministration;
import io.argos.server.entity.EntityAliasService;
import io.argos.server.entity.EntityCatalog;
import io.argos.server.hostagent.logs.NginxLogMetrics;
import io.argos.server.hostagent.otlp.HostAuthFailures;
import io.argos.server.hostagent.otlp.HostIntake;
import io.argos.server.hostagent.otlp.HostLogIntake;
import io.argos.server.hostagent.otlp.HostMetricsConverter;
import io.argos.server.hostagent.otlp.HostTokenAuthInterceptor;
import io.argos.server.hostagent.otlp.OtlpLogsServiceDefinition;
import io.argos.server.hostagent.otlp.OtlpMetricsServiceDefinition;
import io.argos.server.hostagent.settings.HostSettingsService;
import io.argos.server.logs.api.LogIntake;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.metricstore.api.MetricSink;
import io.argos.server.privacy.settings.PrivacySettingsService;
import io.argos.server.session.api.IpMode;
import io.argos.server.storage.postgres.hostagent.HostAgentRepository;
import io.argos.server.storage.postgres.hostagent.HostTokenRepository;
import io.grpc.ServerInterceptors;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * The host agent on the server (docs/27 section 3.3, ADR-0011 C-336, C-339, C-340, C-341): the OTLP
 * metrics and logs services on the collector port with their own token authentication and
 * authentication failure accounting, the host tracker (bindings, liveness, the token's teams) and
 * its 15 s job, the nginx log metrics and their 10 s job.
 */
@Configuration(proxyBeanMethods = false)
public class HostAgentConfiguration {

  private static final Logger LOG = LoggerFactory.getLogger(HostAgentConfiguration.class);

  @Bean
  public HostEntityResolver hostEntityResolver(
      EntityCatalog catalog, ObjectProvider<EntityAliasService> aliases) {
    return new HostEntityResolver(catalog, aliases.getIfAvailable());
  }

  /** The hourly audit records of the intake (refused bindings, revoked or expired tokens). */
  @Bean
  public HostAgentAudit hostAgentAudit(
      ObjectProvider<AsyncAuditDispatcher> dispatcher, Clock clock) {
    return new HostAgentAudit(dispatcher.getIfAvailable(), clock);
  }

  @Bean(initMethod = "start", destroyMethod = "close")
  public HostAgentTracker hostAgentTracker(
      ArgosProperties properties,
      HostAgentRepository repository,
      HostTokenRepository tokens,
      EntityCatalog catalog,
      ObjectProvider<EntityAdministration> administration,
      ObjectProvider<MetricSink> sink,
      ObjectProvider<HostSettingsService> settings,
      AuditService audit,
      Clock clock) {
    return new HostAgentTracker(
        repository,
        catalog,
        sink.getIfAvailable(),
        audit,
        tokenTeams(tokens, administration),
        settingsMarkers(settings),
        properties.hostAgent(),
        clock);
  }

  /**
   * Hands the settings markers of the hosts' exports (ADR-0011 C-342) to the settings service,
   * which keeps them in memory and writes the changed ones to {@code host_agent_sync.reported_*}
   * (V052) every 10 s: one writer of those columns. Called on the tracker's writer thread, only for
   * markers that changed.
   */
  static HostAgentTracker.SettingsListener settingsMarkers(
      ObjectProvider<HostSettingsService> settings) {
    return rows -> {
      HostSettingsService service = settings.getIfAvailable();
      if (service == null) {
        return;
      }
      for (HostAgentTracker.ReportedSettings r : rows) {
        service.observeReported(
            r.entityId(), r.hostName(), Integer.toString(r.version()), r.mode());
      }
    };
  }

  /** The ClickHouse writer of the host agent's top processes ({@code host_processes}, CH V012). */
  @Bean(initMethod = "start", destroyMethod = "close")
  public HostProcessWriter hostProcessWriter(ArgosProperties properties, MeterRegistry meters) {
    return new HostProcessWriter(properties.clickhouse(), meters);
  }

  /**
   * Gives a newly bound host its token's teams (ADR-0011 C-341 (1)), added to the teams it has; on
   * the tracker's writer thread.
   */
  static HostAgentTracker.BindingListener tokenTeams(
      HostTokenRepository tokens, ObjectProvider<EntityAdministration> administration) {
    return (entityId, tokenId) -> {
      Set<UUID> teams = tokens.teams(tokenId);
      EntityAdministration admin = administration.getIfAvailable();
      if (teams.isEmpty() || admin == null) {
        return;
      }
      Set<UUID> next = new LinkedHashSet<>(admin.deviceTeamIds(entityId));
      if (next.addAll(teams)) {
        try {
          admin.replaceDeviceTeams(entityId, next, null);
        } catch (ApiException e) {
          // A team deleted meanwhile: the others are given at the next binding or by hand.
          LOG.info("A team of a host token no longer exists; the host keeps its teams");
        }
      }
    };
  }

  @Bean
  public HostIntake hostIntake(
      ArgosProperties properties,
      HostEntityResolver entities,
      HostAgentTracker tracker,
      ObjectProvider<MetricSink> sink,
      ObjectProvider<HostProcessWriter> processes,
      CollectorMetrics metrics,
      HostAgentAudit audit,
      Clock clock) {
    return new HostIntake(
        entities,
        new HostMetricsConverter(),
        tracker,
        sink.getIfAvailable(),
        processes.getIfAvailable(),
        metrics,
        audit,
        properties.hostAgent(),
        clock);
  }

  /**
   * Authentication failures of the OTLP service, apart from the Java agent collector's address
   * limiter (ADR-0011 C-339 (1)): same thresholds ({@code argos.collector.auth-fail.*}).
   */
  @Bean
  public HostAuthFailures hostAuthFailures(
      ArgosProperties properties,
      CollectorMetrics metrics,
      HostAgentAudit audit,
      ObjectProvider<AgentAuditEvents> events,
      Clock clock) {
    ArgosProperties.Collector.AuthFail authFail = properties.collector().authFail();
    return new HostAuthFailures(
        authFail.perIpPerMinute(),
        Duration.ofMinutes(authFail.blockMinutes()),
        clock,
        metrics,
        audit,
        events::getIfUnique);
  }

  /**
   * The OTLP metrics service for the collector listener: the OTLP-only address failure limiter
   * first (it also puts the caller address into the context), then the host token check.
   */
  @Bean
  public CollectorServiceProvider otlpMetricsService(
      ArgosProperties properties,
      HostIntake intake,
      HostTokenService tokens,
      HostAuthFailures failures,
      CollectorMetrics metrics,
      Clock clock) {
    long max = properties.collector().maxMessageBytes();
    return () ->
        ServerInterceptors.interceptForward(
            OtlpMetricsServiceDefinition.of(intake, max),
            failures,
            new HostTokenAuthInterceptor(tokens, failures, metrics, clock));
  }

  /** The log-based nginx metrics (ADR-0011 C-340). */
  @Bean
  public NginxLogMetrics nginxLogMetrics() {
    return new NginxLogMetrics();
  }

  /** The OTLP logs intake (ADR-0011 C-340). */
  @Bean
  public HostLogIntake hostLogIntake(
      ArgosProperties properties,
      HostEntityResolver entities,
      HostAgentTracker tracker,
      LogIntake logs,
      NginxLogMetrics nginx,
      CollectorMetrics metrics,
      HostAgentAudit audit,
      ObjectProvider<PrivacySettingsService> privacy,
      Clock clock) {
    return new HostLogIntake(
        entities,
        tracker,
        logs,
        nginx,
        metrics,
        audit,
        ipMode(privacy, clock),
        properties.hostAgent(),
        clock);
  }

  /**
   * The server's default IP mode (16 section 6), read at most once a minute; {@code off} until the
   * setting can be read (the privacy-safe side).
   */
  static Supplier<IpMode> ipMode(ObjectProvider<PrivacySettingsService> privacy, Clock clock) {
    return new Supplier<>() {
      private volatile IpMode mode = IpMode.OFF;
      private volatile long readAtMs = Long.MIN_VALUE;

      @Override
      public IpMode get() {
        long now = clock.millis();
        if (readAtMs != Long.MIN_VALUE && now - readAtMs < 60_000) {
          return mode;
        }
        readAtMs = now;
        PrivacySettingsService service = privacy.getIfAvailable();
        if (service != null) {
          try {
            mode = IpMode.fromStoredName(service.defaultIpMode().mode());
          } catch (RuntimeException e) {
            LOG.debug("Reading the IP mode failed: {}", e.getClass().getName());
          }
        }
        return mode;
      }
    };
  }

  /**
   * The OTLP logs service for the collector listener, intercepted like {@link #otlpMetricsService}.
   */
  @Bean
  public CollectorServiceProvider otlpLogsService(
      ArgosProperties properties,
      HostLogIntake intake,
      HostTokenService tokens,
      HostAuthFailures failures,
      CollectorMetrics metrics,
      Clock clock) {
    long max = properties.collector().maxMessageBytes();
    return () ->
        ServerInterceptors.interceptForward(
            OtlpLogsServiceDefinition.of(intake, max),
            failures,
            new HostTokenAuthInterceptor(tokens, failures, metrics, clock));
  }

  /** The 10 s job writing the closed nginx log metric buckets. */
  @Bean(destroyMethod = "close")
  public NginxLogMetricsJob nginxLogMetricsJob(
      NginxLogMetrics nginx, ObjectProvider<MetricSink> sink, Clock clock) {
    return new NginxLogMetricsJob(nginx, sink, clock);
  }

  /** Writes the closed buckets of {@link NginxLogMetrics} every 10 s, the open ones at stop. */
  public static final class NginxLogMetricsJob implements AutoCloseable {
    private final NginxLogMetrics nginx;
    private final ObjectProvider<MetricSink> sink;
    private final Clock clock;

    NginxLogMetricsJob(NginxLogMetrics nginx, ObjectProvider<MetricSink> sink, Clock clock) {
      this.nginx = nginx;
      this.sink = sink;
      this.clock = clock;
    }

    @Scheduled(fixedRate = 10_000, initialDelay = 10_000)
    public void run() {
      write(nginx.drain(clock.millis()));
    }

    @Override
    public void close() {
      write(nginx.drainAll());
    }

    private void write(List<MetricPoint> points) {
      MetricSink s = sink.getIfAvailable();
      if (s != null && !points.isEmpty()) {
        s.write(points);
      }
    }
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
