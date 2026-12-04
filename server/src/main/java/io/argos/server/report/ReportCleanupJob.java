/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.report;

import io.argos.server.config.ArgosProperties;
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
 * The nightly report clean-up (ADR-0010 C-275 (3)), shaped like the error group clean-up: at {@code
 * argos.ops.report-cleanup.cron} (Spring cron, server time zone, default {@code 0 10 4 * * *};
 * {@code argos.ops.report-cleanup.enabled=false} leaves it unscheduled) it deletes the reports
 * created more than {@code argos.retention.reports} (365 days) ago; their deliveries go with them.
 * One INFO line per run with the count and the duration; a failure is one WARN line with the error
 * class, and the next night runs again. Running it on several nodes is harmless.
 */
public final class ReportCleanupJob implements InitializingBean, DisposableBean {

  private static final Logger LOG = LoggerFactory.getLogger(ReportCleanupJob.class);

  /** Deletes the reports created before a cutoff. */
  @FunctionalInterface
  public interface Deleter {

    /** Deletes the reports created before {@code cutoff}; returns the rows deleted. */
    long deleteCreatedBefore(Instant cutoff);
  }

  /**
   * What one run did.
   *
   * @param cutoff reports created before this were deleted
   * @param deleted the rows deleted
   * @param durationMs the run's duration
   */
  public record Result(Instant cutoff, long deleted, long durationMs) {}

  private final Deleter deleter;
  private final Clock clock;
  private final Duration retention;
  private final String cron;
  private final boolean enabled;
  private final AtomicBoolean running = new AtomicBoolean();
  private ThreadPoolTaskScheduler scheduler;

  /**
   * @param properties the server configuration ({@code argos.ops.report-cleanup.*}, {@code
   *     argos.retention.reports})
   * @param deleter the clean-up statement
   * @param clock the clock of the cutoff
   */
  public ReportCleanupJob(ArgosProperties properties, Deleter deleter, Clock clock) {
    this.deleter = Objects.requireNonNull(deleter, "deleter");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.retention = properties.retention().reports();
    ArgosProperties.Ops.ReportCleanup settings = properties.ops().reportCleanup();
    this.cron = settings.cron();
    this.enabled = settings.enabled();
  }

  /** Schedules the job (an invalid cron never reaches a started server: ConfigValidation). */
  @Override
  public void afterPropertiesSet() {
    if (!enabled) {
      LOG.info("The nightly report clean-up is off (argos.ops.report-cleanup.enabled=false)");
      return;
    }
    if (cron == null || !CronExpression.isValidExpression(cron)) {
      LOG.warn(
          "The nightly report clean-up is not scheduled: argos.ops.report-cleanup.cron is invalid");
      return;
    }
    ThreadPoolTaskScheduler s = new ThreadPoolTaskScheduler();
    s.setPoolSize(1);
    s.setThreadNamePrefix("argos-report-cleanup-");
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
   * One run now, at the clock's time.
   *
   * @return what it did; empty when another run was in progress or the run failed (logged)
   */
  public Optional<Result> run() {
    if (!running.compareAndSet(false, true)) {
      LOG.info("The report clean-up is skipped: a run is in progress");
      return Optional.empty();
    }
    long start = System.nanoTime();
    try {
      Instant cutoff = clock.instant().minus(retention);
      long deleted = deleter.deleteCreatedBefore(cutoff);
      long ms = (System.nanoTime() - start) / 1_000_000;
      LOG.info(
          "Report clean-up: {} reports older than {} days deleted in {} ms",
          deleted,
          retention.toDays(),
          ms);
      return Optional.of(new Result(cutoff, deleted, ms));
    } catch (RuntimeException e) {
      LOG.warn(
          "The report clean-up failed; it runs again next night: {}{}",
          e.getClass().getSimpleName(),
          DictionaryCleanupRepository.sqlStateSuffix(e));
      return Optional.empty();
    } finally {
      running.set(false);
    }
  }
}
