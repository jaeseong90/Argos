/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.active;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * One running transaction ({@code GET /apps/{appId}/active/{txId}}, 14 §4.9, ADR-0011 C-319, 12
 * §5.14.4): the row of {@code GET /apps/{appId}/active} plus what only this endpoint carries, the
 * normalized SQL of a running SQL or fetch and its bind values by the instance's {@code
 * capture.sql-parameters} mode. Bind values of the {@code full} mode go to an administrator with
 * {@code pii.view} only (audited {@code SENSITIVE_VIEW} type {@code active_binds}); everyone else
 * gets none and {@code step_detail_restricted}. Collected data, shown as text only.
 *
 * @param sqlText the normalized SQL of a running SQL or fetch (64 KB), null otherwise
 * @param sqlTruncated whether {@code sql_text} was cut
 * @param binds the bind values ({@code <index>=<value>}, at most 16) as the agent rendered them for
 *     the mode; null when none were sent, the mode is {@code masked} or they are restricted
 * @param paramsMode {@code masked}, {@code partial}, {@code full} or {@code masked_by_role} (a
 *     {@code full} value withheld from a user without {@code pii.view}); null outside SQL
 * @param stepDetailRestricted bind values exist but this user may not see them ({@code full} mode
 *     without {@code pii.view})
 */
@Schema(name = "ActiveTransactionDetail")
public record ActiveTransactionDetail(
    @JsonProperty("instance_id") @Schema(requiredMode = RequiredMode.REQUIRED) int instanceId,
    @JsonProperty("tx_id") @Schema(requiredMode = RequiredMode.REQUIRED) String txId,
    @JsonProperty("service") @ArgosUntrusted @Nullable String service,
    @JsonProperty("service_id") @Nullable String serviceId,
    @JsonProperty("elapsed_ms") @Schema(requiredMode = RequiredMode.REQUIRED) long elapsedMs,
    @JsonProperty("state") @Schema(requiredMode = RequiredMode.REQUIRED) String state,
    @JsonProperty("state_detail") @ArgosUntrusted @Nullable String stateDetail,
    @JsonProperty("thread") @ArgosUntrusted @Nullable String thread,
    @JsonProperty("virtual_thread") @Schema(requiredMode = RequiredMode.REQUIRED)
        boolean virtualThread,
    @JsonProperty("user_id") @ArgosUntrusted @Nullable String userId,
    @JsonProperty("user_id_mode") @Nullable String userIdMode,
    @JsonProperty("remote_ip") @Nullable String remoteIp,
    @JsonProperty("ip_mode") @Nullable String ipMode,
    @JsonProperty("kind") @Schema(requiredMode = RequiredMode.REQUIRED) String kind,
    @JsonProperty("started_at") @Schema(requiredMode = RequiredMode.REQUIRED) Instant startedAt,
    @JsonProperty("step_elapsed_ms") @JsonInclude(JsonInclude.Include.NON_NULL)
        @Nullable Long stepElapsedMs,
    @JsonProperty("step_target") @JsonInclude(JsonInclude.Include.NON_NULL) @ArgosUntrusted
        @Nullable String stepTarget,
    @JsonProperty("step_rows") @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable Long stepRows,
    @JsonProperty("http_detail") @JsonInclude(JsonInclude.Include.NON_NULL) @ArgosUntrusted
        @Nullable String httpDetail,
    @JsonProperty("sql_count") @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable Long sqlCount,
    @JsonProperty("sql_text") @ArgosUntrusted @Nullable String sqlText,
    @JsonProperty("sql_truncated") @Nullable Boolean sqlTruncated,
    @JsonProperty("binds")
        @ArraySchema(maxItems = 16, schema = @Schema(implementation = String.class))
        @ArgosUntrusted
        @Nullable List<String> binds,
    @JsonProperty("params_mode") @Nullable String paramsMode,
    @JsonProperty("step_detail_restricted") @Schema(requiredMode = RequiredMode.REQUIRED)
        boolean stepDetailRestricted) {

  /** The detail of the list row {@code item} with the SQL and its bind values. */
  static ActiveTransactionDetail of(
      ActiveTransactions.Item item,
      @Nullable String sqlText,
      @Nullable Boolean sqlTruncated,
      @Nullable List<String> binds,
      @Nullable String paramsMode,
      boolean restricted) {
    return new ActiveTransactionDetail(
        item.instanceId(),
        item.txId(),
        item.service(),
        item.serviceId(),
        item.elapsedMs(),
        item.state(),
        item.stateDetail(),
        item.thread(),
        item.virtualThread(),
        item.userId(),
        item.userIdMode(),
        item.remoteIp(),
        item.ipMode(),
        item.kind(),
        item.startedAt(),
        item.stepElapsedMs(),
        item.stepTarget(),
        item.stepRows(),
        item.httpDetail(),
        item.sqlCount(),
        sqlText,
        sqlTruncated,
        binds,
        paramsMode,
        restricted);
  }
}
