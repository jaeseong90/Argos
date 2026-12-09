/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.storage.schema;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The {@code Enum8}/{@code Enum16} columns defined by the schema scripts so far, followed statement
 * by statement in script order, and the one {@code MODIFY COLUMN} type change the runner accepts:
 * an Enum extension that keeps every {@code 'name' = number} pair of the column's previous
 * definition and only appends new pairs (ADR-0011 C-310, 13 §13.2 "대용량 ALTER"). ClickHouse applies
 * such a change to the table metadata only; existing parts are not rewritten.
 *
 * <p>Refused (with the reason): no earlier Enum definition of the column in the scripts, a width
 * change ({@code Enum8} to {@code Enum16} or back), a removed or renumbered value, a new value that
 * reuses a number, an Enum without explicit numbers (or the generic {@code Enum}), and other column
 * properties ({@code DEFAULT}, {@code CODEC}, ...) in the same {@code MODIFY COLUMN} clause.
 *
 * <p>Followed: {@code CREATE TABLE [IF NOT EXISTS]} column lists, {@code ADD COLUMN IF NOT EXISTS}
 * (an existing column is kept, as ClickHouse does), {@code DROP COLUMN IF EXISTS}, {@code RENAME
 * COLUMN IF EXISTS}, {@code DROP TABLE IF EXISTS} and the accepted extensions. Tables are keyed by
 * the rendered name, so the scripts of one database and prefix are followed together.
 *
 * <p>The same class as {@code io.argos.server.ops.migration.EnumColumns} of the server runner (kept
 * identical apart from the package; both lint the bundled files of {@code deploy/clickhouse}).
 */
final class EnumColumns {

  private static final String IDENT = "(?:`[^`]+`|\"[^\"]+\"|[A-Za-z_][A-Za-z0-9_]*)";
  private static final String TABLE = IDENT + "(?:\\s*\\.\\s*" + IDENT + ")?";
  private static final String CLUSTER = "(?:\\s+ON\\s+CLUSTER\\s+" + IDENT + ")?";
  private static final Pattern CREATE_TABLE =
      Pattern.compile(
          "(?is)^CREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?("
              + TABLE
              + ")"
              + CLUSTER
              + "\\s*\\(");
  private static final Pattern DROP_TABLE =
      Pattern.compile(
          "(?is)^DROP\\s+TABLE\\s+(?:IF\\s+EXISTS\\s+)?(" + TABLE + ")" + CLUSTER + "\\s*$");
  private static final Pattern ALTER_TABLE =
      Pattern.compile("(?is)^ALTER\\s+TABLE\\s+(" + TABLE + ")" + CLUSTER + "\\s+(.*)$");
  private static final Pattern ADD_COLUMN =
      Pattern.compile("(?is)^ADD\\s+COLUMN\\s+IF\\s+NOT\\s+EXISTS\\s+(" + IDENT + ")\\s+(.*)$");
  private static final Pattern DROP_COLUMN =
      Pattern.compile("(?is)^DROP\\s+COLUMN\\s+IF\\s+EXISTS\\s+(" + IDENT + ")\\s*$");
  private static final Pattern RENAME_COLUMN =
      Pattern.compile(
          "(?is)^RENAME\\s+COLUMN\\s+IF\\s+EXISTS\\s+("
              + IDENT
              + ")\\s+TO\\s+("
              + IDENT
              + ")\\s*$");
  private static final Pattern MODIFY_COLUMN =
      Pattern.compile("(?is)^MODIFY\\s+COLUMN\\s+(?:IF\\s+EXISTS\\s+)?(" + IDENT + ")\\s+(.*)$");
  private static final Pattern ENUM_START = Pattern.compile("(?is)^(Enum8|Enum16|Enum)\\s*\\(");
  private static final Pattern NAME_AND_REST = Pattern.compile("(?s)^(" + IDENT + ")\\s+(.*)$");
  private static final Pattern PAIR =
      Pattern.compile("(?s)^'((?:[^'\\\\]|\\\\.|'')*)'\\s*=\\s*(-?\\d+)$");

  /** table → column → definition. */
  private final Map<String, Map<String, EnumType>> tables = new HashMap<>();

  /**
   * An Enum type with explicit numbers.
   *
   * @param width {@code Enum8} or {@code Enum16}
   * @param values name → number in declaration order
   */
  record EnumType(String width, Map<String, Integer> values) {

    EnumType {
      values = Collections.unmodifiableMap(new LinkedHashMap<>(values));
    }
  }

  /** The current definition of {@code table.column} (rendered table name), or null. */
  EnumType column(String table, String column) {
    Map<String, EnumType> columns = tables.get(key(table));
    return columns == null ? null : columns.get(key(column));
  }

  /**
   * Follows one statement (comments allowed) and checks its Enum {@code MODIFY COLUMN} clauses.
   *
   * @return the problem of the first refused clause, or null when the statement is accepted
   */
  String accept(String statement) {
    String sql = SqlScript.withoutComments(statement).strip();
    Matcher create = CREATE_TABLE.matcher(sql);
    if (create.find()) {
      int open = create.end() - 1;
      int close = closing(sql, open);
      if (close < 0) {
        return null; // unbalanced: the statement fails in ClickHouse, nothing to follow
      }
      String table = key(create.group(1));
      if (tables.containsKey(table)) {
        return null; // IF NOT EXISTS on an existing table: no change
      }
      Map<String, EnumType> columns = new HashMap<>();
      for (String element : splitTopLevel(sql.substring(open + 1, close), ',')) {
        String[] nameAndRest = nameAndRest(element.strip());
        if (nameAndRest == null) {
          continue;
        }
        EnumType type = leadingEnum(nameAndRest[1]);
        if (type != null) {
          columns.put(key(nameAndRest[0]), type);
        }
      }
      tables.put(table, columns);
      return null;
    }
    Matcher drop = DROP_TABLE.matcher(sql);
    if (drop.matches()) {
      tables.remove(key(drop.group(1)));
      return null;
    }
    Matcher alter = ALTER_TABLE.matcher(sql);
    if (!alter.matches()) {
      return null;
    }
    String table = key(alter.group(1));
    for (String action : splitTopLevel(alter.group(2), ',')) {
      String problem = action(table, action.strip());
      if (problem != null) {
        return problem;
      }
    }
    return null;
  }

  private String action(String table, String action) {
    Matcher add = ADD_COLUMN.matcher(action);
    if (add.matches()) {
      EnumType type = leadingEnum(add.group(2));
      if (type != null) {
        tables.computeIfAbsent(table, t -> new HashMap<>()).putIfAbsent(key(add.group(1)), type);
      }
      return null;
    }
    Matcher drop = DROP_COLUMN.matcher(action);
    if (drop.matches()) {
      Map<String, EnumType> columns = tables.get(table);
      if (columns != null) {
        columns.remove(key(drop.group(1)));
      }
      return null;
    }
    Matcher rename = RENAME_COLUMN.matcher(action);
    if (rename.matches()) {
      Map<String, EnumType> columns = tables.get(table);
      if (columns != null) {
        EnumType moved = columns.remove(key(rename.group(1)));
        if (moved != null) {
          columns.put(key(rename.group(2)), moved);
        }
      }
      return null;
    }
    Matcher modify = MODIFY_COLUMN.matcher(action);
    if (!modify.matches()) {
      return null;
    }
    String rest = modify.group(2).strip();
    Matcher start = ENUM_START.matcher(rest);
    if (!start.find()) {
      return null; // not an Enum type: SchemaLint's other rules decide
    }
    String column = key(modify.group(1));
    String where = table + "." + column;
    String width = canonicalWidth(start.group(1));
    if (width == null) {
      return "MODIFY COLUMN of "
          + where
          + " to the generic Enum is forbidden (only an Enum8 or Enum16 extension that appends"
          + " values is allowed)";
    }
    int close = closing(rest, start.end() - 1);
    if (close < 0) {
      return "MODIFY COLUMN of " + where + " has an unbalanced Enum type";
    }
    if (!rest.substring(close + 1).isBlank()) {
      return "MODIFY COLUMN of "
          + where
          + " may only append Enum values (no other column property in the same clause)";
    }
    Map<String, Integer> next = pairs(rest.substring(start.end(), close));
    if (next == null) {
      return "MODIFY COLUMN of "
          + where
          + " needs an Enum with explicit, distinct 'name' = number pairs";
    }
    Map<String, EnumType> columns = tables.get(table);
    EnumType previous = columns == null ? null : columns.get(column);
    if (previous == null) {
      return "MODIFY COLUMN with a type change is forbidden: "
          + where
          + " has no earlier Enum definition in the scripts (only an Enum extension that appends"
          + " values is allowed)";
    }
    if (!previous.width().equals(width)) {
      return "MODIFY COLUMN of "
          + where
          + " changes the Enum width ("
          + previous.width()
          + " to "
          + width
          + "), which rewrites data";
    }
    for (Map.Entry<String, Integer> e : previous.values().entrySet()) {
      Integer now = next.get(e.getKey());
      if (now == null) {
        return "MODIFY COLUMN of " + where + " removes Enum value '" + e.getKey() + "'";
      }
      if (!now.equals(e.getValue())) {
        return "MODIFY COLUMN of "
            + where
            + " renumbers Enum value '"
            + e.getKey()
            + "' ("
            + e.getValue()
            + " to "
            + now
            + ")";
      }
    }
    if (!fits(width, next)) {
      return "MODIFY COLUMN of " + where + " has an Enum number outside the " + width + " range";
    }
    columns.put(column, new EnumType(width, next));
    return null;
  }

  /** The Enum type at the start of a column definition, or null (not an Enum, or unparsable). */
  private static EnumType leadingEnum(String definition) {
    String text = definition.strip();
    Matcher start = ENUM_START.matcher(text);
    if (!start.find()) {
      return null;
    }
    String width = canonicalWidth(start.group(1));
    int close = closing(text, start.end() - 1);
    if (width == null || close < 0) {
      return null;
    }
    Map<String, Integer> values = pairs(text.substring(start.end(), close));
    return values == null ? null : new EnumType(width, values);
  }

  private static String canonicalWidth(String keyword) {
    String upper = keyword.toUpperCase(Locale.ROOT);
    return switch (upper) {
      case "ENUM8" -> "Enum8";
      case "ENUM16" -> "Enum16";
      default -> null;
    };
  }

  /** {@code 'a' = 1, 'b' = 2} → ordered map, or null when a pair lacks a number or repeats. */
  private static Map<String, Integer> pairs(String body) {
    Map<String, Integer> values = new LinkedHashMap<>();
    Map<Integer, String> numbers = new HashMap<>();
    List<String> parts = splitTopLevel(body, ',');
    if (parts.isEmpty()) {
      return null;
    }
    for (String part : parts) {
      Matcher pair = PAIR.matcher(part.strip());
      if (!pair.matches()) {
        return null;
      }
      String name = unescape(pair.group(1));
      int number;
      try {
        number = Integer.parseInt(pair.group(2));
      } catch (NumberFormatException e) {
        return null;
      }
      if (values.put(name, number) != null || numbers.put(number, name) != null) {
        return null;
      }
    }
    return values;
  }

  private static boolean fits(String width, Map<String, Integer> values) {
    int min = width.equals("Enum8") ? Byte.MIN_VALUE : Short.MIN_VALUE;
    int max = width.equals("Enum8") ? Byte.MAX_VALUE : Short.MAX_VALUE;
    for (int number : values.values()) {
      if (number < min || number > max) {
        return false;
      }
    }
    return true;
  }

  private static String unescape(String quoted) {
    StringBuilder out = new StringBuilder(quoted.length());
    for (int i = 0; i < quoted.length(); i++) {
      char c = quoted.charAt(i);
      if ((c == '\\' || c == '\'') && i + 1 < quoted.length()) {
        out.append(quoted.charAt(++i));
      } else {
        out.append(c);
      }
    }
    return out.toString();
  }

  /** {@code name rest} with a plain or quoted identifier; null when there is no type part. */
  private static String[] nameAndRest(String element) {
    Matcher m = NAME_AND_REST.matcher(element);
    return m.matches() ? new String[] {m.group(1), m.group(2)} : null;
  }

  /** Identifier without quotes, lower case; {@code db.table} parts joined with one dot. */
  private static String key(String identifier) {
    StringBuilder out = new StringBuilder();
    for (String part : identifier.split("\\s*\\.\\s*", -1)) {
      if (out.length() > 0) {
        out.append('.');
      }
      String p = part.strip();
      if (p.length() >= 2
          && (p.charAt(0) == '`' || p.charAt(0) == '"')
          && p.charAt(p.length() - 1) == p.charAt(0)) {
        p = p.substring(1, p.length() - 1);
      }
      out.append(p.toLowerCase(Locale.ROOT));
    }
    return out.toString();
  }

  /** Index of the parenthesis that closes the one at {@code open}, or -1. */
  private static int closing(String text, int open) {
    int depth = 0;
    char quote = 0;
    for (int i = open; i < text.length(); i++) {
      char c = text.charAt(i);
      if (quote != 0) {
        if (c == '\\') {
          i++;
        } else if (c == quote) {
          quote = 0;
        }
      } else if (c == '\'' || c == '"' || c == '`') {
        quote = c;
      } else if (c == '(') {
        depth++;
      } else if (c == ')' && --depth == 0) {
        return i;
      }
    }
    return -1;
  }

  /** Splits at {@code separator} outside parentheses and quoted text. */
  private static List<String> splitTopLevel(String text, char separator) {
    List<String> parts = new ArrayList<>();
    StringBuilder current = new StringBuilder();
    int depth = 0;
    char quote = 0;
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (quote != 0) {
        current.append(c);
        if (c == '\\' && i + 1 < text.length()) {
          current.append(text.charAt(++i));
        } else if (c == quote) {
          quote = 0;
        }
        continue;
      }
      if (c == '\'' || c == '"' || c == '`') {
        quote = c;
      } else if (c == '(') {
        depth++;
      } else if (c == ')') {
        depth--;
      } else if (depth == 0 && c == separator) {
        parts.add(current.toString());
        current.setLength(0);
        continue;
      }
      current.append(c);
    }
    if (!current.toString().isBlank()) {
      parts.add(current.toString());
    }
    return parts;
  }
}
