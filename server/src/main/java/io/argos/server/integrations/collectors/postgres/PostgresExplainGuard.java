/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.postgres;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * The collector's own check of a statement before it asks the database for its plan (docs/21
 * sections 3.1 and 3.3): one plain {@code SELECT}, {@code WITH} or {@code VALUES} statement, no
 * data-changing clause ({@code INSERT}, {@code UPDATE} other than {@code FOR [NO KEY] UPDATE},
 * {@code DELETE}, {@code MERGE}, {@code INTO}), not longer than {@link #MAX_LENGTH}, and before
 * PostgreSQL 16 (no {@code GENERIC_PLAN}) no {@code $n} parameters. It reads the text as PostgreSQL
 * does: string literals (standard, {@code E''}, dollar-quoted), comments (nested block comments)
 * and quoted identifiers are not taken for keywords. The explain function in the database checks
 * the same and more (user functions, operators, views, row security and casts); this check only
 * saves the round trip.
 */
public final class PostgresExplainGuard {
  private PostgresExplainGuard() {}

  /** Longest statement explained (the explain function refuses longer ones too). */
  public static final int MAX_LENGTH = 32_768;

  private static final Set<String> HEADS = Set.of("select", "with", "values");

  private static final Set<String> CHANGING = Set.of("insert", "update", "delete", "merge", "into");

  private static final Set<String> LOCKING = Set.of("for", "key");

  /**
   * Why a statement is not explained, or null when it may be.
   *
   * @return {@code too_long}, {@code empty}, {@code unterminated}, {@code multiple_statements},
   *     {@code not_select} or {@code parameters}
   */
  public static @Nullable String refusal(String statement, int versionNum) {
    if (statement.length() > MAX_LENGTH) {
      return "too_long";
    }
    Scan scan = scan(statement);
    if (scan.unterminated) {
      return "unterminated";
    }
    if (scan.multiple) {
      return "multiple_statements";
    }
    if (scan.tokens.isEmpty()) {
      return "empty";
    }
    if (!HEADS.contains(scan.tokens.get(0))) {
      return "not_select";
    }
    for (int i = 0; i < scan.tokens.size(); i++) {
      String t = scan.tokens.get(i);
      // SELECT ... FOR [NO KEY] UPDATE is a query: EXPLAIN without ANALYZE locks no rows.
      if (CHANGING.contains(t)
          && !(t.equals("update") && i > 0 && LOCKING.contains(scan.tokens.get(i - 1)))) {
        return "not_select";
      }
    }
    if (scan.parameters && versionNum < 160_000) {
      return "parameters";
    }
    return null;
  }

  /** The words of a statement outside literals and comments (bare ones in lower case). */
  static List<String> tokens(String statement) {
    return scan(statement).tokens;
  }

  private static final class Scan {
    final List<String> tokens = new ArrayList<>();
    boolean multiple;
    boolean parameters;
    boolean unterminated;
  }

  private static boolean identStart(char c) {
    return Character.isLetter(c) || c == '_' || c >= 0x80;
  }

  private static boolean identPart(char c) {
    return identStart(c) || Character.isDigit(c) || c == '$';
  }

  private static Scan scan(String s) {
    Scan out = new Scan();
    int n = s.length();
    int i = 0;
    boolean sawSemicolon = false;
    while (i < n) {
      char c = s.charAt(i);
      if (sawSemicolon && !Character.isWhitespace(c) && c != ';') {
        out.multiple = true;
      }
      if (c == '-' && i + 1 < n && s.charAt(i + 1) == '-') {
        int end = s.indexOf('\n', i);
        i = end < 0 ? n : end + 1;
        continue;
      }
      if (c == '/' && i + 1 < n && s.charAt(i + 1) == '*') {
        int depth = 1;
        i += 2;
        while (i < n && depth > 0) {
          if (s.charAt(i) == '/' && i + 1 < n && s.charAt(i + 1) == '*') {
            depth++;
            i += 2;
          } else if (s.charAt(i) == '*' && i + 1 < n && s.charAt(i + 1) == '/') {
            depth--;
            i += 2;
          } else {
            i++;
          }
        }
        if (depth > 0) {
          out.unterminated = true;
        }
        continue;
      }
      if (c == '\'') {
        boolean escapes =
            i > 0
                && (s.charAt(i - 1) == 'E' || s.charAt(i - 1) == 'e')
                && (i < 2 || !identPart(s.charAt(i - 2)));
        if (escapes && !out.tokens.isEmpty() && out.tokens.get(out.tokens.size() - 1).equals("e")) {
          out.tokens.remove(out.tokens.size() - 1);
        }
        i++;
        boolean closed = false;
        while (i < n) {
          char d = s.charAt(i);
          if (escapes && d == '\\') {
            i += 2;
            continue;
          }
          if (d == '\'') {
            if (i + 1 < n && s.charAt(i + 1) == '\'') {
              i += 2;
              continue;
            }
            i++;
            closed = true;
            break;
          }
          i++;
        }
        if (!closed) {
          out.unterminated = true;
        }
        continue;
      }
      if (c == '"') {
        StringBuilder name = new StringBuilder();
        i++;
        boolean closed = false;
        while (i < n) {
          char d = s.charAt(i);
          if (d == '"') {
            if (i + 1 < n && s.charAt(i + 1) == '"') {
              name.append('"');
              i += 2;
              continue;
            }
            i++;
            closed = true;
            break;
          }
          name.append(d);
          i++;
        }
        if (!closed) {
          out.unterminated = true;
        }
        out.tokens.add(name.toString());
        continue;
      }
      if (c == '$' && (i == 0 || !identPart(s.charAt(i - 1)))) {
        if (i + 1 < n && Character.isDigit(s.charAt(i + 1))) {
          out.parameters = true;
          i++;
          while (i < n && Character.isDigit(s.charAt(i))) {
            i++;
          }
          continue;
        }
        int close = i + 1;
        while (close < n
            && (close == i + 1 ? identStart(s.charAt(close)) : identPart(s.charAt(close)))
            && s.charAt(close) != '$') {
          close++;
        }
        if (close < n && s.charAt(close) == '$') {
          String tag = s.substring(i, close + 1);
          int end = s.indexOf(tag, close + 1);
          if (end < 0) {
            out.unterminated = true;
            i = n;
          } else {
            i = end + tag.length();
          }
          continue;
        }
        i++;
        continue;
      }
      if (c == ';') {
        sawSemicolon = true;
        i++;
        continue;
      }
      if (identStart(c)) {
        int start = i;
        while (i < n && identPart(s.charAt(i))) {
          i++;
        }
        out.tokens.add(s.substring(start, i).toLowerCase(Locale.ROOT));
        continue;
      }
      i++;
    }
    return out;
  }
}
