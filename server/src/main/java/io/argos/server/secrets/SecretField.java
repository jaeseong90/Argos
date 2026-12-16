/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.secrets;

import java.nio.charset.StandardCharsets;
import org.jspecify.annotations.Nullable;

/**
 * The PostgreSQL columns that hold envelopes of the {@link EnvelopeCipher} (16 §8.3), each with its
 * associated data {@code <table>:<column>:<row id>}: one place for the AAD of every secret column,
 * used by the stores that write and read them and by {@code argos-admin secrets rekey}, which
 * re-encrypts all of them ({@link io.argos.server.storage.postgres.secrets.SecretsRekeyService}).
 *
 * <p>Every column is {@code BYTEA} holding the envelope string as UTF-8 (ASCII) bytes (ADR-0010
 * C-98, C-226 (2)).
 */
public enum SecretField {

  /** {@code notification_channels.config_enc}: a channel's secret configuration (SEC-52). */
  CHANNEL_CONFIG("notification_channels", "config_enc"),

  /**
   * {@code webhook_signing_keys.key_enc}: a webhook signing secret (SEC-53); row id {@code <channel
   * id>/<key id>}.
   */
  WEBHOOK_SIGNING_KEY("webhook_signing_keys", "key_enc"),

  /** {@code command_results.body_enc}: a remote command's gzip-compressed result (SEC-22). */
  COMMAND_RESULT("command_results", "body_enc"),

  /** {@code apps.user_id_salt_enc}: an application's 32-byte user id salt (16 §6.3). */
  APP_USER_ID_SALT("apps", "user_id_salt_enc"),

  /**
   * {@code heap_dumps.key_enc}: the random 256-bit data key of a stored heap dump file (ADR-0010
   * C-282 (3), SEC-94); row id {@code <command id>}. The file is encrypted with this key and is not
   * touched by a rekey: only the key is re-encrypted.
   */
  HEAP_DUMP_KEY("heap_dumps", "key_enc"),

  /**
   * {@code crash_reports.body_enc}: a JVM crash log's allowed sections, gzip-compressed (ADR-0010
   * C-282 (2)); row id the report id.
   */
  CRASH_REPORT("crash_reports", "body_enc"),

  /**
   * {@code integration_targets.password_enc}: the password of a monitored database's account
   * (ADR-0011 C-295 (4), SEC-100); row id the target id (UUID).
   */
  INTEGRATION_PASSWORD("integration_targets", "password_enc"),

  /**
   * {@code ndm_credentials.community_enc}: an SNMP v2c community (ADR-0011 C-307 (2), SEC-120); row
   * id the credential id (UUID).
   */
  NDM_COMMUNITY("ndm_credentials", "community_enc"),

  /** {@code ndm_credentials.auth_key_enc}: an SNMPv3 authentication passphrase (SEC-120). */
  NDM_AUTH_KEY("ndm_credentials", "auth_key_enc"),

  /** {@code ndm_credentials.priv_key_enc}: an SNMPv3 privacy passphrase (SEC-120). */
  NDM_PRIV_KEY("ndm_credentials", "priv_key_enc"),

  /**
   * {@code integration_cloudwatch.secret_enc}: the AWS secret access key of a monitored database's
   * CloudWatch collection (docs/21 section 5.4, SEC-100); row id the target id (UUID).
   */
  INTEGRATION_AWS_SECRET("integration_cloudwatch", "secret_enc"),

  /**
   * {@code kafka_clusters.password_enc}: the SASL password (SCRAM, PLAIN) of a Kafka cluster of the
   * Kafka integration (docs/27 section 3.2.1, SEC-141); row id the cluster id (UUID).
   */
  KAFKA_PASSWORD("kafka_clusters", "password_enc"),

  /**
   * {@code aws_accounts.secret_enc}: the secret access key of an AWS account connection of the EC2
   * and MSK collection (docs/27 section 3.1.1, SEC-141); row id the account id (UUID).
   */
  AWS_ACCOUNT_SECRET_KEY("aws_accounts", "secret_enc"),

  /**
   * {@code enrollment_codes.app_token_enc}: the agent token a Java enrollment code hands to the
   * installations it enrolls (docs/27 section 3.3.14, ADR-0011 C-346, SEC-147), kept only while the
   * code is active; row id the code id (UUID).
   */
  ENROLLMENT_APP_TOKEN("enrollment_codes", "app_token_enc");

  private final String table;
  private final String column;

  SecretField(String table, String column) {
    this.table = table;
    this.column = column;
  }

  /** The table name (schema {@code argos}). */
  public String table() {
    return table;
  }

  /** The column name. */
  public String column() {
    return column;
  }

  /** {@code table.column}, as reports name it. */
  public String qualifiedName() {
    return table + "." + column;
  }

  /** The associated data of the value of row {@code rowId}. */
  public String aad(String rowId) {
    return EnvelopeCipher.aad(table, column, rowId);
  }

  /** The envelope of {@code plaintext} for row {@code rowId}, under the current key. */
  public String encrypt(EnvelopeCipher cipher, byte[] plaintext, String rowId) {
    return cipher.encrypt(plaintext, aad(rowId));
  }

  /** {@link #encrypt} of a UTF-8 string. */
  public String encryptString(EnvelopeCipher cipher, String plaintext, String rowId) {
    return cipher.encryptString(plaintext, aad(rowId));
  }

  /**
   * The plaintext of the envelope stored in row {@code rowId}.
   *
   * @throws SecretUnavailableException as {@link EnvelopeCipher#decrypt}
   */
  public byte[] decrypt(EnvelopeCipher cipher, String envelope, String rowId) {
    return cipher.decrypt(envelope, aad(rowId));
  }

  /** {@link #decrypt} to a UTF-8 string. */
  public String decryptString(EnvelopeCipher cipher, String envelope, String rowId) {
    return cipher.decryptString(envelope, aad(rowId));
  }

  /** The envelope string of a stored column value (UTF-8 bytes), or null for null. */
  public static @Nullable String envelope(byte @Nullable [] stored) {
    return stored == null ? null : new String(stored, StandardCharsets.UTF_8);
  }

  /** The column value of an envelope string. */
  public static byte[] stored(String envelope) {
    return envelope.getBytes(StandardCharsets.UTF_8);
  }

  /** The key id an envelope names, or null when it is not an envelope. */
  public static @Nullable String kidOf(@Nullable String envelope) {
    return EnvelopeCipher.kidOf(envelope);
  }
}
