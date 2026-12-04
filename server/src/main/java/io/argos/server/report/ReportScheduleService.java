/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.report;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.storage.postgres.alert.channel.ChannelRepository;
import io.argos.server.storage.postgres.alert.channel.ChannelRow;
import io.argos.server.storage.postgres.report.ReportRepository;
import io.argos.server.storage.postgres.report.ReportRepository.ScheduleRow;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/**
 * The report schedules (ADR-0010 C-275 (4)): at most {@value #MAX_SCHEDULES}, each with a name, a
 * scope (one application, or every application with an optional environment), a kind, a send time
 * {@code HH:mm} in the display time zone (default 08:00), the weekday of a weekly report (default
 * Monday), 1 to {@value #MAX_CHANNELS} existing notification channels and an enabled switch.
 *
 * <p>Saving a schedule marks the latest due period as done, so a save never sends a past period at
 * once: the first report goes out at the next send time.
 */
@Service
public class ReportScheduleService {

  /** Most schedules (C-275 (4)). */
  public static final int MAX_SCHEDULES = 50;

  /** Most channels of a schedule (C-275 (4)). */
  public static final int MAX_CHANNELS = 10;

  /** Longest name. */
  public static final int MAX_NAME_CHARS = 120;

  /** Longest environment filter (V001 {@code apps.env}). */
  public static final int MAX_ENV_CHARS = 32;

  private final ReportRepository repository;
  private final ReportService reports;
  private final ChannelRepository channels;

  public ReportScheduleService(
      ReportRepository repository, ReportService reports, ChannelRepository channels) {
    this.repository = repository;
    this.reports = reports;
    this.channels = channels;
  }

  /**
   * A schedule as the user sends it.
   *
   * @param name 1 to 120 characters
   * @param appId the application, or null for every application
   * @param env the environment filter of every application, or null
   * @param kind daily or weekly
   * @param sendTime the send time in the display time zone
   * @param weekday the weekday of a weekly report
   * @param channelIds 1 to 10 channels
   * @param enabled whether it sends
   */
  public record Draft(
      String name,
      @Nullable Integer appId,
      @Nullable String env,
      ReportKind kind,
      LocalTime sendTime,
      DayOfWeek weekday,
      List<UUID> channelIds,
      boolean enabled) {

    public Draft {
      channelIds = List.copyOf(channelIds);
    }
  }

  /**
   * A schedule with what its list shows.
   *
   * @param row the stored schedule
   * @param channels its channels (deleted ones marked)
   * @param nextSendAt the next send time, or null while disabled
   * @param lastDelivery the delivery statuses of its last report (status to count)
   */
  public record View(
      ScheduleRow row,
      List<Channel> channels,
      @Nullable Instant nextSendAt,
      Map<String, Long> lastDelivery) {}

  /**
   * A channel of a schedule.
   *
   * @param id the channel
   * @param name its name, or null when it was deleted
   * @param type its type, or null when it was deleted
   * @param available false when the channel was deleted or is disabled (nothing is sent to it)
   */
  public record Channel(UUID id, @Nullable String name, @Nullable String type, boolean available) {}

  /** Every schedule, by name. */
  public List<View> list() {
    Map<UUID, Map<String, Long>> deliveries = repository.lastDeliveryCounts();
    Instant now = reports.now();
    List<View> out = new ArrayList<>();
    for (ScheduleRow row : repository.schedules(MAX_SCHEDULES)) {
      out.add(view(row, now, deliveries.getOrDefault(row.id(), Map.of())));
    }
    return out;
  }

  /** One schedule. */
  public View get(UUID id) {
    ScheduleRow row = find(id);
    Map<String, Long> last = repository.lastDeliveryCounts().getOrDefault(id, Map.of());
    return view(row, reports.now(), last);
  }

  /** The stored schedule {@code id}. */
  public ScheduleRow find(UUID id) {
    return repository.findSchedule(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
  }

  /**
   * Creates a schedule.
   *
   * @throws ApiException 409 {@code invalid_state} ({@code schedules: too_many}) at {@value
   *     #MAX_SCHEDULES} schedules; 400 for an invalid draft
   */
  public View create(Draft draft, UUID user) {
    validate(draft);
    if (repository.countSchedules() >= MAX_SCHEDULES) {
      throw new ApiException(
              ErrorCode.INVALID_STATE, "There are " + MAX_SCHEDULES + " report schedules already")
          .detail("schedules", "too_many");
    }
    UUID id = UUID.randomUUID();
    Instant now = reports.now();
    repository.insertSchedule(id, values(draft, now), user, now);
    return get(id);
  }

  /** Replaces a schedule. */
  public View update(UUID id, Draft draft, UUID user) {
    find(id);
    validate(draft);
    Instant now = reports.now();
    if (!repository.updateSchedule(id, values(draft, now), user, now)) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    return get(id);
  }

  /** Deletes a schedule (its reports stay). */
  public void delete(UUID id) {
    if (!repository.deleteSchedule(id)) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
  }

  /** The deliveries of a schedule, newest first. */
  public List<ReportRepository.DeliveryRow> deliveries(UUID id, int limit) {
    find(id);
    return repository.deliveries(id, limit);
  }

  /** The values to store: the latest due period counts as done. */
  private ReportRepository.ScheduleValues values(Draft d, Instant now) {
    Instant done =
        ReportPeriods.latestDue(d.kind(), d.sendTime(), d.weekday(), now, reports.zone())
            .period()
            .from();
    return new ReportRepository.ScheduleValues(
        d.name(),
        d.appId(),
        d.appId() == null ? d.env() : null,
        d.kind().wire(),
        sendTime(d.sendTime()),
        d.weekday().getValue(),
        d.channelIds(),
        d.enabled(),
        done);
  }

  /**
   * Checks what the stored data must satisfy: the name, the application, the environment filter and
   * that every channel exists.
   *
   * @throws ApiException 400 {@code invalid_request} with one detail per invalid field
   */
  void validate(Draft d) {
    ApiException e = new ApiException(ErrorCode.INVALID_REQUEST, "The schedule is invalid");
    boolean invalid = false;
    String name = d.name() == null ? "" : d.name().strip();
    if (name.isEmpty()) {
      e.detail("name", "required");
      invalid = true;
    } else if (name.length() > MAX_NAME_CHARS) {
      e.detail("name", "too_long");
      invalid = true;
    } else if (name.chars().anyMatch(Character::isISOControl)) {
      e.detail("name", "control_characters");
      invalid = true;
    }
    if (d.appId() != null) {
      if (d.appId() <= 0) {
        e.detail("app_id", "invalid_value");
        invalid = true;
      } else {
        try {
          reports.app(d.appId());
        } catch (ApiException notFound) {
          e.detail("app_id", "not_found");
          invalid = true;
        }
      }
    }
    if (d.env() != null) {
      if (d.appId() != null) {
        e.detail("env", "not_allowed_with_app");
        invalid = true;
      } else if (d.env().isBlank() || d.env().length() > MAX_ENV_CHARS) {
        e.detail("env", "invalid_value");
        invalid = true;
      }
    }
    if (d.channelIds().isEmpty()) {
      e.detail("channel_ids", "required");
      invalid = true;
    } else if (d.channelIds().size() > MAX_CHANNELS) {
      e.detail("channel_ids", "too_many");
      invalid = true;
    } else if (new LinkedHashSet<>(d.channelIds()).size() != d.channelIds().size()) {
      e.detail("channel_ids", "duplicate");
      invalid = true;
    } else {
      Instant now = reports.now();
      for (UUID channel : d.channelIds()) {
        if (channels.find(channel, now).isEmpty()) {
          e.detail("channel_ids", "not_found");
          invalid = true;
          break;
        }
      }
    }
    if (invalid) {
      throw e;
    }
  }

  private View view(ScheduleRow row, Instant now, Map<String, Long> lastDelivery) {
    List<Channel> list = new ArrayList<>(row.channelIds().size());
    for (UUID id : row.channelIds()) {
      Optional<ChannelRow> c = channels.find(id, now);
      list.add(
          c.map(ch -> new Channel(id, ch.name(), ch.type(), ch.enabled()))
              .orElseGet(() -> new Channel(id, null, null, false)));
    }
    Instant next = null;
    if (row.enabled() && !row.appDeleted()) {
      ReportKind kind = ReportKind.of(row.kind()).orElseThrow();
      next =
          ReportPeriods.nextDue(
                  kind,
                  LocalTime.parse(row.sendTime()),
                  DayOfWeek.of(row.weekday()),
                  now,
                  reports.zone())
              .at();
    }
    return new View(row, List.copyOf(list), next, Map.copyOf(lastDelivery));
  }

  /** {@code HH:mm}. */
  static String sendTime(LocalTime time) {
    return String.format(java.util.Locale.ROOT, "%02d:%02d", time.getHour(), time.getMinute());
  }
}
