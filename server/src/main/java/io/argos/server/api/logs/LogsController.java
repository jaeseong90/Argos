/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.logs;

import io.argos.server.api.csv.CsvExport;
import io.argos.server.api.csv.CsvTable;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosAudit;
import io.argos.server.api.openapi.ArgosCsv;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.api.openapi.ArgosSource;
import io.argos.server.api.query.QueryLimits;
import io.argos.server.api.query.ResponseEnvelope;
import io.argos.server.api.query.Source;
import io.argos.server.api.transactions.Ids;
import io.argos.server.audit.AuditEvent;
import io.argos.server.auth.AppAccessPolicy;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.auth.VisibleApps;
import io.argos.server.entity.EntityCatalog;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry.Relation;
import io.argos.server.entity.api.RelationKind;
import io.argos.server.storage.query.QueryRow;
import io.argos.server.storage.query.lookup.AppDirectory;
import io.argos.server.web.security.RateLimitBucket;
import io.argos.server.web.security.RateLimited;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Instant;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Collected log lines (14 §4.20, ADR-0010 C-280 (7), ADR-0011 C-340, F-S13): viewer and above,
 * every application-addressed call checked against the caller's application scope first (ADR-0010
 * C-276, {@link AppAccessPolicy}); the {@code /logs} calls read the Java agent lines of the
 * applications the caller may see and the host agent lines of the hosts the caller may see (the
 * host entity's teams, ADR-0011 C-289; an administrator or a user who sees every application sees
 * every host).
 *
 * <ul>
 *   <li>{@code POST /api/v1/logs/search}, {@code /logs/histogram}, {@code /logs/export}: the
 *       application calls below over every visible application and host, with the {@code app_id},
 *       {@code host_entity_id}, {@code source} and {@code file} filters;
 *   <li>{@code GET /api/v1/logs/facets}: the sources, hosts and files of a range;
 *   <li>{@code POST /api/v1/apps/{appId}/logs/search}: a page, newest first, keyset paging (the
 *       screen refreshes it every 10 s, so it is not in the heavy bucket);
 *   <li>{@code POST /api/v1/apps/{appId}/logs/export}: the same filters as CSV, heavy bucket,
 *       recorded as {@code EXPORT_CSV};
 *   <li>{@code POST /api/v1/apps/{appId}/logs/histogram}: lines per level over time;
 *   <li>{@code GET /api/v1/apps/{appId}/logs/loggers}: the loggers of a range;
 *   <li>{@code GET /api/v1/traces/{traceId}/logs}: the lines of one trace in every application the
 *       caller may see (the trace screen's Logs tab).
 * </ul>
 */
@RestController
@RequiresRole(Role.VIEWER)
public class LogsController {

  /** Why the search and histogram POSTs write no audit event (x-argos-audit: none). */
  private static final String NO_AUDIT =
      "A log search reads collected lines and changes nothing (16 §11.1 closed catalogue); the CSV"
          + " export is audited as EXPORT_CSV";

  private static final List<String> CSV_HEADER =
      List.of(
          "ts",
          "level",
          "logger",
          "thread",
          "message",
          "instance",
          "env",
          "tx_id",
          "trace_id",
          "exception_class",
          "truncated",
          "source",
          "host",
          "file");

  /** Hosts a caller's scope names at most. */
  static final int MAX_VISIBLE_HOSTS = 10_000;

  private final LogsService logs;
  private final AppAccessPolicy access;
  private final AppDirectory directory;
  private final CsvExport csvExport;
  private final ObjectProvider<EntityCatalog> catalog;

  public LogsController(
      LogsService logs,
      AppAccessPolicy access,
      AppDirectory directory,
      CsvExport csvExport,
      ObjectProvider<EntityCatalog> catalog) {
    this.logs = logs;
    this.access = access;
    this.directory = directory;
    this.csvExport = csvExport;
    this.catalog = catalog;
  }

  /** The log search over every visible application and host (ADR-0011 C-340). */
  @PostMapping(value = "/api/v1/logs/search", produces = MediaType.APPLICATION_JSON_VALUE)
  @Operation(
      operationId = "logs_search_all",
      summary = "Search the collected log lines of every visible application and host",
      description =
          "The Java agent lines of the applications the caller may see and the host agent lines"
              + " (files, nginx access and error logs, the journal) of the hosts the caller may"
              + " see. Filters of logs_search plus app_id and host_entity_id (with either, the"
              + " lines of the named applications and hosts only, a host with the Java lines of"
              + " the instances running on it; a value the caller may not see selects nothing),"
              + " source and a file path prefix. Newest first, keyset paging, at most 500 lines"
              + " a page, ranges up to 24 h.",
      responses =
          @ApiResponse(
              responseCode = "200",
              description = "A page",
              content =
                  @Content(
                      mediaType = MediaType.APPLICATION_JSON_VALUE,
                      schema = @Schema(implementation = LogSearch.Response.class))))
  @ArgosAudit(none = NO_AUDIT)
  @ArgosLimits(rangeMax = "24h", rowsMax = LogsService.MAX_LIMIT, timeoutS = 10)
  @ArgosSource({"logs", "postgres:instances", "postgres:entities"})
  public ResponseEnvelope<List<LogSearch.Row>> searchAll(
      @RequestBody(required = false) LogSearch.Request body) {
    ArgosPrincipal principal = ArgosPrincipal.current().orElse(null);
    LogsService.Plan plan = logs.plan(visible(principal), body, LogsService.MAX_LIMIT);
    LogsService.Page page = logs.page(plan);
    return ResponseEnvelope.builder(page.rows())
        .range(plan.from(), plan.to())
        .source(Source.RAW)
        .truncated(false)
        .counts(page.rows().size(), page.total())
        .nextCursor(page.nextCursor())
        .retentionExceeded(plan.retentionExceeded())
        .build();
  }

  /** The search over applications and hosts as CSV (ADR-0011 C-340). */
  @PostMapping(value = "/api/v1/logs/export", produces = "text/csv")
  @Operation(
      operationId = "logs_export_all",
      summary = "Export the collected log lines of every visible application and host as CSV",
      description =
          "The filters of logs_search_all; up to 10,000 lines (more: 400 limit_exceeded), newest"
              + " first; recorded as EXPORT_CSV.",
      responses =
          @ApiResponse(
              responseCode = "200",
              description = "The export",
              content =
                  @Content(
                      mediaType = "text/csv",
                      schema = @Schema(type = "string", format = "binary"))))
  @RateLimited(RateLimitBucket.HEAVY)
  @ArgosCsv
  @ArgosAudit(AuditEvent.EXPORT_CSV)
  @ArgosLimits(rangeMax = "24h", rowsMax = CsvExport.MAX_ROWS, timeoutS = 10)
  @ArgosSource({"logs", "postgres:instances", "postgres:entities"})
  public void exportAll(
      @RequestBody(required = false) LogSearch.Request body,
      @Parameter(description = "csv (the only format; may be omitted)")
          @RequestParam(value = "format", required = false)
          String format,
      @Parameter(description = "IANA time zone of the CSV times (UTC by default)")
          @RequestParam(value = "tz", required = false)
          String tz,
      HttpServletRequest request,
      HttpServletResponse response)
      throws IOException {
    ArgosPrincipal principal = ArgosPrincipal.current().orElse(null);
    LogsService.Plan plan =
        logs.plan(visible(principal), withoutPaging(body), LogsService.MAX_LIMIT);
    export(plan, format, tz, request, response, 0);
  }

  /** Lines per level over time over applications and hosts (ADR-0011 C-340). */
  @PostMapping(value = "/api/v1/logs/histogram", produces = MediaType.APPLICATION_JSON_VALUE)
  @Operation(
      operationId = "logs_histogram_all",
      summary = "Log lines per level over time of every visible application and host",
      description =
          "The filters of logs_search_all (cursor and limit ignored); buckets of about a"
              + " sixtieth of the range (10 s to 1 h), non-empty buckets only, oldest first.")
  @ArgosAudit(none = NO_AUDIT)
  @ArgosLimits(rangeMax = "24h", timeoutS = 10)
  @ArgosSource({"logs", "postgres:entities"})
  public ResponseEnvelope<LogSearch.Histogram> histogramAll(
      @RequestBody(required = false) LogSearch.Request body) {
    ArgosPrincipal principal = ArgosPrincipal.current().orElse(null);
    LogsService.Plan plan =
        logs.plan(visible(principal), withoutPaging(body), LogsService.MAX_LIMIT);
    return ResponseEnvelope.builder(logs.histogram(plan))
        .range(plan.from(), plan.to())
        .source(Source.RAW)
        .retentionExceeded(plan.retentionExceeded())
        .build();
  }

  /** The sources, hosts and files of a range (ADR-0011 C-340). */
  @GetMapping(value = "/api/v1/logs/facets", produces = MediaType.APPLICATION_JSON_VALUE)
  @Operation(
      operationId = "logs_facets",
      summary = "The log sources, hosts and files of a time range",
      description =
          "Over every visible application and host, most lines first, at most 200 values each;"
              + " ranges up to 24 h. truncated: more combinations than read, the lists hold the"
              + " largest.")
  @ArgosLimits(rangeMax = "24h", rowsMax = LogsService.MAX_FACET_VALUES, timeoutS = 10)
  @ArgosSource({"logs", "postgres:entities"})
  public ResponseEnvelope<LogSearch.Facets> facets(
      @Parameter(description = "Range start, ISO-8601 UTC") @RequestParam("from") String from,
      @Parameter(description = "Range end, exclusive") @RequestParam("to") String to) {
    ArgosPrincipal principal = ArgosPrincipal.current().orElse(null);
    Instant start = QueryLimits.time("from", from);
    Instant end = QueryLimits.time("to", to);
    QueryLimits.range(start, end, QueryLimits.RAW_RANGE_MAX);
    return ResponseEnvelope.builder(logs.facets(visible(principal), start, end))
        .range(start, end)
        .source(Source.RAW)
        .build();
  }

  /**
   * The applications and hosts {@code principal} may read: its application scope and the host
   * entities its teams see (every host for a caller who sees everything).
   */
  LogsService.Visible visible(ArgosPrincipal principal) {
    VisibleApps apps = access.visibility(principal);
    EntityCatalog c = catalog.getIfAvailable();
    if (principal == null || c == null) {
      return new LogsService.Visible(apps, false, Set.of());
    }
    LogsService.HostInstances instancesOn = host -> instancesOn(c, host);
    EntityCatalog.Visibility v = c.visibility(principal);
    if (v.all()) {
      return new LogsService.Visible(apps, true, Set.of(), instancesOn);
    }
    Set<Long> hosts = new LinkedHashSet<>();
    for (Long id : c.matching(EntityKind.HOST, Map.of())) {
      if (hosts.size() >= MAX_VISIBLE_HOSTS) {
        break;
      }
      if (v.test(id)) {
        hosts.add(id);
      }
    }
    return new LogsService.Visible(apps, false, hosts, instancesOn);
  }

  /**
   * The Java agent instances that run on {@code host} ({@code runs_on}, as the host page lists
   * them): instance id to application id (ADR-0011 C-345 (6)).
   */
  static Map<Integer, Integer> instancesOn(EntityCatalog c, long host) {
    Map<Integer, Integer> out = new LinkedHashMap<>();
    for (Relation r : c.relations(host)) {
      if (r.relation() != RelationKind.RUNS_ON || r.toId() != host) {
        continue;
      }
      c.find(r.fromId())
          .filter(e -> e.kind() == EntityKind.INSTANCE)
          .filter(e -> e.instanceId() != null && e.appId() != null)
          .ifPresent(e -> out.put(e.instanceId(), e.appId()));
    }
    return out;
  }

  /** The log search (14 §4.20). */
  @PostMapping(
      value = "/api/v1/apps/{appId}/logs/search",
      produces = MediaType.APPLICATION_JSON_VALUE)
  @Operation(
      operationId = "logs_search",
      summary = "Search the collected log lines of an application",
      description =
          "Newest first, keyset paging with meta.next_cursor, at most 500 lines a page, ranges up"
              + " to 24 h (from and to required). Filters: env, instances, levels, a logger prefix,"
              + " the lines of one transaction or trace, and text: token mode (default) needs every"
              + " word as a whole token of the message or stack (case-sensitive, indexed),"
              + " substring mode finds the text anywhere (case-insensitive, within the query"
              + " limits). Messages and stacks are masked by the agent and the server.",
      responses =
          @ApiResponse(
              responseCode = "200",
              description = "A page",
              content =
                  @Content(
                      mediaType = MediaType.APPLICATION_JSON_VALUE,
                      schema = @Schema(implementation = LogSearch.Response.class))))
  @ArgosAudit(none = NO_AUDIT)
  @ArgosLimits(rangeMax = "24h", rowsMax = LogsService.MAX_LIMIT, timeoutS = 10)
  @ArgosSource({"logs", "postgres:instances"})
  public ResponseEnvelope<List<LogSearch.Row>> search(
      @PathVariable("appId") int appId, @RequestBody(required = false) LogSearch.Request body) {
    ArgosPrincipal principal = ArgosPrincipal.current().orElse(null);
    access.check(principal, appId);
    requireApp(appId);
    LogsService.Plan plan = logs.plan(appId, body, LogsService.MAX_LIMIT);
    LogsService.Page page = logs.page(plan);
    return ResponseEnvelope.builder(page.rows())
        .range(plan.from(), plan.to())
        .source(Source.RAW)
        .truncated(false)
        .counts(page.rows().size(), page.total())
        .nextCursor(page.nextCursor())
        .retentionExceeded(plan.retentionExceeded())
        .build();
  }

  /** The log search as CSV (14 §4.20, §4.17). */
  @PostMapping(value = "/api/v1/apps/{appId}/logs/export", produces = "text/csv")
  @Operation(
      operationId = "logs_export",
      summary = "Export the collected log lines of an application as CSV",
      description =
          "The filters of logs_search; up to 10,000 lines (more: 400 limit_exceeded), newest"
              + " first; recorded as EXPORT_CSV.",
      responses =
          @ApiResponse(
              responseCode = "200",
              description = "The export",
              content =
                  @Content(
                      mediaType = "text/csv",
                      schema = @Schema(type = "string", format = "binary"))))
  @RateLimited(RateLimitBucket.HEAVY)
  @ArgosCsv
  @ArgosAudit(AuditEvent.EXPORT_CSV)
  @ArgosLimits(rangeMax = "24h", rowsMax = CsvExport.MAX_ROWS, timeoutS = 10)
  @ArgosSource({"logs", "postgres:instances"})
  public void export(
      @PathVariable("appId") int appId,
      @RequestBody(required = false) LogSearch.Request body,
      @Parameter(description = "csv (the only format; may be omitted)")
          @RequestParam(value = "format", required = false)
          String format,
      @Parameter(description = "IANA time zone of the CSV times (UTC by default)")
          @RequestParam(value = "tz", required = false)
          String tz,
      HttpServletRequest request,
      HttpServletResponse response)
      throws IOException {
    ArgosPrincipal principal = ArgosPrincipal.current().orElse(null);
    access.check(principal, appId);
    requireApp(appId);
    LogsService.Plan plan = logs.plan(appId, withoutPaging(body), LogsService.MAX_LIMIT);
    export(plan, format, tz, request, response, appId);
  }

  private void export(
      LogsService.Plan plan,
      String format,
      String tz,
      HttpServletRequest request,
      HttpServletResponse response,
      int appId)
      throws IOException {
    if (format != null && !format.isBlank() && !format.strip().equalsIgnoreCase("csv")) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("format", "invalid_value");
    }
    ZoneId zone = CsvExport.zone(tz);
    if (logs.count(plan) > CsvExport.MAX_ROWS) {
      throw new ApiException(
              ErrorCode.LIMIT_EXCEEDED, "The export has more than 10,000 rows; narrow the filters")
          .detail("format", "too_many_rows");
    }
    List<QueryRow> rows = logs.rows(plan, CsvExport.QUERY_ROWS);
    CsvTable table = new CsvTable(CSV_HEADER.toArray(String[]::new));
    for (LogSearch.Row r : logs.convert(rows)) {
      table.add(
          r.ts(),
          r.level(),
          r.logger(),
          r.thread(),
          r.message(),
          r.instance(),
          r.env(),
          r.txId(),
          r.traceId(),
          r.exceptionClass(),
          r.truncated(),
          r.source(),
          r.host(),
          r.file());
    }
    Map<String, Object> filters = new LinkedHashMap<>();
    filters.put("set", plan.filterNames());
    csvExport.write(request, response, table, "logs", plan.from(), plan.to(), zone, appId, filters);
  }

  /** Lines per level over time (14 §4.20). */
  @PostMapping(
      value = "/api/v1/apps/{appId}/logs/histogram",
      produces = MediaType.APPLICATION_JSON_VALUE)
  @Operation(
      operationId = "logs_histogram",
      summary = "Log lines per level over time",
      description =
          "The filters of logs_search (cursor and limit ignored); buckets of about a sixtieth of"
              + " the range (10 s to 1 h), non-empty buckets only, oldest first.")
  @ArgosAudit(none = NO_AUDIT)
  @ArgosLimits(rangeMax = "24h", timeoutS = 10)
  @ArgosSource({"logs"})
  public ResponseEnvelope<LogSearch.Histogram> histogram(
      @PathVariable("appId") int appId, @RequestBody(required = false) LogSearch.Request body) {
    ArgosPrincipal principal = ArgosPrincipal.current().orElse(null);
    access.check(principal, appId);
    requireApp(appId);
    LogsService.Plan plan = logs.plan(appId, withoutPaging(body), LogsService.MAX_LIMIT);
    return ResponseEnvelope.builder(logs.histogram(plan))
        .range(plan.from(), plan.to())
        .source(Source.RAW)
        .retentionExceeded(plan.retentionExceeded())
        .build();
  }

  /** The loggers of a range (14 §4.20). */
  @GetMapping(
      value = "/api/v1/apps/{appId}/logs/loggers",
      produces = MediaType.APPLICATION_JSON_VALUE)
  @Operation(
      operationId = "logs_loggers",
      summary = "The loggers of an application in a time range",
      description = "At most 200 loggers, most lines first; ranges up to 24 h.")
  @ArgosLimits(rangeMax = "24h", rowsMax = LogsService.MAX_LOGGERS, timeoutS = 10)
  @ArgosSource({"logs"})
  public ResponseEnvelope<List<LogSearch.LoggerCount>> loggers(
      @PathVariable("appId") int appId,
      @Parameter(description = "Range start, ISO-8601 UTC") @RequestParam("from") String from,
      @Parameter(description = "Range end, exclusive") @RequestParam("to") String to) {
    ArgosPrincipal principal = ArgosPrincipal.current().orElse(null);
    access.check(principal, appId);
    requireApp(appId);
    Instant start = QueryLimits.time("from", from);
    Instant end = QueryLimits.time("to", to);
    QueryLimits.range(start, end, QueryLimits.RAW_RANGE_MAX);
    return ResponseEnvelope.builder(logs.loggers(appId, start, end))
        .range(start, end)
        .source(Source.RAW)
        .build();
  }

  /** The lines of a trace (14 §4.20; the trace screen's Logs tab). */
  @GetMapping(value = "/api/v1/traces/{traceId}/logs", produces = MediaType.APPLICATION_JSON_VALUE)
  @Operation(
      operationId = "logs_trace",
      summary = "The collected log lines of a trace",
      description =
          "Every application the caller may see, oldest first, at most 1,000 lines; ranges up to"
              + " 24 h.")
  @ArgosLimits(rangeMax = "24h", rowsMax = LogsService.MAX_TRACE_LINES, timeoutS = 10)
  @ArgosSource({"logs", "postgres:instances"})
  public ResponseEnvelope<List<LogSearch.Row>> trace(
      @PathVariable("traceId") String traceId,
      @Parameter(description = "Range start, ISO-8601 UTC") @RequestParam("from") String from,
      @Parameter(description = "Range end, exclusive") @RequestParam("to") String to) {
    ArgosPrincipal principal = ArgosPrincipal.current().orElse(null);
    String trace = Ids.traceId("traceId", traceId);
    Instant start = QueryLimits.time("from", from);
    Instant end = QueryLimits.time("to", to);
    QueryLimits.range(start, end, QueryLimits.RAW_RANGE_MAX);
    List<LogSearch.Row> rows = logs.trace(trace, start, end, access.visibility(principal));
    // Defence in depth: the query is restricted to the visible applications already.
    List<LogSearch.Row> visible =
        rows.stream().filter(r -> access.canSee(principal, r.appId())).toList();
    return ResponseEnvelope.builder(visible)
        .range(start, end)
        .source(Source.RAW)
        .counts(visible.size(), visible.size())
        .build();
  }

  private void requireApp(int appId) {
    if (appId <= 0 || directory.app(appId).isEmpty()) {
      throw new ApiException(ErrorCode.NOT_FOUND).detail("appId", "unknown");
    }
  }

  private static LogSearch.Request withoutPaging(LogSearch.Request body) {
    if (body == null) {
      return null;
    }
    return new LogSearch.Request(body.from(), body.to(), body.filters(), null, null);
  }
}
