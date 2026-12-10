/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.report;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The snapshot of a report (ADR-0010 C-275 (2), (3); 14 §4.19): stored in PostgreSQL {@code
 * reports.body} when the report is made and returned unchanged later, so the report that was sent
 * and the one opened later are the same. Version {@value #SCHEMA_VERSION}; a later version only
 * adds fields (old snapshots stay readable).
 *
 * <p>Values are raw (not formatted): counts, ratios (0.0123 = 1.23 %), milliseconds, minutes. Each
 * KPI carries the value of the period and of the previous period of equal length; the screen and
 * the messages apply the 15 §13.1 change rules (rounding before sign and colour, percentage points
 * for ratios, ×N from ten times, grey below 30 requests in either period). Collected names (service
 * names, normalized SQL, exception classes, host names, versions) are cut to a few hundred
 * characters and are text only (16 §9); user ids, client addresses and bind values are never part
 * of a report.
 *
 * @param schemaVersion the snapshot format version ({@value #SCHEMA_VERSION})
 * @param kind {@code daily} or {@code weekly}
 * @param scope what the report covers
 * @param period the period
 * @param previous the comparison period (equal length, right before)
 * @param transactionKind the transaction kind the figures count ({@code HTTP})
 * @param kpis the key figures
 * @param trend the trend by local hour (daily) or local day (weekly)
 * @param apps one row per application (all-applications reports; empty for one application)
 * @param topServices the services with the most total time (at least 30 requests), at most 5
 * @param topSql the SQL statements with the most total time, at most 5
 * @param topErrors the error groups with the most occurrences, at most 5
 * @param topHosts the outgoing call hosts with the most errors, then the most time, at most 5
 * @param alerts the alerts of the period
 * @param deploys the deploy markers of the period, newest first, at most 50
 * @param notes what the figures could not cover
 * @param network the network availability and link utilisation of the period (all-applications
 *     reports with network devices; docs/26 3.1.7, ADR-0011 C-325), or null
 */
@Schema(name = "ReportBody")
public record ReportBody(
    @JsonProperty("schema_version") int schemaVersion,
    @Schema(allowableValues = {"daily", "weekly"}) String kind,
    Scope scope,
    Period period,
    Period previous,
    @JsonProperty("transaction_kind") String transactionKind,
    Kpis kpis,
    Trend trend,
    List<AppRow> apps,
    @JsonProperty("top_services") List<ServiceRow> topServices,
    @JsonProperty("top_sql") List<SqlRow> topSql,
    @JsonProperty("top_errors") List<ErrorRow> topErrors,
    @JsonProperty("top_hosts") List<HostRow> topHosts,
    Alerts alerts,
    List<Deploy> deploys,
    Notes notes,
    @Nullable Network network) {

  /** The current snapshot version. */
  public static final int SCHEMA_VERSION = 1;

  /** Rows of a top list. */
  public static final int TOP = 5;

  public ReportBody {
    apps = List.copyOf(apps);
    topServices = List.copyOf(topServices);
    topSql = List.copyOf(topSql);
    topErrors = List.copyOf(topErrors);
    topHosts = List.copyOf(topHosts);
    deploys = List.copyOf(deploys);
  }

  /** A snapshot without the network section. */
  public ReportBody(
      int schemaVersion,
      String kind,
      Scope scope,
      Period period,
      Period previous,
      String transactionKind,
      Kpis kpis,
      Trend trend,
      List<AppRow> apps,
      List<ServiceRow> topServices,
      List<SqlRow> topSql,
      List<ErrorRow> topErrors,
      List<HostRow> topHosts,
      Alerts alerts,
      List<Deploy> deploys,
      Notes notes) {
    this(
        schemaVersion,
        kind,
        scope,
        period,
        previous,
        transactionKind,
        kpis,
        trend,
        apps,
        topServices,
        topSql,
        topErrors,
        topHosts,
        alerts,
        deploys,
        notes,
        null);
  }

  /** The snapshot with a network section. */
  public ReportBody withNetwork(@Nullable Network value) {
    return new ReportBody(
        schemaVersion,
        kind,
        scope,
        period,
        previous,
        transactionKind,
        kpis,
        trend,
        apps,
        topServices,
        topSql,
        topErrors,
        topHosts,
        alerts,
        deploys,
        notes,
        value);
  }

  /**
   * The network section (docs/26 3.1.7, ADR-0011 C-325): every network device, because an
   * all-applications report is only for users that see every device (PD-5).
   *
   * @param devices the network devices
   * @param deviceAvailability the mean availability of the devices with data (1 - the average of
   *     {@code snmp_device_down}), 0.0 to 1.0, or null
   * @param criticalLinks the critical interfaces
   * @param criticalLinkAvailability the mean availability of the critical interfaces with data (1 -
   *     the average of {@code snmp_if_link_down}), or null
   * @param deviceDowns the device down events of the period
   * @param lowestAvailability the devices with the lowest availability, at most 5
   * @param topUtilization the interfaces with the highest utilisation, at most 5
   * @param mostDowns the devices that went down most often, at most 5
   */
  @Schema(name = "ReportNetwork")
  public record Network(
      int devices,
      @JsonProperty("device_availability") @Nullable Double deviceAvailability,
      @JsonProperty("critical_links") int criticalLinks,
      @JsonProperty("critical_link_availability") @Nullable Double criticalLinkAvailability,
      @JsonProperty("device_downs") long deviceDowns,
      @JsonProperty("lowest_availability") List<NetworkDevice> lowestAvailability,
      @JsonProperty("top_utilization") List<NetworkLink> topUtilization,
      @JsonProperty("most_downs") List<NetworkDevice> mostDowns) {

    public Network {
      lowestAvailability = List.copyOf(lowestAvailability);
      topUtilization = List.copyOf(topUtilization);
      mostDowns = List.copyOf(mostDowns);
    }
  }

  /**
   * A device of the network section.
   *
   * @param entityId the NETWORK_DEVICE entity
   * @param name its name
   * @param availability its availability of the period, or null
   * @param downs its down events of the period
   */
  @Schema(name = "ReportNetworkDevice")
  public record NetworkDevice(
      @JsonProperty("entity_id") String entityId,
      @ArgosUntrusted String name,
      @Nullable Double availability,
      long downs) {}

  /**
   * An interface of the network section.
   *
   * @param entityId the NETWORK_INTERFACE entity
   * @param device its device's name
   * @param name the interface name
   * @param maxUtilization the highest utilisation of the period, percent
   * @param avgUtilization the average utilisation, percent (the larger direction)
   */
  @Schema(name = "ReportNetworkLink")
  public record NetworkLink(
      @JsonProperty("entity_id") String entityId,
      @ArgosUntrusted String device,
      @ArgosUntrusted String name,
      @JsonProperty("max_utilization") @Nullable Double maxUtilization,
      @JsonProperty("avg_utilization") @Nullable Double avgUtilization) {}

  /**
   * What a report covers.
   *
   * @param appId the application, or null for all applications
   * @param appName the application's name, or null
   * @param env the application's environment, or the environment filter of all applications, or
   *     null (every environment)
   */
  @Schema(name = "ReportScope")
  public record Scope(
      @JsonProperty("app_id") @Nullable Integer appId,
      @JsonProperty("app_name") @ArgosUntrusted @Nullable String appName,
      @ArgosUntrusted @Nullable String env) {}

  /**
   * A period.
   *
   * @param from start (UTC)
   * @param to end (exclusive)
   * @param timezone the time zone the days are counted in ({@code argos.server.timezone})
   * @param firstDay the first local day ({@code yyyy-MM-dd})
   * @param lastDay the last local day, inclusive
   */
  @Schema(name = "ReportPeriod")
  public record Period(
      Instant from,
      Instant to,
      String timezone,
      @JsonProperty("first_day") String firstDay,
      @JsonProperty("last_day") String lastDay) {}

  /**
   * A count of the period and of the previous one.
   *
   * @param current this period
   * @param previous the previous period
   */
  @Schema(name = "ReportCount")
  public record Count(long current, long previous) {}

  /**
   * A value of the period and of the previous one (null where there is none).
   *
   * @param current this period
   * @param previous the previous period
   */
  @Schema(name = "ReportValue")
  public record Value(@Nullable Double current, @Nullable Double previous) {}

  /**
   * The key figures.
   *
   * @param requests transactions of the kind
   * @param errors failed transactions
   * @param errorRate errors / requests
   * @param p95Ms the p95 response time (DD state merge, C-53); null for all applications (it does
   *     not merge across applications)
   * @param apdex the Apdex of the services ((satisfied + tolerating / 2) / requests, each service's
   *     T, D-17); null for all applications
   * @param outageMinutes minutes of collection outages (D-18), the instances' and the server's
   *     summed
   */
  @Schema(name = "ReportKpis")
  public record Kpis(
      Count requests,
      Count errors,
      @JsonProperty("error_rate") Value errorRate,
      @JsonProperty("p95_ms") Value p95Ms,
      Value apdex,
      @JsonProperty("outage_minutes") Value outageMinutes) {}

  /**
   * The trend.
   *
   * @param bucket {@code 1h} (daily) or {@code 1d} (weekly)
   * @param buckets the buckets in time order (a daylight saving day has 23 or 25 hours)
   */
  @Schema(name = "ReportTrend")
  public record Trend(@Schema(allowableValues = {"1h", "1d"}) String bucket, List<Bucket> buckets) {

    public Trend {
      buckets = List.copyOf(buckets);
    }
  }

  /**
   * One trend bucket.
   *
   * @param from start
   * @param to end (exclusive)
   * @param requests transactions
   * @param errors failed transactions
   * @param errorRate errors / requests, null without requests
   * @param avgMs the mean response time, null without requests (a sum, exact for every bucket;
   *     percentiles of local buckets cannot be added up from UTC-aligned rollups)
   */
  @Schema(name = "ReportBucket")
  public record Bucket(
      Instant from,
      Instant to,
      long requests,
      long errors,
      @JsonProperty("error_rate") @Nullable Double errorRate,
      @JsonProperty("avg_ms") @Nullable Double avgMs) {}

  /**
   * One application of an all-applications report.
   *
   * @param appId the application
   * @param appName its name
   * @param env its environment
   * @param requests transactions of the period and the previous one
   * @param errors failed transactions of the period
   * @param errorRate error rates of both periods
   * @param p95Ms p95 of both periods
   * @param outageMinutes collection outage minutes of the period
   * @param alerts first FIRING transitions of the period
   */
  @Schema(name = "ReportAppRow")
  public record AppRow(
      @JsonProperty("app_id") int appId,
      @JsonProperty("app_name") @ArgosUntrusted String appName,
      @ArgosUntrusted String env,
      Count requests,
      long errors,
      @JsonProperty("error_rate") Value errorRate,
      @JsonProperty("p95_ms") Value p95Ms,
      @JsonProperty("outage_minutes") double outageMinutes,
      long alerts) {}

  /**
   * A service of the top list.
   *
   * @param serviceId dictionary key
   * @param service name
   * @param requests transactions
   * @param errors failed transactions
   * @param errorRate error rate
   * @param sumMs total response time
   * @param avgMs mean response time
   * @param p95Ms p95
   * @param apdex Apdex, null without non-batch transactions
   */
  @Schema(name = "ReportServiceRow")
  public record ServiceRow(
      @JsonProperty("service_id") String serviceId,
      @ArgosUntrusted @Nullable String service,
      long requests,
      long errors,
      @JsonProperty("error_rate") @Nullable Double errorRate,
      @JsonProperty("sum_ms") long sumMs,
      @JsonProperty("avg_ms") @Nullable Double avgMs,
      @JsonProperty("p95_ms") @Nullable Double p95Ms,
      @Nullable Double apdex) {}

  /**
   * A SQL statement of the top list (complete counts, D-12; percentiles estimated, C-14).
   *
   * @param sqlId dictionary key
   * @param sqlNormalized normalized text (no bind values), cut
   * @param sqlTruncated whether it was cut
   * @param dbName the data source target, or null
   * @param count executions
   * @param errors failed executions
   * @param sumMs total time
   * @param avgMs mean time
   * @param p95Ms estimated p95
   */
  @Schema(name = "ReportSqlRow")
  public record SqlRow(
      @JsonProperty("sql_id") String sqlId,
      @JsonProperty("sql_normalized") @ArgosUntrusted @Nullable String sqlNormalized,
      @JsonProperty("sql_truncated") boolean sqlTruncated,
      @JsonProperty("db_name") @ArgosUntrusted @Nullable String dbName,
      long count,
      long errors,
      @JsonProperty("sum_ms") long sumMs,
      @JsonProperty("avg_ms") @Nullable Double avgMs,
      @JsonProperty("p95_ms") @Nullable Double p95Ms) {}

  /**
   * An error group of the top list.
   *
   * @param groupId the group fingerprint
   * @param errorClass the exception class
   * @param messagePattern the masked message pattern, cut
   * @param count occurrences in the period
   * @param isNew first seen ever within the period
   * @param regressed resolved before and seen again (14 §4.8)
   * @param firstSeen first occurrence ever, or null
   * @param lastSeen last occurrence in the period
   */
  @Schema(name = "ReportErrorRow")
  public record ErrorRow(
      @JsonProperty("group_id") String groupId,
      @JsonProperty("error_class") @ArgosUntrusted @Nullable String errorClass,
      @JsonProperty("message_pattern") @ArgosUntrusted @Nullable String messagePattern,
      long count,
      @JsonProperty("is_new") boolean isNew,
      boolean regressed,
      @JsonProperty("first_seen") @Nullable Instant firstSeen,
      @JsonProperty("last_seen") Instant lastSeen) {}

  /**
   * An outgoing call host of the top list.
   *
   * @param hostId dictionary key
   * @param host name
   * @param count calls
   * @param errors failed calls (timeouts and connection failures among them)
   * @param timeouts timeouts
   * @param connectFailures connection failures
   * @param sumMs total time
   * @param avgMs mean time
   * @param p95Ms estimated p95
   */
  @Schema(name = "ReportHostRow")
  public record HostRow(
      @JsonProperty("host_id") String hostId,
      @ArgosUntrusted @Nullable String host,
      long count,
      long errors,
      long timeouts,
      @JsonProperty("connect_failures") long connectFailures,
      @JsonProperty("sum_ms") long sumMs,
      @JsonProperty("avg_ms") @Nullable Double avgMs,
      @JsonProperty("p95_ms") @Nullable Double p95Ms) {}

  /**
   * The alerts of the period (application alerts; server self alerts are not part of reports).
   *
   * @param critical alerts that fired with severity critical
   * @param warn alerts that fired with severity warn
   * @param previousTotal alerts that fired in the previous period
   * @param topRules the rules that fired most, at most 5
   * @param avgTimeToAckS mean seconds from firing to acknowledgement, or null
   * @param avgTimeToResolveS mean seconds from firing to resolution, or null
   * @param open alerts still firing or acknowledged at the end of the period
   */
  @Schema(name = "ReportAlerts")
  public record Alerts(
      long critical,
      long warn,
      @JsonProperty("previous_total") long previousTotal,
      @JsonProperty("top_rules") List<AlertRule> topRules,
      @JsonProperty("avg_time_to_ack_s") @Nullable Double avgTimeToAckS,
      @JsonProperty("avg_time_to_resolve_s") @Nullable Double avgTimeToResolveS,
      long open) {

    public Alerts {
      topRules = List.copyOf(topRules);
    }
  }

  /**
   * A rule of the alert summary.
   *
   * @param ruleId the rule
   * @param name its name (operator text)
   * @param firings times it fired in the period
   */
  @Schema(name = "ReportAlertRule")
  public record AlertRule(
      @JsonProperty("rule_id") String ruleId, @ArgosUntrusted String name, long firings) {}

  /**
   * A deploy marker.
   *
   * @param ts time
   * @param appId the application
   * @param appName its name
   * @param version the deployed version, or null
   * @param title the marker title, or null
   */
  @Schema(name = "ReportDeploy")
  public record Deploy(
      Instant ts,
      @JsonProperty("app_id") int appId,
      @JsonProperty("app_name") @ArgosUntrusted String appName,
      @ArgosUntrusted @Nullable String version,
      @ArgosUntrusted @Nullable String title) {}

  /**
   * What the figures could not cover.
   *
   * @param retentionExceeded part of a period is older than a raw or rollup retention (figures may
   *     be incomplete)
   * @param appsTruncated more than 500 applications: the first 500 by name are listed
   * @param servicesTruncated more than 500 services: the Apdex covers the 500 with the most time
   * @param trendUnavailable the trend could not be read on a grid of this time zone
   */
  @Schema(name = "ReportNotes")
  public record Notes(
      @JsonProperty("retention_exceeded") boolean retentionExceeded,
      @JsonProperty("apps_truncated") boolean appsTruncated,
      @JsonProperty("services_truncated") boolean servicesTruncated,
      @JsonProperty("trend_unavailable") boolean trendUnavailable) {}
}
