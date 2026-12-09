/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.admin.commands;

import io.argos.server.admin.command.CommandKind;
import io.argos.server.admin.command.CommandRouter;
import io.argos.server.api.Envelope;
import io.argos.server.api.apps.AppScope;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosAudit;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.api.openapi.ArgosSource;
import io.argos.server.api.transactions.ActiveProfileView;
import io.argos.server.api.transactions.ActiveProfileViews;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.ObjectAccessPolicy;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * The remote command API (14 §4.10, 16 §5.1-§5.3, SEC-21 to SEC-24, SEC-50; WO-26): request a
 * command of an instance, read its state, read its decrypted result, list the commands of an
 * instance. Command ids are UUIDv4 (16 §7.11); a command and its result are visible to the
 * requester and to administrators only, an administrator command's result to administrators only.
 * Every {@code /api/**} response is {@code Cache-Control: no-store} ({@code
 * SecurityHeadersFilter}).
 */
@RestController
public class CommandsController {

  /** Commands listed by default. */
  static final int DEFAULT_LIST = 50;

  private final CommandRouter commands;
  private final AppScope scope;
  private final ActiveProfileViews profiles;

  public CommandsController(CommandRouter commands, AppScope scope, ActiveProfileViews profiles) {
    this.commands = commands;
    this.scope = scope;
    this.profiles = profiles;
  }

  /** Requests a command. */
  @PostMapping("/api/v1/instances/{instanceId}/commands")
  @RequiresRole(Role.OPERATOR)
  @ResponseStatus(HttpStatus.ACCEPTED)
  @ArgosAudit({AuditEvent.COMMAND_REQUESTED, AuditEvent.COMMAND_REJECTED})
  @Operation(
      operationId = "commands_create",
      summary = "Request a command of an instance",
      description =
          "Queues one command of the closed list (thread_dump, thread_stack, self_diagnosis,"
              + " loaded_classes, active_profile: operator; reload_config, env_dump, heap_histogram,"
              + " gc_run,"
              + " heap_dump: admin, 403 otherwise) and sends it on the instance's agent session."
              + " heap_dump cools down 30 minutes per instance, is refused by an agent without"
              + " diagnostics.heap-dump.enabled (failed, error disabled) and is followed through GET"
              + " /instances/{instanceId}/heap-dumps (409 invalid_state with details.artifacts"
              + " storage_full when the heap dump storage is full). thread_stack takes"
              + " exactly one of args.thread_id, args.tx_id (digits); loaded_classes an optional"
              + " args.prefix (a package prefix); active_profile exactly args.tx_id (digits) of a"
              + " transaction in the instance's latest active snapshot (409 invalid_state with"
              + " details.tx_id not_active otherwise, ADR-0011 C-319); the others take no args."
              + " active_profile cools down 1 second per instance. heap_histogram and"
              + " gc_run cool down 10 minutes per instance (429 rate_limited with details.type"
              + " cooldown and Retry-After; see GET .../commands/cooldowns). 409 instance_offline"
              + " without a"
              + " live session, 409 invalid_state while another command of the instance runs,"
              + " 429 rate_limited (Retry-After) beyond 10 per instance per minute, 409"
              + " secret_unavailable without a master key (results are stored encrypted). A"
              + " command not sent within ttl_s expires and is never delivered; poll GET"
              + " /commands/{commandId}.")
  @ArgosLimits(timeoutS = 10)
  @ArgosSource({"postgres:commands", "memory:sessions"})
  public Envelope<CommandDtos.CommandQueued> create(
      @PathVariable("instanceId") int instanceId,
      @RequestBody CommandDtos.CommandRequest body,
      HttpServletRequest request) {
    if (body == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("type", "required");
    }
    ArgosPrincipal principal = principal();
    scope.checkInstance(instanceId);
    return Envelope.of(
        CommandDtos.CommandQueued.of(
            commands.issue(
                principal, Actor.user(principal, request), instanceId, body.type(), body.args())));
  }

  /** A command's state. */
  @GetMapping("/api/v1/commands/{commandId}")
  @RequiresRole(Role.VIEWER)
  @Operation(
      operationId = "commands_get",
      summary = "A command's state",
      description =
          "The requester's own command, or any command for an administrator (403 not_owner"
              + " otherwise, 404 when it does not exist). status: queued, sent, done, failed,"
              + " expired.")
  @ArgosLimits(timeoutS = 10)
  @ArgosSource({"postgres:commands", "postgres:command_results"})
  public Envelope<CommandDtos.CommandView> get(@PathVariable("commandId") String commandId) {
    var row = commands.find(principal(), ObjectAccessPolicy.requireUuidV4(commandId, "commandId"));
    scope.checkInstance(row.instanceId());
    return Envelope.of(CommandDtos.CommandView.of(row));
  }

  /** A command's decrypted result. */
  @GetMapping("/api/v1/commands/{commandId}/result")
  @RequiresRole(Role.VIEWER)
  @ArgosAudit({AuditEvent.COMMAND_RESULT_VIEWED, AuditEvent.SENSITIVE_VIEW})
  @Operation(
      operationId = "commands_result",
      summary = "A command's result",
      description =
          "The decrypted result of a done command for its requester or an administrator (the"
              + " result of reload_config and env_dump for administrators only). format=json"
              + " (default) parses a thread dump or stack into threads[] and deadlocks[], other"
              + " results come as text; format=text returns every result as text, except"
              + " active_profile, which always comes as active_profile (steps with names, running"
              + " steps marked, bind values by the transaction detail's pii.view rule) and never"
              + " as raw text. Viewing is audited (COMMAND_RESULT_VIEWED; SENSITIVE_VIEW for"
              + " env_dump, thread dumps and active_profile results that show full bind values)."
              + " 409 invalid_state when the command has no result.")
  @ArgosLimits(timeoutS = 10)
  @ArgosSource({"postgres:commands", "postgres:command_results"})
  public Envelope<CommandDtos.CommandResultView> result(
      @PathVariable("commandId") String commandId,
      @Parameter(description = "json (default) or text")
          @RequestParam(value = "format", required = false)
          String format,
      HttpServletRequest request) {
    ArgosPrincipal principal = principal();
    UUID id = ObjectAccessPolicy.requireUuidV4(commandId, "commandId");
    // The application of the command's instance before anything is decrypted or audited.
    scope.checkInstance(commands.find(principal, id).instanceId());
    Actor actor = Actor.user(principal, request);
    CommandRouter.ResultView view = commands.result(principal, actor, id, format);
    ActiveProfileView profile =
        view.kind() == CommandKind.ACTIVE_PROFILE
            ? profiles.view(id, view.command().instanceId(), view.text(), principal, actor)
            : null;
    return Envelope.of(CommandDtos.CommandResultView.of(view, profile));
  }

  /** The cooldowns of an instance's commands. */
  @GetMapping("/api/v1/instances/{instanceId}/commands/cooldowns")
  @RequiresRole(Role.OPERATOR)
  @Operation(
      operationId = "commands_cooldowns",
      summary = "Command cooldowns of an instance",
      description =
          "Per command with a server cooldown (heap_histogram, gc_run: 10 minutes after the last"
              + " one the agent started, ADR-0010 C-279 (5)) the time it may be requested again;"
              + " a command that may run now is absent.")
  @ArgosLimits(timeoutS = 10)
  @ArgosSource({"postgres:commands"})
  public Envelope<CommandDtos.CooldownsView> cooldowns(@PathVariable("instanceId") int instanceId) {
    scope.checkInstance(instanceId);
    return Envelope.of(new CommandDtos.CooldownsView(commands.cooldowns(instanceId)));
  }

  /** The commands of an instance. */
  @GetMapping("/api/v1/instances/{instanceId}/commands")
  @RequiresRole(Role.OPERATOR)
  @Operation(
      operationId = "commands_list",
      summary = "Commands of an instance",
      description =
          "The newest commands of the instance (limit default 50, at most 100), every requester;"
              + " results are read through GET /commands/{commandId}/result.")
  @ArgosLimits(rowsMax = CommandRouter.MAX_LIST, timeoutS = 10)
  @ArgosSource({"postgres:commands", "postgres:command_results"})
  public Envelope<List<CommandDtos.CommandView>> list(
      @PathVariable("instanceId") int instanceId,
      @Parameter(description = "Rows, at most 100 (default 50)")
          @RequestParam(value = "limit", required = false)
          Integer limit) {
    int n = limit == null ? DEFAULT_LIST : limit;
    if (n < 1 || n > CommandRouter.MAX_LIST) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED).detail("limit", "out_of_range");
    }
    scope.checkInstance(instanceId);
    return Envelope.of(
        commands.list(instanceId, n).stream().map(CommandDtos.CommandView::of).toList());
  }

  private static ArgosPrincipal principal() {
    return ArgosPrincipal.current().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
  }
}
