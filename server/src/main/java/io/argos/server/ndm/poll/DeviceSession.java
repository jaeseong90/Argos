/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.poll;

import io.argos.server.integrations.spi.snmp.SnmpSession;
import org.jspecify.annotations.Nullable;

/**
 * An {@link SnmpSession} with what the runner needs from the engine (docs/24 section 3.4): the v3
 * authoritative engine seen in this run and whether a request was retried after a time window
 * resynchronisation.
 */
public interface DeviceSession extends SnmpSession {

  /** The v3 authoritative engine ID (lower-case hex) seen in this run, or null (v2c, none yet). */
  @Nullable String engineIdHex();

  /** The v3 engineBoots seen in this run, or -1. */
  long engineBoots();

  /** Requests that got no answer within their timeout in this run (each retry counts). */
  int timeouts();

  /**
   * Whether a request of this run was not sent because the run's budget ended (docs/24 section
   * 5.4): walks and table reads then return what they have, so the item's result alone does not
   * show it.
   */
  default boolean budgetExceeded() {
    return false;
  }
}
