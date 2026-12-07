/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.integrations;

import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import io.argos.server.integrations.CaBundle;
import io.argos.server.integrations.IntegrationTarget;
import io.argos.server.integrations.ItemSetting;
import io.argos.server.integrations.Placement;
import io.argos.server.integrations.TargetSpec;
import io.argos.server.integrations.TlsMode;
import io.argos.server.integrations.Variant;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@code integration_targets} (V030; ADR-0011 C-295 (4)). The password arrives and leaves as an
 * envelope string ({@code SecretField.INTEGRATION_PASSWORD}); this class never sees plaintext. A
 * stored CA bundle was validated before it was written and is parsed again when read.
 */
@Repository
public class IntegrationTargetRepository {

  /** Seconds a statement may take. */
  static final int QUERY_TIMEOUT_SECONDS = 10;

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private static final String COLUMNS =
      "t.id, t.vendor, t.variant, t.name, t.host, t.port, t.oracle_service, t.database_name,"
          + " t.username, t.password_enc, t.tls_mode, t.ca_bundle, t.driver, t.aws_region,"
          + " t.cluster_identifier, t.cluster_endpoint, t.reader_endpoint, t.items::text AS items,"
          + " t.enabled, t.server_version, t.server_version_text, t.created_at, t.updated_at,"
          + " cu.username AS created_by_name, uu.username AS updated_by_name";

  private static final String FROM =
      " FROM argos.integration_targets t LEFT JOIN argos.users cu ON cu.id = t.created_by"
          + " LEFT JOIN argos.users uu ON uu.id = t.updated_by";

  /** A unique index refused the row: which one. */
  public static final class Conflict extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final String field;

    Conflict(String field) {
      super(field, null, false, false);
      this.field = field;
    }

    /** {@code name} or {@code host} (the same server instance). */
    public String field() {
      return field;
    }
  }

  private final JdbcTemplate jdbc;

  public IntegrationTargetRepository(DataSource dataSource) {
    JdbcTemplate t = new JdbcTemplate(dataSource);
    t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
    this.jdbc = t;
  }

  /** Every target, by name. */
  public List<IntegrationTarget> list(int limit) {
    return jdbc.query(
        "SELECT " + COLUMNS + FROM + " ORDER BY lower(t.name), t.id LIMIT ?",
        IntegrationTargetRepository::map,
        limit);
  }

  /** The number of targets. */
  public int count() {
    Integer n =
        jdbc.queryForObject("SELECT count(*) FROM argos.integration_targets", Integer.class);
    return n == null ? 0 : n;
  }

  /** One target. */
  public Optional<IntegrationTarget> find(UUID id) {
    return jdbc
        .query("SELECT " + COLUMNS + FROM + " WHERE t.id = ?", IntegrationTargetRepository::map, id)
        .stream()
        .findFirst();
  }

  /**
   * Inserts a target.
   *
   * @throws Conflict when the name or the server instance exists
   */
  public void insert(IntegrationTarget t, @Nullable UUID userId) {
    try {
      TargetSpec s = t.spec();
      Placement p = t.placement();
      jdbc.update(
          "INSERT INTO argos.integration_targets (id, vendor, variant, name, host, port,"
              + " oracle_service, database_name, username, password_enc, tls_mode, ca_bundle, driver,"
              + " aws_region, cluster_identifier, cluster_endpoint, reader_endpoint, items, enabled,"
              + " entity_id, identity_key, created_by, updated_by, created_at, updated_at)"
              + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?, ?, ?,"
              + " (SELECT u.id FROM argos.users u WHERE u.id = ?),"
              + " (SELECT u.id FROM argos.users u WHERE u.id = ?), ?, ?)",
          t.id(),
          s.vendor().key(),
          p.variant().key(),
          t.name(),
          s.host(),
          s.port(),
          s.oracleService(),
          s.database(),
          s.username(),
          bytes(t.passwordEnvelope()),
          s.tlsMode().key(),
          s.caBundle() == null ? null : s.caBundle().pem(),
          s.driver(),
          p.awsRegion(),
          p.clusterIdentifier(),
          p.clusterEndpoint(),
          p.readerEndpoint(),
          itemsJson(t.items()),
          t.enabled(),
          s.entityId(),
          s.identityKey(),
          userId,
          userId,
          ts(t.createdAt()),
          ts(t.updatedAt()));
    } catch (DuplicateKeyException e) {
      throw conflict(e);
    }
  }

  /**
   * Replaces a target's fields (the password only when {@code passwordEnvelope} is not null).
   *
   * @return whether the target exists
   * @throws Conflict when the name or the server instance belongs to another target
   */
  public boolean update(
      IntegrationTarget t, @Nullable String passwordEnvelope, @Nullable UUID userId) {
    try {
      TargetSpec s = t.spec();
      Placement p = t.placement();
      return jdbc.update(
              "UPDATE argos.integration_targets SET vendor = ?, variant = ?, name = ?, host = ?,"
                  + " port = ?, oracle_service = ?, database_name = ?, username = ?,"
                  + " password_enc = COALESCE(?, password_enc), tls_mode = ?, ca_bundle = ?,"
                  + " driver = ?, aws_region = ?, cluster_identifier = ?, cluster_endpoint = ?,"
                  + " reader_endpoint = ?, items = CAST(? AS jsonb), enabled = ?, entity_id = ?,"
                  + " server_version = CASE WHEN identity_key = ? THEN server_version END,"
                  + " server_version_text = CASE WHEN identity_key = ? THEN server_version_text END,"
                  + " identity_key = ?, updated_by = (SELECT u.id FROM argos.users u WHERE u.id = ?),"
                  + " updated_at = ? WHERE id = ?",
              s.vendor().key(),
              p.variant().key(),
              t.name(),
              s.host(),
              s.port(),
              s.oracleService(),
              s.database(),
              s.username(),
              passwordEnvelope == null ? null : bytes(passwordEnvelope),
              s.tlsMode().key(),
              s.caBundle() == null ? null : s.caBundle().pem(),
              s.driver(),
              p.awsRegion(),
              p.clusterIdentifier(),
              p.clusterEndpoint(),
              p.readerEndpoint(),
              itemsJson(t.items()),
              t.enabled(),
              s.entityId(),
              s.identityKey(),
              s.identityKey(),
              s.identityKey(),
              userId,
              ts(t.updatedAt()),
              t.id())
          > 0;
    } catch (DuplicateKeyException e) {
      throw conflict(e);
    }
  }

  /** Deletes a target (its encrypted password goes with the row). */
  public boolean delete(UUID id) {
    return jdbc.update("DELETE FROM argos.integration_targets WHERE id = ?", id) > 0;
  }

  /** Stores the last server version the runner saw; true when it changed. */
  public boolean serverVersionSeen(UUID id, String version, String text, Instant at) {
    return jdbc.update(
            "UPDATE argos.integration_targets SET server_version = ?, server_version_text = ?,"
                + " server_version_at = ? WHERE id = ? AND (server_version IS DISTINCT FROM ?"
                + " OR server_version_text IS DISTINCT FROM ?)",
            cut(version, 32),
            cut(text, 256),
            ts(at),
            id,
            cut(version, 32),
            cut(text, 256))
        > 0;
  }

  private static Conflict conflict(DuplicateKeyException e) {
    String message = String.valueOf(e.getMostSpecificCause().getMessage());
    return new Conflict(message.contains("ux_integration_targets_name_lower") ? "name" : "host");
  }

  static IntegrationTarget map(ResultSet rs, int n) throws SQLException {
    Vendor vendor = Vendor.parse(rs.getString("vendor"));
    if (vendor == null) {
      throw new SQLException("unknown vendor in integration_targets");
    }
    String caText = rs.getString("ca_bundle");
    CaBundle ca = caText == null ? null : CaBundle.parse(caText);
    TargetSpec spec =
        new TargetSpec(
            vendor,
            rs.getString("host"),
            rs.getInt("port"),
            rs.getString("oracle_service"),
            rs.getString("database_name"),
            rs.getString("username"),
            TlsMode.of(rs.getString("tls_mode")).orElse(TlsMode.VERIFY_FULL),
            ca,
            rs.getString("driver"));
    Placement placement =
        new Placement(
            Variant.of(rs.getString("variant")).orElse(Variant.SELF_HOSTED),
            rs.getString("aws_region"),
            rs.getString("cluster_identifier"),
            rs.getString("cluster_endpoint"),
            rs.getString("reader_endpoint"));
    byte[] password = rs.getBytes("password_enc");
    return new IntegrationTarget(
        rs.getObject("id", UUID.class),
        rs.getString("name"),
        spec,
        placement,
        password == null ? "" : new String(password, StandardCharsets.UTF_8),
        items(rs.getString("items")),
        rs.getBoolean("enabled"),
        rs.getString("server_version"),
        rs.getString("server_version_text"),
        instant(rs.getTimestamp("created_at")),
        rs.getString("created_by_name"),
        instant(rs.getTimestamp("updated_at")),
        rs.getString("updated_by_name"));
  }

  /** The stored JSON of item settings. */
  static String itemsJson(Map<String, ItemSetting> items) {
    ObjectNode root = JSON.createObjectNode();
    items.forEach(
        (id, setting) -> {
          ObjectNode node = root.putObject(id);
          node.put("enabled", setting.enabled());
          if (setting.intervalSeconds() == null) {
            node.putNull("interval_seconds");
          } else {
            node.put("interval_seconds", setting.intervalSeconds());
          }
        });
    return root.toString();
  }

  /** The item settings of stored JSON (entries that do not parse are left out). */
  static Map<String, ItemSetting> items(@Nullable String json) {
    Map<String, ItemSetting> out = new LinkedHashMap<>();
    if (json == null || json.isBlank()) {
      return out;
    }
    JsonNode root;
    try {
      root = JSON.readTree(json);
    } catch (RuntimeException e) {
      return out;
    }
    for (Map.Entry<String, JsonNode> e : root.properties()) {
      JsonNode node = e.getValue();
      if (!node.isObject()) {
        continue;
      }
      JsonNode interval = node.path("interval_seconds");
      out.put(
          e.getKey(),
          new ItemSetting(
              node.path("enabled").asBoolean(true),
              interval.isIntegralNumber() ? interval.asInt() : null));
    }
    return out;
  }

  private static String cut(String s, int max) {
    return s.length() <= max ? s : s.substring(0, max);
  }

  private static byte[] bytes(String envelope) {
    return envelope.getBytes(StandardCharsets.UTF_8);
  }

  private static @Nullable Timestamp ts(@Nullable Instant i) {
    return i == null ? null : Timestamp.from(i);
  }

  private static Instant instant(Timestamp t) {
    return t.toInstant();
  }
}
