/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.stats;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalInt;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The order of two application versions for the regression rule of error issues (15 §9.7, ADR-0010
 * C-266: "해결 버전이 있으면 그 버전 이후 발생만 회귀"). Applications report free-form version strings, so the order
 * is decided in this sequence and is empty when none applies:
 *
 * <ol>
 *   <li>Equal strings (after trimming) are the same version.
 *   <li>Numeric versions: an optional {@code v}, one to six dot-separated numbers and an optional
 *       qualifier ({@code 1.4.2}, {@code v2.0}, {@code 1.4.2-SNAPSHOT}, {@code 5.3.0.RELEASE},
 *       {@code 2026.12.01-a1b2c3}). The numbers decide when they differ (missing ones count as 0).
 *       With equal numbers the qualifier decides when both are known words: {@code alpha} &lt;
 *       {@code beta} &lt; {@code milestone}/{@code m} &lt; {@code rc}/{@code cr} &lt; {@code
 *       snapshot} &lt; release (none, {@code final}, {@code ga}, {@code release}) &lt; {@code sp},
 *       then a trailing number ({@code rc1} &lt; {@code rc2}); build metadata after {@code +} is
 *       ignored (SemVer). Two different unknown qualifiers have no order.
 *   <li>Otherwise the first time each version was seen by the application ({@code dictionary} kind
 *       {@code app_version}, the deploy order), when both were seen at different times.
 * </ol>
 */
public final class VersionOrder {

  private static final Pattern NUMERIC =
      Pattern.compile("^[vV]?(\\d{1,9}(?:\\.\\d{1,9}){0,5})(.*)$", Pattern.DOTALL);

  private static final Pattern QUALIFIER = Pattern.compile("^([a-z]+)[-._]?(\\d{0,9})$");

  /** Rank of a release without qualifier. */
  private static final int RELEASE = 6;

  private VersionOrder() {}

  /**
   * The order of {@code a} and {@code b}: negative when {@code a} is older, 0 for the same version,
   * positive when newer; empty when it cannot be determined.
   *
   * @param firstSeen first time each version was seen by the application (may lack either)
   */
  public static OptionalInt compare(String a, String b, Map<String, Instant> firstSeen) {
    String x = a.strip();
    String y = b.strip();
    if (x.equals(y)) {
      return OptionalInt.of(0);
    }
    Parsed px = parse(x);
    Parsed py = parse(y);
    if (px != null && py != null) {
      OptionalInt numeric = px.compareTo(py);
      if (numeric.isPresent()) {
        return numeric;
      }
    }
    Instant fx = firstSeen.get(x);
    Instant fy = firstSeen.get(y);
    if (fx != null && fy != null && !fx.equals(fy)) {
      return OptionalInt.of(fx.compareTo(fy));
    }
    return OptionalInt.empty();
  }

  /** True when {@code version} is a numeric version this class can order on its own. */
  static boolean isNumeric(String version) {
    return parse(version.strip()) != null;
  }

  /**
   * A numeric version.
   *
   * @param numbers the dot-separated numbers
   * @param rank the qualifier's rank ({@link #RELEASE} without one), or null for an unknown word
   * @param serial the qualifier's trailing number (0 without one)
   * @param qualifier the normalised qualifier text (lower case, no leading separator, no build
   *     metadata)
   */
  private record Parsed(List<Long> numbers, @Nullable Integer rank, long serial, String qualifier) {

    OptionalInt compareTo(Parsed other) {
      int n = Math.max(numbers.size(), other.numbers.size());
      for (int i = 0; i < n; i++) {
        long left = i < numbers.size() ? numbers.get(i) : 0;
        long right = i < other.numbers.size() ? other.numbers.get(i) : 0;
        if (left != right) {
          return OptionalInt.of(Long.compare(left, right));
        }
      }
      if (rank != null && other.rank != null) {
        if (!rank.equals(other.rank)) {
          return OptionalInt.of(Integer.compare(rank, other.rank));
        }
        return OptionalInt.of(Long.compare(serial, other.serial));
      }
      return qualifier.equals(other.qualifier) ? OptionalInt.of(0) : OptionalInt.empty();
    }
  }

  private static @Nullable Parsed parse(String version) {
    Matcher m = NUMERIC.matcher(version);
    if (!m.matches()) {
      return null;
    }
    List<Long> numbers = new ArrayList<>();
    for (String part : m.group(1).split("\\.", -1)) {
      numbers.add(Long.parseLong(part));
    }
    String rest = m.group(2);
    int plus = rest.indexOf('+');
    if (plus >= 0) {
      rest = rest.substring(0, plus); // build metadata does not order (SemVer)
    }
    String q = rest.replaceFirst("^[-._~]+", "").toLowerCase(Locale.ROOT);
    if (q.isEmpty()) {
      return new Parsed(numbers, RELEASE, 0, "");
    }
    if (!rest.isEmpty() && Character.isDigit(rest.charAt(0))) {
      // "1.2.3x" style: the regex took the longest number run, so a digit cannot follow; kept for
      // safety (no order for such a tail).
      return new Parsed(numbers, null, 0, q);
    }
    Matcher w = QUALIFIER.matcher(q);
    if (!w.matches()) {
      return new Parsed(numbers, null, 0, q);
    }
    Integer rank = rank(w.group(1));
    long serial = w.group(2).isEmpty() ? 0 : Long.parseLong(w.group(2));
    return new Parsed(numbers, rank, serial, q);
  }

  private static @Nullable Integer rank(String word) {
    return switch (word) {
      case "alpha", "a" -> 1;
      case "beta", "b" -> 2;
      case "milestone", "m" -> 3;
      case "rc", "cr" -> 4;
      case "snapshot" -> 5;
      case "final", "ga", "release" -> RELEASE;
      case "sp" -> 7;
      default -> null;
    };
  }
}
