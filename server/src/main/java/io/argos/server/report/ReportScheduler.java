/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.report;

import io.argos.server.alert.channel.PayloadSender;
import io.argos.server.config.ArgosProperties;
import io.argos.server.report.ReportPeriods.Due;
import io.argos.server.storage.postgres.report.ReportRepository;
import io.argos.server.storage.postgres.report.ReportRepository.ScheduleRow;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Component;

/**
 * Sends the scheduled reports (ADR-0010 C-275 (4)): every minute ({@code argos-reports}) each
 * enabled schedule whose application (if any) still exists is checked:
 *
 * <ol>
 *   <li>its latest due time ({@link ReportPeriods#latestDue}) at or before now;
 *   <li>skipped when that is more than {@link ReportPeriods#CATCH_UP 24 hours} ago (a send missed
 *       while the server was down goes out once if the server runs again within 24 hours, never
 *       later), when its period was claimed already, or within 10 minutes after a failed build;
 *   <li>the period is claimed in PostgreSQL ({@link ReportRepository#claim}: one UPDATE that only
 *       moves forward, so a period is sent once, after a restart and with several server nodes);
 *   <li>the report is built and stored, and delivered to the schedule's channels ({@link
 *       ReportDelivery}). A failed build gives the claim back and is tried again after 10 minutes
 *       (within the 24-hour window).
 * </ol>
 *
 * Deliveries left {@code pending} by a stop of the server are ended as {@code failed} ({@code
 * interrupted}) by the next tick. One INFO line per report sent; failures are one WARN line with
 * the schedule id and the error class.
 */
@Component
public class ReportScheduler implements InitializingBean, DisposableBean {

  private static final Logger LOG = LoggerFactory.getLogger(ReportScheduler.class);

  /** A failed build is tried again after this. */
  static final Duration RETRY_BUILD_AFTER = Duration.ofMinutes(10);

  /** Pending deliveries older than this were interrupted by a stop (retries take under 40 s). */
  static final Duration INTERRUPTED_AFTER = Duration.ofMinutes(5);

  private final ReportRepository repository;
  private final ReportService reports;
  private final ReportDelivery delivery;
  private final Clock clock;
  private final @Nullable String publicUrl;
  private final AtomicBoolean running = new AtomicBoolean();
  private ThreadPoolTaskScheduler scheduler;

  public ReportScheduler(
      ReportRepository repository,
      ReportService reports,
      ReportDelivery delivery,
      ArgosProperties properties,
      Clock clock) {
    this.repository = repository;
    this.reports = reports;
    this.delivery = delivery;
    this.clock = clock;
    this.publicUrl = properties.web() == null ? null : properties.web().publicUrl();
  }

  /** Starts the minute tick (5 seconds after each minute). */
  @Override
  public void afterPropertiesSet() {
    ThreadPoolTaskScheduler s = new ThreadPoolTaskScheduler();
    s.setPoolSize(1);
    s.setThreadNamePrefix("argos-reports-");
    s.setDaemon(true);
    s.setWaitForTasksToCompleteOnShutdown(false);
    s.initialize();
    Instant first = clock.instant().truncatedTo(ChronoUnit.MINUTES).plusSeconds(65);
    // tick() catches and logs every failure; the future carries nothing to check.
    var unused = s.scheduleAtFixedRate(this::scheduledTick, first, Duration.ofMinutes(1));
    scheduler = s;
  }

  @Override
  public void destroy() {
    if (scheduler != null) {
      scheduler.shutdown();
    }
  }

  private void scheduledTick() {
    tick(clock.instant());
  }

  /**
   * One check of every schedule at {@code now} (the minute tick, and tests).
   *
   * @return the reports made by this call
   */
  public List<UUID> tick(Instant now) {
    if (!running.compareAndSet(false, true)) {
      return List.of();
    }
    List<UUID> made = new ArrayList<>();
    try {
      try {
        repository.failInterrupted(now.minus(INTERRUPTED_AFTER), now);
      } catch (RuntimeException e) {
        LOG.warn("Interrupted report deliveries not ended: {}", e.getClass().getSimpleName());
      }
      List<ScheduleRow> schedules;
      try {
        schedules = repository.enabledSchedules();
      } catch (RuntimeException e) {
        LOG.warn("Report schedules not read: {}", e.getClass().getSimpleName());
        return made;
      }
      for (ScheduleRow s : schedules) {
        run(s, now).ifPresent(made::add);
      }
      return made;
    } finally {
      running.set(false);
    }
  }

  /** Runs one schedule if it is due and its period was not claimed yet. */
  Optional<UUID> run(ScheduleRow s, Instant now) {
    Optional<ReportKind> kind = ReportKind.of(s.kind());
    if (kind.isEmpty()) {
      return Optional.empty();
    }
    Due due =
        ReportPeriods.latestDue(
            kind.get(),
            LocalTime.parse(s.sendTime()),
            DayOfWeek.of(s.weekday()),
            now,
            reports.zone());
    if (!shouldRun(s, due, now)) {
      return Optional.empty();
    }
    if (!repository.claim(s.id(), due.period().from(), now)) {
      return Optional.empty();
    }
    ReportService.Stored stored;
    try {
      stored = reports.createScheduled(s, due.period());
      repository.recordRun(s.id(), "ok", stored.row().id(), now);
    } catch (RuntimeException e) {
      try {
        repository.releaseClaim(s.id(), due.period().from(), s.lastPeriodFrom());
        repository.recordRun(s.id(), "build_failed", null, now);
      } catch (RuntimeException ignored) {
        // the claim stays: this period is skipped, the next one is sent
      }
      LOG.warn(
          "Report of schedule {} not built; tried again in {} minutes: {}",
          s.id(),
          RETRY_BUILD_AFTER.toMinutes(),
          e.getClass().getSimpleName());
      return Optional.empty();
    }
    UUID id = stored.row().id();
    delivery.deliver(id, s.id(), s.channelIds(), payload(id, stored.body()));
    LOG.info("Report {} of schedule {} made for {} channels", id, s.id(), s.channelIds().size());
    return Optional.of(id);
  }

  /**
   * Whether a due send of {@code s} should run now: due within {@link ReportPeriods#CATCH_UP}, its
   * period not claimed yet, and not within {@link #RETRY_BUILD_AFTER} of a failed build.
   */
  static boolean shouldRun(ScheduleRow s, Due due, Instant now) {
    if (Duration.between(due.at(), now).compareTo(ReportPeriods.CATCH_UP) > 0) {
      return false;
    }
    if (s.lastPeriodFrom() != null && !s.lastPeriodFrom().isBefore(due.period().from())) {
      return false;
    }
    return !("build_failed".equals(s.lastStatus())
        && s.lastRunAt() != null
        && now.isBefore(s.lastRunAt().plus(RETRY_BUILD_AFTER)));
  }

  /** The three channel formats of a stored report. */
  public PayloadSender.Payload payload(UUID reportId, ReportBody body) {
    String link = link(reportId);
    return new PayloadSender.Payload(
        ReportMessages.webhookJson(reportId, body, link),
        ReportMessages.slackJson(body, link),
        ReportMessages.subject(body),
        ReportMessages.mailText(body, link),
        ReportMessages.mailHtml(body, link));
  }

  /** The report page on this server ({@code argos.web.public-url}), or null without it. */
  @Nullable String link(UUID reportId) {
    if (publicUrl == null || publicUrl.isBlank()) {
      return null;
    }
    String base = publicUrl.strip();
    while (base.endsWith("/")) {
      base = base.substring(0, base.length() - 1);
    }
    return base + "/reports/" + reportId;
  }
}
