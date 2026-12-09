/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.mysql;

import java.util.Locale;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Which sample statements the MySQL plan item hands to the EXPLAIN procedure (docs/21 sections 3.1
 * and 3.3, T-SEC-110). The procedures check the same rules on the server ({@link MysqlInstallSql});
 * this check keeps the collector from even asking for anything else:
 *
 * <ul>
 *   <li>one {@code SELECT} (after white space and opening parentheses), no semicolon and no
 *       comment: the plan item strips leading comments ({@link #withoutLeadingComments}); any other
 *       comment could hide text from the checks (MySQL runs versioned comments, {@code /*!50000
 *       ...}, as code);
 *   <li>no {@code INTO} (no {@code SELECT ... INTO OUTFILE}, {@code DUMPFILE} or variables);
 *   <li>no built-in function with an effect outside the statement ({@link #SIDE_EFFECT_FUNCTIONS});
 *       stored functions are refused by the server: the EXPLAIN account has no EXECUTE on them, and
 *       the procedures refuse statements that name one;
 *   <li>at most {@link #MAX_LENGTH} characters (a text the server cut is never explained either:
 *       the plan item checks {@code performance_schema_max_sql_text_length}).
 * </ul>
 */
public final class MysqlExplainGuard {
  private MysqlExplainGuard() {}

  /** The longest statement explained. */
  public static final int MAX_LENGTH = 16_384;

  /**
   * Built-in functions with an effect outside the statement (the same list in the procedures of
   * {@link MysqlInstallSql}).
   */
  static final String SIDE_EFFECT_FUNCTIONS =
      "sleep|benchmark|get_lock|release_lock|release_all_locks|is_used_lock|is_free_lock"
          + "|load_file|master_pos_wait|source_pos_wait|wait_for_executed_gtid_set"
          + "|wait_until_sql_thread_after_gtids|last_insert_id|uuid_short|nextval|setval";

  private static final char NUL = (char) 0;

  private static final char NEWLINE = (char) 10;

  private static final Pattern INTO = Pattern.compile("(^|[^a-z0-9_$])into([^a-z0-9_$]|$)");

  private static final Pattern SIDE_EFFECTS =
      Pattern.compile("(^|[^a-z0-9_$.])(" + SIDE_EFFECT_FUNCTIONS + ")\\s*\\(");

  /** Whether a statement may be explained. */
  public static boolean explainable(@Nullable String statement) {
    if (statement == null || statement.isEmpty() || statement.length() > MAX_LENGTH) {
      return false;
    }
    int i = 0;
    while (i < statement.length()
        && (statement.charAt(i) == '(' || Character.isWhitespace(statement.charAt(i)))) {
      i++;
    }
    if (statement.length() - i < 7
        || !statement.substring(i, i + 6).equalsIgnoreCase("select")
        || !Character.isWhitespace(statement.charAt(i + 6))) {
      return false;
    }
    if (statement.indexOf(';') >= 0
        || statement.indexOf(NUL) >= 0
        || statement.contains("/*")
        || statement.indexOf('#') >= 0
        || statement.contains("--")) {
      return false;
    }
    String lower = statement.toLowerCase(Locale.ROOT);
    return !INTO.matcher(lower).find() && !SIDE_EFFECTS.matcher(lower).find();
  }

  /**
   * The statement as the procedure receives it: without leading white space and comments (the
   * procedure wants the statement to start with {@code SELECT} or a parenthesis). A versioned
   * comment ({@code /*!}) is code, not a comment: it is left in place, and the statement refused.
   */
  public static String withoutLeadingComments(String s) {
    int i = 0;
    int n = s.length();
    while (i < n) {
      char c = s.charAt(i);
      if (Character.isWhitespace(c)) {
        i++;
      } else if (c == '/' && i + 2 < n && s.charAt(i + 1) == '*' && s.charAt(i + 2) != '!') {
        int end = s.indexOf("*/", i + 2);
        if (end < 0) {
          return "";
        }
        i = end + 2;
      } else if (c == '#'
          || (c == '-'
              && i + 2 < n
              && s.charAt(i + 1) == '-'
              && Character.isWhitespace(s.charAt(i + 2)))) {
        int end = s.indexOf(NEWLINE, i);
        if (end < 0) {
          return "";
        }
        i = end + 1;
      } else {
        break;
      }
    }
    return s.substring(i);
  }
}
