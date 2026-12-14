/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.aws;

import io.argos.server.secrets.SecretField;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * {@code argos.aws_accounts} (PG V047, docs/27 section 3.1.1): the AWS account connections. The
 * secret access key is stored as a master key envelope ({@link
 * SecretField#AWS_ACCOUNT_SECRET_KEY}); this class never sees plaintext. The settings are the JSON
 * the service validated.
 */
@Repository
public class AwsAccountRepository {

  /** Seconds a statement may take. */
  static final int QUERY_TIMEOUT_SECONDS = 10;

  /** At most this many connections. */
  public static final int MAX_ACCOUNTS = 50;

  private static final String COLUMNS =
      "id, name, enabled, auth, access_key_id, secret_enc, role_arn, external_id, settings::text,"
          + " created_at, updated_at, updated_by";

  /** A name that another connection already has. */
  public static final class Conflict extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public Conflict() {
      super("name taken", null, false, false);
    }
  }

  /**
   * A stored row.
   *
   * @param id the connection
   * @param name its name
   * @param enabled whether it is polled
   * @param auth {@code instance_role} or {@code access_key}
   * @param accessKeyId the access key id, or null
   * @param secretEnvelope the envelope of the secret access key, or null
   * @param roleArn the role to assume, or null
   * @param externalId the external id, or null
   * @param settingsJson the settings JSON
   * @param createdAt when it was created
   * @param updatedAt its last change
   * @param updatedBy who changed it last, or null
   */
  public record Row(
      UUID id,
      String name,
      boolean enabled,
      String auth,
      @Nullable String accessKeyId,
      @Nullable String secretEnvelope,
      @Nullable String roleArn,
      @Nullable String externalId,
      String settingsJson,
      Instant createdAt,
      Instant updatedAt,
      @Nullable UUID updatedBy) {
    @Override
    public String toString() {
      return "Row[id=" + id + ", name=" + name + ", auth=" + auth + "]";
    }
  }

  private final JdbcTemplate jdbc;

  public AwsAccountRepository(DataSource dataSource) {
    JdbcTemplate t = new JdbcTemplate(dataSource);
    t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
    this.jdbc = t;
  }

  /** Every connection by name. */
  public List<Row> list() {
    return jdbc.query(
        "SELECT " + COLUMNS + " FROM argos.aws_accounts ORDER BY lower(name), id LIMIT ?",
        AwsAccountRepository::map,
        MAX_ACCOUNTS + 1);
  }

  /** One connection. */
  public Optional<Row> find(UUID id) {
    return jdbc
        .query(
            "SELECT " + COLUMNS + " FROM argos.aws_accounts WHERE id = ?",
            AwsAccountRepository::map,
            id)
        .stream()
        .findFirst();
  }

  /** The number of connections. */
  public int count() {
    Integer n = jdbc.queryForObject("SELECT count(*) FROM argos.aws_accounts", Integer.class);
    return n == null ? 0 : n;
  }

  /**
   * Inserts a connection.
   *
   * @throws Conflict when the name is taken
   */
  public void insert(Row r) {
    try {
      jdbc.update(
          "INSERT INTO argos.aws_accounts (id, name, enabled, auth, access_key_id, secret_enc,"
              + " role_arn, external_id, settings, created_at, updated_at, updated_by) VALUES (?,"
              + " ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?, ?, ?)",
          r.id(),
          r.name(),
          r.enabled(),
          r.auth(),
          r.accessKeyId(),
          r.secretEnvelope() == null ? null : SecretField.stored(r.secretEnvelope()),
          r.roleArn(),
          r.externalId(),
          r.settingsJson(),
          Timestamp.from(r.createdAt()),
          Timestamp.from(r.updatedAt()),
          r.updatedBy());
    } catch (DuplicateKeyException e) {
      throw new Conflict();
    }
  }

  /**
   * Replaces a connection's fields.
   *
   * @return whether the row existed
   * @throws Conflict when the name is taken
   */
  public boolean update(Row r) {
    try {
      return jdbc.update(
              "UPDATE argos.aws_accounts SET name = ?, enabled = ?, auth = ?, access_key_id = ?,"
                  + " secret_enc = ?, role_arn = ?, external_id = ?, settings = CAST(? AS jsonb),"
                  + " updated_at = ?, updated_by = ? WHERE id = ?",
              r.name(),
              r.enabled(),
              r.auth(),
              r.accessKeyId(),
              r.secretEnvelope() == null ? null : SecretField.stored(r.secretEnvelope()),
              r.roleArn(),
              r.externalId(),
              r.settingsJson(),
              Timestamp.from(r.updatedAt()),
              r.updatedBy(),
              r.id())
          > 0;
    } catch (DuplicateKeyException e) {
      throw new Conflict();
    }
  }

  /** Deletes a connection and its envelope; whether it existed. */
  public boolean delete(UUID id) {
    return jdbc.update("DELETE FROM argos.aws_accounts WHERE id = ?", id) > 0;
  }

  private static Row map(ResultSet rs, int n) throws SQLException {
    Timestamp created = rs.getTimestamp(10);
    Timestamp updated = rs.getTimestamp(11);
    return new Row(
        rs.getObject(1, UUID.class),
        rs.getString(2),
        rs.getBoolean(3),
        rs.getString(4),
        rs.getString(5),
        SecretField.envelope(rs.getBytes(6)),
        rs.getString(7),
        rs.getString(8),
        rs.getString(9),
        created.toInstant(),
        updated.toInstant(),
        rs.getObject(12, UUID.class));
  }
}
