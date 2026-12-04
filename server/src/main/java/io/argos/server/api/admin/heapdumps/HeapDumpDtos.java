/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.admin.heapdumps;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.argos.server.storage.postgres.heapdump.HeapDumpRepository.HeapDumpRow;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** Response bodies of the heap dump API (14 §4.10, ADR-0010 C-282 (3)). */
public final class HeapDumpDtos {

  private HeapDumpDtos() {}

  /**
   * One heap dump.
   *
   * @param status one of requested, dumping, uploading, available, too_large, failed, deleted,
   *     expired
   * @param errorCode why it failed: the command's end (disabled, unsupported, insufficient_space,
   *     rejected, cooldown, ...) or the upload's (no_upload, dump_failed, upload_failed,
   *     upload_timeout, storage_full, too_large_for_server, invalid_upload, server_restarted)
   * @param progress 0 to 1 while uploading (source bytes read by the agent / source bytes), else
   *     null
   * @param agentPath the file's path on the application server when the agent keeps it (too large,
   *     or {@code diagnostics.heap-dump.keep-local})
   */
  @Schema(name = "HeapDump")
  public record HeapDumpView(
      @JsonProperty("command_id") @Schema(requiredMode = RequiredMode.REQUIRED) UUID commandId,
      @JsonProperty("app_id") @Schema(requiredMode = RequiredMode.REQUIRED) int appId,
      @JsonProperty("instance_id") @Schema(requiredMode = RequiredMode.REQUIRED) int instanceId,
      @JsonProperty("instance_name") @ArgosUntrusted @Nullable String instanceName,
      @JsonProperty("requested_by") @Nullable UUID requestedBy,
      @JsonProperty("requested_by_name") @ArgosUntrusted @Nullable String requestedByName,
      @JsonProperty("status") @Schema(requiredMode = RequiredMode.REQUIRED) String status,
      @JsonProperty("error_code") @Nullable String errorCode,
      @JsonProperty("source_bytes") @Nullable Long sourceBytes,
      @JsonProperty("received_source_bytes") @Nullable Long receivedSourceBytes,
      @JsonProperty("progress") @Nullable Double progress,
      @JsonProperty("stored_bytes") @Nullable Long storedBytes,
      @JsonProperty("sha256") @Nullable String sha256,
      @JsonProperty("agent_path") @ArgosUntrusted @Nullable String agentPath,
      @JsonProperty("requested_at") @Schema(requiredMode = RequiredMode.REQUIRED)
          Instant requestedAt,
      @JsonProperty("upload_started_at") @Nullable Instant uploadStartedAt,
      @JsonProperty("completed_at") @Nullable Instant completedAt,
      @JsonProperty("expires_at") @Nullable Instant expiresAt,
      @JsonProperty("deleted_at") @Nullable Instant deletedAt) {

    static HeapDumpView of(HeapDumpRow r) {
      Double progress = null;
      if ("uploading".equals(r.status()) && r.sourceBytes() != null && r.sourceBytes() > 0) {
        long done = r.receivedSourceBytes() == null ? 0 : r.receivedSourceBytes();
        progress = Math.max(0d, Math.min(1d, (double) done / r.sourceBytes()));
      }
      return new HeapDumpView(
          r.commandId(),
          r.appId(),
          r.instanceId(),
          r.instanceName(),
          r.requestedBy(),
          r.requestedByName(),
          r.status(),
          r.errorCode(),
          r.sourceBytes(),
          r.receivedSourceBytes(),
          progress,
          r.storedBytes(),
          r.sha256(),
          r.agentPath(),
          r.requestedAt(),
          r.uploadStartedAt(),
          r.completedAt(),
          r.expiresAt(),
          r.deletedAt());
    }
  }

  /**
   * The heap dumps of an instance with the storage figures.
   *
   * @param usedBytes bytes of every stored heap dump file now
   * @param maxTotalBytes {@code argos.artifacts.max-total-bytes}
   * @param retentionDays {@code argos.retention.heap-dumps-days}
   */
  @Schema(name = "HeapDumpList")
  public record HeapDumpList(
      @JsonProperty("items") @Schema(requiredMode = RequiredMode.REQUIRED) List<HeapDumpView> items,
      @JsonProperty("used_bytes") @Schema(requiredMode = RequiredMode.REQUIRED) long usedBytes,
      @JsonProperty("max_total_bytes") @Schema(requiredMode = RequiredMode.REQUIRED)
          long maxTotalBytes,
      @JsonProperty("retention_days") @Schema(requiredMode = RequiredMode.REQUIRED)
          int retentionDays) {}
}
