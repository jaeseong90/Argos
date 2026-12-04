/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.routing;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * A label value pattern of a {@code glob} matcher (ADR-0010 C-274 (2)): {@code *} matches any run
 * of characters (also none), {@code ?} exactly one character (one Unicode code point), every other
 * character itself; there is no escape and no other syntax. Regular expressions are deliberately
 * not offered (ReDoS, no new dependency).
 *
 * <p>Matching runs in time linear in the value: the pattern is split at its stars into segments;
 * the first is compared at the start and the last at the end, and each middle segment is searched
 * leftmost after the previous one with a bit-parallel (shift-and) scan, which never goes back. A
 * pattern has at most {@value #MAX_CHARS} code points, so every segment fits one {@code long}.
 */
public final class GlobPattern {

  /** Code points of a pattern at most (each segment fits a 64-bit mask). */
  public static final int MAX_CHARS = 64;

  private static final int ANY = '?';
  private static final int STAR = '*';

  private final String text;
  private final boolean hasStar;
  private final int[] head;
  private final int[] tail;
  private final List<Segment> middle;

  private GlobPattern(String text, boolean hasStar, int[] head, int[] tail, List<Segment> middle) {
    this.text = text;
    this.hasStar = hasStar;
    this.head = head;
    this.tail = tail;
    this.middle = middle;
  }

  /**
   * Compiles a pattern.
   *
   * @throws IllegalArgumentException when it is empty or longer than {@value #MAX_CHARS} code
   *     points
   */
  public static GlobPattern compile(String pattern) {
    Objects.requireNonNull(pattern, "pattern");
    int[] cps = pattern.codePoints().toArray();
    if (cps.length == 0 || cps.length > MAX_CHARS) {
      throw new IllegalArgumentException("a glob has 1 to " + MAX_CHARS + " characters");
    }
    List<int[]> parts = new ArrayList<>();
    int start = 0;
    boolean star = false;
    for (int i = 0; i <= cps.length; i++) {
      if (i == cps.length || cps[i] == STAR) {
        int[] part = new int[i - start];
        System.arraycopy(cps, start, part, 0, part.length);
        parts.add(part);
        star |= i < cps.length;
        start = i + 1;
      }
    }
    if (!star) {
      return new GlobPattern(pattern, false, parts.get(0), new int[0], List.of());
    }
    List<Segment> middle = new ArrayList<>();
    for (int i = 1; i < parts.size() - 1; i++) {
      if (parts.get(i).length > 0) {
        middle.add(new Segment(parts.get(i)));
      }
    }
    return new GlobPattern(
        pattern, true, parts.get(0), parts.get(parts.size() - 1), List.copyOf(middle));
  }

  /** The pattern text. */
  public String text() {
    return text;
  }

  /** Whether {@code value} matches the whole pattern. */
  public boolean matches(String value) {
    if (value == null) {
      return false;
    }
    int[] v = value.codePoints().toArray();
    if (!hasStar) {
      return v.length == head.length && equalAt(head, v, 0);
    }
    if (head.length + tail.length > v.length) {
      return false;
    }
    if (!equalAt(head, v, 0) || !equalAt(tail, v, v.length - tail.length)) {
      return false;
    }
    int pos = head.length;
    int end = v.length - tail.length;
    for (Segment s : middle) {
      int found = s.find(v, pos, end);
      if (found < 0) {
        return false;
      }
      pos = found + s.length;
    }
    return true;
  }

  private static boolean equalAt(int[] part, int[] v, int offset) {
    for (int i = 0; i < part.length; i++) {
      if (part[i] != ANY && part[i] != v[offset + i]) {
        return false;
      }
    }
    return true;
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof GlobPattern g && g.text.equals(text);
  }

  @Override
  public int hashCode() {
    return text.hashCode();
  }

  @Override
  public String toString() {
    return text;
  }

  /** One middle segment: its length and the shift-and masks of its characters. */
  private static final class Segment {
    final int length;
    final long anyMask;
    final long last;
    final Map<Integer, Long> masks = new HashMap<>();

    Segment(int[] cps) {
      this.length = cps.length;
      long any = 0;
      for (int i = 0; i < cps.length; i++) {
        if (cps[i] == ANY) {
          any |= 1L << i;
        } else {
          masks.merge(cps[i], 1L << i, (a, b) -> a | b);
        }
      }
      this.anyMask = any;
      this.last = 1L << (cps.length - 1);
    }

    /** The leftmost start in {@code [from, end - length]} where the segment matches, or -1. */
    int find(int[] v, int from, int end) {
      long d = 0;
      for (int i = from; i < end; i++) {
        d = ((d << 1) | 1L) & (anyMask | masks.getOrDefault(v[i], 0L));
        if ((d & last) != 0) {
          return i - length + 1;
        }
      }
      return -1;
    }
  }
}
