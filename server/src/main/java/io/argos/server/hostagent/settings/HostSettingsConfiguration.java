/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.settings;

import io.argos.server.audit.AuditService;
import io.argos.server.config.ArgosProperties;
import io.argos.server.entity.EntityCatalog;
import io.argos.server.hostagent.HostAgentAudit;
import io.argos.server.hostagent.HostAgentTracker;
import io.argos.server.hostagent.HostTokenService;
import io.argos.server.storage.postgres.hostagent.HostAgentSettingsRepository;
import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * The remote collection settings of the host agent (docs/27 section 3.3.11, ADR-0011 C-342): the
 * settings service and the 10 s job that stores the settings markers of the hosts' exports.
 */
@Configuration(proxyBeanMethods = false)
public class HostSettingsConfiguration {

  @Bean(destroyMethod = "")
  public HostSettingsService hostSettingsService(
      HostAgentSettingsRepository repository,
      HostTokenService tokens,
      HostAgentTracker tracker,
      EntityCatalog catalog,
      AuditService audit,
      HostAgentAudit agentAudit,
      ArgosProperties properties,
      Clock clock) {
    return new HostSettingsService(
        repository,
        tokens,
        tracker,
        catalog,
        audit,
        agentAudit,
        properties.hostAgent().maxHostsPerToken(),
        clock);
  }

  /** The 10 s job of {@link HostSettingsService#flushReported}. */
  @Bean(destroyMethod = "close")
  public ReportedSettingsJob reportedSettingsJob(HostSettingsService settings) {
    return new ReportedSettingsJob(settings);
  }

  /** Runs {@link HostSettingsService#flushReported} every 10 s and once at stop. */
  public static final class ReportedSettingsJob implements AutoCloseable {
    private final HostSettingsService settings;

    ReportedSettingsJob(HostSettingsService settings) {
      this.settings = settings;
    }

    @Scheduled(fixedRate = 10_000, initialDelay = 10_000)
    public void run() {
      settings.flushReported();
    }

    @Override
    public void close() {
      settings.flushReported();
    }
  }
}
