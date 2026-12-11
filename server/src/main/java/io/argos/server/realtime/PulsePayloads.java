/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.realtime;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The {@code data} of a {@code pulse} push and the elements of {@code GET /live/pulse} (ADR-0011
 * C-329 (4), 14 §5.3, 12 §3.7): the transactions of one closed 1-second window ({@code ts} in
 * {@code [window_end − 1 s, window_end)}, every kind) per application and instance, with each
 * instance's active transactions from its newest 1-second summary or full snapshot. Only ids, no
 * names: the console reads names from the application and instance APIs (SEC-137). A null value is
 * unknown, never 0 (D-23).
 */
public final class PulsePayloads {

  private PulsePayloads() {}

  /**
   * One window.
   *
   * @param windowEnd the window end, ISO-8601 UTC with milliseconds
   * @param apps the applications asked for that the server tracks, in the order asked
   */
  @Schema(name = "LivePulse")
  @JsonPropertyOrder({"window_end", "apps"})
  public record Pulse(
      @JsonProperty("window_end")
          @Schema(requiredMode = RequiredMode.REQUIRED, format = "date-time")
          String windowEnd,
      @JsonProperty("apps") @Schema(requiredMode = RequiredMode.REQUIRED) List<App> apps) {

    /** Copies. */
    public Pulse {
      apps = List.copyOf(apps);
    }
  }

  /**
   * One application in one window.
   *
   * @param appId the application
   * @param count transactions that ended in the window
   * @param tps {@code count} per second (the window is 1 s)
   * @param avgMs average elapsed, null without transactions
   * @param errorCount failed transactions
   * @param active the sum of the instances' {@code active}, null when no instance has a recent
   *     snapshot or summary
   * @param instances the live instances, then those that lost their session (STALE, DOWN)
   */
  @Schema(name = "LivePulseApp")
  @JsonPropertyOrder({"app_id", "count", "tps", "avg_ms", "error_count", "active", "instances"})
  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record App(
      @JsonProperty("app_id") @Schema(requiredMode = RequiredMode.REQUIRED) int appId,
      @JsonProperty("count") @Schema(requiredMode = RequiredMode.REQUIRED) long count,
      @JsonProperty("tps") @Schema(requiredMode = RequiredMode.REQUIRED) double tps,
      @JsonProperty("avg_ms") @Schema(requiredMode = RequiredMode.REQUIRED) @Nullable Double avgMs,
      @JsonProperty("error_count") @Schema(requiredMode = RequiredMode.REQUIRED) long errorCount,
      @JsonProperty("active") @Schema(requiredMode = RequiredMode.REQUIRED) @Nullable Long active,
      @JsonProperty("instances") @Schema(requiredMode = RequiredMode.REQUIRED)
          List<Instance> instances) {

    /** Copies. */
    public App {
      instances = List.copyOf(instances);
    }

    /** This application without the elapsed lists of its instances (older ring entries). */
    App withoutElapsed() {
      return new App(
          appId,
          count,
          tps,
          avgMs,
          errorCount,
          active,
          instances.stream().map(Instance::withoutElapsed).toList());
    }
  }

  /**
   * One instance in one window.
   *
   * @param instanceId the instance
   * @param count its transactions that ended in the window
   * @param avgMs their average elapsed, null without transactions
   * @param errorCount its failed transactions
   * @param active its active transactions ({@code total_active} of the newest summary or snapshot
   *     not older than 15 s), null without one
   * @param activeElapsedMs the elapsed times of its active transactions, descending, at most 200
   * @param activeTruncated whether {@code active} is larger than the list (the agent sends at most
   *     500, the server keeps 200, and history older than the newest seconds keeps none)
   * @param activeAt when the server received that summary or snapshot, null without one
   * @param state {@code UP}, {@code WARN}, {@code BUSY}, {@code STALE} or {@code DOWN}
   */
  @Schema(name = "LivePulseInstance")
  @JsonPropertyOrder({
    "instance_id",
    "count",
    "avg_ms",
    "error_count",
    "active",
    "active_elapsed_ms",
    "active_truncated",
    "active_at",
    "state"
  })
  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record Instance(
      @JsonProperty("instance_id") @Schema(requiredMode = RequiredMode.REQUIRED) int instanceId,
      @JsonProperty("count") @Schema(requiredMode = RequiredMode.REQUIRED) long count,
      @JsonProperty("avg_ms") @Schema(requiredMode = RequiredMode.REQUIRED) @Nullable Double avgMs,
      @JsonProperty("error_count") @Schema(requiredMode = RequiredMode.REQUIRED) long errorCount,
      @JsonProperty("active") @Schema(requiredMode = RequiredMode.REQUIRED) @Nullable Long active,
      @JsonProperty("active_elapsed_ms") @Schema(requiredMode = RequiredMode.REQUIRED)
          List<Integer> activeElapsedMs,
      @JsonProperty("active_truncated") @Schema(requiredMode = RequiredMode.REQUIRED)
          boolean activeTruncated,
      @JsonProperty("active_at") @Schema(requiredMode = RequiredMode.REQUIRED, format = "date-time")
          @Nullable String activeAt,
      @JsonProperty("state") @Schema(requiredMode = RequiredMode.REQUIRED) String state) {

    /** Copies. */
    public Instance {
      activeElapsedMs = List.copyOf(activeElapsedMs);
    }

    Instance withoutElapsed() {
      if (activeElapsedMs.isEmpty()) {
        return this;
      }
      return new Instance(
          instanceId,
          count,
          avgMs,
          errorCount,
          active,
          List.of(),
          active != null && active > 0,
          activeAt,
          state);
    }
  }
}
