/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.reports;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.argos.server.report.ReportBody;
import io.argos.server.report.ReportPeriods;
import io.argos.server.report.ReportScheduleService;
import io.argos.server.storage.postgres.report.ReportRepository;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/** The request and response bodies of {@code /api/v1/reports} (14 §4.19, ADR-0010 C-275). */
public final class ReportDtos {

  private ReportDtos() {}

  /**
   * A report in the list.
   *
   * @param reportId the report (UUIDv4)
   * @param kind {@code daily} or {@code weekly}
   * @param appId the application, or null for all applications
   * @param appName the application's name, or null
   * @param env the application's environment, or the all-applications filter, or null
   * @param periodFrom period start (UTC)
   * @param periodTo period end (exclusive)
   * @param timezone the time zone the days are counted in
   * @param firstDay the first local day
   * @param lastDay the last local day (inclusive)
   * @param createdAt creation time
   * @param createdByName the user of an on-demand report, or null for a scheduled one
   * @param scheduleId the schedule that made it, or null
   * @param scheduleName that schedule's name, or null
   */
  @Schema(name = "ReportSummary")
  public record Summary(
      @JsonProperty("report_id") String reportId,
      @Schema(allowableValues = {"daily", "weekly"}) String kind,
      @JsonProperty("app_id") @Nullable Integer appId,
      @JsonProperty("app_name") @ArgosUntrusted @Nullable String appName,
      @ArgosUntrusted @Nullable String env,
      @JsonProperty("period_from") Instant periodFrom,
      @JsonProperty("period_to") Instant periodTo,
      String timezone,
      @JsonProperty("first_day") String firstDay,
      @JsonProperty("last_day") String lastDay,
      @JsonProperty("created_at") Instant createdAt,
      @JsonProperty("created_by_name") @ArgosUntrusted @Nullable String createdByName,
      @JsonProperty("schedule_id") @Nullable String scheduleId,
      @JsonProperty("schedule_name") @ArgosUntrusted @Nullable String scheduleName) {

    static Summary of(ReportRepository.ReportRow r) {
      ZoneId zone;
      try {
        zone = ZoneId.of(r.timezone());
      } catch (DateTimeException e) {
        zone = ZoneOffset.UTC;
      }
      ReportPeriods.Period p = new ReportPeriods.Period(r.periodFrom(), r.periodTo());
      return new Summary(
          r.id().toString(),
          r.kind(),
          r.appId(),
          r.appName(),
          r.env(),
          r.periodFrom(),
          r.periodTo(),
          r.timezone(),
          ReportPeriods.firstDay(p, zone).toString(),
          ReportPeriods.lastDay(p, zone).toString(),
          r.createdAt(),
          r.createdByName(),
          r.scheduleId() == null ? null : r.scheduleId().toString(),
          r.scheduleName());
    }
  }

  /**
   * One report: its list fields, its snapshot and, for a scheduled report, its deliveries.
   *
   * @param summary the list fields
   * @param body the snapshot (as made, never recomputed)
   * @param deliveries the deliveries of a scheduled report, oldest first (empty on demand)
   */
  @Schema(name = "Report")
  public record Report(Summary summary, ReportBody body, List<Delivery> deliveries) {}

  /**
   * The body of {@code POST /reports}.
   *
   * @param appId the application; absent or null for all applications
   * @param env the environment filter of all applications (not with {@code app_id})
   * @param kind {@code daily} or {@code weekly}
   * @param day a day of the period ({@code yyyy-MM-dd}, any day of a week); absent for the last
   *     complete period
   */
  @Schema(name = "ReportCreateRequest")
  public record CreateRequest(
      @JsonProperty("app_id") @Nullable Integer appId,
      @Nullable String env,
      @Schema(
              requiredMode = Schema.RequiredMode.REQUIRED,
              allowableValues = {"daily", "weekly"})
          String kind,
      @Schema(format = "date") @Nullable String day) {}

  /**
   * A channel of a schedule.
   *
   * @param channelId the channel
   * @param name its name, or null when it was deleted
   * @param type {@code email}, {@code slack} or {@code webhook}, or null when it was deleted
   * @param available false when the channel was deleted or is disabled (nothing is sent to it)
   */
  @Schema(name = "ReportScheduleChannel")
  public record ScheduleChannel(
      @JsonProperty("channel_id") String channelId,
      @ArgosUntrusted @Nullable String name,
      @Nullable String type,
      boolean available) {}

  /**
   * A report schedule.
   *
   * @param scheduleId the schedule (UUIDv4)
   * @param name its name (user content)
   * @param appId the application, or null for all applications
   * @param appName the application's name, or null
   * @param appDeleted the application was deleted: the schedule no longer sends
   * @param env the all-applications environment filter, or null
   * @param kind {@code daily} or {@code weekly}
   * @param sendTime {@code HH:mm} in {@code timezone}
   * @param weekday ISO day of week of a weekly send (1 = Monday)
   * @param timezone the display time zone ({@code argos.server.timezone})
   * @param channels its channels
   * @param enabled whether it sends
   * @param nextSendAt the next send time, or null while disabled
   * @param lastRunAt the last run, or null
   * @param lastStatus {@code ok} or {@code build_failed}, or null
   * @param lastReportId the last report, or null
   * @param lastDelivery the delivery statuses of the last report (status to count)
   * @param updatedAt the last change
   * @param updatedByName the user of the last change, or null
   */
  @Schema(name = "ReportSchedule")
  public record Schedule(
      @JsonProperty("schedule_id") String scheduleId,
      @ArgosUntrusted String name,
      @JsonProperty("app_id") @Nullable Integer appId,
      @JsonProperty("app_name") @ArgosUntrusted @Nullable String appName,
      @JsonProperty("app_deleted") boolean appDeleted,
      @ArgosUntrusted @Nullable String env,
      @Schema(allowableValues = {"daily", "weekly"}) String kind,
      @JsonProperty("send_time") String sendTime,
      int weekday,
      String timezone,
      List<ScheduleChannel> channels,
      boolean enabled,
      @JsonProperty("next_send_at") @Nullable Instant nextSendAt,
      @JsonProperty("last_run_at") @Nullable Instant lastRunAt,
      @JsonProperty("last_status") @Schema(allowableValues = {"ok", "build_failed"})
          @Nullable String lastStatus,
      @JsonProperty("last_report_id") @Nullable String lastReportId,
      @JsonProperty("last_delivery") Map<String, Long> lastDelivery,
      @JsonProperty("updated_at") Instant updatedAt,
      @JsonProperty("updated_by_name") @ArgosUntrusted @Nullable String updatedByName) {

    static Schedule of(ReportScheduleService.View v, String timezone) {
      ReportRepository.ScheduleRow r = v.row();
      return new Schedule(
          r.id().toString(),
          r.name(),
          r.appId(),
          r.appName(),
          r.appDeleted(),
          r.env(),
          r.kind(),
          r.sendTime(),
          r.weekday(),
          timezone,
          v.channels().stream()
              .map(c -> new ScheduleChannel(c.id().toString(), c.name(), c.type(), c.available()))
              .toList(),
          r.enabled(),
          v.nextSendAt(),
          r.lastRunAt(),
          r.lastStatus(),
          r.lastReportId() == null ? null : r.lastReportId().toString(),
          v.lastDelivery(),
          r.updatedAt(),
          r.updatedByName());
    }
  }

  /**
   * The body of {@code POST /reports/schedules} and {@code PUT /reports/schedules/{id}}.
   *
   * @param name 1 to 120 characters
   * @param appId the application; absent or null for all applications
   * @param env the environment filter of all applications (not with {@code app_id})
   * @param kind {@code daily} or {@code weekly}
   * @param sendTime {@code HH:mm} in the display time zone (default 08:00)
   * @param weekday ISO day of week of a weekly send, 1 = Monday (default) to 7 = Sunday
   * @param channelIds 1 to 10 notification channels
   * @param enabled whether it sends (default true)
   */
  @Schema(name = "ReportScheduleRequest")
  public record ScheduleRequest(
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String name,
      @JsonProperty("app_id") @Nullable Integer appId,
      @Nullable String env,
      @Schema(
              requiredMode = Schema.RequiredMode.REQUIRED,
              allowableValues = {"daily", "weekly"})
          String kind,
      @JsonProperty("send_time") @Schema(pattern = "^([01][0-9]|2[0-3]):[0-5][0-9]$")
          @Nullable String sendTime,
      @Schema(minimum = "1", maximum = "7") @Nullable Integer weekday,
      @JsonProperty("channel_ids") @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
          List<String> channelIds,
      @Nullable Boolean enabled) {}

  /**
   * A delivery of a report to one channel.
   *
   * @param deliveryId the delivery
   * @param reportId the report
   * @param channelId the channel
   * @param channelName its name, or null
   * @param channelType its type, or null
   * @param status {@code pending}, {@code sent}, {@code failed} or {@code dropped}
   * @param attempt attempts so far
   * @param statusCode HTTP status or SMTP reply of the last attempt, or null
   * @param error the error code of the last attempt, or null
   * @param createdAt creation time
   * @param updatedAt time of the last attempt
   * @param periodFrom the report's period start
   * @param periodTo the report's period end
   */
  @Schema(name = "ReportDelivery")
  public record Delivery(
      @JsonProperty("delivery_id") String deliveryId,
      @JsonProperty("report_id") String reportId,
      @JsonProperty("channel_id") String channelId,
      @JsonProperty("channel_name") @ArgosUntrusted @Nullable String channelName,
      @JsonProperty("channel_type") @Nullable String channelType,
      @Schema(allowableValues = {"pending", "sent", "failed", "dropped"}) String status,
      int attempt,
      @JsonProperty("status_code") @Nullable Integer statusCode,
      @Nullable String error,
      @JsonProperty("created_at") Instant createdAt,
      @JsonProperty("updated_at") Instant updatedAt,
      @JsonProperty("period_from") Instant periodFrom,
      @JsonProperty("period_to") Instant periodTo) {

    static Delivery of(ReportRepository.DeliveryRow d) {
      return new Delivery(
          d.id().toString(),
          d.reportId().toString(),
          d.channelId().toString(),
          d.channelName(),
          d.channelType(),
          d.status(),
          d.attempt(),
          d.statusCode(),
          d.error(),
          d.createdAt(),
          d.updatedAt(),
          d.periodFrom(),
          d.periodTo());
    }
  }
}
