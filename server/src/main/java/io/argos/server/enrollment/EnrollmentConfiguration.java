/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.enrollment;

import io.argos.server.admin.token.TokenService;
import io.argos.server.audit.AuditService;
import io.argos.server.config.ArgosProperties;
import io.argos.server.entity.EntityCatalog;
import io.argos.server.hostagent.HostAgentTracker;
import io.argos.server.hostagent.HostTokenService;
import io.argos.server.hostagent.settings.HostSettingsService;
import io.argos.server.secrets.EnvelopeCipher;
import io.argos.server.storage.postgres.enrollment.EnrollmentRepository;
import io.argos.server.web.AgentDownloads;
import io.argos.server.web.HostAgentDownloads;
import java.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * The enrollment codes of the one-command installation (docs/27 section 3.3.14, ADR-0011 C-346):
 * the service, the per-address refusal counter and the jobs that clear the agent token envelopes of
 * ended codes (every minute) and delete codes 90 days after they ended (every 6 hours).
 */
@Configuration(proxyBeanMethods = false)
public class EnrollmentConfiguration {

  @Bean
  public EnrollmentFailureLimiter enrollmentFailureLimiter(Clock clock) {
    return new EnrollmentFailureLimiter(clock);
  }

  @Bean
  public EnrollmentService enrollmentService(
      EnrollmentRepository repository,
      HostTokenService hostTokens,
      HostSettingsService settings,
      HostAgentTracker tracker,
      EntityCatalog catalog,
      TokenService appTokens,
      EnvelopeCipher cipher,
      AuditService audit,
      AgentDownloads agentDownloads,
      HostAgentDownloads hostDownloads,
      ArgosProperties properties,
      EnrollmentFailureLimiter limiter,
      Clock clock) {
    return new EnrollmentService(
        repository,
        hostTokens,
        settings,
        tracker,
        catalog,
        appTokens,
        cipher,
        audit,
        agentDownloads,
        hostDownloads,
        properties,
        limiter,
        clock);
  }

  @Bean
  public EnrollmentJobs enrollmentJobs(EnrollmentService service) {
    return new EnrollmentJobs(service);
  }

  /** The scheduled work of {@link EnrollmentService}. */
  public static final class EnrollmentJobs {

    private static final Logger LOG = LoggerFactory.getLogger(EnrollmentJobs.class);

    private final EnrollmentService service;

    EnrollmentJobs(EnrollmentService service) {
      this.service = service;
    }

    /** Clears the agent token envelopes of codes that are no longer active. */
    @Scheduled(fixedDelayString = "PT60S", initialDelayString = "PT60S")
    public void clearEnded() {
      try {
        service.clearEnded();
      } catch (RuntimeException e) {
        LOG.warn("Clearing ended enrollment codes failed: {}", e.getClass().getSimpleName());
      }
    }

    /** Deletes codes (and their uses) that ended more than 90 days ago. */
    @Scheduled(fixedDelayString = "PT6H", initialDelayString = "PT17M")
    public void deleteEnded() {
      try {
        service.deleteEnded();
      } catch (RuntimeException e) {
        LOG.warn("Deleting ended enrollment codes failed: {}", e.getClass().getSimpleName());
      }
    }
  }
}
