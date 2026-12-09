/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.admin.commands;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.admin.command.CommandKind;
import io.argos.server.admin.command.CommandRouter;
import io.argos.server.admin.command.ThreadDump;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.argos.server.api.transactions.ActiveProfileView;
import io.argos.server.storage.postgres.command.CommandStore.CommandRow;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** Request and response bodies of the command API (14 §4.10; WO-26). */
public final class CommandDtos {

  private CommandDtos() {}

  /**
   * {@code POST /instances/{instanceId}/commands}.
   *
   * @param type {@code thread_dump}, {@code thread_stack}, {@code self_diagnosis}, {@code
   *     loaded_classes}, {@code active_profile}, {@code reload_config}, {@code env_dump}, {@code
   *     heap_histogram}, {@code gc_run} or {@code heap_dump} (the last five: admin)
   * @param args {@code thread_stack}: exactly one of {@code thread_id}, {@code tx_id} (digits);
   *     {@code loaded_classes}: an optional {@code prefix}; {@code active_profile}: {@code tx_id}
   *     (digits, a transaction of the instance's latest active snapshot)
   */
  @Schema(name = "CommandRequest")
  public record CommandRequest(
      @JsonProperty("type") @Schema(requiredMode = RequiredMode.REQUIRED) String type,
      @JsonProperty("args") @Nullable Map<String, String> args) {}

  /**
   * {@code GET /instances/{instanceId}/commands/cooldowns}: per command type with a server cooldown
   * the time it may be requested again (absent: now).
   */
  @Schema(name = "CommandCooldowns")
  public record CooldownsView(
      @JsonProperty("cooldowns") @Schema(requiredMode = RequiredMode.REQUIRED)
          Map<String, Instant> cooldowns) {}

  /** {@code 202 {command_id, status: queued, ttl_s}}. */
  @Schema(name = "CommandQueued")
  public record CommandQueued(
      @JsonProperty("command_id") @Schema(requiredMode = RequiredMode.REQUIRED) UUID commandId,
      @JsonProperty("status") @Schema(requiredMode = RequiredMode.REQUIRED) String status,
      @JsonProperty("ttl_s") @Schema(requiredMode = RequiredMode.REQUIRED) int ttlS) {

    static CommandQueued of(CommandRouter.Issued issued) {
      return new CommandQueued(issued.commandId(), issued.status(), issued.ttlS());
    }
  }

  /**
   * A command ({@code GET /commands/{commandId}}, {@code GET /instances/{instanceId}/commands}).
   *
   * @param status {@code queued}, {@code sent}, {@code done}, {@code failed} or {@code expired}
   * @param error why it did not finish {@code done}: {@code rejected}, {@code unsupported} (the JVM
   *     cannot run it), {@code cooldown}, {@code agent_failed}, {@code agent_expired}, {@code ttl}
   *     (never delivered), {@code timeout}, {@code session_ended}, {@code invalid_result}; null
   *     otherwise
   * @param resultSize bytes of the stored result (uncompressed), null without one
   * @param truncated the agent cut the result at 1 MiB, null without a result
   * @param requestedByName the requester's user name for the command history (WO-37, 05 §2.7-4):
   *     {@code deleted-<id>} for a deleted user (ADR-0010 C-231 (5)), null when unknown
   */
  @Schema(name = "CommandView")
  public record CommandView(
      @JsonProperty("command_id") @Schema(requiredMode = RequiredMode.REQUIRED) UUID commandId,
      @JsonProperty("type") @Schema(requiredMode = RequiredMode.REQUIRED) String type,
      @JsonProperty("instance_id") @Schema(requiredMode = RequiredMode.REQUIRED) int instanceId,
      @JsonProperty("args") @Schema(requiredMode = RequiredMode.REQUIRED) Map<String, String> args,
      @JsonProperty("requested_by") @Schema(requiredMode = RequiredMode.REQUIRED) UUID requestedBy,
      @JsonProperty("requested_at") @Schema(requiredMode = RequiredMode.REQUIRED)
          Instant requestedAt,
      @JsonProperty("expires_at") @Schema(requiredMode = RequiredMode.REQUIRED) Instant expiresAt,
      @JsonProperty("status") @Schema(requiredMode = RequiredMode.REQUIRED) String status,
      @JsonProperty("sent_at") @Nullable Instant sentAt,
      @JsonProperty("finished_at") @Nullable Instant finishedAt,
      @JsonProperty("duration_ms") @Nullable Integer durationMs,
      @JsonProperty("result_size") @Nullable Integer resultSize,
      @JsonProperty("truncated") @Nullable Boolean truncated,
      @JsonProperty("error") @Nullable String error,
      @Schema(
              description =
                  "The requester's user name; deleted-<id> for a deleted user, null when unknown")
          @JsonProperty("requested_by_name")
          @ArgosUntrusted
          @Nullable String requestedByName) {

    static CommandView of(CommandRow r) {
      return new CommandView(
          r.id(),
          r.type(),
          r.instanceId(),
          r.args(),
          r.requestedBy(),
          r.requestedAt(),
          r.expiresAt(),
          r.status().toLowerCase(Locale.ROOT),
          r.sentAt(),
          r.finishedAt(),
          r.durationMs(),
          r.resultSize(),
          r.truncated(),
          r.errorCode(),
          r.requestedByName());
    }
  }

  /**
   * A command result ({@code GET /commands/{commandId}/result}): a thread dump or stack in {@code
   * json} format has {@code threads} and {@code deadlocks}; every other result, and {@code
   * format=text}, has {@code text}. Collected data: shown as text only, never as markup.
   *
   * @param format {@code json} or {@code text}
   * @param contentType what the agent sent: {@code text/plain} or {@code application/json}
   * @param truncated cut at 1 MiB by the agent, or by the parser's bounds
   * @param sizeBytes bytes of the result
   * @param threads the parsed threads, null when not parsed
   * @param deadlocks the deadlock cycles, null when not parsed
   * @param text the result as UTF-8 text, null when parsed (and always for {@code active_profile},
   *     whose raw result may hold bind values)
   * @param activeProfile the steps of an {@code active_profile} result with names (ADR-0011 C-319),
   *     null for other commands
   */
  @Schema(name = "CommandResultView")
  public record CommandResultView(
      @JsonProperty("command_id") @Schema(requiredMode = RequiredMode.REQUIRED) UUID commandId,
      @JsonProperty("type") @Schema(requiredMode = RequiredMode.REQUIRED) String type,
      @JsonProperty("instance_id") @Schema(requiredMode = RequiredMode.REQUIRED) int instanceId,
      @JsonProperty("format") @Schema(requiredMode = RequiredMode.REQUIRED) String format,
      @JsonProperty("content_type") @Schema(requiredMode = RequiredMode.REQUIRED)
          String contentType,
      @JsonProperty("truncated") @Schema(requiredMode = RequiredMode.REQUIRED) boolean truncated,
      @JsonProperty("size_bytes") @Schema(requiredMode = RequiredMode.REQUIRED) int sizeBytes,
      @JsonProperty("threads") @Nullable List<ThreadView> threads,
      @JsonProperty("deadlocks") @Nullable List<DeadlockView> deadlocks,
      @JsonProperty("text") @ArgosUntrusted @Nullable String text,
      @JsonProperty("active_profile") @Nullable ActiveProfileView activeProfile) {

    static CommandResultView of(CommandRouter.ResultView v) {
      return of(v, null);
    }

    /**
     * The view of {@code v}; an {@code active_profile} result shows {@code activeProfile} and never
     * its raw text (bind values follow the {@code pii.view} rule only in the parsed form).
     */
    static CommandResultView of(
        CommandRouter.ResultView v, @Nullable ActiveProfileView activeProfile) {
      boolean profile = v.kind() == CommandKind.ACTIVE_PROFILE;
      ThreadDump dump = v.threads();
      return new CommandResultView(
          v.command().id(),
          v.kind().wire(),
          v.command().instanceId(),
          v.format(),
          v.contentType(),
          v.truncated() || (dump != null && dump.cut()),
          v.sizeBytes(),
          dump == null ? null : dump.threads().stream().map(ThreadView::of).toList(),
          dump == null ? null : dump.deadlocks().stream().map(DeadlockView::of).toList(),
          profile ? null : v.text(),
          profile ? activeProfile : null);
    }
  }

  /**
   * One thread of a dump (14 §4.10).
   *
   * @param id the JVM thread id, null when the dump has none
   * @param txId the Argos transaction running on it, null when none
   */
  @Schema(name = "CommandThread")
  public record ThreadView(
      @JsonProperty("id") @Nullable Long id,
      @JsonProperty("name") @ArgosUntrusted @Schema(requiredMode = RequiredMode.REQUIRED)
          String name,
      @JsonProperty("state") @ArgosUntrusted @Nullable String state,
      @JsonProperty("virtual") @Schema(requiredMode = RequiredMode.REQUIRED) boolean virtual,
      @JsonProperty("locks_held") @ArgosUntrusted @Schema(requiredMode = RequiredMode.REQUIRED)
          List<String> locksHeld,
      @JsonProperty("waiting_on") @ArgosUntrusted @Nullable String waitingOn,
      @JsonProperty("frames") @ArgosUntrusted @Schema(requiredMode = RequiredMode.REQUIRED)
          List<String> frames,
      @JsonProperty("tx_id") @Nullable String txId) {

    static ThreadView of(ThreadDump.ThreadInfo t) {
      return new ThreadView(
          t.id(),
          t.name(),
          t.state(),
          t.virtual(),
          t.locksHeld(),
          t.waitingOn(),
          t.frames(),
          t.txId());
    }
  }

  /** One deadlock cycle: the ids of its threads. */
  @Schema(name = "CommandDeadlock")
  public record DeadlockView(
      @JsonProperty("thread_ids") @Schema(requiredMode = RequiredMode.REQUIRED)
          List<Long> threadIds) {

    static DeadlockView of(ThreadDump.Deadlock d) {
      return new DeadlockView(d.threadIds());
    }
  }
}
