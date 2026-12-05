/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.reports;

import io.argos.server.api.Envelope;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosAudit;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.api.openapi.ArgosSource;
import io.argos.server.api.query.CursorCodec;
import io.argos.server.api.query.ResponseEnvelope;
import io.argos.server.auth.AppAccessPolicy;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.ObjectAccessPolicy;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.auth.VisibleApps;
import io.argos.server.auth.teams.TeamDirectory;
import io.argos.server.report.ReportKind;
import io.argos.server.report.ReportScheduleService;
import io.argos.server.report.ReportService;
import io.argos.server.storage.postgres.report.ReportRepository;
import io.argos.server.web.security.RateLimitBucket;
import io.argos.server.web.security.RateLimited;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.DateTimeException;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * Reports: {@code /api/v1/reports} (F-S12, ADR-0010 C-275; 14 §4.19, 15 §9.17, 16 §7.10). Every
 * signed-in role lists and opens reports, makes one on demand (heavy bucket: 10 a minute, as the
 * search) and reads the schedules and their deliveries; operators and administrators create, change
 * and delete schedules. Every handler of an application's report or schedule asks {@link
 * AppAccessPolicy} for that application (16 §7.11); reports of all applications are the
 * all-applications scope's.
 *
 * <p>Reports and schedules are views over collected data that change neither collection, alerting
 * nor access, so their changes write no audit event ({@code x-argos-audit: none}; the 16 §11.1
 * catalogue is closed, C-238 (5)).
 */
@RestController
@RequestMapping("/api/v1/reports")
@RequiresRole(Role.VIEWER)
public class ReportsController {

  /** Rows of a list page by default. */
  static final int DEFAULT_LIMIT = 50;

  /** Rows of a list page at most. */
  static final int MAX_LIMIT = 200;

  /** Deliveries of a schedule at most. */
  static final int MAX_DELIVERIES = 100;

  private static final String NO_AUDIT =
      "A report is a summary of collected data and changes neither collection, alerting nor"
          + " access (16 §11.1 closed catalogue, ADR-0010 C-275 (7))";

  private static final String CURSOR_SCOPE = "reports_list";

  private static final Set<String> CREATE_FIELDS = Set.of("app_id", "env", "kind", "day");
  private static final Set<String> SCHEDULE_FIELDS =
      Set.of("name", "app_id", "env", "kind", "send_time", "weekday", "channel_ids", "enabled");
  private static final Pattern DAY = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");
  private static final Pattern TIME = Pattern.compile("([01][0-9]|2[0-3]):[0-5][0-9]");

  private final ReportService reports;
  private final ReportScheduleService schedules;
  private final AppAccessPolicy access;
  private final CursorCodec cursors;
  private final ReportRepository repository;
  private final TeamDirectory teams;

  public ReportsController(
      ReportService reports,
      ReportScheduleService schedules,
      AppAccessPolicy access,
      CursorCodec cursors,
      ReportRepository repository,
      TeamDirectory teams) {
    this.reports = reports;
    this.schedules = schedules;
    this.access = access;
    this.cursors = cursors;
    this.repository = repository;
    this.teams = teams;
  }

  // --- reports ---------------------------------------------------------------------------------

  /** The reports, newest first. */
  @GetMapping
  @Operation(
      operationId = "reports_list",
      summary = "Reports",
      description =
          "Scheduled and on-demand reports, newest first, without their snapshots. app: one"
              + " application's reports; all_apps=true: only reports of all applications; kind;"
              + " from/to: reports whose period starts in [from, to); limit (default 50, at most"
              + " 200) and cursor (meta.next_cursor) page the list.")
  @ArgosLimits(rowsMax = MAX_LIMIT, timeoutS = 10)
  @ArgosSource({"postgres:reports"})
  public ResponseEnvelope<List<ReportDtos.Summary>> list(
      @Parameter(description = "Only this application's reports")
          @RequestParam(value = "app", required = false)
          @Nullable Integer app,
      @Parameter(description = "Only reports of all applications")
          @RequestParam(value = "all_apps", required = false)
          @Nullable Boolean allApps,
      @Parameter(schema = @Schema(allowableValues = {"daily", "weekly"}))
          @RequestParam(value = "kind", required = false)
          @Nullable String kind,
      @Parameter(description = "Reports whose period starts at or after this (ISO-8601)")
          @RequestParam(value = "from", required = false)
          @Nullable String from,
      @Parameter(description = "Reports whose period starts before this (ISO-8601)")
          @RequestParam(value = "to", required = false)
          @Nullable String to,
      @Parameter(description = "Rows of a page, 1 to 200 (default 50)")
          @RequestParam(value = "limit", required = false)
          @Nullable Integer limit,
      @Parameter(description = "meta.next_cursor of the previous page")
          @RequestParam(value = "cursor", required = false)
          @Nullable String cursor,
      @Parameter(
              description =
                  "Team filter (ADR-0010 C-284 (3)): a team id of GET /teams or mine (the caller's teams); keeps the team's applications that the caller may see")
          @RequestParam(value = "team", required = false)
          @Nullable String team) {
    ArgosPrincipal p = principal();
    if (app != null) {
      if (app <= 0) {
        throw new ApiException(ErrorCode.FILTER_INVALID).detail("app", "invalid_value");
      }
      access.check(p, app);
    }
    String k = null;
    if (kind != null && !kind.isBlank()) {
      k = ReportKind.of(kind).map(ReportKind::wire).orElse(null);
      if (k == null) {
        throw new ApiException(ErrorCode.FILTER_INVALID).detail("kind", "unsupported_value");
      }
    }
    Instant periodFrom = instant("from", from);
    Instant periodTo = instant("to", to);
    int rows = limit == null ? DEFAULT_LIMIT : limit;
    if (rows < 1 || rows > MAX_LIMIT) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED).detail("limit", "out_of_range");
    }
    if (Boolean.TRUE.equals(allApps)) {
      access.requireAll(p);
    }
    VisibleApps visible = teams.visibility(p, team);
    ReportRepository.ReportFilter filter =
        new ReportRepository.ReportFilter(
            app,
            Boolean.TRUE.equals(allApps),
            k,
            periodFrom,
            periodTo,
            null,
            visible.all() ? null : visible.ids());
    String scope = CURSOR_SCOPE + "|" + filter;
    ReportRepository.ReportKey after = null;
    if (cursor != null && !cursor.isBlank()) {
      List<String> values = cursors.decode(scope, cursor);
      try {
        after =
            new ReportRepository.ReportKey(
                Instant.parse(values.get(0)), UUID.fromString(values.get(1)));
      } catch (RuntimeException e) {
        throw new ApiException(ErrorCode.FILTER_INVALID).detail("cursor", "invalid");
      }
    }
    List<ReportRepository.ReportRow> page = reports.list(filter, after, rows + 1);
    boolean more = page.size() > rows;
    if (more) {
      page = page.subList(0, rows);
    }
    List<ReportDtos.Summary> out =
        page.stream().filter(r -> visible(p, r.appId())).map(ReportDtos.Summary::of).toList();
    ResponseEnvelope.Builder<List<ReportDtos.Summary>> envelope =
        ResponseEnvelope.builder(out).truncated(more);
    if (more) {
      ReportRepository.ReportRow last = page.get(page.size() - 1);
      envelope.nextCursor(
          cursors.encode(scope, List.of(last.createdAt().toString(), last.id().toString())));
    }
    return envelope.build();
  }

  /** Makes a report now. */
  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  @RateLimited(RateLimitBucket.HEAVY)
  @ArgosAudit(none = NO_AUDIT)
  @Operation(
      operationId = "reports_create",
      summary = "Make a report now",
      description =
          "A daily or weekly report of one application (app_id) or of all applications"
              + " (optionally of one env), for the period that contains day (yyyy-MM-dd in the"
              + " display time zone; any day of a week) or, without day, the last complete period."
              + " The period must have ended (400 invalid_request, day: not_complete) and start at"
              + " most 62 days ago (day: too_old). The snapshot is stored and returned. Heavy"
              + " bucket: 10 a minute.")
  @ArgosLimits(rangeMax = "7d", rowsMax = 500, timeoutS = 10)
  @ArgosSource({
    "xlog",
    "app_stat_1m",
    "service_stat_1m",
    "service_stat_1h",
    "sql_stat_1m",
    "ext_stat_1m",
    "error_stat_1m",
    "postgres:events",
    "postgres:alert_events",
    "postgres:reports"
  })
  public Envelope<ReportDtos.Report> create(
      @io.swagger.v3.oas.annotations.parameters.RequestBody(
              required = true,
              content = @Content(schema = @Schema(implementation = ReportDtos.CreateRequest.class)))
          @RequestBody(required = false)
          @Nullable JsonNode body) {
    JsonNode b = object(body, CREATE_FIELDS, "The report request is invalid");
    ArgosPrincipal p = principal();
    Integer appId = integer(b, "app_id");
    if (appId != null) {
      if (appId <= 0) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail("app_id", "invalid_value");
      }
      access.check(p, appId);
    } else {
      // A report of all applications is the all-applications scope's (ADR-0010 C-276).
      access.requireAll(p);
    }
    String env = text(b, "env");
    if (env != null) {
      if (appId != null) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail("env", "not_allowed_with_app");
      }
      if (env.isBlank() || env.length() > ReportScheduleService.MAX_ENV_CHARS) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail("env", "invalid_value");
      }
    }
    ReportKind kind = kind(text(b, "kind"));
    LocalDate day = day(text(b, "day"));
    ReportService.Stored stored = reports.create(appId, env, kind, day, p.userId());
    return Envelope.of(
        new ReportDtos.Report(ReportDtos.Summary.of(stored.row()), stored.body(), List.of()));
  }

  /** One report with its snapshot. */
  @GetMapping("/{reportId}")
  @Operation(
      operationId = "reports_get",
      summary = "One report",
      description =
          "The report as it was made (its snapshot is never recomputed) with the deliveries of a"
              + " scheduled report.")
  @ArgosLimits(rowsMax = 1, timeoutS = 10)
  @ArgosSource({"postgres:reports", "postgres:report_deliveries"})
  public Envelope<ReportDtos.Report> get(@PathVariable("reportId") String reportId) {
    ArgosPrincipal p = principal();
    UUID id = ObjectAccessPolicy.requireUuidV4(reportId, "reportId");
    ReportService.Stored stored =
        reports.find(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
    if (!visible(p, stored.row().appId())) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    List<ReportDtos.Delivery> deliveries =
        repository.deliveriesOfReport(id).stream().map(ReportDtos.Delivery::of).toList();
    return Envelope.of(
        new ReportDtos.Report(ReportDtos.Summary.of(stored.row()), stored.body(), deliveries));
  }

  // --- schedules -------------------------------------------------------------------------------

  /** The report schedules. */
  @GetMapping("/schedules")
  @Operation(
      operationId = "report_schedules_list",
      summary = "Report schedules",
      description =
          "Every report schedule (at most 50) by name, with its channels, next send time and the"
              + " delivery statuses of its last report.")
  @ArgosLimits(rowsMax = ReportScheduleService.MAX_SCHEDULES, timeoutS = 10)
  @ArgosSource({"postgres:report_schedules", "postgres:report_deliveries"})
  public Envelope<List<ReportDtos.Schedule>> schedules() {
    ArgosPrincipal p = principal();
    String zone = reports.zone().getId();
    List<ReportDtos.Schedule> out = new ArrayList<>();
    for (ReportScheduleService.View v : schedules.list()) {
      if (visible(p, v.row().appId())) {
        out.add(ReportDtos.Schedule.of(v, zone));
      }
    }
    return Envelope.of(out);
  }

  /** Creates a schedule. */
  @PostMapping("/schedules")
  @ResponseStatus(HttpStatus.CREATED)
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(none = NO_AUDIT)
  @Operation(
      operationId = "report_schedules_create",
      summary = "Create a report schedule",
      description =
          "Operators and administrators. 400 invalid_request with one detail per invalid field"
              + " (unknown fields included); 409 invalid_state (schedules: too_many) at 50"
              + " schedules. The first report is sent at the next send time.")
  public Envelope<ReportDtos.Schedule> createSchedule(
      @io.swagger.v3.oas.annotations.parameters.RequestBody(
              required = true,
              content =
                  @Content(schema = @Schema(implementation = ReportDtos.ScheduleRequest.class)))
          @RequestBody(required = false)
          @Nullable JsonNode body) {
    ArgosPrincipal p = principal();
    ReportScheduleService.Draft draft = draft(body);
    checkNew(p, draft.appId());
    return Envelope.of(ReportDtos.Schedule.of(schedules.create(draft, p.userId()), zone()));
  }

  /** One schedule. */
  @GetMapping("/schedules/{scheduleId}")
  @Operation(operationId = "report_schedules_get", summary = "One report schedule")
  @ArgosLimits(rowsMax = 1, timeoutS = 10)
  @ArgosSource({"postgres:report_schedules", "postgres:report_deliveries"})
  public Envelope<ReportDtos.Schedule> getSchedule(@PathVariable("scheduleId") String scheduleId) {
    ArgosPrincipal p = principal();
    ReportScheduleService.View v = schedules.get(id(scheduleId));
    if (!visible(p, v.row().appId())) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    return Envelope.of(ReportDtos.Schedule.of(v, zone()));
  }

  /** Replaces a schedule. */
  @PutMapping("/schedules/{scheduleId}")
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(none = NO_AUDIT)
  @Operation(
      operationId = "report_schedules_update",
      summary = "Replace a report schedule",
      description =
          "Operators and administrators. The whole schedule; validation as for create. A change"
              + " never sends a past period at once.")
  public Envelope<ReportDtos.Schedule> updateSchedule(
      @PathVariable("scheduleId") String scheduleId,
      @io.swagger.v3.oas.annotations.parameters.RequestBody(
              required = true,
              content =
                  @Content(schema = @Schema(implementation = ReportDtos.ScheduleRequest.class)))
          @RequestBody(required = false)
          @Nullable JsonNode body) {
    ArgosPrincipal p = principal();
    UUID id = id(scheduleId);
    ReportRepository.ScheduleRow current = schedules.find(id);
    if (!visible(p, current.appId())) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    ReportScheduleService.Draft draft = draft(body);
    checkNew(p, draft.appId());
    return Envelope.of(ReportDtos.Schedule.of(schedules.update(id, draft, p.userId()), zone()));
  }

  /** Deletes a schedule. */
  @DeleteMapping("/schedules/{scheduleId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(none = NO_AUDIT)
  @Operation(
      operationId = "report_schedules_delete",
      summary = "Delete a report schedule",
      description = "Operators and administrators. The reports it made stay.")
  public void deleteSchedule(@PathVariable("scheduleId") String scheduleId) {
    ArgosPrincipal p = principal();
    UUID id = id(scheduleId);
    ReportRepository.ScheduleRow current = schedules.find(id);
    if (!visible(p, current.appId())) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    schedules.delete(id);
  }

  /** The deliveries of a schedule. */
  @GetMapping("/schedules/{scheduleId}/deliveries")
  @Operation(
      operationId = "report_schedule_deliveries_list",
      summary = "Deliveries of a report schedule",
      description = "The latest 100 deliveries, newest first.")
  @ArgosLimits(rowsMax = MAX_DELIVERIES, timeoutS = 10)
  @ArgosSource({"postgres:report_deliveries"})
  public Envelope<List<ReportDtos.Delivery>> deliveries(
      @PathVariable("scheduleId") String scheduleId) {
    ArgosPrincipal p = principal();
    UUID id = id(scheduleId);
    ReportRepository.ScheduleRow current = schedules.find(id);
    if (!visible(p, current.appId())) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    return Envelope.of(
        schedules.deliveries(id, MAX_DELIVERIES).stream().map(ReportDtos.Delivery::of).toList());
  }

  // --- parsing ---------------------------------------------------------------------------------

  private ReportScheduleService.Draft draft(@Nullable JsonNode body) {
    JsonNode b = object(body, SCHEDULE_FIELDS, "The schedule is invalid");
    ApiException invalid = new ApiException(ErrorCode.INVALID_REQUEST, "The schedule is invalid");
    boolean bad = false;
    String name = null;
    Integer appId = null;
    String env = null;
    ReportKind kind = null;
    LocalTime sendTime = LocalTime.of(8, 0);
    DayOfWeek weekday = DayOfWeek.MONDAY;
    List<UUID> channels = new ArrayList<>();
    boolean enabled = true;
    try {
      name = text(b, "name");
      if (name == null) {
        invalid.detail("name", "required");
        bad = true;
      }
    } catch (ApiException e) {
      invalid.detail("name", "not_a_string");
      bad = true;
    }
    try {
      appId = integer(b, "app_id");
    } catch (ApiException e) {
      invalid.detail("app_id", "not_an_integer");
      bad = true;
    }
    try {
      env = text(b, "env");
    } catch (ApiException e) {
      invalid.detail("env", "not_a_string");
      bad = true;
    }
    try {
      String k = text(b, "kind");
      kind = k == null ? null : ReportKind.of(k).orElse(null);
      if (kind == null) {
        invalid.detail("kind", k == null ? "required" : "unsupported_value");
        bad = true;
      }
    } catch (ApiException e) {
      invalid.detail("kind", "not_a_string");
      bad = true;
    }
    try {
      String t = text(b, "send_time");
      if (t != null) {
        if (!TIME.matcher(t).matches()) {
          invalid.detail("send_time", "invalid_value");
          bad = true;
        } else {
          sendTime = LocalTime.parse(t);
        }
      }
    } catch (ApiException e) {
      invalid.detail("send_time", "not_a_string");
      bad = true;
    }
    try {
      Integer w = integer(b, "weekday");
      if (w != null) {
        if (w < 1 || w > 7) {
          invalid.detail("weekday", "out_of_range");
          bad = true;
        } else {
          weekday = DayOfWeek.of(w);
        }
      }
    } catch (ApiException e) {
      invalid.detail("weekday", "not_an_integer");
      bad = true;
    }
    JsonNode list = b.get("channel_ids");
    if (list == null || list.isNull()) {
      invalid.detail("channel_ids", "required");
      bad = true;
    } else if (!list.isArray()) {
      invalid.detail("channel_ids", "not_an_array");
      bad = true;
    } else {
      for (JsonNode item : list) {
        if (!item.isString() || !ObjectAccessPolicy.isUuidV4(item.asString())) {
          invalid.detail("channel_ids", "invalid_value");
          bad = true;
          break;
        }
        channels.add(UUID.fromString(item.asString()));
      }
    }
    JsonNode on = b.get("enabled");
    if (on != null && !on.isNull()) {
      if (!on.isBoolean()) {
        invalid.detail("enabled", "not_a_boolean");
        bad = true;
      } else {
        enabled = on.asBoolean();
      }
    }
    if (bad) {
      throw invalid;
    }
    return new ReportScheduleService.Draft(
        name, appId, env, kind, sendTime, weekday, channels, enabled);
  }

  /** The body as an object with only the {@code allowed} fields. */
  private static JsonNode object(@Nullable JsonNode body, Set<String> allowed, String message) {
    if (body == null || !body.isObject()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "The body must be a JSON object")
          .detail("body", "required");
    }
    ApiException unknown = null;
    for (String f : body.propertyNames()) {
      if (!allowed.contains(f)) {
        if (unknown == null) {
          unknown = new ApiException(ErrorCode.INVALID_REQUEST, message);
        }
        unknown.detail(f, "unknown_field");
      }
    }
    if (unknown != null) {
      throw unknown;
    }
    return body;
  }

  /** A string field, or null when absent or null. */
  private static @Nullable String text(JsonNode b, String field) {
    JsonNode v = b.get(field);
    if (v == null || v.isNull()) {
      return null;
    }
    if (!v.isString()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail(field, "not_a_string");
    }
    return v.asString();
  }

  /** An integer field, or null when absent or null. */
  private static @Nullable Integer integer(JsonNode b, String field) {
    JsonNode v = b.get(field);
    if (v == null || v.isNull()) {
      return null;
    }
    if (!v.isIntegralNumber() || !v.canConvertToInt()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail(field, "not_an_integer");
    }
    return v.asInt();
  }

  private static ReportKind kind(@Nullable String value) {
    if (value == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("kind", "required");
    }
    return ReportKind.of(value)
        .orElseThrow(
            () -> new ApiException(ErrorCode.INVALID_REQUEST).detail("kind", "unsupported_value"));
  }

  private static @Nullable LocalDate day(@Nullable String value) {
    if (value == null) {
      return null;
    }
    if (!DAY.matcher(value).matches()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("day", "invalid_value");
    }
    try {
      return LocalDate.parse(value);
    } catch (DateTimeParseException e) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("day", "invalid_value");
    }
  }

  private static @Nullable Instant instant(String field, @Nullable String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    try {
      return Instant.parse(value.strip());
    } catch (DateTimeException e) {
      throw new ApiException(ErrorCode.FILTER_INVALID).detail(field, "invalid_value");
    }
  }

  private String zone() {
    return reports.zone().getId();
  }

  private static UUID id(String text) {
    return ObjectAccessPolicy.requireUuidV4(text, "scheduleId");
  }

  private static ArgosPrincipal principal() {
    return ArgosPrincipal.current().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
  }

  /**
   * The application of a new report schedule: one the user sees (404), or all applications, which
   * needs the all-applications scope (403, ADR-0010 C-276).
   */
  private void checkNew(ArgosPrincipal principal, @Nullable Integer appId) {
    if (appId == null) {
      access.requireAll(principal);
    } else {
      access.check(principal, appId);
    }
  }

  /**
   * Whether {@code principal} may see a report or schedule of the application {@code appId}; one of
   * all applications ({@code null}) needs the all-applications scope (ADR-0010 C-276).
   */
  private boolean visible(ArgosPrincipal principal, @Nullable Integer appId) {
    if (appId == null) {
      return access.seesAll(principal);
    }
    return access.canSee(principal, appId);
  }
}
