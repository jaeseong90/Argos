/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ops.dbm;

import io.argos.server.config.ArgosProperties;
import io.argos.server.storage.postgres.dbm.DbmRecommendationStore;
import java.time.Clock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The nightly clean-up of resolved database recommendations ({@link DbmRecommendationCleanupJob},
 * docs/26 section 2.6, ADR-0011 C-326).
 */
@Configuration(proxyBeanMethods = false)
public class DbmRecommendationCleanupConfiguration {

  /**
   * The job, scheduled at {@code argos.ops.dbm-recommendation-cleanup.cron} unless {@code
   * argos.ops.dbm-recommendation-cleanup.enabled=false}. A context without a clock bean gets the
   * UTC system clock.
   */
  @Bean
  public DbmRecommendationCleanupJob dbmRecommendationCleanupJob(
      ArgosProperties properties, DbmRecommendationStore store, ObjectProvider<Clock> clock) {
    return new DbmRecommendationCleanupJob(
        properties, store::cleanupResolved, clock.getIfAvailable(Clock::systemUTC));
  }
}
