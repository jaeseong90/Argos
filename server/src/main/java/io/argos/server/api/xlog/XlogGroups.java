/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.xlog;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The XLog groups of 14 §4.5 {@code GET /apps/{appId}/xlog/groups} (ADR-0011 C-331 (3)): the
 * transactions of the XLog filters and a Y-axis rectangle grouped by one dimension, the largest
 * groups first.
 *
 * @param groups the groups, {@code count} descending (then {@code key})
 * @param total the number of groups (before the limit)
 * @param truncated whether more groups than {@code limit} exist
 */
@Schema(name = "XlogGroups")
public record XlogGroups(
    @JsonProperty("groups") @Schema(requiredMode = RequiredMode.REQUIRED) List<Group> groups,
    @JsonProperty("total") @Schema(requiredMode = RequiredMode.REQUIRED) long total,
    @JsonProperty("truncated") @Schema(requiredMode = RequiredMode.REQUIRED) boolean truncated) {

  /** Copies. */
  public XlogGroups {
    groups = List.copyOf(groups);
  }

  /**
   * One group.
   *
   * @param key the value of the dimension: group_by service: the service key, group_by error: the
   *     exception class key (unsigned decimal strings, {@code "0"} for a failure without an
   *     exception class), instance: the instance id, user: the stored user id (plain or the agent's
   *     hash, as stored), ip: the stored address (IPv4 dotted), trace: the trace id in lower-case
   *     hex, status: the HTTP status (BATCH: 0 success, 1 failure)
   * @param label the name of a service, instance or exception class when it is known; null for the
   *     other dimensions
   * @param count transactions
   * @param errors failed transactions
   * @param avgMs average {@code elapsed_ms}
   * @param maxMs largest {@code elapsed_ms}
   * @param sumMs summed {@code elapsed_ms}
   */
  @Schema(name = "XlogGroup")
  public record Group(
      @JsonProperty("key") @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted String key,
      @JsonProperty("label") @ArgosUntrusted @Nullable String label,
      @JsonProperty("count") @Schema(requiredMode = RequiredMode.REQUIRED) long count,
      @JsonProperty("errors") @Schema(requiredMode = RequiredMode.REQUIRED) long errors,
      @JsonProperty("avg_ms") @Schema(requiredMode = RequiredMode.REQUIRED) double avgMs,
      @JsonProperty("max_ms") @Schema(requiredMode = RequiredMode.REQUIRED) long maxMs,
      @JsonProperty("sum_ms") @Schema(requiredMode = RequiredMode.REQUIRED) long sumMs) {}
}
