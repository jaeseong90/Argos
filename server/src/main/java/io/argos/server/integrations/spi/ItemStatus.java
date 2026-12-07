/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi;

import java.util.Locale;

/**
 * The health of one collection item of one target (ADR-0011 C-295 (4)); its {@link #metricValue()}
 * is the value of the {@code argos_integration_status} gauge (0 ok, 1 warning, 2 critical, 3
 * unknown; the MONITOR lane's state check template reads it).
 */
public enum ItemStatus {
  /** Collected as intended. */
  OK(0),
  /** Collected, but with a limitation the operator should fix (reason and hint say which). */
  WARNING(1),
  /** Not collected: the connection or the item failed. */
  CRITICAL(2),
  /** Not run yet, or not run because an earlier step failed. */
  UNKNOWN(3);

  private final int metricValue;

  ItemStatus(int metricValue) {
    this.metricValue = metricValue;
  }

  /** The gauge value. */
  public int metricValue() {
    return metricValue;
  }

  /** The API name. */
  public String key() {
    return name().toLowerCase(Locale.ROOT);
  }

  /** The worse of two states (critical over warning over unknown over ok). */
  public ItemStatus worse(ItemStatus other) {
    return rank(other) > rank(this) ? other : this;
  }

  private static int rank(ItemStatus s) {
    return switch (s) {
      case OK -> 0;
      case UNKNOWN -> 1;
      case WARNING -> 2;
      case CRITICAL -> 3;
    };
  }
}
