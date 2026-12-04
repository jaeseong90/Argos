/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.admin.profiling;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.admin.profiling.ProfilingService;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.argos.server.storage.postgres.profiling.ProfilingRepository.SessionRow;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** Request and response bodies of the profiling session API (14 §4.10; ADR-0010 C-279 (6)). */
public final class ProfilingDtos {

  private ProfilingDtos() {}

  /**
   * {@code POST /instances/{instanceId}/profiling-sessions}.
   *
   * @param methods 1 to 50 items {@code <class glob>#<method glob>}
   * @param ttlMinutes 1 to 30, default 10
   */
  @Schema(name = "ProfilingSessionRequest")
  public record StartRequest(
      @JsonProperty("methods") @Schema(requiredMode = RequiredMode.REQUIRED) List<String> methods,
      @JsonProperty("ttl_minutes") @Nullable Integer ttlMinutes) {}

  /**
   * A profiling session.
   *
   * @param status {@code starting}, {@code active}, {@code stopping}, {@code stopped}, {@code
   *     expired} or {@code failed}
   * @param remainingS seconds until the TTL ends while it runs, else null
   * @param endReason {@code ttl}, {@code stopped}, {@code rejected} or {@code no_result}
   * @param rejectCode the agent's reject code of a refused start ({@code not_allowed}, {@code
   *     forbidden_pattern}, {@code invalid_value}, {@code limit_exceeded}, ...), {@code no_result}
   *     or {@code instance_offline}
   * @param agentRevertedAt when the agent reported the end, null when only the server's clock did
   */
  @Schema(name = "ProfilingSession")
  public record SessionView(
      @JsonProperty("session_id") @Schema(requiredMode = RequiredMode.REQUIRED) UUID sessionId,
      @JsonProperty("app_id") @Schema(requiredMode = RequiredMode.REQUIRED) int appId,
      @JsonProperty("instance_id") @Schema(requiredMode = RequiredMode.REQUIRED) int instanceId,
      @JsonProperty("methods") @Schema(requiredMode = RequiredMode.REQUIRED) List<String> methods,
      @JsonProperty("ttl_s") @Schema(requiredMode = RequiredMode.REQUIRED) int ttlS,
      @JsonProperty("status") @Schema(requiredMode = RequiredMode.REQUIRED) String status,
      @JsonProperty("requested_by") @Nullable UUID requestedBy,
      @Schema(description = "The requester's user name; deleted-<id> for a deleted user")
          @JsonProperty("requested_by_name")
          @ArgosUntrusted
          @Nullable String requestedByName,
      @JsonProperty("requested_at") @Schema(requiredMode = RequiredMode.REQUIRED)
          Instant requestedAt,
      @JsonProperty("started_at") @Nullable Instant startedAt,
      @JsonProperty("ends_at") @Nullable Instant endsAt,
      @JsonProperty("ended_at") @Nullable Instant endedAt,
      @JsonProperty("remaining_s") @Nullable Long remainingS,
      @JsonProperty("end_reason") @Nullable String endReason,
      @JsonProperty("reject_code") @Nullable String rejectCode,
      @JsonProperty("retransformed_classes") @Nullable Integer retransformedClasses,
      @JsonProperty("agent_reverted_at") @Nullable Instant agentRevertedAt) {

    static SessionView of(SessionRow r, Instant now) {
      Long remaining = null;
      if (r.live() && r.endsAt() != null) {
        remaining = Math.max(0L, (r.endsAt().toEpochMilli() - now.toEpochMilli() + 999) / 1000);
      }
      return new SessionView(
          r.id(),
          r.appId(),
          r.instanceId(),
          r.methods(),
          r.ttlS(),
          r.status(),
          r.requestedBy(),
          r.requestedByName(),
          r.requestedAt(),
          r.startedAt(),
          r.endsAt(),
          r.endedAt(),
          remaining,
          r.endReason(),
          r.rejectCode(),
          r.retransformedClasses(),
          r.agentRevertedAt());
    }
  }

  /**
   * One method of a summary.
   *
   * @param methodId the METHOD dictionary key (unsigned decimal)
   * @param method {@code Class#method}, null when the dictionary has no entry
   * @param exampleTxId the transaction with the slowest step (unsigned decimal)
   */
  @Schema(name = "ProfilingMethodSummary")
  public record MethodView(
      @JsonProperty("method_id") @Schema(requiredMode = RequiredMode.REQUIRED) String methodId,
      @JsonProperty("method") @ArgosUntrusted @Nullable String method,
      @JsonProperty("calls") @Schema(requiredMode = RequiredMode.REQUIRED) long calls,
      @JsonProperty("total_ms") @Schema(requiredMode = RequiredMode.REQUIRED) long totalMs,
      @JsonProperty("avg_ms") @Schema(requiredMode = RequiredMode.REQUIRED) double avgMs,
      @JsonProperty("max_ms") @Schema(requiredMode = RequiredMode.REQUIRED) long maxMs,
      @JsonProperty("transactions") @Schema(requiredMode = RequiredMode.REQUIRED) long transactions,
      @JsonProperty("example_tx_id") @Schema(requiredMode = RequiredMode.REQUIRED)
          String exampleTxId,
      @JsonProperty("example_ts") @Nullable Instant exampleTs) {

    static MethodView of(ProfilingService.MethodSummary m) {
      return new MethodView(
          m.methodId(),
          m.method(),
          m.calls(),
          m.totalMs(),
          m.avgMs(),
          m.maxMs(),
          m.transactions(),
          m.exampleTxId(),
          m.exampleTs());
    }
  }

  /**
   * A session's method summary: the window it covers (null for a session that never started) and
   * the methods, the most total time first (at most 200; profiled transactions only, a sample).
   */
  @Schema(name = "ProfilingSummary")
  public record SummaryView(
      @JsonProperty("session") @Schema(requiredMode = RequiredMode.REQUIRED) SessionView session,
      @JsonProperty("from") @Nullable Instant from,
      @JsonProperty("to") @Nullable Instant to,
      @JsonProperty("methods") @Schema(requiredMode = RequiredMode.REQUIRED)
          List<MethodView> methods) {

    static SummaryView of(ProfilingService.Summary s, Instant now) {
      return new SummaryView(
          SessionView.of(s.session(), now),
          s.from(),
          s.to(),
          s.methods().stream().map(MethodView::of).toList());
    }
  }
}
