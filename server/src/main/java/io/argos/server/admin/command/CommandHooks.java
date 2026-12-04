/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.admin.command;

import io.argos.server.audit.Actor;
import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Lets a feature follow the commands of its kind through the {@link CommandRouter} (ADR-0010 C-282
 * (3): the heap dump keeps its own record, {@code heap_dumps}, beside the command). Every method
 * has an empty default; a hook that throws from {@link #beforeIssue} refuses the request.
 */
public interface CommandHooks {

  /**
   * Before a request is queued, after the role, argument and cooldown checks.
   *
   * @throws io.argos.server.api.error.ApiException to refuse the request
   */
  default void beforeIssue(CommandKind kind, int instanceId) {}

  /** After the command row was stored and {@code COMMAND_REQUESTED} audited (request thread). */
  default void issued(
      CommandKind kind,
      UUID commandId,
      int instanceId,
      UUID requestedBy,
      Actor actor,
      Instant at) {}

  /**
   * When the command ended (router worker): status DONE without a code, or FAILED or EXPIRED with
   * the router's error code.
   */
  default void ended(
      CommandKind kind,
      UUID commandId,
      int instanceId,
      String status,
      @Nullable String code,
      Instant at) {}
}
