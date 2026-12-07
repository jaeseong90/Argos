/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi;

import java.util.Locale;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * What a privilege and feature check found for one item on one target (docs/21 section 5.2):
 * available, degraded (collected partly) or unavailable, with the reason and how to fix it. An
 * unavailable item is not a failure of the target: the item is skipped and shows its reason.
 *
 * @param state the state
 * @param reason a reason code, null when available
 * @param hint how to fix it (English; for a missing privilege, the statement to run), or null
 */
public record Capability(State state, @Nullable String reason, @Nullable String hint) {

  /** The states of docs/21 section 5.2. */
  public enum State {
    AVAILABLE,
    DEGRADED,
    UNAVAILABLE;

    /** The API name. */
    public String key() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  /** Checks the state. */
  public Capability {
    Objects.requireNonNull(state, "state");
  }

  /** Everything the item needs is there. */
  public static Capability available() {
    return new Capability(State.AVAILABLE, null, null);
  }

  /** Collected partly. */
  public static Capability degraded(String reason, String hint) {
    return new Capability(State.DEGRADED, reason, hint);
  }

  /** Not collected. */
  public static Capability unavailable(String reason, String hint) {
    return new Capability(State.UNAVAILABLE, reason, hint);
  }
}
