/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.bootstrap;

/**
 * Levels of a captured application log line (ADR-0010 C-280, 10 §6.9.1): the protocol {@code
 * LogLevel} numbers. A lower number is more severe. FATAL (Log4j) is {@link #ERROR}; DEBUG and
 * TRACE are never captured ({@link #NONE}).
 */
public final class LogLevel {
  /** Not a captured level (DEBUG, TRACE, unknown). */
  public static final int NONE = 0;

  public static final int ERROR = 1;
  public static final int WARN = 2;
  public static final int INFO = 3;

  private static final String[] NAMES = {"NONE", "ERROR", "WARN", "INFO"};

  private LogLevel() {}

  /** The constant name of {@code level}, or {@code UNKNOWN(<level>)}. */
  public static String name(int level) {
    return level >= 0 && level < NAMES.length ? NAMES[level] : "UNKNOWN(" + level + ")";
  }

  /**
   * The level of a level name as Logback's {@code Level.toString()} and Log4j's {@code
   * Level.name()} write it: {@code ERROR} and {@code FATAL} are {@link #ERROR}, {@code WARN} {@link
   * #WARN}, {@code INFO} {@link #INFO}; anything else (and null) {@link #NONE}. No allocation.
   */
  public static int of(String name) {
    if (name == null) {
      return NONE;
    }
    if ("ERROR".equals(name) || "FATAL".equals(name)) {
      return ERROR;
    }
    if ("WARN".equals(name)) {
      return WARN;
    }
    return "INFO".equals(name) ? INFO : NONE;
  }
}
