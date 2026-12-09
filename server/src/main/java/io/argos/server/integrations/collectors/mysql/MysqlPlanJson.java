/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.mysql;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * The optimizer's estimates of a MySQL {@code EXPLAIN FORMAT=JSON} document for the plan sample:
 * version 1 ({@code query_block}): the outermost {@code query_cost}, no row estimate; version 2
 * ({@code explain_json_format_version = 2}, 8.3 and later, the default of 9.x): {@code
 * estimated_total_cost} and {@code estimated_rows} of the root operation ({@code query_plan}, or
 * the document itself without that wrapper).
 *
 * <p>A small reader of the JDK only (the collector core takes no JSON library, C-295 (4)): it reads
 * the root object's members and those of {@code query_plan}, skips every other value without
 * recursion, and gives up (no estimate) on anything it cannot read.
 */
final class MysqlPlanJson {

  /** The estimates of one plan; either may be null. */
  record Estimates(@Nullable Double cost, @Nullable Double rows) {}

  private static final Estimates NONE = new Estimates(null, null);

  private static final Set<String> WANTED = Set.of("estimated_total_cost", "estimated_rows");

  private final String s;
  private int i;

  private MysqlPlanJson(String s) {
    this.s = s;
  }

  /** The estimates of a plan document of either version. */
  static Estimates estimates(@Nullable String json) {
    if (json == null || json.isBlank()) {
      return NONE;
    }
    if (json.contains("\"query_block\"")) {
      return new Estimates(MysqlPlansItem.queryCost(json), null);
    }
    try {
      MysqlPlanJson p = new MysqlPlanJson(json);
      p.ws();
      if (p.i >= p.s.length() || p.s.charAt(p.i) != '{') {
        return NONE;
      }
      Map<String, Double> root = new HashMap<>();
      Map<String, Double> plan = p.object(root, true);
      Map<String, Double> v = plan != null ? plan : root;
      return new Estimates(v.get("estimated_total_cost"), v.get("estimated_rows"));
    } catch (RuntimeException e) {
      return NONE;
    }
  }

  /**
   * Reads the object at the cursor into {@code into} (wanted numeric members only); with {@code
   * descend} the members of a {@code query_plan} object are read too and returned (else null).
   */
  private @Nullable Map<String, Double> object(Map<String, Double> into, boolean descend) {
    expect('{');
    Map<String, Double> nested = null;
    ws();
    if (peek() == '}') {
      i++;
      return null;
    }
    while (true) {
      ws();
      String key = string();
      ws();
      expect(':');
      ws();
      char c = peek();
      if (descend && key.equals("query_plan") && c == '{') {
        nested = new HashMap<>();
        object(nested, false);
      } else if (WANTED.contains(key) && (c == '-' || (c >= '0' && c <= '9'))) {
        Double d = number();
        if (d != null) {
          into.put(key, d);
        }
      } else if (WANTED.contains(key) && c == '"') {
        Double d = parse(string());
        if (d != null) {
          into.put(key, d);
        }
      } else {
        skip();
      }
      ws();
      char next = s.charAt(i++);
      if (next == '}') {
        return nested;
      }
      if (next != ',') {
        throw new IllegalStateException("not JSON");
      }
    }
  }

  /** Skips one value (object and array by bracket depth, strings with escapes). */
  private void skip() {
    char c = peek();
    if (c == '"') {
      string();
      return;
    }
    if (c != '{' && c != '[') {
      while (i < s.length() && ",}] \t\r\n".indexOf(s.charAt(i)) < 0) {
        i++;
      }
      return;
    }
    int depth = 0;
    while (i < s.length()) {
      char x = s.charAt(i);
      if (x == '"') {
        string();
        continue;
      }
      i++;
      if (x == '{' || x == '[') {
        depth++;
      } else if ((x == '}' || x == ']') && --depth == 0) {
        return;
      }
    }
    throw new IllegalStateException("not JSON");
  }

  private String string() {
    expect('"');
    StringBuilder out = new StringBuilder();
    while (true) {
      char c = s.charAt(i++);
      if (c == '"') {
        return out.toString();
      }
      if (c == '\\') {
        char e = s.charAt(i++);
        if (e == 'u') {
          out.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
          i += 4;
        } else {
          out.append(e);
        }
      } else {
        out.append(c);
      }
    }
  }

  private @Nullable Double number() {
    int start = i;
    while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) {
      i++;
    }
    return parse(s.substring(start, i));
  }

  private static @Nullable Double parse(String text) {
    try {
      double d = Double.parseDouble(text.strip());
      return Double.isFinite(d) ? d : null;
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private void ws() {
    while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
      i++;
    }
  }

  private char peek() {
    if (i >= s.length()) {
      throw new IllegalStateException("not JSON");
    }
    return s.charAt(i);
  }

  private void expect(char c) {
    if (peek() != c) {
      throw new IllegalStateException("not JSON");
    }
    i++;
  }
}
