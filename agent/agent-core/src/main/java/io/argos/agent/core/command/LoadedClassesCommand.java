/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.command;

import java.lang.instrument.Instrumentation;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * {@code LOADED_CLASSES} (F-A17, ADR-0010 C-279 (5), 10 §12.1): the number of classes the JVM has
 * loaded and, filtered by an optional package prefix (argument {@value #PREFIX_ARG}), their names
 * sorted, at most {@value #MAX_NAMES}. Names only, from {@code
 * Instrumentation.getAllLoadedClasses()}: no class is loaded, initialized or inspected further.
 * Array classes are not listed (they are counted in {@code total}).
 *
 * <p>The payload is JSON: {@code {"total", "prefix", "matched", "shown", "truncated", "classes":
 * [...]}}. Without an {@code Instrumentation} (an agent started without one) the command is {@link
 * CommandRejectedException unsupported}. The prefix is checked like on the server (letters, digits,
 * {@code _ $ .}, at most {@value #MAX_PREFIX_CHARS} characters); an invalid one fails the command.
 */
final class LoadedClassesCommand implements CommandHandler {
  /** Names in the answer at most (C-279 (5)). */
  static final int MAX_NAMES = 5_000;

  /** The optional package prefix argument (14 §4.10). */
  static final String PREFIX_ARG = "prefix";

  static final int MAX_PREFIX_CHARS = 256;

  static final String NO_INSTRUMENTATION = "the agent has no java.lang.instrument access";

  /** The loaded classes of the JVM (tests replace it). */
  interface Source {
    /** Every loaded class, or null without instrumentation. */
    Class<?>[] loaded();
  }

  private final Source source;

  LoadedClassesCommand(final Instrumentation instrumentation) {
    this(
        new Source() {
          @Override
          public Class<?>[] loaded() {
            return instrumentation == null ? null : instrumentation.getAllLoadedClasses();
          }
        });
  }

  LoadedClassesCommand(Source source) {
    this.source = source;
  }

  @Override
  public CommandOutput run(Map<String, String> args) throws Exception {
    String prefix = args == null ? null : args.get(PREFIX_ARG);
    if (prefix != null) {
      prefix = prefix.trim();
      if (!validPrefix(prefix)) {
        throw new IllegalArgumentException("invalid prefix argument");
      }
    }
    Class<?>[] loaded = source.loaded();
    if (loaded == null) {
      throw CommandRejectedException.unsupported(NO_INSTRUMENTATION);
    }
    List<String> names = new ArrayList<String>();
    int matched = 0;
    for (Class<?> type : loaded) {
      if (type == null || type.isArray()) {
        continue;
      }
      String name = type.getName();
      if (prefix != null && !prefix.isEmpty() && !name.startsWith(prefix)) {
        continue;
      }
      matched++;
      names.add(name);
    }
    Collections.sort(names);
    boolean truncated = names.size() > MAX_NAMES;
    List<String> shown = truncated ? names.subList(0, MAX_NAMES) : names;
    StringBuilder out = new StringBuilder(96 + shown.size() * 48);
    out.append("{\"total\":").append(loaded.length);
    out.append(",\"prefix\":");
    ThreadDumpJson.string(out, prefix == null || prefix.isEmpty() ? null : prefix);
    out.append(",\"matched\":").append(matched);
    out.append(",\"shown\":").append(shown.size());
    out.append(",\"truncated\":").append(truncated);
    out.append(",\"classes\":[");
    for (int i = 0; i < shown.size(); i++) {
      if (i > 0) {
        out.append(',');
      }
      ThreadDumpJson.string(out, shown.get(i));
    }
    out.append("]}");
    return CommandOutput.json(out.toString().getBytes(StandardCharsets.UTF_8), truncated);
  }

  /** A package prefix: empty, or letters, digits, {@code _ $ .}, at most 256 characters. */
  static boolean validPrefix(String prefix) {
    if (prefix.length() > MAX_PREFIX_CHARS) {
      return false;
    }
    for (int i = 0; i < prefix.length(); i++) {
      char c = prefix.charAt(i);
      if (!(Character.isLetterOrDigit(c) || c == '_' || c == '$' || c == '.')) {
        return false;
      }
    }
    return true;
  }
}
