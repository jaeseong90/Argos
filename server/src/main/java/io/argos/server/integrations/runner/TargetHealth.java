/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.runner;

import io.argos.server.integrations.spi.ItemStatus;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * The runner's view of one target (in memory; the {@code argos_integration_status} points keep the
 * history).
 *
 * @param targetId the target
 * @param state what the runner does with it
 * @param overall the worst item status (unknown before the first check)
 * @param reason the reason of the overall status, or null when ok
 * @param connectedSince when the current connection was opened, or null
 * @param lastCheckAt the end of the last cycle, or null
 * @param nextCheckAt when the next cycle is due, or null
 * @param consecutiveFailures connection attempts that failed in a row
 * @param serverVersion the server version (major.minor), or null
 * @param serverVersionText the server's own version text, or null
 * @param driverId the driver of the current or last connection, or null
 * @param driverVersion its version, or null
 * @param driverSupport whether the driver supports the server version ({@code supported}, {@code
 *     unverified}, {@code unsupported}, {@code unknown})
 * @param items the health of each enabled item
 */
public record TargetHealth(
    UUID targetId,
    State state,
    ItemStatus overall,
    @Nullable String reason,
    @Nullable Instant connectedSince,
    @Nullable Instant lastCheckAt,
    @Nullable Instant nextCheckAt,
    int consecutiveFailures,
    @Nullable String serverVersion,
    @Nullable String serverVersionText,
    @Nullable String driverId,
    @Nullable String driverVersion,
    String driverSupport,
    List<ItemHealth> items) {

  /** Copies the list. */
  public TargetHealth {
    items = List.copyOf(items);
  }

  /** What the runner does with a target. */
  public enum State {
    /** Not checked yet. */
    PENDING,
    /** Connected; items run at their intervals. */
    CONNECTED,
    /** The last connection attempt failed; the next one waits for the backoff. */
    BACKOFF,
    /** The target is turned off. */
    DISABLED,
    /** Collection is turned off on this server. */
    RUNNER_DISABLED;

    /** The API name. */
    public String key() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  /**
   * The health of one item.
   *
   * @param item the item id
   * @param status the status
   * @param reason the reason code, or null when ok
   * @param hint the fix hint, or null
   * @param detail the scrubbed database message, or null
   * @param facts what the item learned (server version, driver, refused settings)
   * @param lastRunAt the start of the last run, or null
   * @param lastOkAt the start of the last ok or warning run, or null
   * @param durationMs how long the last run took
   * @param nextRunAt when it runs next, or null
   */
  public record ItemHealth(
      String item,
      ItemStatus status,
      @Nullable String reason,
      @Nullable String hint,
      @Nullable String detail,
      Map<String, String> facts,
      @Nullable Instant lastRunAt,
      @Nullable Instant lastOkAt,
      long durationMs,
      @Nullable Instant nextRunAt) {

    /** Copies the facts. */
    public ItemHealth {
      facts = Map.copyOf(facts);
    }
  }
}
