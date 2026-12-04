/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.command;

/**
 * Thrown by a {@link CommandHandler} that does not run its command (ADR-0010 C-279 (5): a JVM
 * without the HotSpot {@code DiagnosticCommand} MBean, explicit GC disabled, no {@code
 * Instrumentation}; C-282 (3): heap dumps switched off locally, too little free disk, a heap dump
 * still running). The dispatcher answers {@code REJECTED} with {@link #getMessage()} as {@code
 * CommandResult.error} and does not start the type's cooldown. The message is a constant English
 * reason that starts with one of the prefixes below (the server's error code) and never carries
 * collected data.
 */
public final class CommandRejectedException extends Exception {
  private static final long serialVersionUID = 1L;

  /** The reason prefix of a command this JVM does not support (the server's error code). */
  public static final String UNSUPPORTED = "unsupported";

  /**
   * The reason prefix of a command the agent's local configuration switches off (ADR-0010 C-282
   * (3): {@code diagnostics.heap-dump.enabled} is false).
   */
  public static final String DISABLED = "disabled";

  /** The reason prefix of a heap dump refused for lack of free disk space (C-282 (3)). */
  public static final String INSUFFICIENT_SPACE = "insufficient_space";

  /** The reason prefix of a command whose previous run on this agent has not ended. */
  public static final String BUSY = "busy";

  private CommandRejectedException(String message) {
    super(message, null, false, false);
  }

  /** {@code "unsupported: <reason>"}. */
  public static CommandRejectedException unsupported(String reason) {
    return new CommandRejectedException(UNSUPPORTED + ": " + reason);
  }

  /** {@code "disabled: <reason>"}. */
  public static CommandRejectedException disabled(String reason) {
    return new CommandRejectedException(DISABLED + ": " + reason);
  }

  /** {@code "insufficient_space: <reason>"}. */
  public static CommandRejectedException insufficientSpace(String reason) {
    return new CommandRejectedException(INSUFFICIENT_SPACE + ": " + reason);
  }

  /** {@code "busy: <reason>"}. */
  public static CommandRejectedException busy(String reason) {
    return new CommandRejectedException(BUSY + ": " + reason);
  }
}
