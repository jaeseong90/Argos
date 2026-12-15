/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.logs;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.argos.server.api.query.ResponseEnvelope;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The request and result types of the log API (14 §4.20, ADR-0010 C-280 (7), ADR-0011 C-340):
 * {@code POST /apps/{appId}/logs/search}, {@code /logs/export}, {@code /logs/histogram}, {@code GET
 * /apps/{appId}/logs/loggers}, {@code GET /traces/{traceId}/logs} and the lines of every visible
 * application and host, {@code POST /logs/search}, {@code /logs/export}, {@code /logs/histogram}
 * and {@code GET /logs/facets}.
 */
public final class LogSearch {

  private LogSearch() {}

  /**
   * A search (and the histogram and export, which ignore {@code cursor} and {@code limit}).
   *
   * @param from range start (ISO-8601 UTC), required
   * @param to range end (exclusive), required, at most 24 h after {@code from}
   * @param filters the filters, all optional
   * @param cursor {@code meta.next_cursor} of the previous page
   * @param limit page size, 1 to 500 (default 100)
   */
  @Schema(name = "LogSearchRequest")
  public record Request(
      @JsonProperty("from")
          @Schema(
              description = "Range start, ISO-8601 UTC (required)",
              example = "2026-12-04T09:00:00Z")
          String from,
      @JsonProperty("to")
          @Schema(description = "Range end, exclusive, at most 24 h after from (required)")
          String to,
      @JsonProperty("filters") @Nullable Filters filters,
      @JsonProperty("cursor") @Nullable String cursor,
      @JsonProperty("limit") @Nullable Integer limit) {}

  /**
   * The filters. Arrays hold at most 100 values, text filters at most 1 KB.
   *
   * @param env an environment of the application or host
   * @param instanceId instances (Java agent lines only)
   * @param level levels ({@code ERROR}, {@code WARN}, {@code INFO}); none: all
   * @param logger a logger name prefix
   * @param q search text
   * @param match {@code token} (default: every word of {@code q} is a whole token of the message or
   *     stack, case-sensitive, indexed) or {@code substring} ({@code q} anywhere, case-insensitive,
   *     within the query limits)
   * @param txId the lines of one transaction (unsigned decimal)
   * @param traceId the lines of one trace (32 hex digits)
   * @param source sources ({@code java}, {@code file}, a {@code --log} source name, {@code nginx},
   *     {@code nginx_error}, {@code journald}); none: all
   * @param appId applications (the {@code /logs} endpoints only)
   * @param hostEntityId host entities, unsigned decimal (the {@code /logs} endpoints only)
   * @param file a file path prefix (host agent lines)
   */
  @Schema(name = "LogSearchFilters")
  public record Filters(
      @JsonProperty("env") @Nullable String env,
      @JsonProperty("instance_id") @Nullable List<Integer> instanceId,
      @JsonProperty("level")
          @Schema(description = "ERROR, WARN or INFO; none or empty: every level")
          @Nullable List<String> level,
      @JsonProperty("logger") @Schema(description = "Logger name prefix") @Nullable String logger,
      @JsonProperty("q") @Schema(description = "Search text") @Nullable String q,
      @JsonProperty("match")
          @Schema(
              allowableValues = {"token", "substring"},
              description =
                  "token (default): every word of q is a whole token (case-sensitive, indexed);"
                      + " substring: q anywhere, case-insensitive, within the query limits")
          @Nullable String match,
      @JsonProperty("tx_id") @Nullable String txId,
      @JsonProperty("trace_id") @Nullable String traceId,
      @JsonProperty("source")
          @Schema(
              description =
                  "Sources: java (Java agent), file (a --log file without a name) or the name given"
                      + " with --log <glob>=<name>, nginx, nginx_error, journald; none: every source")
          @Nullable List<String> source,
      @JsonProperty("app_id")
          @Schema(
              description =
                  "Applications (POST /logs/* only): with host_entity_id, the lines of these"
                      + " applications and hosts; neither: every visible application and host")
          @Nullable List<Integer> appId,
      @JsonProperty("host_entity_id")
          @Schema(
              description =
                  "Host entities, unsigned decimal (POST /logs/* only): the host agent lines of"
                      + " these hosts and the Java lines of the instances running on them (of"
                      + " the applications the caller may see)")
          @Nullable List<String> hostEntityId,
      @JsonProperty("file") @Schema(description = "File path prefix (lines of the host agent)")
          @Nullable String file) {

    /** No filter. */
    public static Filters none() {
      return new Filters(null, null, null, null, null, null, null, null, null, null, null, null);
    }
  }

  /**
   * One log line. Every text is collected data, masked by the agent and the server.
   *
   * @param ts time of the line
   * @param appId application
   * @param env environment
   * @param instanceId instance
   * @param instance instance name, null when unknown
   * @param level {@code ERROR}, {@code WARN} or {@code INFO}
   * @param logger logger name
   * @param thread thread name
   * @param message the message (at most 8 KiB)
   * @param txId the transaction of the line, null outside one
   * @param traceId its trace (32 hex digits), null outside one
   * @param exceptionClass the logged throwable's class, null without one
   * @param stack the throwable as text, null without one
   * @param truncated message or stack was cut by the agent
   * @param mdc the {@code logs.mdc-keys} values
   * @param source where the line comes from: {@code java} (Java agent) or a host agent source
   * @param hostEntityId the host entity of a host agent line, null for a Java agent line
   * @param host the host name of a host agent line, null when unknown
   * @param file the file of a host agent file line, null otherwise
   * @param attributes the parsed fields of a host agent line (nginx access and error lines, the
   *     journal unit), masked like the message
   */
  @Schema(name = "LogRow")
  public record Row(
      @JsonProperty("ts") @Schema(requiredMode = RequiredMode.REQUIRED) Instant ts,
      @JsonProperty("app_id") @Schema(requiredMode = RequiredMode.REQUIRED) int appId,
      @JsonProperty("env") @ArgosUntrusted @Schema(requiredMode = RequiredMode.REQUIRED) String env,
      @JsonProperty("instance_id") @Schema(requiredMode = RequiredMode.REQUIRED) int instanceId,
      @JsonProperty("instance") @ArgosUntrusted @Nullable String instance,
      @JsonProperty("level")
          @Schema(
              requiredMode = RequiredMode.REQUIRED,
              allowableValues = {"ERROR", "WARN", "INFO"})
          String level,
      @JsonProperty("logger") @ArgosUntrusted @Schema(requiredMode = RequiredMode.REQUIRED)
          String logger,
      @JsonProperty("thread") @ArgosUntrusted @Schema(requiredMode = RequiredMode.REQUIRED)
          String thread,
      @JsonProperty("message") @ArgosUntrusted @Schema(requiredMode = RequiredMode.REQUIRED)
          String message,
      @JsonProperty("tx_id") @Nullable String txId,
      @JsonProperty("trace_id") @Nullable String traceId,
      @JsonProperty("exception_class") @ArgosUntrusted @Nullable String exceptionClass,
      @JsonProperty("stack") @ArgosUntrusted @Nullable String stack,
      @JsonProperty("truncated") @Schema(requiredMode = RequiredMode.REQUIRED) boolean truncated,
      @JsonProperty("mdc") @ArgosUntrusted @Schema(requiredMode = RequiredMode.REQUIRED)
          Map<String, String> mdc,
      @JsonProperty("source") @ArgosUntrusted @Schema(requiredMode = RequiredMode.REQUIRED)
          String source,
      @JsonProperty("host_entity_id")
          @Schema(description = "Host entity of a host agent line (unsigned decimal)")
          @Nullable String hostEntityId,
      @JsonProperty("host") @ArgosUntrusted @Nullable String host,
      @JsonProperty("file") @ArgosUntrusted @Nullable String file,
      @JsonProperty("attributes")
          @ArgosUntrusted
          @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description =
                  "Parsed fields of a host agent line, for example http.status, http.path,"
                      + " nginx.request_time, nginx.upstream_failure, journald.unit")
          Map<String, String> attributes) {}

  /**
   * The JSON response of the search (documentation type of the envelope).
   *
   * @param data the page
   * @param meta {@code shown}, {@code total}, {@code next_cursor}, range, source
   */
  @Schema(name = "LogSearchResponse")
  public record Response(
      @JsonProperty("data") @Schema(requiredMode = RequiredMode.REQUIRED) List<Row> data,
      @JsonProperty("meta") @Schema(requiredMode = RequiredMode.REQUIRED)
          ResponseEnvelope.Meta meta) {}

  /**
   * One bucket of the level histogram.
   *
   * @param ts bucket start
   * @param error ERROR lines
   * @param warn WARN lines
   * @param info INFO lines
   */
  @Schema(name = "LogHistogramBucket")
  public record Bucket(
      @JsonProperty("ts") @Schema(requiredMode = RequiredMode.REQUIRED) Instant ts,
      @JsonProperty("error") @Schema(requiredMode = RequiredMode.REQUIRED) long error,
      @JsonProperty("warn") @Schema(requiredMode = RequiredMode.REQUIRED) long warn,
      @JsonProperty("info") @Schema(requiredMode = RequiredMode.REQUIRED) long info) {}

  /**
   * The level histogram.
   *
   * @param stepSeconds bucket width
   * @param buckets non-empty buckets, oldest first
   */
  @Schema(name = "LogHistogram")
  public record Histogram(
      @JsonProperty("step_seconds") @Schema(requiredMode = RequiredMode.REQUIRED) int stepSeconds,
      @JsonProperty("buckets") @Schema(requiredMode = RequiredMode.REQUIRED)
          List<Bucket> buckets) {}

  /**
   * A value of a facet and its lines in the range.
   *
   * @param value the source or file
   * @param count lines
   */
  @Schema(name = "LogFacetValue")
  public record FacetValue(
      @JsonProperty("value") @ArgosUntrusted @Schema(requiredMode = RequiredMode.REQUIRED)
          String value,
      @JsonProperty("count") @Schema(requiredMode = RequiredMode.REQUIRED) long count) {}

  /**
   * A host of the range and its lines.
   *
   * @param entityId the host entity (unsigned decimal)
   * @param name the host name, null when unknown
   * @param count lines
   */
  @Schema(name = "LogFacetHost")
  public record FacetHost(
      @JsonProperty("entity_id") @Schema(requiredMode = RequiredMode.REQUIRED) String entityId,
      @JsonProperty("name") @ArgosUntrusted @Nullable String name,
      @JsonProperty("count") @Schema(requiredMode = RequiredMode.REQUIRED) long count) {}

  /**
   * The filter choices of a range over every visible application and host.
   *
   * @param sources the sources, most lines first
   * @param hosts the hosts with host agent lines, most lines first
   * @param files the files of host agent lines, most lines first
   * @param truncated more combinations than read (the lists are the largest ones)
   */
  @Schema(name = "LogFacets")
  public record Facets(
      @JsonProperty("sources") @Schema(requiredMode = RequiredMode.REQUIRED)
          List<FacetValue> sources,
      @JsonProperty("hosts") @Schema(requiredMode = RequiredMode.REQUIRED) List<FacetHost> hosts,
      @JsonProperty("files") @Schema(requiredMode = RequiredMode.REQUIRED) List<FacetValue> files,
      @JsonProperty("truncated") @Schema(requiredMode = RequiredMode.REQUIRED) boolean truncated) {}

  /**
   * A logger of the range.
   *
   * @param logger the name
   * @param count its lines in the range
   */
  @Schema(name = "LogLogger")
  public record LoggerCount(
      @JsonProperty("logger") @ArgosUntrusted @Schema(requiredMode = RequiredMode.REQUIRED)
          String logger,
      @JsonProperty("count") @Schema(requiredMode = RequiredMode.REQUIRED) long count) {}
}
