/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.report;

import java.util.Locale;
import java.util.Optional;

/** The kinds of report (ADR-0010 C-275 (1)). */
public enum ReportKind {

  /** The previous day of the display time zone, 00:00 to 24:00; trend buckets of 1 hour. */
  DAILY,

  /** The previous week, Monday 00:00 to the next Monday 00:00; trend buckets of 1 day. */
  WEEKLY;

  /** The value of the API and of PostgreSQL ({@code daily}, {@code weekly}). */
  public String wire() {
    return name().toLowerCase(Locale.ROOT);
  }

  /** The kind of a wire value, or empty. */
  public static Optional<ReportKind> of(String value) {
    if (value == null) {
      return Optional.empty();
    }
    return switch (value.strip().toLowerCase(Locale.ROOT)) {
      case "daily" -> Optional.of(DAILY);
      case "weekly" -> Optional.of(WEEKLY);
      default -> Optional.empty();
    };
  }
}
