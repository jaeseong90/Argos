/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.hosts;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Bodies of the hosts API (docs/27 section 4, ADR-0011 C-336). Figures are the latest values of the
 * last five minutes (null without data); percentages are 0 to 100.
 */
final class HostDtos {

  private HostDtos() {}

  /** One host of {@code GET /hosts}. */
  record HostRow(
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("entity_id") String entityId,
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted String name,
      @ArgosUntrusted @Nullable String env,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              allowableValues = {"up", "down", "retired", "unknown"},
              description =
                  "The host agent's view: up or down (host_agent_up), retired, or unknown when no"
                      + " host agent reports this host")
          String status,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description = "Who reports the host: host_agent, ec2, java_agent")
          List<String> sources,
      @JsonProperty("cpu_utilization") @Nullable Double cpuUtilization,
      @JsonProperty("memory_utilization") @Nullable Double memoryUtilization,
      @Schema(description = "The fullest filesystem's utilization")
          @JsonProperty("disk_max_utilization")
          @Nullable Double diskMaxUtilization,
      @JsonProperty("load_5m_per_cpu") @Nullable Double load5mPerCpu,
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted Map<String, String> tags,
      @Schema(description = "The last host agent report") @JsonProperty("last_report")
          @Nullable Instant lastReport,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("last_seen") Instant lastSeen,
      @Schema(description = "The host agent's collector version; null without a host agent")
          @ArgosUntrusted
          @JsonProperty("agent_version")
          @Nullable String agentVersion,
      @Schema(
              description =
                  "Whether the collector is older than the version this server pins"
                      + " (expected_version of the host detail); null when unknown")
          @JsonProperty("agent_outdated")
          @Nullable Boolean agentOutdated,
      @Schema(
              description =
                  "The remote collection settings of a host agent host; null without a host"
                      + " agent")
          @Nullable HostSettingsFacts settings) {}

  /** {@code GET /hosts}: the rows and whether the limit cut the list. */
  record HostList(
      @Schema(requiredMode = RequiredMode.REQUIRED) List<HostRow> hosts,
      @Schema(requiredMode = RequiredMode.REQUIRED) boolean truncated) {}

  /** A watched process of a host (the processes of one name summed). */
  record ProcessRow(
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted String process,
      @Schema(description = "Running processes of the name; 0: the watched process is missing")
          @Nullable Double count,
      @JsonProperty("cpu_percent") @Nullable Double cpuPercent,
      @JsonProperty("memory_rss_bytes") @Nullable Double memoryRssBytes) {}

  /** A filesystem of a host. */
  record FilesystemRow(
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted String mountpoint,
      @Nullable Double utilization,
      @JsonProperty("inodes_utilization") @Nullable Double inodesUtilization,
      @JsonProperty("size_bytes") @Nullable Double sizeBytes,
      @JsonProperty("used_bytes") @Nullable Double usedBytes) {}

  /** An nginx endpoint the host agent reads. */
  record NginxRow(
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "host:port of the status page")
          @ArgosUntrusted
          String endpoint,
      @Schema(description = "1 up, 0 down (nginx_up), null without data") @Nullable Double up,
      @JsonProperty("connections_active") @Nullable Double connectionsActive,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("last_seen") Instant lastSeen) {}

  /** An application instance running on the host. */
  record InstanceRef(
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("entity_id") String entityId,
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted String name,
      @JsonProperty("app_id") @Nullable Integer appId,
      @JsonProperty("instance_id") @Nullable Integer instanceId) {}

  /** The host agent facts of a host. */
  record AgentFacts(
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              allowableValues = {"active", "retired"})
          String state,
      @Schema(requiredMode = RequiredMode.REQUIRED) boolean up,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("first_report")
          Instant firstReport,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("last_report") Instant lastReport,
      @ArgosUntrusted @JsonProperty("agent_version") @Nullable String agentVersion,
      @ArgosUntrusted @Nullable String os,
      @Schema(
              description =
                  "Whether the collector is older than expected_version (ADR-0011 C-344 (2)); null"
                      + " when the version is unknown")
          @JsonProperty("agent_outdated")
          @Nullable Boolean agentOutdated,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description = "The collector version this server pins (install.sh --upgrade)")
          @JsonProperty("expected_version")
          String expectedVersion,
      @Schema(description = "The remote collection settings; null when they cannot be read")
          @Nullable HostSettingsFacts settings) {}

  /** {@code GET /hosts/{entityId}}. */
  record HostDetail(
      @Schema(requiredMode = RequiredMode.REQUIRED) HostRow host,
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted List<String> aliases,
      @Schema(description = "null when no host agent reports this host") @Nullable AgentFacts agent,
      @JsonProperty("cpu_count") @Nullable Double cpuCount,
      @JsonProperty("memory_total_bytes") @Nullable Double memoryTotalBytes,
      @JsonProperty("swap_utilization") @Nullable Double swapUtilization,
      @JsonProperty("uptime_seconds") @Nullable Double uptimeSeconds,
      @Schema(requiredMode = RequiredMode.REQUIRED) List<FilesystemRow> filesystems,
      @Schema(requiredMode = RequiredMode.REQUIRED) List<ProcessRow> processes,
      @Schema(requiredMode = RequiredMode.REQUIRED) List<NginxRow> nginx,
      @Schema(requiredMode = RequiredMode.REQUIRED) List<InstanceRef> instances) {}
}
