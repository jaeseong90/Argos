/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.secrets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The secret columns in one place (16 §8.3, WO-28): the associated data is the one the stores used
 * before ({@code <table>:<column>:<row id>}), so envelopes written earlier still open, a value
 * sealed for one row or column does not open for another, and the key id of an envelope is readable
 * without a key.
 */
@Tag("req:SEC-52")
@Tag("req:C-226")
class SecretFieldTest {

  private static final SecureRandom RANDOM = new SecureRandom();

  private static MasterKey key() {
    byte[] b = new byte[MasterKey.LENGTH];
    RANDOM.nextBytes(b);
    return MasterKey.of(b);
  }

  @Test
  @DisplayName(
      "T-SEC-52 every secret column keeps the associated data of WO-25/WO-26 (table:column:row)")
  void associatedData() {
    UUID id = UUID.randomUUID();
    assertThat(SecretField.CHANNEL_CONFIG.aad(id.toString()))
        .isEqualTo(EnvelopeCipher.aad("notification_channels", "config_enc", id.toString()));
    assertThat(SecretField.WEBHOOK_SIGNING_KEY.aad(id + "/k1"))
        .isEqualTo(EnvelopeCipher.aad("webhook_signing_keys", "key_enc", id + "/k1"));
    assertThat(SecretField.COMMAND_RESULT.aad(id.toString()))
        .isEqualTo(EnvelopeCipher.aad("command_results", "body_enc", id.toString()));
    assertThat(SecretField.APP_USER_ID_SALT.aad("7")).isEqualTo("apps:user_id_salt_enc:7");
    assertThat(Arrays.stream(SecretField.values()).map(SecretField::qualifiedName).toList())
        .containsExactly(
            "notification_channels.config_enc",
            "webhook_signing_keys.key_enc",
            "command_results.body_enc",
            "apps.user_id_salt_enc",
            "heap_dumps.key_enc",
            "crash_reports.body_enc",
            "integration_targets.password_enc",
            "ndm_credentials.community_enc",
            "ndm_credentials.auth_key_enc",
            "ndm_credentials.priv_key_enc",
            "integration_cloudwatch.secret_enc",
            "kafka_clusters.password_enc",
            "aws_accounts.secret_enc",
            "enrollment_codes.app_token_enc");
    assertThat(SecretField.HEAP_DUMP_KEY.aad(id.toString())).isEqualTo("heap_dumps:key_enc:" + id);
    // ADR-0010 C-282 (2): a crash report body, row id the report id.
    assertThat(SecretField.CRASH_REPORT.aad("42")).isEqualTo("crash_reports:body_enc:42");
    // ADR-0011 C-295 (4): a monitored database's password, row id the target id.
    assertThat(SecretField.INTEGRATION_PASSWORD.aad(id.toString()))
        .isEqualTo("integration_targets:password_enc:" + id);
    // ADR-0011 C-307 (2): SNMP credentials, row id the credential id.
    assertThat(SecretField.NDM_COMMUNITY.aad(id.toString()))
        .isEqualTo("ndm_credentials:community_enc:" + id);
    assertThat(SecretField.NDM_AUTH_KEY.aad(id.toString()))
        .isEqualTo("ndm_credentials:auth_key_enc:" + id);
    assertThat(SecretField.NDM_PRIV_KEY.aad(id.toString()))
        .isEqualTo("ndm_credentials:priv_key_enc:" + id);
    // docs/21 section 5.4: the AWS secret access key of the CloudWatch settings, row id the target.
    assertThat(SecretField.INTEGRATION_AWS_SECRET.aad(id.toString()))
        .isEqualTo("integration_cloudwatch:secret_enc:" + id);
    // docs/27 section 3.2.1 (SEC-141): a Kafka cluster's SASL password, row id the cluster id.
    assertThat(SecretField.KAFKA_PASSWORD.aad(id.toString()))
        .isEqualTo("kafka_clusters:password_enc:" + id);
    // docs/27 section 3.1.1 (SEC-141): an AWS account connection's secret key, row id the account.
    assertThat(SecretField.AWS_ACCOUNT_SECRET_KEY.aad(id.toString()))
        .isEqualTo("aws_accounts:secret_enc:" + id);
    // docs/27 section 3.3.14 (SEC-147, T-SV-922): a Java enrollment code's agent token, row id the
    // code id.
    assertThat(SecretField.ENROLLMENT_APP_TOKEN.aad(id.toString()))
        .isEqualTo("enrollment_codes:app_token_enc:" + id);
  }

  @Test
  @DisplayName(
      "T-SEC-52 an envelope written with EnvelopeCipher and the old AAD opens through SecretField;"
          + " another row or column does not; the key id is read without the key")
  void roundTrip() {
    MasterKey k = key();
    EnvelopeCipher cipher = new EnvelopeCipher(new MasterKeyRing(k, null));
    UUID id = UUID.randomUUID();
    String legacy =
        cipher.encryptString(
            "{\"url\":\"secret\"}",
            EnvelopeCipher.aad("notification_channels", "config_enc", id.toString()));
    assertThat(SecretField.CHANNEL_CONFIG.decryptString(cipher, legacy, id.toString()))
        .isEqualTo("{\"url\":\"secret\"}");
    assertThatThrownBy(
            () -> SecretField.CHANNEL_CONFIG.decrypt(cipher, legacy, UUID.randomUUID().toString()))
        .isInstanceOfSatisfying(
            SecretUnavailableException.class,
            e -> assertThat(e.reason()).isEqualTo("authentication_failed"));
    assertThatThrownBy(() -> SecretField.COMMAND_RESULT.decrypt(cipher, legacy, id.toString()))
        .isInstanceOf(SecretUnavailableException.class);

    byte[] salt = new byte[32];
    RANDOM.nextBytes(salt);
    String sealed = SecretField.APP_USER_ID_SALT.encrypt(cipher, salt, "42");
    byte[] stored = SecretField.stored(sealed);
    assertThat(new String(stored, StandardCharsets.US_ASCII)).isEqualTo(sealed);
    assertThat(SecretField.envelope(stored)).isEqualTo(sealed);
    assertThat(SecretField.envelope(null)).isNull();
    assertThat(SecretField.kidOf(sealed)).isEqualTo(k.kid());
    assertThat(SecretField.kidOf("not an envelope")).isNull();
    assertThat(SecretField.APP_USER_ID_SALT.decrypt(cipher, sealed, "42")).isEqualTo(salt);
  }
}
