/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.report;

import io.argos.server.alert.channel.ChannelVault;
import io.argos.server.alert.channel.DeliveryException;
import io.argos.server.alert.channel.DestinationBlockedException;
import io.argos.server.alert.channel.NotificationChannel;
import io.argos.server.alert.channel.Notifier;
import io.argos.server.alert.channel.PayloadSender;
import io.argos.server.config.ArgosProperties;
import io.argos.server.config.TestingHooks;
import io.argos.server.secrets.SecretUnavailableException;
import io.argos.server.storage.postgres.alert.channel.ChannelRepository;
import io.argos.server.storage.postgres.alert.channel.ChannelRow;
import io.argos.server.storage.postgres.report.ReportRepository;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Sends a scheduled report to its channels (ADR-0010 C-275 (4)) with the alert notifier's rules:
 * the channel's payload format through {@link PayloadSender} (destination validation, pinning,
 * signing, SMTP policy), and after a failed attempt 3 retries after 1 s, 5 s and 30 s (a
 * development build may shorten them with {@code argos.testing.notify-retry-delays}, as for
 * alerts). Each channel has one {@code report_deliveries} row, updated by every attempt with the
 * status code and an error code (never a response body). A deleted or disabled channel is {@code
 * dropped}. The work runs on {@code argos-report-send} (2 threads, at most {@value #MAX_PENDING}
 * pending deliveries); report deliveries do not change the alert channel health (its failing state
 * and self alert stay about alert notifications).
 *
 * <p>Log lines name the report, the channel id and an error code only.
 */
@Component
public class ReportDelivery {

  private static final Logger LOG = LoggerFactory.getLogger(ReportDelivery.class);

  /** Threads of {@code argos-report-send}. */
  static final int THREADS = 2;

  /** Deliveries waiting or running at most (50 schedules × 10 channels, twice). */
  static final int MAX_PENDING = 1_000;

  private final ReportRepository repository;
  private final ChannelRepository channels;
  private final ChannelVault vault;
  private final PayloadSender sender;
  private final Clock clock;
  private final List<Duration> retryDelays;
  private final ScheduledThreadPoolExecutor executor;
  private final AtomicInteger pending = new AtomicInteger();

  public ReportDelivery(
      ReportRepository repository,
      ChannelRepository channels,
      ChannelVault vault,
      PayloadSender sender,
      Clock clock,
      TestingHooks hooks) {
    this.repository = repository;
    this.channels = channels;
    this.vault = vault;
    this.sender = sender;
    this.clock = clock;
    List<Duration> configured =
        hooks.active().map(ArgosProperties.Testing::notifyRetryDelays).orElse(List.of());
    this.retryDelays =
        configured.size() == Notifier.RETRY_DELAYS.size()
            ? List.copyOf(configured)
            : Notifier.RETRY_DELAYS;
    AtomicInteger n = new AtomicInteger();
    this.executor =
        new ScheduledThreadPoolExecutor(
            THREADS,
            task -> {
              Thread t = new Thread(task, "argos-report-send-" + n.incrementAndGet());
              t.setDaemon(true);
              return t;
            });
    executor.setRemoveOnCancelPolicy(true);
    executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
  }

  /**
   * Starts one delivery per channel of a stored report.
   *
   * @return the delivery ids, in channel order
   */
  public List<UUID> deliver(
      UUID reportId,
      @Nullable UUID scheduleId,
      List<UUID> channelIds,
      PayloadSender.Payload payload) {
    Instant now = clock.instant();
    List<UUID> out = new ArrayList<>(channelIds.size());
    for (UUID channel : channelIds) {
      UUID id = UUID.randomUUID();
      try {
        repository.insertDelivery(id, reportId, scheduleId, channel, now);
      } catch (RuntimeException e) {
        LOG.warn(
            "Report {} delivery to channel {} not recorded: {}",
            reportId,
            channel,
            e.getClass().getSimpleName());
        continue;
      }
      out.add(id);
      if (pending.incrementAndGet() > MAX_PENDING) {
        pending.decrementAndGet();
        record(id, 0, "dropped", null, "queue_full");
        continue;
      }
      Attempt first = new Attempt(id, reportId, channel, payload, 1);
      try {
        executor.execute(() -> attempt(first));
      } catch (RuntimeException e) {
        pending.decrementAndGet();
        record(id, 0, "dropped", null, "queue_full");
      }
    }
    return out;
  }

  /** Deliveries waiting or running now. */
  public int pending() {
    return pending.get();
  }

  /** The retry delays in use. */
  public List<Duration> retryDelays() {
    return retryDelays;
  }

  @PreDestroy
  void shutdown() {
    executor.shutdownNow();
    try {
      executor.awaitTermination(2, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private void attempt(Attempt a) {
    boolean rescheduled = false;
    try {
      Instant now = clock.instant();
      Optional<ChannelRow> row = channels.find(a.channelId(), now);
      if (row.isEmpty()) {
        record(a.deliveryId(), a.attempt() - 1, "dropped", null, "channel_deleted");
        return;
      }
      if (!row.get().enabled()) {
        record(a.deliveryId(), a.attempt() - 1, "dropped", null, "channel_disabled");
        return;
      }
      Integer status = null;
      String error;
      try {
        NotificationChannel.OpenChannel open = vault.open(row.get(), now);
        NotificationChannel.Outcome outcome = sender.send(open, a.payload());
        record(a.deliveryId(), a.attempt(), "sent", outcome.statusCode(), null);
        return;
      } catch (DeliveryException e) {
        error = e.code();
        status = e.statusCode();
      } catch (DestinationBlockedException e) {
        error = "destination_blocked";
      } catch (SecretUnavailableException e) {
        error = "secret_unavailable";
      } catch (RuntimeException e) {
        error = "internal_error";
      }
      if (a.attempt() <= retryDelays.size()) {
        record(a.deliveryId(), a.attempt(), "pending", status, error);
        Attempt next =
            new Attempt(a.deliveryId(), a.reportId(), a.channelId(), a.payload(), a.attempt() + 1);
        Duration wait = retryDelays.get(a.attempt() - 1);
        ScheduledFuture<?> unused =
            executor.schedule(() -> attempt(next), wait.toMillis(), TimeUnit.MILLISECONDS);
        rescheduled = true;
        return;
      }
      record(a.deliveryId(), a.attempt(), "failed", status, error);
      LOG.warn(
          "Report {} delivery to channel {} ({}) failed after {} attempts: {}",
          a.reportId(),
          a.channelId(),
          row.get().type(),
          a.attempt(),
          error);
    } catch (RuntimeException e) {
      LOG.warn(
          "Report {} delivery to channel {} could not be recorded: {}",
          a.reportId(),
          a.channelId(),
          e.getClass().getSimpleName());
    } finally {
      if (!rescheduled) {
        pending.decrementAndGet();
      }
    }
  }

  private void record(
      UUID id, int attempt, String status, @Nullable Integer code, @Nullable String error) {
    try {
      repository.recordAttempt(id, attempt, status, code, error, clock.instant());
    } catch (RuntimeException e) {
      LOG.warn("Report delivery {} not recorded: {}", id, e.getClass().getSimpleName());
    }
  }

  /** One attempt of a delivery. */
  private record Attempt(
      UUID deliveryId, UUID reportId, UUID channelId, PayloadSender.Payload payload, int attempt) {}
}
