/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.runner;

import io.argos.server.integrations.spi.ItemStatus;
import java.time.Instant;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The state of one item of one device (docs/24 section 11 {@code /monitoring}, section 3.6
 * reasons).
 *
 * @param item the item id
 * @param enabled whether it runs
 * @param intervalSeconds its interval
 * @param status the last state
 * @param reason the reason code, or null
 * @param hint the English hint, or null
 * @param lastRunAt the last run, or null
 * @param lastSuccessAt the last OK or WARNING run, or null
 * @param durationMs the last run's duration
 * @param requests requests of the last run
 * @param varBinds varbinds of the last run
 * @param getBatch the device's GET batch after the last run
 * @param maxRepetitions the device's GETBULK max-repetitions after the last run
 * @param budgetExceededInARow runs in a row that hit the budget (3: "increase the interval")
 * @param facts small facts of the last run
 */
public record ItemHealth(
    String item,
    boolean enabled,
    int intervalSeconds,
    ItemStatus status,
    @Nullable String reason,
    @Nullable String hint,
    @Nullable Instant lastRunAt,
    @Nullable Instant lastSuccessAt,
    long durationMs,
    int requests,
    int varBinds,
    int getBatch,
    int maxRepetitions,
    int budgetExceededInARow,
    Map<String, String> facts) {

  /** Copies the facts. */
  public ItemHealth {
    facts = Map.copyOf(facts);
  }
}
