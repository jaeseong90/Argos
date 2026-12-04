/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.routing;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * One condition on a label (ADR-0010 C-274 (2)) of a notification policy or an inhibition rule:
 * {@code =}, {@code !=}, {@code in} (one of at most {@value RoutingCodec#MAX_IN_VALUES} values) or
 * {@code glob} ({@link GlobPattern}). A label the notification does not have makes every condition
 * on it false, {@code !=} included (C-274 (7): a server self alert has no {@code app}, so a
 * condition on {@code app} does not match it).
 */
public final class LabelMatcher {

  /** The operator. */
  public enum Op {
    /** Equal. */
    EQ("="),
    /** Not equal (the label present with another value). */
    NE("!="),
    /** One of the values. */
    IN("in"),
    /** A glob pattern ({@code *}, {@code ?}). */
    GLOB("glob");

    private final String symbol;

    Op(String symbol) {
      this.symbol = symbol;
    }

    /** The JSON symbol. */
    public String symbol() {
      return symbol;
    }

    /** The operator of a JSON symbol (case-insensitive for the words), or null. */
    public static Op of(String symbol) {
      if (symbol == null) {
        return null;
      }
      String s = symbol.strip().toLowerCase(Locale.ROOT);
      for (Op o : values()) {
        if (o.symbol.equals(s)) {
          return o;
        }
      }
      return null;
    }
  }

  private final String label;
  private final Op op;
  private final List<String> values;
  private final GlobPattern glob;

  private LabelMatcher(String label, Op op, List<String> values, GlobPattern glob) {
    this.label = label;
    this.op = op;
    this.values = values;
    this.glob = glob;
  }

  /**
   * A matcher; {@code values} has one value for {@code =}, {@code !=} and {@code glob}.
   *
   * @throws IllegalArgumentException for an invalid glob
   */
  public static LabelMatcher of(String label, Op op, List<String> values) {
    Objects.requireNonNull(label, "label");
    Objects.requireNonNull(op, "op");
    List<String> v = List.copyOf(values);
    if (v.isEmpty() || (op != Op.IN && v.size() != 1)) {
      throw new IllegalArgumentException("wrong number of values for " + op.symbol());
    }
    return new LabelMatcher(label, op, v, op == Op.GLOB ? GlobPattern.compile(v.get(0)) : null);
  }

  /** The label key. */
  public String label() {
    return label;
  }

  /** The operator. */
  public Op op() {
    return op;
  }

  /** The values (one except for {@code in}). */
  public List<String> values() {
    return values;
  }

  /** Whether the labels meet the condition. */
  public boolean matches(Map<String, String> labels) {
    String v = labels.get(label);
    if (v == null) {
      return false;
    }
    return switch (op) {
      case EQ -> v.equals(values.get(0));
      case NE -> !v.equals(values.get(0));
      case IN -> values.contains(v);
      case GLOB -> glob.matches(v);
    };
  }

  /** Whether every matcher holds (an empty list holds for every label set). */
  public static boolean all(List<LabelMatcher> matchers, Map<String, String> labels) {
    for (LabelMatcher m : matchers) {
      if (!m.matches(labels)) {
        return false;
      }
    }
    return true;
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof LabelMatcher m
        && m.label.equals(label)
        && m.op == op
        && m.values.equals(values);
  }

  @Override
  public int hashCode() {
    return Objects.hash(label, op, values);
  }

  @Override
  public String toString() {
    return label + " " + op.symbol() + " " + (op == Op.IN ? values : values.get(0));
  }
}
