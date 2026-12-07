/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi;

import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;

/**
 * The outcome of one run of a collection item (ADR-0011 C-295 (4)).
 *
 * @param status the state
 * @param reason a reason code ({@code [a-z_]+}, see {@code Reasons}), null when ok
 * @param hint how to fix it, in English (the UI translates the reason code and falls back to this)
 * @param detail the database's own message, already scrubbed of the password and cut to 300
 *     characters, or null
 * @param facts small facts the item learned (for {@code connection}: {@code server_version}), at
 *     most 16 entries of at most 256 characters
 */
public record ItemResult(
    ItemStatus status,
    @Nullable String reason,
    @Nullable String hint,
    @Nullable String detail,
    Map<String, String> facts) {

  /** Most facts kept. */
  public static final int MAX_FACTS = 16;

  /** Longest fact value. */
  public static final int MAX_FACT_LENGTH = 256;

  /** Copies the facts (key order, capped). */
  public ItemResult {
    Objects.requireNonNull(status, "status");
    TreeMap<String, String> kept = new TreeMap<>();
    if (facts != null) {
      for (Map.Entry<String, String> e : new TreeMap<>(facts).entrySet()) {
        if (kept.size() >= MAX_FACTS || e.getKey() == null || e.getValue() == null) {
          continue;
        }
        String v = e.getValue();
        kept.put(e.getKey(), v.length() > MAX_FACT_LENGTH ? v.substring(0, MAX_FACT_LENGTH) : v);
      }
    }
    facts = Map.copyOf(kept);
  }

  /** An ok result with facts. */
  public static ItemResult ok(Map<String, String> facts) {
    return new ItemResult(ItemStatus.OK, null, null, null, facts);
  }

  /** A warning: collected with a limitation. */
  public static ItemResult warning(
      String reason, String hint, @Nullable String detail, Map<String, String> facts) {
    return new ItemResult(ItemStatus.WARNING, reason, hint, detail, facts);
  }

  /** A failure. */
  public static ItemResult critical(String reason, String hint, @Nullable String detail) {
    return new ItemResult(ItemStatus.CRITICAL, reason, hint, detail, Map.of());
  }

  /** Not run (an earlier step failed). */
  public static ItemResult unknown(String reason, String hint) {
    return new ItemResult(ItemStatus.UNKNOWN, reason, hint, null, Map.of());
  }
}
