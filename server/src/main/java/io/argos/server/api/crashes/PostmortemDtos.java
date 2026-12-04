/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.crashes;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.argos.server.storage.postgres.crash.CrashReportRepository.CrashRow;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.time.Instant;
import java.util.List;

/** Response bodies of the GC event and crash report API (14 §4.10; ADR-0010 C-282 (1), (2)). */
public final class PostmortemDtos {

  private PostmortemDtos() {}

  /**
   * One heap pool around a collection.
   *
   * @param name the pool name ("G1 Eden Space")
   * @param beforeBytes used bytes before
   * @param afterBytes used bytes after
   */
  @Schema(name = "GcPoolUsage")
  public record PoolView(
      @JsonProperty("name") @ArgosUntrusted @Schema(requiredMode = RequiredMode.REQUIRED)
          String name,
      @JsonProperty("before_bytes") @Schema(requiredMode = RequiredMode.REQUIRED) long beforeBytes,
      @JsonProperty("after_bytes") @Schema(requiredMode = RequiredMode.REQUIRED) long afterBytes) {}

  /**
   * One garbage collection.
   *
   * @param ts the start
   * @param durationMs the pause (a pause collector) or the cycle (a concurrent cycle), ms
   * @param collector the collector bean ("G1 Young Generation")
   * @param gc the D-25 gc label ("g1")
   * @param gcType the D-25 gc_type label ("young", "old", "concurrent", "pause", "cycle")
   * @param pause whether its time is stop-the-world time (D-25)
   * @param major a major collection
   * @param action the JVM's action ("end of minor GC")
   * @param cause the JVM's cause ("G1 Evacuation Pause")
   * @param heapBeforeBytes heap used before
   * @param heapAfterBytes heap used after
   * @param reclaimedBytes before minus after, never below 0
   * @param pools at most 4 heap pools, fullest first
   * @param gcId the collector's collection number
   */
  @Schema(name = "GcEvent")
  public record GcEventView(
      @JsonProperty("ts") @Schema(requiredMode = RequiredMode.REQUIRED) Instant ts,
      @JsonProperty("duration_ms") @Schema(requiredMode = RequiredMode.REQUIRED) long durationMs,
      @JsonProperty("collector") @ArgosUntrusted @Schema(requiredMode = RequiredMode.REQUIRED)
          String collector,
      @JsonProperty("gc") @ArgosUntrusted @Schema(requiredMode = RequiredMode.REQUIRED) String gc,
      @JsonProperty("gc_type") @ArgosUntrusted @Schema(requiredMode = RequiredMode.REQUIRED)
          String gcType,
      @JsonProperty("pause") @Schema(requiredMode = RequiredMode.REQUIRED) boolean pause,
      @JsonProperty("major") @Schema(requiredMode = RequiredMode.REQUIRED) boolean major,
      @JsonProperty("action") @ArgosUntrusted @Schema(requiredMode = RequiredMode.REQUIRED)
          String action,
      @JsonProperty("cause") @ArgosUntrusted @Schema(requiredMode = RequiredMode.REQUIRED)
          String cause,
      @JsonProperty("heap_before_bytes") @Schema(requiredMode = RequiredMode.REQUIRED)
          long heapBeforeBytes,
      @JsonProperty("heap_after_bytes") @Schema(requiredMode = RequiredMode.REQUIRED)
          long heapAfterBytes,
      @JsonProperty("reclaimed_bytes") @Schema(requiredMode = RequiredMode.REQUIRED)
          long reclaimedBytes,
      @JsonProperty("pools") @Schema(requiredMode = RequiredMode.REQUIRED) List<PoolView> pools,
      @JsonProperty("gc_id") @Schema(requiredMode = RequiredMode.REQUIRED) long gcId) {}

  /**
   * The totals of the range.
   *
   * @param events GC events in the range
   * @param longPauses pauses of at least 1 s
   * @param maxPauseMs the longest pause, ms (0 without pauses)
   * @param pauseMs the total pause time, ms
   * @param reclaimedBytes the bytes reclaimed
   */
  @Schema(name = "GcEventSummary")
  public record SummaryView(
      @JsonProperty("events") @Schema(requiredMode = RequiredMode.REQUIRED) long events,
      @JsonProperty("long_pauses") @Schema(requiredMode = RequiredMode.REQUIRED) long longPauses,
      @JsonProperty("max_pause_ms") @Schema(requiredMode = RequiredMode.REQUIRED) long maxPauseMs,
      @JsonProperty("pause_ms") @Schema(requiredMode = RequiredMode.REQUIRED) long pauseMs,
      @JsonProperty("reclaimed_bytes") @Schema(requiredMode = RequiredMode.REQUIRED)
          long reclaimedBytes) {}

  /**
   * The GC events of an instance in a range.
   *
   * @param summary the totals of the whole range (all events, also those past the row cap)
   * @param events the events, newest first
   */
  @Schema(name = "GcEvents")
  public record GcEventsView(
      @JsonProperty("summary") @Schema(requiredMode = RequiredMode.REQUIRED) SummaryView summary,
      @JsonProperty("events") @Schema(requiredMode = RequiredMode.REQUIRED)
          List<GcEventView> events) {}

  /**
   * A JVM crash report without its body (viewer and above).
   *
   * @param crashId the report id
   * @param instanceId the instance whose agent found the file
   * @param ts the crash time (the file's Time: line, else its modification time)
   * @param fileName the file name ("hs_err_pid4242.log")
   * @param fileSize the size of the original file
   * @param fileModifiedAt its modification time
   * @param pid the crashed process's pid, 0 when unknown
   * @param summary the first error line of the header, masked by the agent
   * @param bodySize bytes of the stored sections
   * @param truncated the agent cut the file or the body at 256 KiB
   * @param receivedAt when the server stored it
   */
  @Schema(name = "CrashReport")
  public record CrashView(
      @JsonProperty("crash_id") @Schema(requiredMode = RequiredMode.REQUIRED) long crashId,
      @JsonProperty("instance_id") @Schema(requiredMode = RequiredMode.REQUIRED) int instanceId,
      @JsonProperty("ts") @Schema(requiredMode = RequiredMode.REQUIRED) Instant ts,
      @JsonProperty("file_name") @ArgosUntrusted @Schema(requiredMode = RequiredMode.REQUIRED)
          String fileName,
      @JsonProperty("file_size") @Schema(requiredMode = RequiredMode.REQUIRED) long fileSize,
      @JsonProperty("file_modified_at") @Schema(requiredMode = RequiredMode.REQUIRED)
          Instant fileModifiedAt,
      @JsonProperty("pid") @Schema(requiredMode = RequiredMode.REQUIRED) long pid,
      @JsonProperty("summary") @ArgosUntrusted @Schema(requiredMode = RequiredMode.REQUIRED)
          String summary,
      @JsonProperty("body_size") @Schema(requiredMode = RequiredMode.REQUIRED) int bodySize,
      @JsonProperty("truncated") @Schema(requiredMode = RequiredMode.REQUIRED) boolean truncated,
      @JsonProperty("received_at") @Schema(requiredMode = RequiredMode.REQUIRED)
          Instant receivedAt) {

    /** The view of a stored row. */
    public static CrashView of(CrashRow r) {
      return new CrashView(
          r.id(),
          r.instanceId(),
          r.crashTs(),
          r.fileName(),
          r.fileSize(),
          r.fileMtime(),
          r.pid(),
          r.summary(),
          r.bodySize(),
          r.truncated(),
          r.receivedAt());
    }
  }

  /**
   * A JVM crash report with its body (operator and above).
   *
   * @param report the report
   * @param body the allowed sections of the file, masked by the agent (text/plain lines)
   */
  @Schema(name = "CrashReportDetail")
  public record CrashDetailView(
      @JsonProperty("report") @Schema(requiredMode = RequiredMode.REQUIRED) CrashView report,
      @JsonProperty("body") @ArgosUntrusted @Schema(requiredMode = RequiredMode.REQUIRED)
          String body) {}
}
