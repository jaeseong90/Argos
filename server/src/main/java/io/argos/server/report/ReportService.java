/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.report;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.config.ArgosProperties;
import io.argos.server.report.ReportPeriods.Period;
import io.argos.server.storage.postgres.catalog.CatalogRepository;
import io.argos.server.storage.postgres.catalog.CatalogRepository.AppRecord;
import io.argos.server.storage.postgres.report.ReportRepository;
import io.argos.server.storage.postgres.report.ReportRepository.ReportRow;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/**
 * Makes, stores and reads reports (ADR-0010 C-275 (3)): a report is built once ({@link
 * ReportBuilder}) and its snapshot is kept in PostgreSQL {@code reports} (at most {@value
 * #MAX_BODY_BYTES} bytes of compact JSON), so what was sent and what is opened later are the same.
 *
 * <p>An on-demand report covers a complete period (it ended before now) that starts at most {@value
 * #MAX_AGE_DAYS} days ago: its comparison period then still lies within the minute rollup retention
 * (90 days), so both are counted on exact local day edges.
 */
@Service
public class ReportService {

  /** Largest snapshot (C-275 (3): 512 KiB). */
  public static final int MAX_BODY_BYTES = 512 * 1024;

  /** Oldest start of an on-demand report's period, in days before today. */
  public static final int MAX_AGE_DAYS = 62;

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final ReportBuilder builder;
  private final ReportRepository repository;
  private final CatalogRepository catalog;
  private final ZoneId zone;
  private final Clock clock;

  public ReportService(
      ReportBuilder builder,
      ReportRepository repository,
      CatalogRepository catalog,
      ArgosProperties properties,
      Clock clock) {
    this.builder = builder;
    this.repository = repository;
    this.catalog = catalog;
    this.zone = properties.server() == null ? ZoneId.of("UTC") : properties.server().timezone();
    this.clock = clock;
  }

  /** The display time zone the periods are cut in ({@code argos.server.timezone}). */
  public ZoneId zone() {
    return zone;
  }

  /** The current time. */
  public Instant now() {
    return clock.instant();
  }

  /**
   * A stored report.
   *
   * @param row the row (without its body text)
   * @param body the snapshot
   */
  public record Stored(ReportRow row, ReportBody body) {}

  /**
   * Makes an on-demand report.
   *
   * @param appId the application, or null for every application
   * @param env the environment filter of every application, or null
   * @param kind daily or weekly
   * @param day a day of the period (its Monday or any day of a week), or null for the last complete
   *     period
   * @param user the user who asked
   * @throws ApiException 404 for an unknown application, 400 {@code invalid_request} for a period
   *     that has not ended ({@code day: not_complete}) or is too old ({@code day: too_old})
   */
  public Stored create(
      @Nullable Integer appId,
      @Nullable String env,
      ReportKind kind,
      @Nullable LocalDate day,
      UUID user) {
    AppRecord app = appId == null ? null : app(appId);
    Instant now = clock.instant();
    Period period;
    if (day == null) {
      period = ReportPeriods.lastComplete(kind, now, zone);
    } else {
      period = ReportPeriods.period(kind, day, zone);
      if (period.to().isAfter(now)) {
        throw new ApiException(ErrorCode.INVALID_REQUEST, "The period has not ended yet")
            .detail("day", "not_complete");
      }
      LocalDate oldest = now.atZone(zone).toLocalDate().minusDays(MAX_AGE_DAYS);
      if (ReportPeriods.firstDay(period, zone).isBefore(oldest)) {
        throw new ApiException(
                ErrorCode.INVALID_REQUEST,
                "The period starts more than " + MAX_AGE_DAYS + " days ago")
            .detail("day", "too_old");
      }
    }
    return make(kind, app, app == null ? env : null, period, null, user);
  }

  /** Makes the report of a schedule for {@code period}. */
  public Stored createScheduled(ReportRepository.ScheduleRow schedule, Period period) {
    ReportKind kind = ReportKind.of(schedule.kind()).orElseThrow();
    AppRecord app = schedule.appId() == null ? null : app(schedule.appId());
    return make(kind, app, schedule.env(), period, schedule.id(), null);
  }

  private Stored make(
      ReportKind kind,
      @Nullable AppRecord app,
      @Nullable String env,
      Period period,
      @Nullable UUID scheduleId,
      @Nullable UUID user) {
    ReportBody body =
        fit(
            builder.build(
                new ReportBuilder.Request(kind, app, app == null ? env : null, period, zone)));
    String json = JSON.writeValueAsString(body);
    UUID id = UUID.randomUUID();
    Instant at = clock.instant();
    repository.insert(
        new ReportRepository.NewReport(
            id,
            scheduleId,
            app == null ? null : app.id(),
            app == null ? env : app.env(),
            kind.wire(),
            period.from(),
            period.to(),
            zone.getId(),
            at,
            user,
            json,
            ReportBody.SCHEMA_VERSION));
    ReportRow row = repository.find(id).orElseThrow();
    return new Stored(withoutBody(row), body);
  }

  /**
   * The snapshot within {@value #MAX_BODY_BYTES} bytes: application rows are dropped from the end
   * (the least busy ones) until it fits, and {@code notes.apps_truncated} says so.
   */
  static ReportBody fit(ReportBody body) {
    if (size(body) <= MAX_BODY_BYTES) {
      return body;
    }
    List<ReportBody.AppRow> apps = new ArrayList<>(body.apps());
    ReportBody out = body;
    while (size(out) > MAX_BODY_BYTES) {
      if (apps.isEmpty()) {
        throw new IllegalStateException("A report snapshot does not fit 512 KiB");
      }
      apps = apps.subList(0, apps.size() * 3 / 4);
      ReportBody.Notes n = body.notes();
      out =
          new ReportBody(
                  body.schemaVersion(),
                  body.kind(),
                  body.scope(),
                  body.period(),
                  body.previous(),
                  body.transactionKind(),
                  body.kpis(),
                  body.trend(),
                  apps,
                  body.topServices(),
                  body.topSql(),
                  body.topErrors(),
                  body.topHosts(),
                  body.alerts(),
                  body.deploys(),
                  new ReportBody.Notes(
                      n.retentionExceeded(), true, n.servicesTruncated(), n.trendUnavailable()))
              .withNetwork(body.network());
    }
    return out;
  }

  private static int size(ReportBody body) {
    return JSON.writeValueAsString(body).getBytes(StandardCharsets.UTF_8).length;
  }

  /** A report with its snapshot. */
  public Optional<Stored> find(UUID id) {
    return repository
        .find(id)
        .map(row -> new Stored(withoutBody(row), JSON.readValue(row.bodyJson(), ReportBody.class)));
  }

  /** Reports matching {@code filter}, newest first. */
  public List<ReportRow> list(
      ReportRepository.ReportFilter filter, ReportRepository.@Nullable ReportKey after, int limit) {
    return repository.list(filter, after, limit);
  }

  /** The snapshot JSON of a body (the same bytes the database keeps). */
  public static String json(ReportBody body) {
    return JSON.writeValueAsString(body);
  }

  /** A body read back from its JSON. */
  public static ReportBody read(String json) {
    return JSON.readValue(json, ReportBody.class);
  }

  /** The application {@code appId} (not deleted). */
  public AppRecord app(int appId) {
    return catalog
        .app(appId)
        .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND).detail("app_id", "not_found"));
  }

  private static ReportRow withoutBody(ReportRow r) {
    return new ReportRow(
        r.id(),
        r.scheduleId(),
        r.scheduleName(),
        r.appId(),
        r.appName(),
        r.env(),
        r.kind(),
        r.periodFrom(),
        r.periodTo(),
        r.timezone(),
        r.createdAt(),
        r.createdBy(),
        r.createdByName(),
        r.bodyVersion(),
        null);
  }
}
