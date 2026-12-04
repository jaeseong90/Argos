/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.report;

import io.argos.server.config.ArgosProperties;
import io.argos.server.storage.postgres.report.ReportRepository;
import java.time.Clock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The nightly report clean-up ({@link ReportCleanupJob}, ADR-0010 C-275 (3)). */
@Configuration(proxyBeanMethods = false)
public class ReportCleanupConfiguration {

  /**
   * The job, scheduled at {@code argos.ops.report-cleanup.cron} unless {@code
   * argos.ops.report-cleanup.enabled=false}. A context without a clock bean gets the UTC system
   * clock.
   */
  @Bean
  public ReportCleanupJob reportCleanupJob(
      ArgosProperties properties, ReportRepository repository, ObjectProvider<Clock> clock) {
    return new ReportCleanupJob(
        properties, repository::deleteCreatedBefore, clock.getIfAvailable(Clock::systemUTC));
  }
}
