/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.trap;

import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The trap listener settings, stored as the JSON object of the settings key {@value #KEY} (docs/24
 * sections 8.1 and 9.4): whether the listener runs (default off) and how many days {@code ndm_trap}
 * keeps rows (7 to 90, default 30).
 *
 * @param enabled whether the listener runs
 * @param retentionDays the retention of {@code ndm_trap}
 */
public record TrapSettings(boolean enabled, int retentionDays) {

  /** The settings key. */
  public static final String KEY = "ndm.trap";

  /** The defaults: off, 30 days. */
  public static final TrapSettings DEFAULT = new TrapSettings(false, 30);

  /** The shortest retention. */
  public static final int MIN_RETENTION_DAYS = 7;

  /** The longest retention. */
  public static final int MAX_RETENTION_DAYS = 90;

  private static final JsonMapper JSON = JsonMapper.builder().build();

  /** Checks. */
  public TrapSettings {
    if (retentionDays < MIN_RETENTION_DAYS || retentionDays > MAX_RETENTION_DAYS) {
      throw new IllegalArgumentException("retention out of range");
    }
  }

  /** The settings of a stored JSON text; the defaults for null or an unreadable text. */
  public static TrapSettings parse(@Nullable String json) {
    if (json == null) {
      return DEFAULT;
    }
    try {
      JsonNode n = JSON.readTree(json);
      boolean enabled = n.path("enabled").asBoolean(false);
      int days = n.path("retention_days").asInt(DEFAULT.retentionDays());
      if (days < MIN_RETENTION_DAYS || days > MAX_RETENTION_DAYS) {
        days = DEFAULT.retentionDays();
      }
      return new TrapSettings(enabled, days);
    } catch (RuntimeException e) {
      return DEFAULT;
    }
  }

  /** The JSON text to store. */
  public String json() {
    ObjectNode n = JSON.createObjectNode();
    n.put("enabled", enabled);
    n.put("retention_days", retentionDays);
    return n.toString();
  }
}
