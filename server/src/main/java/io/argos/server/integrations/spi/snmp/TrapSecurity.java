/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.snmp;

import java.util.List;

/**
 * What the trap listener needs from the credential store (docs/24 section 8.2). Implemented by the
 * NDM core; the credentials are decrypted on each call and the caller destroys them ({@link
 * SnmpCredential#destroy()}) once its engine holds the derived keys.
 */
public interface TrapSecurity {

  /** The credentials whose usage includes {@code trap} (v2c communities and v3 users). */
  List<SnmpCredential> trapCredentials();

  /**
   * Argos's own SNMP engine ID (lower-case hex; setting {@code ndm.engine_id}, created at install):
   * the authoritative engine of v3 informs.
   */
  String localEngineIdHex();

  /** Increases whenever a trap credential changes (the listener reloads its USM). */
  long generation();
}
