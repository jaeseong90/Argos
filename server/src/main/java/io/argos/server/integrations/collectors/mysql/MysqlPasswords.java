/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.mysql;

import java.util.Locale;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Removes passwords from statement texts before they leave the collector (docs/21 section 6,
 * SEC-100), as a first line of defense: the core masks every literal anyway. MySQL itself rewrites
 * passwords in the texts of the Performance Schema from 8.0 ({@code IDENTIFIED BY <secret>}), but
 * MySQL 5.6 and 5.7 and MariaDB may keep them in a running statement or a sample.
 *
 * <p>Covers {@code IDENTIFIED [WITH plugin] BY|AS 'x'}, {@code BY PASSWORD 'x'}, {@code
 * PASSWORD('x')}, {@code SET PASSWORD ... = 'x'} and the replication options {@code
 * MASTER_PASSWORD}, {@code SOURCE_PASSWORD} and {@code PASSWORD = 'x'} (also with double quotes):
 * the literal becomes {@code '****'}.
 */
final class MysqlPasswords {

  private static final String DQ = String.valueOf((char) 34);

  /**
   * A quoted literal (single or double quotes, backslash escapes, doubled quotes, unterminated).
   */
  private static final String LITERAL =
      "('(?:[^'\\\\]|\\\\.|'')*'?|"
          + DQ
          + "(?:[^"
          + DQ
          + "\\\\]|\\\\.|"
          + DQ
          + DQ
          + ")*"
          + DQ
          + "?)";

  private static final Pattern SECRET =
      Pattern.compile(
          "(?i)(identified\\s+(?:with\\s+\\S+\\s+)?(?:by|as)\\s+(?:password\\s+)?"
              + "|password\\s*\\(\\s*"
              + "|password\\s*(?:for\\s+\\S+\\s*)?=\\s*(?:password\\s*\\(\\s*)?)"
              + LITERAL);

  private MysqlPasswords() {}

  /** The text with password literals replaced by {@code '****'}; null stays null. */
  static @Nullable String redact(@Nullable String text) {
    if (text == null || text.isEmpty()) {
      return text;
    }
    String lower = text.toLowerCase(Locale.ROOT);
    if (!lower.contains("identified") && !lower.contains("password")) {
      return text;
    }
    return SECRET.matcher(text).replaceAll("$1'****'");
  }
}
