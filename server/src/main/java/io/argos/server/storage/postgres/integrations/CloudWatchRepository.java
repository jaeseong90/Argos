/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.integrations;

import io.argos.server.integrations.aws.AwsAuth;
import io.argos.server.integrations.aws.AwsGateway.RdsEvent;
import io.argos.server.integrations.aws.CloudWatchPoller;
import io.argos.server.integrations.aws.CloudWatchSettings;
import io.argos.server.secrets.SecretField;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * {@code integration_cloudwatch} (V042) and the RDS events in {@code dbm_events} (type {@code
 * aws_event}; docs/21 section 5.4). The secret access key arrives and leaves as an envelope string
 * ({@link SecretField#INTEGRATION_AWS_SECRET}); this class never sees plaintext.
 */
@Repository
public class CloudWatchRepository {

  /** Seconds a statement may take. */
  static final int QUERY_TIMEOUT_SECONDS = 10;

  /** The longest stored event message. */
  public static final int MAX_MESSAGE = 512;

  private static final String COLUMNS =
      "target_id, enabled, auth, access_key_id, secret_enc, role_arn, external_id,"
          + " instance_identifier, interval_seconds, last_point_at, updated_at";

  /**
   * A stored row.
   *
   * @param settings the settings (with {@code secretSet})
   * @param secretEnvelope the envelope of the secret access key, or null
   * @param lastPointAt the newest point the runner wrote, or null
   */
  public record Stored(
      CloudWatchSettings settings, @Nullable String secretEnvelope, @Nullable Instant lastPointAt) {
    @Override
    public String toString() {
      return "Stored[" + settings + "]";
    }
  }

  private final JdbcTemplate jdbc;

  public CloudWatchRepository(DataSource dataSource) {
    JdbcTemplate t = new JdbcTemplate(dataSource);
    t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
    this.jdbc = t;
  }

  /** Every row. */
  public List<Stored> list() {
    return jdbc.query(
        "SELECT " + COLUMNS + " FROM argos.integration_cloudwatch ORDER BY target_id",
        CloudWatchRepository::map);
  }

  /** The row of a target. */
  public Optional<Stored> find(UUID targetId) {
    return jdbc
        .query(
            "SELECT " + COLUMNS + " FROM argos.integration_cloudwatch WHERE target_id = ?",
            CloudWatchRepository::map,
            targetId)
        .stream()
        .findFirst();
  }

  /**
   * Inserts or replaces the row of a target.
   *
   * @param secretEnvelope the new secret's envelope; null keeps the stored one unless {@code
   *     clearSecret}
   * @param clearSecret removes the stored secret (instance role mode)
   */
  public void upsert(
      CloudWatchSettings s,
      @Nullable String secretEnvelope,
      boolean clearSecret,
      @Nullable UUID userId) {
    byte[] secret = secretEnvelope == null ? null : SecretField.stored(secretEnvelope);
    // The proposed row already carries the kept secret: PostgreSQL checks the CHECK constraints
    // (a key id goes with a secret) on it before it finds the conflicting row.
    jdbc.update(
        "INSERT INTO argos.integration_cloudwatch (target_id, enabled, auth, access_key_id,"
            + " secret_enc, role_arn, external_id, instance_identifier, interval_seconds,"
            + " created_by, updated_by, created_at, updated_at)"
            + " VALUES (?, ?, ?, ?,"
            + " CASE WHEN ? THEN NULL ELSE COALESCE(CAST(? AS BYTEA),"
            + " (SELECT c.secret_enc FROM argos.integration_cloudwatch c WHERE c.target_id = ?))"
            + " END, ?, ?, ?, ?,"
            + " (SELECT u.id FROM argos.users u WHERE u.id = ?),"
            + " (SELECT u.id FROM argos.users u WHERE u.id = ?), ?, ?)"
            + " ON CONFLICT (target_id) DO UPDATE SET enabled = EXCLUDED.enabled,"
            + " auth = EXCLUDED.auth, access_key_id = EXCLUDED.access_key_id,"
            + " secret_enc = EXCLUDED.secret_enc,"
            + " role_arn = EXCLUDED.role_arn, external_id = EXCLUDED.external_id,"
            + " instance_identifier = EXCLUDED.instance_identifier,"
            + " interval_seconds = EXCLUDED.interval_seconds, updated_by = EXCLUDED.updated_by,"
            + " updated_at = EXCLUDED.updated_at",
        s.targetId(),
        s.enabled(),
        s.auth().key(),
        s.accessKeyId(),
        clearSecret,
        secret,
        s.targetId(),
        s.roleArn(),
        s.externalId(),
        s.instanceIdentifier(),
        s.intervalSeconds(),
        userId,
        userId,
        Timestamp.from(s.updatedAt()),
        Timestamp.from(s.updatedAt()));
  }

  /** Removes the row of a target (its secret goes with it). */
  public boolean delete(UUID targetId) {
    return jdbc.update("DELETE FROM argos.integration_cloudwatch WHERE target_id = ?", targetId)
        > 0;
  }

  /** Moves {@code last_point_at} forward. */
  public void pointsWritten(UUID targetId, Instant newest) {
    jdbc.update(
        "UPDATE argos.integration_cloudwatch SET last_point_at = ? WHERE target_id = ?"
            + " AND (last_point_at IS NULL OR last_point_at < ?)",
        Timestamp.from(newest),
        targetId,
        Timestamp.from(newest));
  }

  /** The newest RDS event of an entity, or null. */
  public @Nullable Instant lastEventAt(long entityId) {
    Timestamp t =
        jdbc.queryForObject(
            "SELECT max(ts) FROM argos.dbm_events WHERE entity_id = ? AND type = 'aws_event'",
            Timestamp.class,
            entityId);
    return t == null ? null : t.toInstant();
  }

  /** AWS text on one line: control characters (line breaks, escapes) become spaces. */
  static String oneLine(String text) {
    StringBuilder b = new StringBuilder(text.length());
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      b.append(Character.isISOControl(c) ? ' ' : c);
    }
    return b.toString().strip();
  }

  /** Stores events of an entity; returns those that were not stored yet. */
  public List<RdsEvent> insertEvents(
      long entityId, @Nullable Long clusterEntityId, List<RdsEvent> events) {
    List<RdsEvent> added = new ArrayList<>();
    for (RdsEvent e : events) {
      String text = oneLine(e.message());
      String message = text.length() > MAX_MESSAGE ? text.substring(0, MAX_MESSAGE) : text;
      String source = e.sourceType().equals("db-cluster") ? "db-cluster" : "db-instance";
      int n =
          jdbc.update(
              "INSERT INTO argos.dbm_events (entity_id, cluster_entity_id, ts, type, aws_category,"
                  + " aws_message, aws_source) VALUES (?, ?, ?, 'aws_event', ?, ?, ?)"
                  + " ON CONFLICT (entity_id, ts, md5(aws_message)) WHERE type = 'aws_event'"
                  + " DO NOTHING",
              entityId,
              clusterEntityId,
              Timestamp.from(e.at()),
              CloudWatchPoller.category(e),
              message,
              source);
      if (n > 0) {
        added.add(e);
      }
    }
    return added;
  }

  private static Stored map(ResultSet rs, int row) throws SQLException {
    byte[] secret = rs.getBytes("secret_enc");
    String envelope = SecretField.envelope(secret);
    Timestamp last = rs.getTimestamp("last_point_at");
    AwsAuth auth = AwsAuth.of(rs.getString("auth")).orElse(AwsAuth.INSTANCE_ROLE);
    CloudWatchSettings s =
        new CloudWatchSettings(
            rs.getObject("target_id", UUID.class),
            rs.getBoolean("enabled"),
            auth,
            rs.getString("access_key_id"),
            envelope != null && !envelope.isEmpty(),
            rs.getString("role_arn"),
            rs.getString("external_id"),
            rs.getString("instance_identifier"),
            rs.getInt("interval_seconds"),
            rs.getTimestamp("updated_at").toInstant());
    return new Stored(s, envelope, last == null ? null : last.toInstant());
  }
}
