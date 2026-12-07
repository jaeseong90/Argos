/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.embedded;

import io.argos.server.auth.Sensitive;
import io.argos.server.secrets.EnvelopeCipher;
import io.argos.server.secrets.SecretField;
import io.argos.server.secrets.SecretUnavailableException;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Encryption of the monitoring account passwords (SEC-100 (1), 16 §8.3): {@code
 * integration_targets.password_enc} holds the master key envelope with the AAD {@code
 * integration_targets:password_enc:<target id>}, so a value copied to another row does not open.
 * Without a master key nothing can be stored or read ({@code secret_unavailable}).
 */
@Component
public class TargetVault {

  private final EnvelopeCipher cipher;

  public TargetVault(EnvelopeCipher cipher) {
    this.cipher = cipher;
  }

  /** Whether passwords can be stored now (a master key is loaded). */
  public boolean available() {
    return cipher.available();
  }

  /** The envelope of a password for target {@code id}. */
  public String seal(UUID id, @Sensitive String password) {
    if (!cipher.available()) {
      throw new SecretUnavailableException("no_master_key");
    }
    return SecretField.INTEGRATION_PASSWORD.encryptString(cipher, password, id.toString());
  }

  /**
   * The password of target {@code id}.
   *
   * @throws SecretUnavailableException when it cannot be decrypted
   */
  public String open(UUID id, String envelope) {
    if (envelope == null || envelope.isEmpty()) {
      throw new SecretUnavailableException("malformed");
    }
    return SecretField.INTEGRATION_PASSWORD.decryptString(cipher, envelope, id.toString());
  }
}
