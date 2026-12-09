/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.jdbc;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The JDBC resource issue kinds of the API (11 §4.1 {@code JdbcIssueKind}, ADR-0011 C-310): the
 * lower-case names of 14 §4.8 by kind number, the {@code xlog.jdbc_issues} bit of a kind ({@code 1
 * << (kind - 1)}) and back.
 */
public final class JdbcIssueKinds {
  /** Names by kind number (index 0 unused). */
  public static final List<String> NAMES =
      List.of(
          "",
          "connection_not_closed",
          "statement_not_closed",
          "resultset_not_closed",
          "commit_missing",
          "fetch_excess",
          "connection_held_long");

  /** The highest kind number. */
  public static final int MAX_KIND = 6;

  private JdbcIssueKinds() {}

  /** The name of {@code kind}, or null for an unknown number. */
  public static String name(int kind) {
    return kind >= 1 && kind <= MAX_KIND ? NAMES.get(kind) : null;
  }

  /** The kind number of {@code name} (case does not matter), 0 when unknown. */
  public static int kind(String name) {
    if (name == null) {
      return 0;
    }
    String n = name.trim().toLowerCase(Locale.ROOT);
    for (int k = 1; k <= MAX_KIND; k++) {
      if (NAMES.get(k).equals(n)) {
        return k;
      }
    }
    return 0;
  }

  /** The {@code xlog.jdbc_issues} bit of {@code kind}, 0 for an unknown number. */
  public static int bit(int kind) {
    return kind >= 1 && kind <= MAX_KIND ? 1 << (kind - 1) : 0;
  }

  /** The names of the bits set in {@code bits}, in kind order (empty for 0). */
  public static List<String> names(long bits) {
    List<String> out = new ArrayList<>();
    for (int k = 1; k <= MAX_KIND; k++) {
      if ((bits & bit(k)) != 0) {
        out.add(NAMES.get(k));
      }
    }
    return out;
  }

  /** The bits of every kind ({@code jdbc_issue=true}). */
  public static final int ALL_BITS = (1 << MAX_KIND) - 1;

  /**
   * The {@code xlog.jdbc_issues} mask of the filter {@code jdbc_issue} (14 §4.5, §4.6: {@code true}
   * or a kind name): 0 when absent, every bit for {@code true}, the kind's bit for a name.
   *
   * @throws ApiException 400 {@code filter_invalid} ({@code jdbc_issue}: {@code unsupported_value})
   */
  public static int mask(String value) {
    if (value == null || value.isBlank()) {
      return 0;
    }
    String v = value.strip().toLowerCase(Locale.ROOT);
    if (v.equals("true")) {
      return ALL_BITS;
    }
    int k = kind(v);
    if (k == 0) {
      throw new ApiException(ErrorCode.FILTER_INVALID).detail("jdbc_issue", "unsupported_value");
    }
    return bit(k);
  }

  /** Whether a {@code JDBC_ISSUE} step of {@code kind} is named after its SQL (else its pool). */
  public static boolean namedBySql(int kind) {
    return kind == 2 || kind == 3 || kind == 5;
  }
}
