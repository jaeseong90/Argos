/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ops.dbm;

import io.argos.server.config.ArgosProperties;
import io.argos.server.storage.postgres.dbm.DbmRecommendationStore;
import io.argos.server.storage.postgres.ops.DictionaryCleanupRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.scheduling.support.CronTrigger;

/**
 * The nightly clean-up of the stored database recommendations (V043, docs/26 section 2.6, ADR-0011
 * C-326), shaped like the error group clean-up: at {@code
 * argos.ops.dbm-recommendation-cleanup.cron} (Spring cron, server time zone, default {@code 0 20 4
 * * * *}, after the report clean-up at 04:10; {@code
 * argos.ops.dbm-recommendation-cleanup.enabled=false} leaves it unscheduled) it deletes the
 * recommendations resolved more than {@value DbmRecommendationStore#RESOLVED_DAYS} days ago,
 * {@value DbmRecommendationStore#BATCH} rows per statement, and the run markers of databases not
 * evaluated since then that have no recommendation left. Open recommendations are never deleted:
 * the monitor resolves them when it no longer finds them.
 *
 * <p>The job runs on its own thread ({@code argos-dbm-recommendation-cleanup}). One INFO line per
 * run with the count and the duration (no names); a failure is one WARN line with the error class
 * and SQL state, and the next night runs again. Running it on several nodes is harmless.
 */
public final class DbmRecommendationCleanupJob implements InitializingBean, DisposableBean {

  private static final Logger LOG = LoggerFactory.getLogger(DbmRecommendationCleanupJob.class);

  /** Deletes the recommendations resolved before a cutoff. */
  @FunctionalInterface
  public interface Deleter {

    /** Deletes the rows resolved before {@code cutoff}; returns the rows deleted. */
    long cleanupResolved(Instant cutoff);
  }

  /**
   * What one run did.
   *
   * @param cutoff recommendations resolved before this were deleted
   * @param deleted the rows deleted
   * @param durationMs the run's duration
   */
  public record Result(Instant cutoff, long deleted, long durationMs) {}

  private final Deleter deleter;
  private final Clock clock;
  private final String cron;
  private final boolean enabled;
  private final AtomicBoolean running = new AtomicBoolean();
  private ThreadPoolTaskScheduler scheduler;

  /**
   * @param properties the server configuration ({@code argos.ops.dbm-recommendation-cleanup.*})
   * @param deleter the clean-up statement
   * @param clock the clock of the cutoff
   */
  public DbmRecommendationCleanupJob(ArgosProperties properties, Deleter deleter, Clock clock) {
    this.deleter = Objects.requireNonNull(deleter, "deleter");
    this.clock = Objects.requireNonNull(clock, "clock");
    ArgosProperties.Ops.DbmRecommendationCleanup settings =
        properties.ops().dbmRecommendationCleanup();
    this.cron = settings.cron();
    this.enabled = settings.enabled();
  }

  /**
   * The cutoff of a run at {@code now}: {@value DbmRecommendationStore#RESOLVED_DAYS} days back.
   */
  public static Instant cutoff(Instant now) {
    return now.minus(Duration.ofDays(DbmRecommendationStore.RESOLVED_DAYS));
  }

  /**
   * Schedules the job (an invalid cron never reaches a started server: {@code ConfigValidation}
   * refuses the start; here it only leaves the job unscheduled with a WARN line).
   */
  @Override
  public void afterPropertiesSet() {
    if (!enabled) {
      LOG.info(
          "The nightly database recommendation clean-up is off"
              + " (argos.ops.dbm-recommendation-cleanup.enabled=false)");
      return;
    }
    if (cron == null || !CronExpression.isValidExpression(cron)) {
      LOG.warn(
          "The nightly database recommendation clean-up is not scheduled:"
              + " argos.ops.dbm-recommendation-cleanup.cron is invalid");
      return;
    }
    ThreadPoolTaskScheduler s = new ThreadPoolTaskScheduler();
    s.setPoolSize(1);
    s.setThreadNamePrefix("argos-dbm-recommendation-cleanup-");
    s.setDaemon(true);
    s.setWaitForTasksToCompleteOnShutdown(false);
    s.initialize();
    // run() catches and logs every failure; the future carries nothing to check.
    var unused = s.schedule(this::run, new CronTrigger(cron, ZoneId.systemDefault()));
    scheduler = s;
  }

  /** Whether the nightly run is scheduled (tests). */
  public boolean isScheduled() {
    return scheduler != null;
  }

  @Override
  public void destroy() {
    if (scheduler != null) {
      scheduler.shutdown();
    }
  }

  /**
   * One run now, at the clock's time (the cron run, and the "run now" hook for tests).
   *
   * @return what it did; empty when another run was in progress or the run failed (logged)
   */
  public Optional<Result> run() {
    if (!running.compareAndSet(false, true)) {
      LOG.info("The database recommendation clean-up is skipped: a run is in progress");
      return Optional.empty();
    }
    long start = System.nanoTime();
    try {
      Instant cutoff = cutoff(clock.instant());
      long deleted = deleter.cleanupResolved(cutoff);
      long ms = (System.nanoTime() - start) / 1_000_000;
      LOG.info(
          "Database recommendation clean-up: {} recommendations resolved more than {} days ago"
              + " deleted in {} ms",
          deleted,
          DbmRecommendationStore.RESOLVED_DAYS,
          ms);
      return Optional.of(new Result(cutoff, deleted, ms));
    } catch (RuntimeException e) {
      LOG.warn(
          "The database recommendation clean-up failed; it runs again next night: {}{}",
          e.getClass().getSimpleName(),
          DictionaryCleanupRepository.sqlStateSuffix(e));
      return Optional.empty();
    } finally {
      running.set(false);
    }
  }
}
