/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.command;

/**
 * Thrown by a {@link CommandHandler} that cannot run its command in this JVM (ADR-0010 C-279 (5): a
 * JVM without the HotSpot {@code DiagnosticCommand} MBean, explicit GC disabled, no {@code
 * Instrumentation}). The dispatcher answers {@code REJECTED} with {@link #getMessage()} as {@code
 * CommandResult.error} and does not start the type's cooldown. The message is a constant English
 * reason that starts with {@value #UNSUPPORTED} and never carries collected data.
 */
public final class CommandRejectedException extends Exception {
  private static final long serialVersionUID = 1L;

  /** The reason prefix of a command this JVM does not support (the server's error code). */
  public static final String UNSUPPORTED = "unsupported";

  private CommandRejectedException(String message) {
    super(message, null, false, false);
  }

  /** {@code "unsupported: <reason>"}. */
  public static CommandRejectedException unsupported(String reason) {
    return new CommandRejectedException(UNSUPPORTED + ": " + reason);
  }
}
