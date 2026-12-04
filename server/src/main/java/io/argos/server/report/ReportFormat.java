/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.report;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.Locale;
import org.jspecify.annotations.Nullable;

/**
 * Values and changes as the report messages show them (e-mail, Slack), with the rules of 15 §13.1
 * that the report page applies too ({@code ui/src/utils/format.ts}, {@code DeltaValue}):
 *
 * <ul>
 *   <li>no space before a unit ({@code 166ms}, {@code 1.23s}, {@code 7.00%}), thousands grouped;
 *   <li>a change is rounded to the precision it is shown with before its sign and arrow are chosen:
 *       a change shown as {@code 0%} or {@code 0pp} is neutral (no arrow);
 *   <li>a relative change of ten times or more reads as a multiple ({@code ×12});
 *   <li>a difference of two ratios is in percentage points ({@code +0.14pp});
 *   <li>with fewer than {@value #SMALL_SAMPLE} requests in either period the change is marked "few
 *       samples" instead of an arrow (no good/bad judgement);
 *   <li>a missing value is {@code —}.
 * </ul>
 *
 * Messages are English (server text, like alert notifications); the page is translated.
 */
public final class ReportFormat {

  /** Fewer requests than this in either period: the change has no arrow. */
  public static final long SMALL_SAMPLE = 30;

  /** From this multiple on a relative change reads as {@code ×N}. */
  public static final double MULTIPLE_FROM = 10;

  /** The text of a missing value. */
  public static final String MISSING = "—";

  private static final char MINUS = '−';
  private static final String UP = "▲";
  private static final String DOWN = "▼";

  private ReportFormat() {}

  /** Which direction is good for a figure (error rate and response time get worse going up). */
  public enum Good {
    /** Higher is better (Apdex). */
    UP,
    /** Lower is better (errors, response time, outages). */
    DOWN,
    /** Neither (request counts). */
    NEUTRAL
  }

  /**
   * A formatted change.
   *
   * @param text the signed change ({@code +12%}, {@code ×12}, {@code −0.10pp}, {@code 0%}), or
   *     {@code —} without a comparison
   * @param arrow {@code ▲}, {@code ▼} or empty (neutral, missing or few samples)
   * @param tone {@code good}, {@code bad}, {@code neutral} or {@code muted} (few samples)
   */
  public record Change(String text, String arrow, String tone) {

    /** The arrow and the text, as one short string ({@code ▲ +12%}, {@code 0%}). */
    public String compact() {
      return arrow.isEmpty() ? text : arrow + " " + text;
    }
  }

  /** A count: {@code 1,234}. */
  public static String count(long value) {
    return grouped(value);
  }

  /** A count, or {@code —}. */
  public static String count(@Nullable Double value) {
    return value == null ? MISSING : grouped(Math.round(value));
  }

  /** A duration in milliseconds: {@code 0.42ms}, {@code 5.3ms}, {@code 850ms}, {@code 1.00s}, … */
  public static String duration(@Nullable Double ms) {
    if (ms == null || ms.isNaN() || ms.isInfinite()) {
      return MISSING;
    }
    if (ms < 0) {
      return "-" + duration(-ms);
    }
    if (ms < 1) {
      return trimmed(ms, 2) + "ms";
    }
    if (ms < 10) {
      return trimmed(ms, 1) + "ms";
    }
    if (Math.round(ms) < 1_000) {
      return grouped(Math.round(ms)) + "ms";
    }
    if (Math.round(ms / 100) < 100) {
      return fixed(ms / 1_000, 2) + "s";
    }
    if (Math.round(ms / 100) < 600) {
      return fixed(ms / 1_000, 1) + "s";
    }
    long total = Math.round(ms / 1_000) * 1_000;
    long minute = 60_000;
    long hour = 60 * minute;
    long day = 24 * hour;
    if (total < hour) {
      long m = total / minute;
      long s = (total % minute) / 1_000;
      return s == 0 ? m + "m" : m + "m " + s + "s";
    }
    if (total < day) {
      long h = total / hour;
      long m = (total % hour) / minute;
      return m == 0 ? h + "h" : h + "h " + m + "m";
    }
    long d = total / day;
    long h = (total % day) / hour;
    return h == 0 ? d + "d" : d + "d " + h + "h";
  }

  /** Minutes as a duration ({@code 0ms} for none). */
  public static String minutes(@Nullable Double minutes) {
    return minutes == null ? MISSING : duration(minutes * 60_000);
  }

  /** A ratio as a percentage: {@code 1.23%}, {@code 45.6%}, {@code 100%}, {@code 0%}. */
  public static String percent(@Nullable Double ratio) {
    if (ratio == null || ratio.isNaN() || ratio.isInfinite()) {
      return MISSING;
    }
    if (ratio == 0) {
      return "0%";
    }
    double p = ratio * 100;
    double abs = Math.abs(p);
    int digits = abs < 10 ? 2 : abs < 100 ? 1 : 0;
    return fixed(p, digits) + "%";
  }

  /** An Apdex score: {@code 0.94}. */
  public static String apdex(@Nullable Double value) {
    return value == null ? MISSING : fixed(value, 2);
  }

  /**
   * The relative change of {@code current} against {@code previous}.
   *
   * @param samples the requests of both periods ({@code null}: no sample rule, e.g. outages)
   */
  public static Change relative(
      @Nullable Double current, @Nullable Double previous, Good good, long @Nullable [] samples) {
    if (current == null || previous == null || previous == 0) {
      return new Change(MISSING, "", "neutral");
    }
    double ratio = (current - previous) / previous;
    double multiple = 1 + ratio;
    String text;
    double shown;
    if (multiple >= MULTIPLE_FROM) {
      text = "×" + grouped(Math.round(multiple));
      shown = ratio;
    } else {
      shown = roundRelative(ratio);
      double percent = shown * 100;
      double abs = Math.abs(percent);
      String number = trimmed(abs, abs < 10 ? 1 : 0);
      text = shown == 0 ? number + "%" : (shown > 0 ? "+" : String.valueOf(MINUS)) + number + "%";
    }
    return judged(text, shown, good, samples);
  }

  /** The difference of two ratios in percentage points ({@code +0.14pp}). */
  public static Change points(
      @Nullable Double current, @Nullable Double previous, Good good, long @Nullable [] samples) {
    if (current == null || previous == null) {
      return new Change(MISSING, "", "neutral");
    }
    double shown = roundPoints(current - previous);
    double points = shown * 100;
    String text =
        shown == 0
            ? "0pp"
            : (shown > 0 ? "+" : String.valueOf(MINUS)) + fixed(Math.abs(points), 2) + "pp";
    return judged(text, shown, good, samples);
  }

  /**
   * A relative change rounded to its shown precision: 0.1 % below 10 %, 1 % above; 0 when it rounds
   * to zero.
   */
  public static double roundRelative(double ratio) {
    double percent = ratio * 100;
    int digits = Math.abs(percent) < 10 ? 1 : 0;
    double rounded =
        BigDecimal.valueOf(percent).setScale(digits, RoundingMode.HALF_UP).doubleValue();
    return rounded == 0 ? 0 : rounded / 100;
  }

  /** A difference of ratios rounded to 0.01 percentage points; 0 when it rounds to zero. */
  public static double roundPoints(double difference) {
    double points =
        BigDecimal.valueOf(difference * 100).setScale(2, RoundingMode.HALF_UP).doubleValue();
    return points == 0 ? 0 : points / 100;
  }

  /** Whether either period has fewer than {@value #SMALL_SAMPLE} requests. */
  public static boolean smallSample(long @Nullable [] samples) {
    if (samples == null) {
      return false;
    }
    for (long s : samples) {
      if (s < SMALL_SAMPLE) {
        return true;
      }
    }
    return false;
  }

  private static Change judged(String text, double shown, Good good, long @Nullable [] samples) {
    if (smallSample(samples)) {
      return new Change(text, "", "muted");
    }
    if (shown == 0) {
      return new Change(text, "", "neutral");
    }
    String arrow = shown > 0 ? UP : DOWN;
    String tone =
        good == Good.NEUTRAL ? "neutral" : (shown > 0) == (good == Good.UP) ? "good" : "bad";
    return new Change(text, arrow, tone);
  }

  private static String grouped(long value) {
    DecimalFormat f = new DecimalFormat("#,##0", DecimalFormatSymbols.getInstance(Locale.ROOT));
    return f.format(value);
  }

  /** Exactly {@code digits} decimals, grouped. */
  private static String fixed(double value, int digits) {
    StringBuilder pattern = new StringBuilder("#,##0");
    if (digits > 0) {
      pattern.append('.');
      pattern.append("0".repeat(digits));
    }
    DecimalFormat f =
        new DecimalFormat(pattern.toString(), DecimalFormatSymbols.getInstance(Locale.ROOT));
    f.setRoundingMode(RoundingMode.HALF_UP);
    return f.format(value);
  }

  /** Up to {@code digits} decimals, grouped. */
  private static String trimmed(double value, int digits) {
    StringBuilder pattern = new StringBuilder("#,##0");
    if (digits > 0) {
      pattern.append('.');
      pattern.append("#".repeat(digits));
    }
    DecimalFormat f =
        new DecimalFormat(pattern.toString(), DecimalFormatSymbols.getInstance(Locale.ROOT));
    f.setRoundingMode(RoundingMode.HALF_UP);
    return f.format(value);
  }
}
