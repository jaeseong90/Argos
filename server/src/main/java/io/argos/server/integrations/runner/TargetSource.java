/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.runner;

import io.argos.server.integrations.IntegrationTarget;
import java.util.List;
import java.util.UUID;

/**
 * Where the runner gets its targets and their passwords: in the server, PostgreSQL {@code
 * integration_targets} with the master key envelope; in a later standalone collector, its own
 * configuration.
 */
public interface TargetSource {

  /** Every target (enabled or not). */
  List<IntegrationTarget> targets();

  /**
   * The plaintext password of a target, for one connection attempt.
   *
   * @throws CredentialUnavailableException when it cannot be decrypted
   */
  String password(IntegrationTarget target) throws CredentialUnavailableException;

  /** Remembers the server version the runner saw (automatic driver selection after a restart). */
  void serverVersionSeen(UUID targetId, String version, String versionText);

  /** A password that cannot be read (no master key, wrong key, damaged value). */
  final class CredentialUnavailableException extends Exception {
    private static final long serialVersionUID = 1L;

    public CredentialUnavailableException(String reason) {
      super(reason, null, false, false);
    }
  }
}
