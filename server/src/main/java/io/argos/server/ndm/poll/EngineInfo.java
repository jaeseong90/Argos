/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.poll;

import java.util.Objects;

/**
 * A v3 authoritative engine as its discovery report gives it.
 *
 * @param engineIdHex the engine ID, lower-case hex
 * @param boots snmpEngineBoots
 * @param time snmpEngineTime in seconds
 */
public record EngineInfo(String engineIdHex, long boots, long time) {

  /** Checks the id. */
  public EngineInfo {
    Objects.requireNonNull(engineIdHex, "engineIdHex");
  }
}
