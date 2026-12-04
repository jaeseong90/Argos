/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The glob of label matchers (ADR-0010 C-274 (2)): {@code *} and {@code ?} only, whole-value
 * matching, no regular expressions, and matching time linear in the value even for patterns that
 * make backtracking matchers explode.
 */
@Tag("req:F-S17")
class GlobPatternTest {

  @Test
  @DisplayName(
      "T-SV-060a glob: * matches any run (also none), ? one character, the rest literally; the"
          + " whole value must match; regex syntax is literal text")
  void semantics() {
    assertThat(GlobPattern.compile("*").matches("anything")).isTrue();
    assertThat(GlobPattern.compile("*").matches("")).isTrue();
    assertThat(GlobPattern.compile("shop-*").matches("shop-api")).isTrue();
    assertThat(GlobPattern.compile("shop-*").matches("shop-")).isTrue();
    assertThat(GlobPattern.compile("shop-*").matches("my-shop-api")).isFalse();
    assertThat(GlobPattern.compile("*-api").matches("shop-api")).isTrue();
    assertThat(GlobPattern.compile("*-api").matches("shop-api2")).isFalse();
    assertThat(GlobPattern.compile("s?op").matches("shop")).isTrue();
    assertThat(GlobPattern.compile("s?op").matches("sop")).isFalse();
    assertThat(GlobPattern.compile("a*b*c").matches("aXXbYYc")).isTrue();
    assertThat(GlobPattern.compile("a*b*c").matches("abc")).isTrue();
    assertThat(GlobPattern.compile("a*b*c").matches("acb")).isFalse();
    assertThat(GlobPattern.compile("*ab*ab*").matches("xabyab")).isTrue();
    assertThat(GlobPattern.compile("*ab*ab*").matches("xaby")).isFalse();
    assertThat(GlobPattern.compile("*a?c*").matches("zzabczz")).isTrue();
    assertThat(GlobPattern.compile("a**b").matches("ab")).isTrue();
    assertThat(GlobPattern.compile("prod").matches("prod")).isTrue();
    assertThat(GlobPattern.compile("prod").matches("prod2")).isFalse();
    assertThat(GlobPattern.compile("x.*").matches("xyz"))
        .as("a dot is a literal dot, not a regular expression")
        .isFalse();
    assertThat(GlobPattern.compile("x.*").matches("x.yz")).isTrue();
    assertThat(GlobPattern.compile("[ab]").matches("a")).isFalse();
    assertThat(GlobPattern.compile("[ab]").matches("[ab]")).isTrue();
    assertThat(GlobPattern.compile("주문-?").matches("주문-1")).as("code points").isTrue();
    assertThat(GlobPattern.compile("*").matches(null)).isFalse();
  }

  @Test
  @DisplayName("T-SV-060a a glob has 1 to 64 characters")
  void length() {
    assertThatThrownBy(() -> GlobPattern.compile("")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> GlobPattern.compile("a".repeat(65)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(GlobPattern.compile("a".repeat(64)).matches("a".repeat(64))).isTrue();
  }

  @Test
  @DisplayName(
      "T-SV-060a linear time: patterns that make backtracking matchers exponential (a*a*...*b over"
          + " a long run of a) answer at once")
  void linearTime() {
    String value = "a".repeat(100_000);
    GlobPattern evil = GlobPattern.compile("*a*a*a*a*a*a*a*a*a*a*a*a*a*a*a*a*a*a*a*a*b");
    GlobPattern evil2 = GlobPattern.compile("*" + "?a".repeat(20) + "*b*");
    long start = System.nanoTime();
    for (int i = 0; i < 20; i++) {
      assertThat(evil.matches(value)).isFalse();
      assertThat(evil2.matches(value)).isFalse();
    }
    long ms = (System.nanoTime() - start) / 1_000_000;
    // 40 scans of 100,000 characters: a linear matcher needs a few milliseconds; a backtracking one
    // would not finish. The bound is generous for a shared machine.
    assertThat(ms).as("40 matches of 100k characters, ms").isLessThan(3_000);
    assertThat(evil.matches(value + "b")).isTrue();
  }
}
