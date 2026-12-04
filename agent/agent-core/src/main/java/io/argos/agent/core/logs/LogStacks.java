/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.logs;

import io.argos.proto.ProtocolLimits;
import java.util.IdentityHashMap;

/**
 * The text of a logged throwable (ADR-0010 C-280 (2), 11 {@code LogRecord.stack}), built on the
 * agent thread: {@code Class: message}, then {@code \tat <frame>} lines, then up to {@value
 * ProtocolLimits#MAX_LOG_STACK_CAUSES} causes as {@code Caused by: Class: message} with their
 * frames. At most {@value ProtocolLimits#MAX_LOG_STACK_FRAMES} frames over the whole chain; frames
 * beyond the cap become one {@code \t... n more} line per throwable, causes beyond the cap one
 * {@code ... n more causes} line. A cause cycle ends the chain. The caller masks and cuts the text.
 */
final class LogStacks {
  private LogStacks() {}

  /** The stack text of {@code error}; empty for null; never throws. */
  static String text(Throwable error) {
    if (error == null) {
      return "";
    }
    StringBuilder out = new StringBuilder(1024);
    IdentityHashMap<Throwable, Boolean> seen = new IdentityHashMap<Throwable, Boolean>();
    int framesLeft = ProtocolLimits.MAX_LOG_STACK_FRAMES;
    int causes = 0;
    Throwable t = error;
    while (t != null && !seen.containsKey(t)) {
      seen.put(t, Boolean.TRUE);
      if (causes > 0) {
        if (causes > ProtocolLimits.MAX_LOG_STACK_CAUSES) {
          int more = 0;
          Throwable rest = t;
          while (rest != null && more < 64) {
            more++;
            Throwable next = cause(rest);
            if (next == null || seen.containsKey(next)) {
              break;
            }
            seen.put(next, Boolean.TRUE);
            rest = next;
          }
          out.append("... ").append(more).append(" more causes\n");
          break;
        }
        out.append("Caused by: ");
      }
      out.append(header(t)).append('\n');
      StackTraceElement[] frames = frames(t);
      int shown = Math.min(frames.length, framesLeft);
      for (int i = 0; i < shown; i++) {
        out.append("\tat ").append(frames[i]).append('\n');
      }
      framesLeft -= shown;
      if (shown < frames.length) {
        out.append("\t... ").append(frames.length - shown).append(" more\n");
      }
      causes++;
      t = cause(t);
    }
    int end = out.length();
    while (end > 0 && out.charAt(end - 1) == '\n') {
      end--;
    }
    return out.substring(0, end);
  }

  /** {@code Class: message} (the form of {@code Throwable.toString()}); never throws. */
  static String header(Throwable t) {
    String name = t.getClass().getName();
    String message;
    try {
      message = t.getMessage();
    } catch (Throwable e) {
      message = null;
    }
    return message == null ? name : name + ": " + message;
  }

  private static StackTraceElement[] frames(Throwable t) {
    try {
      StackTraceElement[] frames = t.getStackTrace();
      return frames == null ? new StackTraceElement[0] : frames;
    } catch (Throwable e) {
      return new StackTraceElement[0];
    }
  }

  private static Throwable cause(Throwable t) {
    try {
      return t.getCause();
    } catch (Throwable e) {
      return null;
    }
  }
}
