/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.oracle;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * The views the Oracle collectors may read (docs/21 section 5.4, ADR-0011 C-298): the dynamic
 * performance views and dictionary views of the base database, granted one by one by the setup SQL
 * ({@code SELECT_CATALOG_ROLE} is never needed: it also opens the views of the Diagnostics and
 * Tuning Packs). Nothing of a separately licensed option is read: no Active Session History, no AWR
 * ({@code DBA_HIST_*}), no SQL Monitor, no metric views, no {@code DBMS_*} package.
 *
 * <p>{@link #violations} checks a statement text: every object after {@code FROM} or {@code JOIN}
 * must be on {@link #ALLOWED}, and no token anywhere (also in string literals) may name a
 * licensed-pack object ({@link #FORBIDDEN_PREFIXES}). The test {@code OracleViewAllowListTest} runs
 * it over every statement of {@link OracleSql}, and an ArchUnit rule keeps every Oracle statement
 * in {@link OracleSql}.
 */
public final class OracleViews {
  private OracleViews() {}

  /** The views that exist from 12.2 on (index usage tracking). */
  public static final Set<String> FROM_12_2 = Set.of("V$INDEX_USAGE_INFO", "DBA_INDEX_USAGE");

  /**
   * The dynamic performance views (public synonyms {@code V$x} of {@code SYS.V_$x}) with what they
   * are read for.
   */
  public static final Map<String, String> PERFORMANCE_VIEWS =
      sorted(
          Map.ofEntries(
              Map.entry("V$INSTANCE", "version, instance state and start time"),
              Map.entry("V$DATABASE", "database name, role, open mode and CDB"),
              Map.entry("V$CONTAINERS", "names of the pluggable databases (12c and later)"),
              Map.entry("V$PARAMETER", "settings, statistics level and block size"),
              Map.entry("V$SPPARAMETER", "settings written to the server parameter file"),
              Map.entry("V$SQLSTATS", "cumulative statement statistics and texts"),
              Map.entry("V$SQL", "the statement of each session"),
              Map.entry("V$SQL_PLAN", "cached execution plans"),
              Map.entry("V$SESSION", "session samples and blocking chains"),
              Map.entry("V$TRANSACTION", "when the open transaction of a session began"),
              Map.entry("V$SYSSTAT", "commits, reads, executions, parses, redo, deadlocks"),
              Map.entry("V$SYSTEM_WAIT_CLASS", "cumulative wait time per wait class"),
              Map.entry("V$RESOURCE_LIMIT", "sessions and processes against their limits"),
              Map.entry("V$SGA", "SGA size"),
              Map.entry("V$PGASTAT", "PGA allocated"),
              Map.entry("V$DATAGUARD_STATS", "transport and apply lag on a standby"),
              Map.entry(
                  "V$INDEX_USAGE_INFO",
                  "whether index usage tracking is on and how it samples (12.2 and later)")));

  /** The dictionary views with what they are read for. */
  public static final Map<String, String> DICTIONARY_VIEWS =
      sorted(
          Map.ofEntries(
              Map.entry("DBA_INDEXES", "every index (metadata only)"),
              Map.entry("DBA_IND_COLUMNS", "index key columns"),
              Map.entry("DBA_CONSTRAINTS", "which index enforces a primary key"),
              Map.entry("DBA_TABLESPACES", "block size of each tablespace"),
              Map.entry("DBA_TABLESPACE_USAGE_METRICS", "tablespace use"),
              Map.entry(
                  "DBA_INDEX_USAGE",
                  "index use counts of index usage tracking (12.2 and later, part of no pack)")));

  /**
   * Views every account can read (no grant needed); {@code PRODUCT_COMPONENT_VERSION} is read by
   * the {@code connection} item.
   */
  public static final Set<String> PUBLIC_VIEWS =
      Set.of(
          "DUAL",
          "PRODUCT_COMPONENT_VERSION",
          "ALL_USERS",
          "ALL_VIEWS",
          "ALL_TAB_COLUMNS",
          "ALL_INDEXES",
          "ALL_IND_COLUMNS",
          "ALL_CONSTRAINTS",
          "SESSION_ROLES",
          "SESSION_PRIVS");

  /** Every object a statement may read. */
  public static final Set<String> ALLOWED = allowed();

  /**
   * Prefixes (and names) of objects of the Diagnostics and Tuning Packs and of the metric views:
   * never referenced, also not in a literal.
   */
  public static final List<String> FORBIDDEN_PREFIXES =
      List.of(
          "DBA_HIST_",
          "CDB_HIST_",
          "AWR_",
          "V$ACTIVE_SESSION_HISTORY",
          "GV$ACTIVE_SESSION_HISTORY",
          "V_$ACTIVE_SESSION_HISTORY",
          "V$ASH_",
          "V$SQL_MONITOR",
          "GV$SQL_MONITOR",
          "V_$SQL_MONITOR",
          "V$SQL_PLAN_MONITOR",
          "V$METRIC",
          "V$SYSMETRIC",
          "V$WAITCLASSMETRIC",
          "V$FILEMETRIC",
          "V$EVENTMETRIC",
          "V$SERVICEMETRIC",
          "V$SESSMETRIC",
          "V$CON_SYSMETRIC",
          "DBA_ADDM_",
          "DBA_ADVISOR_",
          "DBA_SQLTUNE_",
          "DBA_SQLSET",
          "DBMS_",
          "X$");

  private static Set<String> allowed() {
    java.util.HashSet<String> s = new java.util.HashSet<>();
    s.addAll(PERFORMANCE_VIEWS.keySet());
    s.addAll(DICTIONARY_VIEWS.keySet());
    s.addAll(PUBLIC_VIEWS);
    return Set.copyOf(s);
  }

  private static Map<String, String> sorted(Map<String, String> m) {
    return java.util.Collections.unmodifiableMap(new TreeMap<>(m));
  }

  /**
   * The {@code SYS} name of a view to grant ({@code V$SQLSTATS} is granted as {@code V_$SQLSTATS}).
   */
  public static String grantName(String view) {
    return view.startsWith("V$") ? "V_$" + view.substring(2) : view;
  }

  /**
   * What is wrong with a statement text: objects read that are not allowed, and forbidden names
   * anywhere. Empty when it is fine.
   */
  public static List<String> violations(String sql) {
    List<String> out = new ArrayList<>();
    String upper = sql.toUpperCase(Locale.ROOT);
    for (String forbidden : FORBIDDEN_PREFIXES) {
      if (containsName(upper, forbidden)) {
        out.add("references a licensed-pack or internal object: " + forbidden);
      }
    }
    List<String> tokens = tokens(sql);
    for (int i = 0; i < tokens.size(); i++) {
      String t = tokens.get(i);
      // Any dictionary or performance view named anywhere (a column list cannot hide one).
      String bare = object(t);
      if (DICTIONARY_PREFIXES.stream().anyMatch(bare::startsWith) && !ALLOWED.contains(bare)) {
        out.add("names an object outside the allow list: " + t);
        continue;
      }
      if (!t.equals("FROM") && !t.equals("JOIN")) {
        continue;
      }
      // FROM a [alias] [, b [alias]] ...: every object read must be on the list.
      int j = i + 1;
      while (j < tokens.size()) {
        String next = tokens.get(j);
        if (next.equals("(")) {
          j = closing(tokens, j) + 1;
        } else {
          if (!ALLOWED.contains(object(next))) {
            out.add("reads an object outside the allow list: " + next);
          }
          j++;
        }
        if (j < tokens.size() && isAlias(tokens.get(j))) {
          j++;
        }
        if (j < tokens.size() && tokens.get(j).equals(",")) {
          j++;
          continue;
        }
        break;
      }
    }
    return out;
  }

  /** Prefixes of dictionary and performance view names. */
  private static final List<String> DICTIONARY_PREFIXES =
      List.of("V$", "GV$", "V_$", "GV_$", "DBA_", "CDB_", "ALL_", "X$");

  /** Words that end a FROM list item instead of naming its alias. */
  private static final Set<String> CLAUSE_WORDS =
      Set.of(
          "WHERE",
          "GROUP",
          "ORDER",
          "HAVING",
          "CONNECT",
          "START",
          "UNION",
          "INTERSECT",
          "MINUS",
          "EXCEPT",
          "JOIN",
          "LEFT",
          "RIGHT",
          "FULL",
          "INNER",
          "OUTER",
          "CROSS",
          "ON",
          "USING",
          "FETCH",
          "OFFSET",
          "FOR",
          "MODEL",
          "PIVOT",
          "UNPIVOT",
          "SAMPLE",
          "PARTITION",
          "WITH");

  private static String object(String token) {
    String o = token.startsWith("SYS.") ? token.substring(4) : token;
    if (o.startsWith("V_$")) {
      return "V$" + o.substring(3);
    }
    if (o.startsWith("GV_$")) {
      return "GV$" + o.substring(4);
    }
    return o;
  }

  private static boolean isAlias(String token) {
    return !token.isEmpty()
        && Character.isLetter(token.charAt(0))
        && token.indexOf('.') < 0
        && !CLAUSE_WORDS.contains(token);
  }

  /** The index of the parenthesis closing the one at {@code open}, or the last token. */
  private static int closing(List<String> tokens, int open) {
    int depth = 0;
    for (int k = open; k < tokens.size(); k++) {
      String t = tokens.get(k);
      if (t.equals("(")) {
        depth++;
      } else if (t.equals(")") && --depth == 0) {
        return k;
      }
    }
    return tokens.size() - 1;
  }

  /** Whether {@code name} starts an identifier in the text (not inside a longer identifier). */
  private static boolean containsName(String upper, String name) {
    int from = 0;
    while (true) {
      int i = upper.indexOf(name, from);
      if (i < 0) {
        return false;
      }
      if (i == 0 || !identifierChar(upper.charAt(i - 1))) {
        return true;
      }
      from = i + 1;
    }
  }

  private static boolean identifierChar(char c) {
    return Character.isLetterOrDigit(c) || c == '_' || c == '$' || c == '#';
  }

  /**
   * The tokens of a statement in upper case, string literals and comments left out: identifiers
   * (with {@code $}, {@code #} and dots of qualified names) and single characters.
   */
  static List<String> tokens(String sql) {
    List<String> out = new ArrayList<>();
    int n = sql.length();
    int i = 0;
    while (i < n) {
      char c = sql.charAt(i);
      if (c == '\'') {
        int j = i + 1;
        while (j < n) {
          if (sql.charAt(j) == '\'') {
            if (j + 1 < n && sql.charAt(j + 1) == '\'') {
              j += 2;
              continue;
            }
            break;
          }
          j++;
        }
        i = j + 1;
      } else if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
        int j = sql.indexOf('\n', i);
        i = j < 0 ? n : j + 1;
      } else if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
        int j = sql.indexOf("*/", i + 2);
        i = j < 0 ? n : j + 2;
      } else if (c == '"') {
        int j = sql.indexOf('"', i + 1);
        int end = j < 0 ? n : j;
        out.add(sql.substring(i + 1, end).toUpperCase(Locale.ROOT));
        i = end + 1;
      } else if (Character.isLetter(c)) {
        int j = i;
        while (j < n && (identifierChar(sql.charAt(j)) || sql.charAt(j) == '.')) {
          j++;
        }
        out.add(sql.substring(i, j).toUpperCase(Locale.ROOT));
        i = j;
      } else if (Character.isWhitespace(c)) {
        i++;
      } else {
        out.add(String.valueOf(c));
        i++;
      }
    }
    return out;
  }
}
