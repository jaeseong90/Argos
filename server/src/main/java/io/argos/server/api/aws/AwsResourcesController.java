/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.aws;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.alert.AlertStatusService;
import io.argos.server.alert.api.AlertUnitEntities;
import io.argos.server.alert.engine.ActiveAlert;
import io.argos.server.api.Envelope;
import io.argos.server.api.dashboard.TimeQueries;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.api.openapi.ArgosSource;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.entity.EntityCatalog;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityView;
import io.argos.server.storage.postgres.metricstore.MetricSeriesRepository;
import io.argos.server.storage.query.QueryParams;
import io.argos.server.storage.query.QueryRow;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The {@code aws_resource} entities of the AWS account connections (ADR-0011 C-347, docs/27 section
 * 4): the resources of the extra CloudWatch metrics (a load balancer, a queue, a function ...) and
 * the account and region entity that carries {@code aws_collection_ok}. A user sees the resources
 * of the connections whose teams they belong to (the entity catalog's visibility, the connection's
 * {@code teams}); administrators see all of them. The detail shows the newest value of every series
 * of the last {@value #LATEST_HOURS} hours and the open alerts that name the resource.
 */
@RestController
@RequiresRole(Role.VIEWER)
public class AwsResourcesController {

  private static final Logger LOG = LoggerFactory.getLogger(AwsResourcesController.class);

  /** Resources in one answer at most. */
  static final int MAX_RESOURCES = 500;

  /** Series of one detail at most. */
  static final int MAX_SERIES = 1_000;

  /** How far back the detail looks for the newest points. */
  static final int LATEST_HOURS = 3;

  private final EntityCatalog catalog;
  private final ObjectProvider<TimeQueries> time;
  private final ObjectProvider<MetricSeriesRepository> series;
  private final ObjectProvider<AlertStatusService> alerts;
  private final ObjectProvider<AlertUnitEntities> alertEntities;
  private final ObjectProvider<Clock> clock;

  public AwsResourcesController(
      EntityCatalog catalog,
      ObjectProvider<TimeQueries> time,
      ObjectProvider<MetricSeriesRepository> series,
      ObjectProvider<AlertStatusService> alerts,
      ObjectProvider<AlertUnitEntities> alertEntities,
      ObjectProvider<Clock> clock) {
    this.catalog = catalog;
    this.time = time;
    this.series = series;
    this.alerts = alerts;
    this.alertEntities = alertEntities;
    this.clock = clock;
  }

  /** An AWS resource (list item). */
  public record AwsResourceView(
      @JsonProperty("entity_id") String entityId,
      @Schema(
              description =
                  "The resource dimension's value (e.g. app/web/50dc6c495c0c9188), the namespace"
                      + " and region, or the connection name and region of the collection entity")
          @ArgosUntrusted
          String name,
      @Schema(
              description =
                  "aws:<account>:<region>:<namespace>:<dimension>=<value>,"
                      + " aws:<account>:<region>:<namespace> or aws:<account>:<region> (the"
                      + " collection entity)")
          @JsonProperty("identity_key")
          @ArgosUntrusted
          String identityKey,
      @Schema(description = "The 12-digit AWS account id") @JsonProperty("aws_account")
          @Nullable String awsAccount,
      @Nullable String region,
      @Schema(description = "The CloudWatch namespace; null for the collection entity")
          @ArgosUntrusted
          @Nullable String namespace,
      @ArgosUntrusted Map<String, String> tags,
      @Schema(description = "Open alerts that name the resource") @JsonProperty("open_alerts")
          int openAlerts,
      @JsonProperty("last_seen") Instant lastSeen) {}

  /** The newest point of one series. */
  public record AwsResourceMetricView(
      String name,
      @ArgosUntrusted Map<String, String> labels,
      @Nullable Double value,
      @Nullable Instant ts) {}

  /** An open alert that names the resource. */
  public record AwsResourceAlertView(
      @JsonProperty("event_id") String eventId,
      @JsonProperty("rule_id") String ruleId,
      @JsonProperty("rule_name") @ArgosUntrusted String ruleName,
      @Schema(allowableValues = {"warning", "critical"}) String severity,
      String state,
      @Nullable Double value,
      Instant since,
      @ArgosUntrusted Map<String, String> group) {}

  /** An AWS resource with its series and open alerts. */
  public record AwsResourceDetailView(
      AwsResourceView resource,
      @Schema(description = "The newest point of every series of the last 3 hours, by name")
          List<AwsResourceMetricView> metrics,
      List<AwsResourceAlertView> alerts) {}

  /**
   * The AWS resources the caller may see, by name; {@code aws_account}, {@code region} and {@code
   * namespace} filter, {@code q} matches part of the name or identity.
   */
  @GetMapping("/api/v1/aws/resources")
  @ArgosLimits(rowsMax = MAX_RESOURCES)
  @ArgosSource({"memory:entity_catalog", "memory:active_alerts"})
  public Envelope<List<AwsResourceView>> list(
      @RequestParam(name = "aws_account", required = false) @Nullable String awsAccount,
      @RequestParam(name = "region", required = false) @Nullable String region,
      @RequestParam(name = "namespace", required = false) @Nullable String namespace,
      @RequestParam(name = "q", required = false) @Nullable String q) {
    ArgosPrincipal principal = principal();
    Map<String, List<String>> filters = new LinkedHashMap<>();
    filter(filters, "aws_account", awsAccount);
    filter(filters, "cloud_region", region);
    filter(filters, "aws_namespace", namespace);
    if (q != null && q.strip().length() > 128) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED).detail("q", "too_long");
    }
    EntityCatalog.Page<EntityView> page =
        catalog.list(
            EntityKind.AWS_RESOURCE,
            q,
            filters,
            null,
            null,
            null,
            catalog.visibility(principal),
            null,
            MAX_RESOURCES);
    Map<Long, Integer> open = openAlerts();
    List<AwsResourceView> out = new ArrayList<>();
    for (EntityView v : page.items()) {
      out.add(view(v, open.getOrDefault(v.id(), 0)));
    }
    return Envelope.of(out, page.more());
  }

  /** One AWS resource. 404 when it is not an aws_resource entity or the caller may not see it. */
  @GetMapping("/api/v1/aws/resources/{entityId}")
  @ArgosLimits(rowsMax = MAX_SERIES)
  @ArgosSource({"memory:entity_catalog", "postgres:metric_series", "metric_point"})
  public Envelope<AwsResourceDetailView> get(@PathVariable("entityId") String entityId) {
    ArgosPrincipal principal = principal();
    long id;
    try {
      id = EntityIds.parse(entityId);
    } catch (IllegalArgumentException e) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("entityId", "invalid");
    }
    EntityView v =
        catalog
            .details(id)
            .map(EntityCatalog.Details::view)
            .filter(e -> e.kind() == EntityKind.AWS_RESOURCE)
            .orElse(null);
    if (v == null || !catalog.canSee(principal, id)) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    List<AwsResourceAlertView> open = new ArrayList<>();
    for (ActiveAlert a : alertsOf(id)) {
      open.add(
          new AwsResourceAlertView(
              a.eventId().toString(),
              a.ruleId().toString(),
              a.ruleName(),
              a.severity(),
              a.state(),
              a.value(),
              a.ts().truncatedTo(ChronoUnit.MILLIS),
              a.group()));
    }
    return Envelope.of(new AwsResourceDetailView(view(v, open.size()), metrics(id), open));
  }

  private static AwsResourceView view(EntityView v, int openAlerts) {
    return new AwsResourceView(
        EntityIds.format(v.id()),
        v.name(),
        v.identityKey(),
        v.tags().get("aws_account"),
        v.tags().get("cloud_region"),
        v.tags().get("aws_namespace"),
        new TreeMap<>(v.tags()),
        openAlerts,
        v.lastSeen().truncatedTo(ChronoUnit.MILLIS));
  }

  /** The newest point of every series of the entity, with the series' labels. */
  private List<AwsResourceMetricView> metrics(long id) {
    TimeQueries t = time.getIfAvailable();
    MetricSeriesRepository repo = series.getIfAvailable();
    if (t == null || repo == null) {
      return List.of();
    }
    Instant to = clock.getIfAvailable(Clock::systemUTC).instant().plusSeconds(60);
    Instant from = to.minus(Duration.ofHours(LATEST_HOURS));
    List<AwsResourceMetricView> out = new ArrayList<>();
    try {
      Map<String, Map<Long, Map<String, String>>> labels = new HashMap<>();
      QueryParams p =
          QueryParams.create().uint64("entity", id).dateTime("from", from).dateTime("to", to);
      for (QueryRow row : t.run("aws/resource_latest", p)) {
        Long seriesId = row.getLongOrNull("series_id");
        String name = row.getString("name");
        if (seriesId == null || name == null || out.size() >= MAX_SERIES) {
          continue;
        }
        Map<Long, Map<String, String>> byId =
            labels.computeIfAbsent(
                name,
                n -> {
                  Map<Long, Map<String, String>> m = new HashMap<>();
                  for (MetricSeriesRepository.SeriesRow s :
                      repo.resolve(n, List.of(id), Map.of(), from, to, MAX_SERIES)) {
                    m.put(s.seriesId(), s.labels());
                  }
                  return m;
                });
        Instant ts = row.getInstant("last_ts");
        out.add(
            new AwsResourceMetricView(
                name,
                new TreeMap<>(byId.getOrDefault(seriesId, Map.of())),
                row.getDoubleOrNull("last_v"),
                ts == null ? null : ts.truncatedTo(ChronoUnit.MILLIS)));
      }
    } catch (RuntimeException e) {
      LOG.debug("The newest points of an AWS resource failed: {}", e.getClass().getSimpleName());
    }
    return out;
  }

  /** Open alerts per entity they name (metric_query alerts by their group). */
  private Map<Long, Integer> openAlerts() {
    Map<Long, Integer> out = new HashMap<>();
    AlertStatusService s = alerts.getIfAvailable();
    AlertUnitEntities r = alertEntities.getIfAvailable();
    if (s == null || r == null) {
      return out;
    }
    try {
      for (ActiveAlert a : s.active()) {
        if (a.group().isEmpty()) {
          continue;
        }
        for (Long e : Set.copyOf(r.resolve(a.group()).entityIds())) {
          out.merge(e, 1, Integer::sum);
        }
      }
    } catch (RuntimeException e) {
      LOG.debug("Open alerts of AWS resources unavailable: {}", e.getClass().getSimpleName());
    }
    return out;
  }

  private List<ActiveAlert> alertsOf(long id) {
    List<ActiveAlert> out = new ArrayList<>();
    AlertStatusService s = alerts.getIfAvailable();
    AlertUnitEntities r = alertEntities.getIfAvailable();
    if (s == null || r == null) {
      return out;
    }
    try {
      for (ActiveAlert a : s.active()) {
        if (!a.group().isEmpty() && r.resolve(a.group()).entityIds().contains(id)) {
          out.add(a);
        }
      }
    } catch (RuntimeException e) {
      LOG.debug("Open alerts of an AWS resource unavailable: {}", e.getClass().getSimpleName());
    }
    return out;
  }

  private static void filter(Map<String, List<String>> filters, String key, @Nullable String v) {
    if (v != null && !v.isBlank()) {
      filters.put(key, List.of(v.strip()));
    }
  }

  private static ArgosPrincipal principal() {
    return ArgosPrincipal.current().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
  }
}
