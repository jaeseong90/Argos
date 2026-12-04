/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.routing;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * The labels of a notification (ADR-0010 C-274 (1)): the built-in labels the engine derives from
 * the rule and its unit ({@link #BUILTIN}) plus the rule's own labels (operator text). Collected
 * raw text never becomes a label value: {@code instance}, {@code service} and {@code host} are the
 * names the statistics already use as dimensions (the unit's target name).
 */
public final class AlertLabels {

  /** The built-in labels, in the order of the label set. */
  public static final List<String> BUILTIN =
      List.of(
          "app",
          "env",
          "app_group",
          "severity",
          "rule",
          "metric",
          "target_type",
          "instance",
          "service",
          "host");

  /** Keys a rule's own label may not use (the built-in ones). */
  public static final Set<String> RESERVED = Set.copyOf(BUILTIN);

  /** A label key: lower case letters, digits and underscores, starting with a letter or one. */
  public static final Pattern KEY = Pattern.compile("[a-z_][a-z0-9_]{0,31}");

  /** A rule's own labels at most. */
  public static final int MAX_RULE_LABELS = 10;

  /** Characters of a rule label value: 1 to this many. */
  public static final int MAX_VALUE_CHARS = 64;

  /** The grouping of a policy without {@code group_by} (the engine's default grouping). */
  public static final List<String> DEFAULT_GROUP_BY = List.of("app", "env", "severity");

  private AlertLabels() {}

  /** Whether {@code key} is a valid label key. */
  public static boolean validKey(String key) {
    return key != null && KEY.matcher(key).matches();
  }

  /**
   * Why {@code value} is not a valid rule label value ({@code length}, {@code control_character}),
   * or null when it is.
   */
  public static String valueProblem(String value, int maxChars) {
    if (value == null || value.isEmpty() || value.length() > maxChars) {
      return "length";
    }
    for (int i = 0; i < value.length(); i++) {
      if (Character.isISOControl(value.charAt(i))) {
        return "control_character";
      }
    }
    return null;
  }

  /**
   * The label set of one notification: the built-in labels that have a value, then the rule's own
   * labels in key order. A built-in label wins over a rule label of the same key (the codec refuses
   * those keys anyway).
   *
   * @param builtin built-in label values by key; null values are left out
   * @param rule the rule's own labels
   */
  public static Map<String, String> of(Map<String, String> builtin, Map<String, String> rule) {
    Map<String, String> out = new LinkedHashMap<>();
    for (String key : BUILTIN) {
      String v = builtin.get(key);
      if (v != null && !v.isEmpty()) {
        out.put(key, v);
      }
    }
    for (Map.Entry<String, String> e : new TreeMap<>(rule).entrySet()) {
      if (!out.containsKey(e.getKey()) && e.getValue() != null) {
        out.put(e.getKey(), e.getValue());
      }
    }
    return Collections.unmodifiableMap(out);
  }
}
