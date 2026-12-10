/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.network;

import java.time.LocalDate;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The capacity forecast of one interface (docs/26 section 3.1.7, ADR-0011 C-325): a least-squares
 * line through the daily p95 utilisation of the last {@value #WINDOW_DAYS} days, and the days it
 * reaches 80 % and 90 %. Fewer than {@value #MIN_DAYS} days with data, or a slope at or below 0,
 * give no forecast; a crossing more than {@value #HORIZON_DAYS} days away is beyond the horizon; a
 * line already above a threshold today gives today.
 */
final class NetworkCapacityForecast {

  /** Days of the window. */
  static final int WINDOW_DAYS = 30;

  /** Days with data needed for a forecast. */
  static final int MIN_DAYS = 14;

  /** Days ahead a crossing is still given. */
  static final int HORIZON_DAYS = 365;

  private NetworkCapacityForecast() {}

  /**
   * A forecast.
   *
   * @param status forecast, insufficient_data, not_rising or beyond_horizon
   * @param days days with data
   * @param slope percentage points a day, or null without a line
   * @param rSquared the coefficient of determination, or null without a line or variance
   * @param date80 the day the line reaches 80 %, or null
   * @param date90 the day the line reaches 90 %, or null
   * @param lastP95 the value of the last day with data, or null
   */
  record Result(
      String status,
      int days,
      @Nullable Double slope,
      @Nullable Double rSquared,
      @Nullable LocalDate date80,
      @Nullable LocalDate date90,
      @Nullable Double lastP95) {}

  /**
   * The forecast of a daily series.
   *
   * @param daily the p95 of each day, index 0 = {@code firstDay}, null for a day without data
   * @param firstDay the day of index 0
   * @param today the current day (a line already above a threshold gives this day)
   */
  static Result forecast(List<@Nullable Double> daily, LocalDate firstDay, LocalDate today) {
    int n = 0;
    double sx = 0;
    double sy = 0;
    Double last = null;
    for (int i = 0; i < daily.size(); i++) {
      Double v = daily.get(i);
      if (v != null && Double.isFinite(v)) {
        n++;
        sx += i;
        sy += v;
        last = v;
      }
    }
    if (n < MIN_DAYS) {
      return new Result("insufficient_data", n, null, null, null, null, last);
    }
    double mx = sx / n;
    double my = sy / n;
    double sxx = 0;
    double sxy = 0;
    double syy = 0;
    for (int i = 0; i < daily.size(); i++) {
      Double v = daily.get(i);
      if (v != null && Double.isFinite(v)) {
        double dx = i - mx;
        double dy = v - my;
        sxx += dx * dx;
        sxy += dx * dy;
        syy += dy * dy;
      }
    }
    double slope = sxx == 0 ? 0 : sxy / sxx;
    double intercept = my - slope * mx;
    Double r2 = null;
    if (syy > 0) {
      double ssRes = 0;
      for (int i = 0; i < daily.size(); i++) {
        Double v = daily.get(i);
        if (v != null && Double.isFinite(v)) {
          double e = v - (intercept + slope * i);
          ssRes += e * e;
        }
      }
      r2 = round(Math.max(0, 1 - ssRes / syy), 4);
    }
    Double slopeOut = round(slope, 4);
    if (slope <= 0) {
      return new Result("not_rising", n, slopeOut, r2, null, null, last);
    }
    LocalDate d80 = crossing(80, intercept, slope, firstDay, today);
    LocalDate d90 = crossing(90, intercept, slope, firstDay, today);
    if (d80 == null && d90 == null) {
      return new Result("beyond_horizon", n, slopeOut, r2, null, null, last);
    }
    return new Result("forecast", n, slopeOut, r2, d80, d90, last);
  }

  /** The first day the line is at or above {@code threshold}, or null beyond the horizon. */
  private static @Nullable LocalDate crossing(
      double threshold, double intercept, double slope, LocalDate firstDay, LocalDate today) {
    double x = (threshold - intercept) / slope;
    if (!Double.isFinite(x) || x > 100_000) {
      return null;
    }
    LocalDate day = firstDay.plusDays((long) Math.ceil(x));
    if (day.isBefore(today)) {
      return today;
    }
    if (day.isAfter(today.plusDays(HORIZON_DAYS))) {
      return null;
    }
    return day;
  }

  private static double round(double v, int digits) {
    double f = Math.pow(10, digits);
    return Math.round(v * f) / f;
  }
}
