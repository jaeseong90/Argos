/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.ndm;

import io.argos.server.integrations.spi.snmp.AddressRange;
import io.argos.server.integrations.spi.snmp.AuthProtocol;
import io.argos.server.integrations.spi.snmp.PrivProtocol;
import io.argos.server.integrations.spi.snmp.SnmpVersion;
import io.argos.server.ndm.credentials.StoredCredential;
import io.argos.server.secrets.SecretField;
import java.sql.Array;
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
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * {@code ndm_credentials} (V034; ADR-0011 C-307 (2)). The secrets arrive and leave as envelope
 * strings ({@link SecretField#NDM_COMMUNITY}, {@link SecretField#NDM_AUTH_KEY}, {@link
 * SecretField#NDM_PRIV_KEY}); this class never sees plaintext.
 */
@Repository
public class NdmCredentialRepository {

  static final int QUERY_TIMEOUT_SECONDS = 10;

  private static final String COLUMNS =
      "id, name, version, usage_poll, usage_trap, community_enc, v3_user, auth_protocol,"
          + " auth_key_enc, priv_protocol, priv_key_enc, context_name, scope_cidrs::text[] AS scope,"
          + " priority, created_at, updated_at";

  /** A unique index refused the row (the name). */
  public static final class DuplicateName extends RuntimeException {
    private static final long serialVersionUID = 1L;

    DuplicateName() {
      super("duplicate credential name");
    }
  }

  private final JdbcTemplate jdbc;

  public NdmCredentialRepository(DataSource dataSource) {
    this.jdbc = new JdbcTemplate(dataSource);
    this.jdbc.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
  }

  /** Every credential in priority, then name order. */
  public List<StoredCredential> list() {
    return jdbc.query(
        "SELECT " + COLUMNS + " FROM argos.ndm_credentials ORDER BY priority, lower(name)",
        (rs, n) -> row(rs));
  }

  /** One credential. */
  public Optional<StoredCredential> find(UUID id) {
    List<StoredCredential> r =
        jdbc.query(
            "SELECT " + COLUMNS + " FROM argos.ndm_credentials WHERE id = ?",
            (rs, n) -> row(rs),
            id);
    return r.isEmpty() ? Optional.empty() : Optional.of(r.get(0));
  }

  /** Number of credentials. */
  public int count() {
    Integer n = jdbc.queryForObject("SELECT count(*) FROM argos.ndm_credentials", Integer.class);
    return n == null ? 0 : n;
  }

  /** Devices that pin this credential. */
  public int devicesUsing(UUID id) {
    Integer n =
        jdbc.queryForObject(
            "SELECT count(*) FROM argos.ndm_devices WHERE credential_id = ?", Integer.class, id);
    return n == null ? 0 : n;
  }

  /**
   * Inserts a credential.
   *
   * @throws DuplicateName when the name is taken
   */
  public void insert(StoredCredential c, @Nullable UUID userId) {
    try {
      jdbc.update(
          "INSERT INTO argos.ndm_credentials (id, name, version, usage_poll, usage_trap,"
              + " community_enc, v3_user, auth_protocol, auth_key_enc, priv_protocol, priv_key_enc,"
              + " context_name, scope_cidrs, priority, created_by, updated_by, created_at,"
              + " updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::cidr[], ?, ?, ?, ?, ?)",
          c.id(),
          c.name(),
          c.version().key(),
          c.usagePoll(),
          c.usageTrap(),
          bytes(c.communityEnvelope()),
          c.user(),
          c.authProtocol() == null ? null : c.authProtocol().key(),
          bytes(c.authEnvelope()),
          c.privProtocol() == null ? null : c.privProtocol().key(),
          bytes(c.privEnvelope()),
          c.contextName(),
          cidrArray(c.scope()),
          c.priority(),
          userId,
          userId,
          Timestamp.from(c.createdAt()),
          Timestamp.from(c.updatedAt()));
    } catch (DuplicateKeyException e) {
      throw new DuplicateName();
    }
  }

  /**
   * Replaces a credential's fields (envelopes included: the caller passes the stored envelope when
   * a secret did not change).
   *
   * @return whether the row existed
   * @throws DuplicateName when the new name is taken
   */
  public boolean update(StoredCredential c, @Nullable UUID userId) {
    try {
      return jdbc.update(
              "UPDATE argos.ndm_credentials SET name = ?, version = ?, usage_poll = ?,"
                  + " usage_trap = ?, community_enc = ?, v3_user = ?, auth_protocol = ?,"
                  + " auth_key_enc = ?, priv_protocol = ?, priv_key_enc = ?, context_name = ?,"
                  + " scope_cidrs = ?::cidr[], priority = ?, updated_by = ?, updated_at = ? WHERE"
                  + " id = ?",
              c.name(),
              c.version().key(),
              c.usagePoll(),
              c.usageTrap(),
              bytes(c.communityEnvelope()),
              c.user(),
              c.authProtocol() == null ? null : c.authProtocol().key(),
              bytes(c.authEnvelope()),
              c.privProtocol() == null ? null : c.privProtocol().key(),
              bytes(c.privEnvelope()),
              c.contextName(),
              cidrArray(c.scope()),
              c.priority(),
              userId,
              Timestamp.from(c.updatedAt()),
              c.id())
          > 0;
    } catch (DuplicateKeyException e) {
      throw new DuplicateName();
    }
  }

  /** Deletes a credential (the caller checked that no device pins it). */
  public boolean delete(UUID id) {
    jdbc.update(
        "UPDATE argos.ndm_devices SET credential_learnt = NULL WHERE credential_learnt = ?", id);
    return jdbc.update("DELETE FROM argos.ndm_credentials WHERE id = ?", id) > 0;
  }

  /** The newest change of any credential (the trap listener reloads on change). */
  public @Nullable Instant lastChange() {
    Timestamp t =
        jdbc.queryForObject("SELECT max(updated_at) FROM argos.ndm_credentials", Timestamp.class);
    return t == null ? null : t.toInstant();
  }

  private static byte @Nullable [] bytes(@Nullable String envelope) {
    return envelope == null ? null : SecretField.stored(envelope);
  }

  private static String cidrArray(List<AddressRange> ranges) {
    StringBuilder sb = new StringBuilder("{");
    for (int i = 0; i < ranges.size(); i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append(ranges.get(i));
    }
    return sb.append('}').toString();
  }

  private static StoredCredential row(ResultSet rs) throws SQLException {
    List<AddressRange> scope = new ArrayList<>();
    Array a = rs.getArray("scope");
    if (a != null) {
      for (Object o : (Object[]) a.getArray()) {
        scope.add(AddressRange.parse(String.valueOf(o)));
      }
    }
    String auth = rs.getString("auth_protocol");
    String priv = rs.getString("priv_protocol");
    return new StoredCredential(
        rs.getObject("id", UUID.class),
        rs.getString("name"),
        SnmpVersion.of(rs.getString("version")),
        rs.getBoolean("usage_poll"),
        rs.getBoolean("usage_trap"),
        SecretField.envelope(rs.getBytes("community_enc")),
        rs.getString("v3_user"),
        auth == null ? null : AuthProtocol.of(auth),
        SecretField.envelope(rs.getBytes("auth_key_enc")),
        priv == null ? null : PrivProtocol.of(priv),
        SecretField.envelope(rs.getBytes("priv_key_enc")),
        rs.getString("context_name"),
        scope,
        rs.getInt("priority"),
        rs.getTimestamp("created_at").toInstant(),
        rs.getTimestamp("updated_at").toInstant());
  }
}
