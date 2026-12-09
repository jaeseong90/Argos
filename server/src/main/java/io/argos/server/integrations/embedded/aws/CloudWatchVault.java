/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.embedded.aws;

import io.argos.server.auth.Sensitive;
import io.argos.server.secrets.EnvelopeCipher;
import io.argos.server.secrets.SecretField;
import io.argos.server.secrets.SecretUnavailableException;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Encryption of the AWS secret access keys (SEC-100 (1), 16 section 8.3, docs/21 section 5.4):
 * {@code integration_cloudwatch.secret_enc} holds the master key envelope with the AAD {@code
 * integration_cloudwatch:secret_enc:<target id>}. Without a master key nothing can be stored or
 * read ({@code secret_unavailable}).
 */
@Component
public class CloudWatchVault {

  private final EnvelopeCipher cipher;

  public CloudWatchVault(EnvelopeCipher cipher) {
    this.cipher = cipher;
  }

  /** The envelope of a secret access key for target {@code id}. */
  public String seal(UUID id, @Sensitive String secret) {
    if (!cipher.available()) {
      throw new SecretUnavailableException("no_master_key");
    }
    return SecretField.INTEGRATION_AWS_SECRET.encryptString(cipher, secret, id.toString());
  }

  /**
   * The secret access key of target {@code id}.
   *
   * @throws SecretUnavailableException when it cannot be decrypted
   */
  public String open(UUID id, String envelope) {
    if (envelope == null || envelope.isEmpty()) {
      throw new SecretUnavailableException("malformed");
    }
    return SecretField.INTEGRATION_AWS_SECRET.decryptString(cipher, envelope, id.toString());
  }
}
