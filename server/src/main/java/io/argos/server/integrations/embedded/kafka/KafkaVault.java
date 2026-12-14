/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.embedded.kafka;

import io.argos.server.auth.Sensitive;
import io.argos.server.secrets.EnvelopeCipher;
import io.argos.server.secrets.SecretField;
import io.argos.server.secrets.SecretUnavailableException;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Encryption of the Kafka SASL passwords (SEC-141, 16 section 8.3, docs/27 section 3.2.1): {@code
 * kafka_clusters.password_enc} holds the master key envelope with the AAD {@code
 * kafka_clusters:password_enc:<cluster id>}. Without a master key nothing can be stored or read
 * ({@code secret_unavailable}).
 */
@Component
public class KafkaVault {

  private final EnvelopeCipher cipher;

  public KafkaVault(EnvelopeCipher cipher) {
    this.cipher = cipher;
  }

  /** The envelope of a password for cluster {@code id}. */
  public String seal(UUID id, @Sensitive String password) {
    if (!cipher.available()) {
      throw new SecretUnavailableException("no_master_key");
    }
    return SecretField.KAFKA_PASSWORD.encryptString(cipher, password, id.toString());
  }

  /**
   * The password of cluster {@code id}.
   *
   * @throws SecretUnavailableException when it cannot be decrypted
   */
  public String open(UUID id, String envelope) {
    if (envelope == null || envelope.isEmpty()) {
      throw new SecretUnavailableException("malformed");
    }
    return SecretField.KAFKA_PASSWORD.decryptString(cipher, envelope, id.toString());
  }
}
