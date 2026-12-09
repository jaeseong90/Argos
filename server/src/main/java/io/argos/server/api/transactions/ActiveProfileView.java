/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.transactions;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The result of an {@code active_profile} command ({@code GET /commands/{commandId}/result}, 14
 * §4.10, ADR-0011 C-319, 12 §5.14.4): the steps a running transaction had recorded when the agent
 * copied them, with names resolved, in the step form of the transaction detail (14 §4.6) plus
 * {@code running}. The copy is approximate: the application kept writing while it was taken. Bind
 * values follow the transaction detail's {@code pii.view} rule ({@code full} values shown as type
 * and length, {@code masked_by_role}, to anyone but an administrator with {@code pii.view}).
 *
 * @param txId the transaction
 * @param capturedAt when the agent copied the steps (agent clock)
 * @param elapsedMs how long the transaction had run then
 * @param approximate always true: a copy taken while the transaction ran
 * @param totalSteps steps the transaction had started then (recorded, summarized or only counted)
 * @param summarized the transaction passed {@code max-steps}; later steps were aggregated and are
 *     not in the copy
 * @param truncated steps were left out to keep the result within 1 MiB
 * @param paramsMode the instance's bind parameter mode ({@code masked}, {@code partial}, {@code
 *     full}) or {@code masked_by_role}
 * @param steps the steps in start order
 */
@Schema(name = "ActiveProfile")
public record ActiveProfileView(
    @JsonProperty("tx_id") @Schema(requiredMode = RequiredMode.REQUIRED) String txId,
    @JsonProperty("captured_at") @Schema(requiredMode = RequiredMode.REQUIRED) Instant capturedAt,
    @JsonProperty("elapsed_ms") @Schema(requiredMode = RequiredMode.REQUIRED) long elapsedMs,
    @JsonProperty("approximate") @Schema(requiredMode = RequiredMode.REQUIRED) boolean approximate,
    @JsonProperty("total_steps") @Schema(requiredMode = RequiredMode.REQUIRED) long totalSteps,
    @JsonProperty("summarized") @Schema(requiredMode = RequiredMode.REQUIRED) boolean summarized,
    @JsonProperty("truncated") @Schema(requiredMode = RequiredMode.REQUIRED) boolean truncated,
    @JsonProperty("params_mode") @Nullable String paramsMode,
    @JsonProperty("steps") @Schema(requiredMode = RequiredMode.REQUIRED) List<Step> steps) {

  /**
   * One step (the fields of the transaction detail's step, 14 §4.6).
   *
   * @param running the step had not ended when the copy was taken; {@code elapsed_ms} is the time
   *     so far
   */
  @Schema(name = "ActiveProfileStep")
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record Step(
      @JsonProperty("seq") @Schema(requiredMode = RequiredMode.REQUIRED) int seq,
      @JsonProperty("parent_seq") @Schema(requiredMode = RequiredMode.REQUIRED) int parentSeq,
      @JsonProperty("type") @Schema(requiredMode = RequiredMode.REQUIRED) String type,
      @JsonProperty("start_offset_ms") @Schema(requiredMode = RequiredMode.REQUIRED)
          long startOffsetMs,
      @JsonProperty("elapsed_ms") @Schema(requiredMode = RequiredMode.REQUIRED) long elapsedMs,
      @JsonProperty("running") @Schema(requiredMode = RequiredMode.REQUIRED) boolean running,
      @JsonProperty("name") @ArgosUntrusted @Nullable String name,
      @JsonProperty("name_id") @Nullable String nameId,
      @JsonProperty("target") @ArgosUntrusted @Nullable String target,
      @JsonProperty("status") @Nullable Integer status,
      @JsonProperty("failure") @Nullable String failure,
      @JsonProperty("error") @Schema(requiredMode = RequiredMode.REQUIRED) boolean error,
      @JsonProperty("repeat") @Schema(requiredMode = RequiredMode.REQUIRED) int repeat,
      @JsonProperty("exec_ms") @Nullable Long execMs,
      @JsonProperty("fetch_ms") @Nullable Long fetchMs,
      @JsonProperty("rows") @Nullable Long rows,
      @JsonProperty("batch_size") @Nullable Long batchSize,
      @JsonProperty("sql_id") @Nullable String sqlId,
      @JsonProperty("sql") @ArgosUntrusted @Nullable String sql,
      @JsonProperty("sql_truncated") @Nullable Boolean sqlTruncated,
      @JsonProperty("params") @ArgosUntrusted @Nullable String params,
      @JsonProperty("params_mode") @Nullable String paramsMode,
      @JsonProperty("url") @ArgosUntrusted @Nullable String url) {}
}
