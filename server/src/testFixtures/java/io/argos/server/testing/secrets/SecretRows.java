/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.testing.secrets;

import io.argos.server.secrets.EnvelopeCipher;
import io.argos.server.secrets.MasterKey;
import io.argos.server.secrets.MasterKeyRing;
import io.argos.server.secrets.SecretField;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.zip.GZIPOutputStream;

/**
 * One stored secret in every {@link SecretField} column, written directly with a given master key
 * the way the server writes them (WO-28 rekey tests): an application with its user id salt, an
 * instance and a finished command with an encrypted result, a webhook channel with a signing key.
 * The plaintexts are random markers, so a dump of the database can be searched for them.
 *
 * @param appId the application (its salt is {@link #salt()})
 * @param instanceId its instance
 * @param commandId the command whose result is {@link #commandBody}
 * @param channelId the channel whose configuration holds {@link #channelMarker}
 * @param keyId the channel's signing key id ({@link #signingSecret})
 * @param saltHex the application's 32-byte salt, hex
 * @param commandBody the command result text
 * @param channelMarker a secret part of the channel URL
 * @param signingSecret the signing secret
 * @param heapDumpId the heap dump row whose data key is {@link #heapDumpKeyHex} (ADR-0010 C-282
 *     (3))
 * @param heapDumpKeyHex the heap dump's 32-byte data key, hex
 * @param crashId the crash report whose body is {@link #crashBody} (ADR-0010 C-282 (2))
 * @param crashBody the crash report's stored sections
 * @param integrationTargetId the monitored database whose password is {@link #integrationPassword}
 *     (ADR-0011 C-295 (4))
 * @param integrationPassword the monitoring account's password
 * @param ndmV2cCredentialId the SNMP v2c credential whose community is {@link #ndmCommunity}
 *     (ADR-0011 C-307)
 * @param ndmCommunity the v2c community
 * @param ndmV3CredentialId the SNMPv3 credential of {@link #ndmAuthKey} and {@link #ndmPrivKey}
 * @param ndmAuthKey the v3 authentication passphrase
 * @param ndmPrivKey the v3 privacy passphrase
 * @param awsSecretAccessKey the AWS secret access key of the CloudWatch settings of {@link
 *     #integrationTargetId} (docs/21 section 5.4)
 * @param kafkaClusterId the Kafka cluster whose SASL password is {@link #kafkaPassword} (docs/27
 *     section 3.2.1)
 * @param kafkaPassword the Kafka cluster SASL password
 * @param awsAccountId the AWS account connection whose secret key is {@link #awsAccountSecret}
 *     (docs/27 section 3.1.1)
 * @param awsAccountSecret the AWS account connection's secret access key
 * @param enrollmentCodeId the Java enrollment code whose agent token is {@link #enrollmentAppToken}
 *     (docs/27 section 3.3.14)
 * @param enrollmentAppToken the agent token kept by the enrollment code
 */
public record SecretRows(
    int appId,
    int instanceId,
    UUID commandId,
    UUID channelId,
    String keyId,
    String saltHex,
    String commandBody,
    String channelMarker,
    String signingSecret,
    UUID heapDumpId,
    String heapDumpKeyHex,
    long crashId,
    String crashBody,
    UUID integrationTargetId,
    String integrationPassword,
    UUID ndmV2cCredentialId,
    String ndmCommunity,
    UUID ndmV3CredentialId,
    String ndmAuthKey,
    String ndmPrivKey,
    String awsSecretAccessKey,
    UUID kafkaClusterId,
    String kafkaPassword,
    UUID awsAccountId,
    String awsAccountSecret,
    UUID enrollmentCodeId,
    String enrollmentAppToken) {

  private static final SecureRandom RANDOM = new SecureRandom();

  /** The user that requested the seeded command (an administrator). */
  public static final UUID REQUESTER =
      UUID.nameUUIDFromBytes("ADMIN".getBytes(StandardCharsets.UTF_8));

  /** A cipher that encrypts with {@code hex} (64 hex characters). */
  public static EnvelopeCipher cipher(String hex) {
    return new EnvelopeCipher(new MasterKeyRing(MasterKey.parse(hex), null));
  }

  /** A cipher that decrypts with exactly these keys and encrypts with the first. */
  public static EnvelopeCipher cipher(String hex, String... others) {
    List<MasterKey> rest = java.util.Arrays.stream(others).map(MasterKey::parse).toList();
    return new EnvelopeCipher(MasterKeyRing.of(MasterKey.parse(hex), rest));
  }

  /** The key id of {@code hex}. */
  public static String kid(String hex) {
    return MasterKey.parse(hex).kid();
  }

  /**
   * Writes the rows with {@code cipher} over {@code app} (the runtime account, which may write all
   * of these tables).
   */
  public static SecretRows seed(Connection app, EnvelopeCipher cipher) throws SQLException {
    String marker = token();
    int appId;
    try (PreparedStatement ps =
        app.prepareStatement(
            "INSERT INTO argos.apps (name, env) VALUES (?, 'prod') RETURNING id")) {
      ps.setString(1, "rekey-" + marker.substring(0, 8).toLowerCase(java.util.Locale.ROOT));
      appId = single(ps);
    }
    byte[] salt = new byte[32];
    RANDOM.nextBytes(salt);
    update(
        app,
        "UPDATE argos.apps SET user_id_salt_enc = ? WHERE id = ?",
        SecretField.stored(
            SecretField.APP_USER_ID_SALT.encrypt(cipher, salt, Integer.toString(appId))),
        appId);
    int instanceId;
    try (PreparedStatement ps =
        app.prepareStatement(
            "INSERT INTO argos.instances (app_id, name) VALUES (?, 'rekey-host:8080') RETURNING"
                + " id")) {
      ps.setInt(1, appId);
      instanceId = single(ps);
    }
    update(
        app,
        "INSERT INTO argos.users (id, username, password_hash, role) VALUES (?, ?, ?, 'ADMIN')"
            + " ON CONFLICT DO NOTHING",
        REQUESTER,
        "rekey-admin",
        "$2a$12$" + "x".repeat(53));
    UUID commandId = UUID.randomUUID();
    update(
        app,
        "INSERT INTO argos.commands (id, instance_id, type, requested_by, expires_at, status,"
            + " finished_at) VALUES (?, ?, 'self_diagnosis', ?, now() + interval '1 hour', 'DONE',"
            + " now())",
        commandId,
        instanceId,
        REQUESTER);
    String body = "{\"rekey-command-body\":\"" + token() + "\"}";
    update(
        app,
        "INSERT INTO argos.command_results (command_id, body_enc, body_size, content_type)"
            + " VALUES (?, ?, ?, 'application/json')",
        commandId,
        SecretField.stored(
            SecretField.COMMAND_RESULT.encrypt(
                cipher, gzip(body.getBytes(StandardCharsets.UTF_8)), commandId.toString())),
        body.length());
    UUID channelId = UUID.randomUUID();
    String config = "{\"url\":\"https://127.0.0.1:9/hooks/" + marker + "\",\"allow_http\":false}";
    update(
        app,
        "INSERT INTO argos.notification_channels (id, name, type, config_enc, config_masked,"
            + " enabled, created_at, updated_at) VALUES (?, ?, 'webhook', ?,"
            + " '{\"target\":\"https://127.0.0.1:9/****\"}'::jsonb, FALSE, now(), now())",
        channelId,
        "rekey-" + marker.substring(0, 8),
        SecretField.stored(
            SecretField.CHANNEL_CONFIG.encryptString(cipher, config, channelId.toString())));
    String keyId = HexFormat.of().formatHex(randomBytes(8));
    String secret = token();
    update(
        app,
        "INSERT INTO argos.webhook_signing_keys (channel_id, key_id, key_enc) VALUES (?, ?, ?)",
        channelId,
        keyId,
        SecretField.stored(
            SecretField.WEBHOOK_SIGNING_KEY.encryptString(
                cipher, secret, channelId + "/" + keyId)));
    UUID heapDumpId = UUID.randomUUID();
    byte[] dataKey = randomBytes(32);
    update(
        app,
        "INSERT INTO argos.heap_dumps (command_id, app_id, instance_id, requested_by, status,"
            + " key_enc, requested_at) VALUES (?, ?, ?, ?, 'available', ?, now())",
        heapDumpId,
        appId,
        instanceId,
        REQUESTER,
        SecretField.stored(
            SecretField.HEAP_DUMP_KEY.encrypt(cipher, dataKey, heapDumpId.toString())));
    long crashId;
    try (PreparedStatement ps =
        app.prepareStatement("SELECT nextval('argos.crash_reports_id_seq')")) {
      try (java.sql.ResultSet rs = ps.executeQuery()) {
        rs.next();
        crashId = rs.getLong(1);
      }
    }
    String crashBody = "#  SIGSEGV (0xb) rekey-crash-body " + token();
    update(
        app,
        "INSERT INTO argos.crash_reports (id, app_id, instance_id, file_name, file_size,"
            + " file_mtime, crash_ts, body_enc, body_size) VALUES (?, ?, ?, 'hs_err_pid1.log', 1,"
            + " now(), now(), ?, ?)",
        crashId,
        appId,
        instanceId,
        SecretField.stored(
            SecretField.CRASH_REPORT.encrypt(
                cipher, gzip(crashBody.getBytes(StandardCharsets.UTF_8)), Long.toString(crashId))),
        crashBody.length());
    UUID integrationTargetId = UUID.randomUUID();
    String integrationPassword = "rekey-dbm-password-" + token();
    String identity = "postgresql://rekey-" + integrationTargetId + ".example.invalid:5432";
    update(
        app,
        "INSERT INTO argos.integration_targets (id, vendor, name, host, port, username,"
            + " password_enc, entity_id, identity_key) VALUES (?, 'postgresql', ?, ?, 5432,"
            + " 'argos_mon', ?, 1, ?)",
        integrationTargetId,
        "rekey-" + integrationTargetId,
        "rekey-" + integrationTargetId + ".example.invalid",
        SecretField.stored(
            SecretField.INTEGRATION_PASSWORD.encryptString(
                cipher, integrationPassword, integrationTargetId.toString())),
        identity);
    UUID ndmV2c = UUID.randomUUID();
    String community = "rekey-community-" + token();
    update(
        app,
        "INSERT INTO argos.ndm_credentials (id, name, version, community_enc, scope_cidrs)"
            + " VALUES (?, ?, 'v2c', ?, '{192.0.2.0/24}'::cidr[])",
        ndmV2c,
        "rekey-v2c-" + ndmV2c,
        SecretField.stored(
            SecretField.NDM_COMMUNITY.encryptString(cipher, community, ndmV2c.toString())));
    UUID ndmV3 = UUID.randomUUID();
    String authKey = "rekey-auth-" + token();
    String privKey = "rekey-priv-" + token();
    update(
        app,
        "INSERT INTO argos.ndm_credentials (id, name, version, v3_user, auth_protocol,"
            + " auth_key_enc, priv_protocol, priv_key_enc, scope_cidrs) VALUES (?, ?, 'v3',"
            + " 'rekey', 'sha256', ?, 'aes128', ?, '{192.0.2.0/24}'::cidr[])",
        ndmV3,
        "rekey-v3-" + ndmV3,
        SecretField.stored(
            SecretField.NDM_AUTH_KEY.encryptString(cipher, authKey, ndmV3.toString())),
        SecretField.stored(
            SecretField.NDM_PRIV_KEY.encryptString(cipher, privKey, ndmV3.toString())));
    // A 40-character AWS-like secret access key (random, base64 alphabet).
    String awsSecret = (token() + token() + token()).replace('-', '+').replace('_', '/');
    awsSecret = awsSecret.substring(0, 40);
    String awsKeyId = "AKIA" + HexFormat.of().formatHex(randomBytes(8)).toUpperCase(Locale.ROOT);
    update(
        app,
        "INSERT INTO argos.integration_cloudwatch (target_id, auth, access_key_id, secret_enc)"
            + " VALUES (?, 'access_key', ?, ?)",
        integrationTargetId,
        awsKeyId,
        SecretField.stored(
            SecretField.INTEGRATION_AWS_SECRET.encryptString(
                cipher, awsSecret, integrationTargetId.toString())));
    UUID kafkaClusterId = UUID.randomUUID();
    String kafkaPassword = "rekey-kafka-" + token();
    update(
        app,
        "INSERT INTO argos.kafka_clusters (id, name, bootstrap_servers, security_protocol,"
            + " sasl_mechanism, username, password_enc) VALUES (?, ?,"
            + " '[\"rekey.example.invalid:9096\"]'::jsonb, 'sasl_ssl', 'scram_sha_512',"
            + " 'argos-monitor', ?)",
        kafkaClusterId,
        "rekey-" + kafkaClusterId.toString().substring(0, 8),
        SecretField.stored(
            SecretField.KAFKA_PASSWORD.encryptString(
                cipher, kafkaPassword, kafkaClusterId.toString())));
    UUID awsAccountId = UUID.randomUUID();
    String awsAccountSecret = (token() + token() + token()).replace('-', '+').replace('_', '/');
    awsAccountSecret = awsAccountSecret.substring(0, 40);
    update(
        app,
        "INSERT INTO argos.aws_accounts (id, name, auth, access_key_id, secret_enc, settings)"
            + " VALUES (?, ?, 'access_key', ?, ?, '{\"regions\": [\"ap-northeast-2\"],"
            + " \"services\": [\"ec2\"]}'::jsonb)",
        awsAccountId,
        "rekey-" + awsAccountId.toString().substring(0, 8),
        awsKeyId,
        SecretField.stored(
            SecretField.AWS_ACCOUNT_SECRET_KEY.encryptString(
                cipher, awsAccountSecret, awsAccountId.toString())));
    UUID enrollmentCodeId = UUID.randomUUID();
    String enrollmentAppToken = "argos_" + token() + token();
    update(
        app,
        "INSERT INTO argos.enrollment_codes (id, kind, name, code_hash, code_prefix, app_id, env,"
            + " app_token_enc, max_uses, expires_at) VALUES (?, 'java', 'rekey', ?, 'argos_e_REKY',"
            + " ?, 'prod', ?, 5, now() + interval '1 day')",
        enrollmentCodeId,
        HexFormat.of().formatHex(randomBytes(32)),
        appId,
        SecretField.stored(
            SecretField.ENROLLMENT_APP_TOKEN.encryptString(
                cipher, enrollmentAppToken, enrollmentCodeId.toString())));
    return new SecretRows(
        appId,
        instanceId,
        commandId,
        channelId,
        keyId,
        HexFormat.of().formatHex(salt),
        body,
        marker,
        secret,
        heapDumpId,
        HexFormat.of().formatHex(dataKey),
        crashId,
        crashBody,
        integrationTargetId,
        integrationPassword,
        ndmV2c,
        community,
        ndmV3,
        authKey,
        privKey,
        awsSecret,
        kafkaClusterId,
        kafkaPassword,
        awsAccountId,
        awsAccountSecret,
        enrollmentCodeId,
        enrollmentAppToken);
  }

  /** The application's salt. */
  public byte[] salt() {
    return HexFormat.of().parseHex(saltHex);
  }

  /** Every plaintext of these rows in the text forms a dump could show them. */
  public List<String> plaintexts() {
    return List.of(
        commandBody,
        channelMarker,
        signingSecret,
        heapDumpKeyHex,
        crashBody,
        integrationPassword,
        ndmCommunity,
        ndmAuthKey,
        ndmPrivKey,
        awsSecretAccessKey,
        kafkaPassword,
        awsAccountSecret,
        enrollmentAppToken,
        saltHex,
        Base64.getEncoder().encodeToString(salt()),
        Base64.getUrlEncoder().withoutPadding().encodeToString(salt()));
  }

  /** The stored envelope of each column for these rows. */
  public Map<SecretField, String> envelopes(Connection c) throws SQLException {
    Map<SecretField, String> out = new LinkedHashMap<>();
    out.put(
        SecretField.APP_USER_ID_SALT,
        text(c, "SELECT user_id_salt_enc FROM argos.apps WHERE id = ?", appId));
    out.put(
        SecretField.COMMAND_RESULT,
        text(c, "SELECT body_enc FROM argos.command_results WHERE command_id = ?", commandId));
    out.put(
        SecretField.CHANNEL_CONFIG,
        text(c, "SELECT config_enc FROM argos.notification_channels WHERE id = ?", channelId));
    out.put(
        SecretField.WEBHOOK_SIGNING_KEY,
        text(
            c,
            "SELECT key_enc FROM argos.webhook_signing_keys WHERE channel_id = ? AND key_id = ?",
            channelId,
            keyId));
    out.put(
        SecretField.HEAP_DUMP_KEY,
        text(c, "SELECT key_enc FROM argos.heap_dumps WHERE command_id = ?", heapDumpId));
    out.put(
        SecretField.CRASH_REPORT,
        text(c, "SELECT body_enc FROM argos.crash_reports WHERE id = ?", crashId));
    out.put(
        SecretField.INTEGRATION_PASSWORD,
        text(
            c,
            "SELECT password_enc FROM argos.integration_targets WHERE id = ?",
            integrationTargetId));
    out.put(
        SecretField.NDM_COMMUNITY,
        text(
            c, "SELECT community_enc FROM argos.ndm_credentials WHERE id = ?", ndmV2cCredentialId));
    out.put(
        SecretField.NDM_AUTH_KEY,
        text(c, "SELECT auth_key_enc FROM argos.ndm_credentials WHERE id = ?", ndmV3CredentialId));
    out.put(
        SecretField.NDM_PRIV_KEY,
        text(c, "SELECT priv_key_enc FROM argos.ndm_credentials WHERE id = ?", ndmV3CredentialId));
    out.put(
        SecretField.INTEGRATION_AWS_SECRET,
        text(
            c,
            "SELECT secret_enc FROM argos.integration_cloudwatch WHERE target_id = ?",
            integrationTargetId));
    out.put(
        SecretField.KAFKA_PASSWORD,
        text(c, "SELECT password_enc FROM argos.kafka_clusters WHERE id = ?", kafkaClusterId));
    out.put(
        SecretField.AWS_ACCOUNT_SECRET_KEY,
        text(c, "SELECT secret_enc FROM argos.aws_accounts WHERE id = ?", awsAccountId));
    out.put(
        SecretField.ENROLLMENT_APP_TOKEN,
        text(c, "SELECT app_token_enc FROM argos.enrollment_codes WHERE id = ?", enrollmentCodeId));
    return out;
  }

  /** The row id (AAD) of each column for these rows. */
  public String rowId(SecretField field) {
    return switch (field) {
      case APP_USER_ID_SALT -> Integer.toString(appId);
      case COMMAND_RESULT -> commandId.toString();
      case CHANNEL_CONFIG -> channelId.toString();
      case WEBHOOK_SIGNING_KEY -> channelId + "/" + keyId;
      case HEAP_DUMP_KEY -> heapDumpId.toString();
      case CRASH_REPORT -> Long.toString(crashId);
      case INTEGRATION_PASSWORD -> integrationTargetId.toString();
      case NDM_COMMUNITY -> ndmV2cCredentialId.toString();
      case NDM_AUTH_KEY, NDM_PRIV_KEY -> ndmV3CredentialId.toString();
      case INTEGRATION_AWS_SECRET -> integrationTargetId.toString();
      case KAFKA_PASSWORD -> kafkaClusterId.toString();
      case AWS_ACCOUNT_SECRET_KEY -> awsAccountId.toString();
      case ENROLLMENT_APP_TOKEN -> enrollmentCodeId.toString();
    };
  }

  /** gzip of {@code plain} (the command result format, 16 §5.3). */
  public static byte[] gzip(byte[] plain) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
      gz.write(plain);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return out.toByteArray();
  }

  /** 18 random bytes, base64url. */
  public static String token() {
    return Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes(18));
  }

  private static byte[] randomBytes(int n) {
    byte[] b = new byte[n];
    RANDOM.nextBytes(b);
    return b;
  }

  private static int single(PreparedStatement ps) throws SQLException {
    try (ResultSet rs = ps.executeQuery()) {
      rs.next();
      return rs.getInt(1);
    }
  }

  private static void update(Connection c, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      ps.executeUpdate();
    }
  }

  private static String text(Connection c, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? SecretField.envelope(rs.getBytes(1)) : null;
      }
    }
  }
}
