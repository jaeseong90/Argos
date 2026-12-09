/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.metricstore;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosAudit;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.api.openapi.ArgosSource;
import io.argos.server.api.query.QueryLimits;
import io.argos.server.api.query.ResponseEnvelope;
import io.argos.server.api.query.SourcePlan;
import io.argos.server.api.query.SourceSelector;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.metricstore.DropLog;
import io.argos.server.metricstore.MetricQueryEngine;
import io.argos.server.metricstore.MetricQueryException;
import io.argos.server.metricstore.MetricStore;
import io.argos.server.metricstore.MetricStoreLimits;
import io.argos.server.metricstore.api.Aggregation;
import io.argos.server.metricstore.api.MetricCatalog;
import io.argos.server.metricstore.api.MetricQuery;
import io.argos.server.metricstore.api.MetricQueryResult;
import io.argos.server.metricstore.api.MetricTags;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The metrics API of the generic metric store (14 §4.24, ADR-0011 C-290, C-291, C-295 (2)): viewer
 * and above; every series read is of an entity the caller may see ({@code EntityAccess}, C-289):
 * the metric store's series and the agents' metrics through the read adapter (instance entities,
 * the application scope of C-276).
 *
 * <ul>
 *   <li>{@code POST /api/v1/metrics/query}: 1 to 10 queries over one range. A query that is invalid
 *       or too broad answers its own {@code error} and the others still run; an invalid range or
 *       step, or more than 10 queries, is 400 for the request.
 *   <li>{@code GET /api/v1/metrics/names}, {@code /tag-keys}, {@code /tag-values}: the pickers.
 * </ul>
 */
@RestController
@RequiresRole(Role.VIEWER)
public class MetricQueryController {

  /** Why the query POST writes no audit event (x-argos-audit: none). */
  private static final String NO_AUDIT =
      "A metric query reads stored series and changes nothing (16 §11.1 closed catalogue)";

  private static final Pattern QUERY_ID = Pattern.compile("[A-Za-z0-9_-]{1,32}");

  /** Request-level fields: an error in one of them fails the whole request. */
  private static final Set<String> REQUEST_FIELDS = Set.of("from", "to", "step");

  private final MetricQueryEngine engine;
  private final MetricCatalog catalog;
  private final MetricStore store;
  private final Clock clock;

  public MetricQueryController(
      MetricQueryEngine engine, MetricCatalog catalog, MetricStore store, Clock clock) {
    this.engine = engine;
    this.catalog = catalog;
    this.store = store;
    this.clock = clock;
  }

  /** Runs 1 to 10 metric queries (14 §4.24). */
  @PostMapping(value = "/api/v1/metrics/query", produces = MediaType.APPLICATION_JSON_VALUE)
  @Operation(
      operationId = "metrics_query",
      summary = "Query metric series by name, tags and labels",
      description =
          "1 to 10 queries over [from, to) (at most 366 days). Each query selects the series of"
              + " one metric whose tags and labels match every filter (reserved keys env, team,"
              + " service, instance, host, db_instance, db_vendor, version, device, device_namespace,"
              + " device_vendor, device_type, interface are entity tags, other"
              + " keys labels; at most 20 keys with 32 values each), aggregates each series over"
              + " time into steps (avg, sum, min, max, last; counters take sum or avg), then across"
              + " the series of each group (avg, sum, min, max, count; at most 4 group-by keys)."
              + " The source (raw, 1m, 1h) follows the range like the other time series. At most"
              + " 5,000 series are read and 500 groups returned (fewer for steps with more than 380"
              + " buckets), ranked by their last value. Only entities the caller may see count."
              + " A query beyond a limit answers its own error; the others still run.")
  @ArgosAudit(none = NO_AUDIT)
  @ArgosLimits(rangeMax = "366d", rowsMax = MetricStoreLimits.MAX_RESULT_VALUES, timeoutS = 10)
  @ArgosSource({
    "metric_point",
    "metric_point_1m",
    "metric_point_1h",
    "metric",
    "metric_1m",
    "metric_1h",
    "postgres:metric_series"
  })
  public ResponseEnvelope<MetricQueryViews.Response> query(
      @RequestBody(required = false) MetricQueryViews.@Nullable Request body) {
    ArgosPrincipal principal = ArgosPrincipal.current().orElse(null);
    if (body == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "A request body is required")
          .detail("body", "required");
    }
    Instant from = QueryLimits.time("from", body.from());
    Instant to = QueryLimits.time("to", body.to());
    Duration step = SourceSelector.parseStep(body.step());
    List<MetricQueryViews.QueryItem> items = body.queries();
    if (items == null || items.isEmpty()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "At least one query is required")
          .detail("queries", "missing");
    }
    if (items.size() > MetricStoreLimits.MAX_QUERIES_PER_REQUEST) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "A request has at most 10 queries")
          .detail("queries", "too_many");
    }
    List<MetricQueryViews.Result> results = new ArrayList<>();
    Set<String> ids = new HashSet<>();
    SourcePlan plan = null;
    boolean truncated = false;
    for (int i = 0; i < items.size(); i++) {
      MetricQueryViews.QueryItem item = items.get(i);
      String prefix = "queries[" + i + "].";
      if (item == null) {
        throw new ApiException(ErrorCode.INVALID_REQUEST, "A query is missing")
            .detail("queries[" + i + "]", "required");
      }
      String id = item.id() == null || item.id().isBlank() ? Integer.toString(i) : item.id();
      if (!QUERY_ID.matcher(id).matches()) {
        throw new ApiException(ErrorCode.INVALID_REQUEST, "A query id is not valid")
            .detail(prefix + "id", "invalid");
      }
      if (!ids.add(id)) {
        throw new ApiException(ErrorCode.INVALID_REQUEST, "Query ids must be unique")
            .detail(prefix + "id", "duplicate");
      }
      String name = item.name() == null ? "" : item.name().strip();
      try {
        MetricQuery query =
            new MetricQuery(
                name,
                item.filters(),
                aggregation(item.timeAggregation(), "time_aggregation"),
                aggregation(item.spaceAggregation(), "space_aggregation"),
                item.groupBy(),
                from,
                to,
                step);
        MetricQueryEngine.Answer answer = engine.run(query, principal);
        if (plan == null) {
          plan = answer.plan();
        }
        truncated |= answer.result().truncated();
        results.add(result(id, answer));
      } catch (MetricQueryException e) {
        if (REQUEST_FIELDS.contains(e.field())) {
          throw e.toApiException("");
        }
        results.add(failed(id, name, e, prefix));
      }
    }
    ResponseEnvelope.Builder<MetricQueryViews.Response> envelope =
        ResponseEnvelope.builder(new MetricQueryViews.Response(List.copyOf(results)))
            .range(from, to)
            .truncated(truncated);
    if (plan != null) {
      envelope.plan(plan);
    }
    return envelope.build();
  }

  /** The metric names for a picker (14 §4.24). */
  @GetMapping(value = "/api/v1/metrics/names", produces = MediaType.APPLICATION_JSON_VALUE)
  @Operation(
      operationId = "metrics_names_list",
      summary = "Metric names",
      description =
          "Names starting with prefix (lower-case letters, digits, underscore; empty: every"
              + " name), of entities of entity_kind (service, instance, host, database, network_device,"
              + " network_interface; absent:"
              + " every kind), that the caller may see, sorted, at most limit (1 to 1,000, default"
              + " 200; meta.truncated when cut). The agents' metrics have entity_kind instance.")
  @ArgosLimits(rowsMax = MetricStoreLimits.MAX_CATALOG_NAMES, timeoutS = 10)
  @ArgosSource({"postgres:metric_series", "metric_1h"})
  public ResponseEnvelope<List<MetricQueryViews.Name>> names(
      @Parameter(description = "Name prefix") @RequestParam(value = "prefix", required = false)
          @Nullable String prefix,
      @Parameter(description = "service, instance, host or database")
          @RequestParam(value = "entity_kind", required = false)
          @Nullable String entityKind,
      @RequestParam(value = "limit", required = false) @Nullable Integer limit) {
    ArgosPrincipal principal = ArgosPrincipal.current().orElse(null);
    EntityKind kind = null;
    if (entityKind != null && !entityKind.isBlank()) {
      try {
        kind = EntityKind.of(entityKind);
      } catch (IllegalArgumentException e) {
        throw new ApiException(ErrorCode.INVALID_REQUEST, "Unknown entity kind")
            .detail("entity_kind", "unsupported_value");
      }
    }
    int max = QueryLimits.limit("limit", limit, 200, MetricStoreLimits.MAX_CATALOG_NAMES);
    List<MetricCatalog.MetricName> names;
    try {
      names = catalog.names(prefix == null ? "" : prefix, kind, max, principal);
    } catch (MetricQueryException e) {
      throw e.toApiException("");
    }
    Instant now = clock.instant();
    DropLog drops = store.drops();
    List<MetricQueryViews.Name> out = new ArrayList<>();
    for (MetricCatalog.MetricName n : names) {
      long dropped = 0;
      for (DropLog.Drop d : drops.forName(n.name(), now)) {
        dropped += d.points();
      }
      out.add(
          new MetricQueryViews.Name(
              n.name(),
              n.kind().name().toLowerCase(Locale.ROOT),
              n.unit(),
              n.entityKind().key(),
              n.seriesCount(),
              dropped));
    }
    return ResponseEnvelope.builder(List.copyOf(out)).truncated(out.size() >= max).build();
  }

  /** The tag and label keys of a metric (14 §4.24). */
  @GetMapping(value = "/api/v1/metrics/tag-keys", produces = MediaType.APPLICATION_JSON_VALUE)
  @Operation(
      operationId = "metrics_tag_keys_list",
      summary = "Tag and label keys of a metric",
      description =
          "The reserved entity tag keys present on the entities that report the metric, then the"
              + " label keys of its series, of what the caller may see.")
  @ArgosLimits(rowsMax = MetricStoreLimits.MAX_CATALOG_VALUES, timeoutS = 10)
  @ArgosSource({"postgres:metric_series", "metric_1h"})
  public ResponseEnvelope<List<MetricQueryViews.TagKey>> tagKeys(
      @RequestParam("name") String name) {
    ArgosPrincipal principal = ArgosPrincipal.current().orElse(null);
    List<String> keys;
    try {
      keys = catalog.tagKeys(name == null ? "" : name.strip(), principal);
    } catch (MetricQueryException e) {
      throw e.toApiException("");
    }
    List<MetricQueryViews.TagKey> out = new ArrayList<>();
    for (String k : keys) {
      out.add(new MetricQueryViews.TagKey(k, MetricTags.RESERVED.contains(k)));
    }
    return ResponseEnvelope.builder(List.copyOf(out)).build();
  }

  /** The values of a tag or label of a metric (14 §4.24). */
  @GetMapping(value = "/api/v1/metrics/tag-values", produces = MediaType.APPLICATION_JSON_VALUE)
  @Operation(
      operationId = "metrics_tag_values_list",
      summary = "Values of a tag or label of a metric",
      description =
          "The values of key (a reserved entity tag key or a label key) among the series of the"
              + " metric the caller may see, starting with prefix, sorted, at most limit (1 to"
              + " 1,000, default 200; meta.truncated when cut).")
  @ArgosLimits(rowsMax = MetricStoreLimits.MAX_CATALOG_VALUES, timeoutS = 10)
  @ArgosSource({"postgres:metric_series", "metric_1h"})
  public ResponseEnvelope<List<String>> tagValues(
      @RequestParam("name") String name,
      @RequestParam("key") String key,
      @RequestParam(value = "prefix", required = false) @Nullable String prefix,
      @RequestParam(value = "limit", required = false) @Nullable Integer limit) {
    ArgosPrincipal principal = ArgosPrincipal.current().orElse(null);
    int max = QueryLimits.limit("limit", limit, 200, MetricStoreLimits.MAX_CATALOG_VALUES);
    List<String> values;
    try {
      values =
          catalog.tagValues(
              name == null ? "" : name.strip(),
              key == null ? "" : key.strip(),
              prefix == null ? "" : prefix,
              max,
              principal);
    } catch (MetricQueryException e) {
      throw e.toApiException("");
    }
    return ResponseEnvelope.builder(List.copyOf(values)).truncated(values.size() >= max).build();
  }

  // --- helpers ---------------------------------------------------------------------------------

  private static Aggregation aggregation(@Nullable String value, String field) {
    if (value == null || value.isBlank()) {
      return Aggregation.AVG;
    }
    try {
      return Aggregation.of(value);
    } catch (IllegalArgumentException e) {
      throw new MetricQueryException(
          ErrorCode.INVALID_REQUEST,
          "The aggregation is not supported",
          field,
          "unsupported_value");
    }
  }

  private static MetricQueryViews.Result result(String id, MetricQueryEngine.Answer answer) {
    MetricQueryResult r = answer.result();
    List<MetricQueryViews.Series> series = new ArrayList<>();
    for (MetricQueryResult.Series s : r.series()) {
      series.add(new MetricQueryViews.Series(Map.copyOf(s.group()), s.values()));
    }
    List<MetricQueryViews.Warning> warnings = new ArrayList<>();
    for (MetricQueryEngine.Warning w : answer.warnings()) {
      warnings.add(new MetricQueryViews.Warning(w.code(), w.reason(), w.points(), w.last()));
    }
    return new MetricQueryViews.Result(
        id,
        r.name(),
        r.kind() == null ? null : r.kind().name().toLowerCase(Locale.ROOT),
        r.unit(),
        r.source(),
        r.step().toSeconds(),
        r.timestamps(),
        List.copyOf(series),
        r.truncated(),
        answer.seriesRead(),
        List.copyOf(warnings),
        null);
  }

  private static MetricQueryViews.Result failed(
      String id, String name, MetricQueryException e, String prefix) {
    return new MetricQueryViews.Result(
        id,
        name,
        null,
        null,
        null,
        0,
        List.of(),
        List.of(),
        false,
        0,
        List.of(),
        new MetricQueryViews.QueryError(
            e.code().code(), e.getMessage(), prefix + e.field(), e.reason()));
  }
}
