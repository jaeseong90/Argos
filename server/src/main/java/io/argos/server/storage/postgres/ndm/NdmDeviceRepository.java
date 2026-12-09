/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.ndm;

import io.argos.server.integrations.ItemSetting;
import io.argos.server.ndm.device.NdmDevice;
import io.argos.server.ndm.device.NdmDevice.InterfaceRules;
import io.argos.server.ndm.device.NdmDevice.Inventory;
import io.argos.server.ndm.device.NdmDevice.PingSettings;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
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
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** {@code ndm_devices} (V034; ADR-0011 C-307). */
@Repository
public class NdmDeviceRepository {

  static final int QUERY_TIMEOUT_SECONDS = 10;

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private static final String COLUMNS =
      "id, entity_id, identity_key, namespace, host(address) AS address, port, display_name,"
          + " credential_id, credential_learnt, profile_pin, items::text AS items, ping::text AS"
          + " ping, interface_rules::text AS interface_rules, tags::text AS tags, enabled, source,"
          + " pinned, discovery_range_id, sys_object_id, sys_name, sys_descr, sys_contact,"
          + " sys_location, vendor, model, os_version, serial, engine_id, engine_boots,"
          + " profile_name, profile_version, counter_bits, state, state_since, last_poll_at,"
          + " last_inventory_at, missing_count, inactive_since, created_at, updated_at";

  /** The (namespace, address, port) or identity is taken. */
  public static final class DuplicateDevice extends RuntimeException {
    private static final long serialVersionUID = 1L;

    DuplicateDevice() {
      super("duplicate device");
    }
  }

  private final JdbcTemplate jdbc;

  public NdmDeviceRepository(DataSource dataSource) {
    this.jdbc = new JdbcTemplate(dataSource);
    this.jdbc.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
  }

  /** Every device. */
  public List<NdmDevice> list() {
    return jdbc.query(
        "SELECT " + COLUMNS + " FROM argos.ndm_devices ORDER BY identity_key", (rs, n) -> row(rs));
  }

  /** One device. */
  public Optional<NdmDevice> find(UUID id) {
    List<NdmDevice> r =
        jdbc.query(
            "SELECT " + COLUMNS + " FROM argos.ndm_devices WHERE id = ?", (rs, n) -> row(rs), id);
    return r.isEmpty() ? Optional.empty() : Optional.of(r.get(0));
  }

  /** The device of a NETWORK_DEVICE entity. */
  public Optional<NdmDevice> findByEntity(long entityId) {
    List<NdmDevice> r =
        jdbc.query(
            "SELECT " + COLUMNS + " FROM argos.ndm_devices WHERE entity_id = ?",
            (rs, n) -> row(rs),
            entityId);
    return r.isEmpty() ? Optional.empty() : Optional.of(r.get(0));
  }

  /** Number of devices. */
  public int count() {
    Integer n = jdbc.queryForObject("SELECT count(*) FROM argos.ndm_devices", Integer.class);
    return n == null ? 0 : n;
  }

  /**
   * Inserts a device.
   *
   * @throws DuplicateDevice when the address (namespace, address, port) is registered
   */
  public void insert(NdmDevice d, @Nullable UUID userId) {
    try {
      jdbc.update(
          "INSERT INTO argos.ndm_devices (id, entity_id, identity_key, namespace, address, port,"
              + " display_name, credential_id, profile_pin, items, ping, interface_rules, tags,"
              + " enabled, source, pinned, discovery_range_id, created_by, updated_by, created_at,"
              + " updated_at) VALUES (?, ?, ?, ?, ?::inet, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?::jsonb,"
              + " ?::jsonb, ?, ?, ?, ?, ?, ?, ?, ?)",
          d.id(),
          d.entityId(),
          d.identityKey(),
          d.namespace(),
          d.address().getHostAddress(),
          d.port(),
          d.displayName(),
          d.credentialId(),
          d.profilePin(),
          itemsJson(d.items()),
          pingJson(d.ping()),
          rulesJson(d.interfaceRules()),
          tagsJson(d.tags()),
          d.enabled(),
          d.source(),
          d.pinned(),
          d.discoveryRangeId(),
          userId,
          userId,
          Timestamp.from(d.createdAt()),
          Timestamp.from(d.updatedAt()));
    } catch (DuplicateKeyException e) {
      throw new DuplicateDevice();
    }
  }

  /**
   * Replaces the operator's settings of a device (not the inventory).
   *
   * @throws DuplicateDevice when the new address is registered
   */
  public boolean updateSettings(NdmDevice d, @Nullable UUID userId) {
    try {
      return jdbc.update(
              "UPDATE argos.ndm_devices SET entity_id = ?, identity_key = ?, namespace = ?,"
                  + " address = ?::inet, port = ?, display_name = ?, credential_id = ?,"
                  + " credential_learnt = CASE WHEN address = ?::inet AND port = ? THEN"
                  + " credential_learnt END, profile_pin = ?, items = ?::jsonb, ping = ?::jsonb,"
                  + " interface_rules = ?::jsonb, tags = ?::jsonb, enabled = ?, pinned = ?,"
                  + " inactive_since = CASE WHEN ? THEN NULL ELSE inactive_since END, updated_by"
                  + " = ?, updated_at = ? WHERE id = ?",
              d.entityId(),
              d.identityKey(),
              d.namespace(),
              d.address().getHostAddress(),
              d.port(),
              d.displayName(),
              d.credentialId(),
              d.address().getHostAddress(),
              d.port(),
              d.profilePin(),
              itemsJson(d.items()),
              pingJson(d.ping()),
              rulesJson(d.interfaceRules()),
              tagsJson(d.tags()),
              d.enabled(),
              d.pinned(),
              d.enabled(),
              userId,
              Timestamp.from(d.updatedAt()),
              d.id())
          > 0;
    } catch (DuplicateKeyException e) {
      throw new DuplicateDevice();
    }
  }

  /** Deletes a device (its inventory rows cascade). */
  public boolean delete(UUID id) {
    return jdbc.update("DELETE FROM argos.ndm_devices WHERE id = ?", id) > 0;
  }

  /** Stores the last inventory and the selected profile. */
  public void updateInventory(
      UUID id,
      Inventory inv,
      @Nullable String profileName,
      int profileVersion,
      int counterBits,
      Instant at) {
    jdbc.update(
        "UPDATE argos.ndm_devices SET sys_object_id = ?, sys_name = ?, sys_descr = ?,"
            + " sys_contact = ?, sys_location = ?, vendor = ?, model = ?, os_version = ?, serial ="
            + " ?, profile_name = ?, profile_version = ?, counter_bits = ?, last_inventory_at = ?"
            + " WHERE id = ?",
        cut(inv.sysObjectId(), 512),
        cut(inv.sysName(), 255),
        cut(inv.sysDescr(), 1024),
        cut(inv.sysContact(), 255),
        cut(inv.sysLocation(), 255),
        cut(inv.vendor(), 64),
        cut(inv.model(), 128),
        cut(inv.osVersion(), 128),
        cut(inv.serial(), 128),
        profileName,
        profileVersion,
        counterBits == 32 || counterBits == 64 ? counterBits : null,
        Timestamp.from(at),
        id);
  }

  /** Stores the v3 engine learnt by polling. */
  public void updateEngine(UUID id, @Nullable String engineIdHex, long boots) {
    jdbc.update(
        "UPDATE argos.ndm_devices SET engine_id = ?, engine_boots = ? WHERE id = ?",
        engineIdHex,
        boots < 0 ? null : boots,
        id);
  }

  /** Stores the device state (changes only). */
  public void updateState(UUID id, String state, Instant since) {
    jdbc.update(
        "UPDATE argos.ndm_devices SET state = ?, state_since = ? WHERE id = ? AND state <> ?",
        state,
        Timestamp.from(since),
        id,
        state);
  }

  /** Stores the time of the last poll. */
  public void touchPoll(UUID id, Instant at) {
    jdbc.update(
        "UPDATE argos.ndm_devices SET last_poll_at = ? WHERE id = ?", Timestamp.from(at), id);
  }

  /** Remembers the credential automatic selection found to work. */
  public void updateCredentialLearnt(UUID id, @Nullable UUID credentialId) {
    jdbc.update(
        "UPDATE argos.ndm_devices SET credential_learnt = ? WHERE id = ?", credentialId, id);
  }

  /** The newest operator change (the runner reloads when it moves). */
  public @Nullable Instant lastChange() {
    Timestamp t =
        jdbc.queryForObject("SELECT max(updated_at) FROM argos.ndm_devices", Timestamp.class);
    return t == null ? null : t.toInstant();
  }

  // --- JSON ---

  static String itemsJson(Map<String, ItemSetting> items) {
    ObjectNode o = JSON.createObjectNode();
    items.forEach(
        (k, v) -> {
          ObjectNode i = o.putObject(k);
          i.put("enabled", v.enabled());
          if (v.intervalSeconds() != null) {
            i.put("interval_seconds", v.intervalSeconds());
          }
        });
    return o.toString();
  }

  static String pingJson(PingSettings p) {
    ObjectNode o = JSON.createObjectNode();
    o.put("method", p.method());
    ArrayNode ports = o.putArray("tcp_ports");
    p.tcpPorts().forEach(ports::add);
    return o.toString();
  }

  static String rulesJson(InterfaceRules r) {
    ObjectNode o = JSON.createObjectNode();
    ArrayNode inc = o.putArray("include_types");
    r.includeTypes().forEach(inc::add);
    ArrayNode exc = o.putArray("exclude_types");
    r.excludeTypes().forEach(exc::add);
    putIf(o, "include_name", r.includeName());
    putIf(o, "exclude_name", r.excludeName());
    putIf(o, "include_alias", r.includeAlias());
    putIf(o, "exclude_alias", r.excludeAlias());
    o.put("extended", r.extended());
    return o.toString();
  }

  static String tagsJson(Map<String, String> tags) {
    ObjectNode o = JSON.createObjectNode();
    tags.forEach(o::put);
    return o.toString();
  }

  private static void putIf(ObjectNode o, String key, @Nullable String value) {
    if (value != null) {
      o.put(key, value);
    }
  }

  private static Map<String, ItemSetting> items(@Nullable String json) {
    Map<String, ItemSetting> out = new LinkedHashMap<>();
    JsonNode n = parse(json);
    for (Map.Entry<String, JsonNode> e : n.properties()) {
      JsonNode v = e.getValue();
      Integer interval =
          v.path("interval_seconds").isNumber() ? v.path("interval_seconds").asInt() : null;
      out.put(e.getKey(), new ItemSetting(v.path("enabled").asBoolean(true), interval));
    }
    return out;
  }

  private static PingSettings ping(@Nullable String json) {
    JsonNode n = parse(json);
    List<Integer> ports = new ArrayList<>();
    for (JsonNode p : n.path("tcp_ports")) {
      ports.add(p.asInt());
    }
    return new PingSettings(n.path("method").asString("auto"), ports);
  }

  private static InterfaceRules rules(@Nullable String json) {
    JsonNode n = parse(json);
    List<Integer> inc = new ArrayList<>();
    n.path("include_types").forEach(t -> inc.add(t.asInt()));
    List<Integer> exc = new ArrayList<>();
    n.path("exclude_types").forEach(t -> exc.add(t.asInt()));
    return new InterfaceRules(
        inc,
        exc,
        text(n, "include_name"),
        text(n, "exclude_name"),
        text(n, "include_alias"),
        text(n, "exclude_alias"),
        n.path("extended").asBoolean(true));
  }

  private static Map<String, String> tags(@Nullable String json) {
    Map<String, String> out = new LinkedHashMap<>();
    for (Map.Entry<String, JsonNode> e : parse(json).properties()) {
      out.put(e.getKey(), e.getValue().asString(""));
    }
    return out;
  }

  private static @Nullable String text(JsonNode n, String key) {
    JsonNode v = n.get(key);
    return v == null || v.isNull() ? null : v.asString();
  }

  private static JsonNode parse(@Nullable String json) {
    if (json == null || json.isBlank()) {
      return JSON.createObjectNode();
    }
    return JSON.readTree(json);
  }

  private static @Nullable String cut(@Nullable String s, int max) {
    return s == null || s.length() <= max ? s : s.substring(0, max);
  }

  private static NdmDevice row(ResultSet rs) throws SQLException {
    InetAddress address;
    try {
      address = InetAddress.getByName(rs.getString("address"));
    } catch (UnknownHostException e) {
      throw new SQLException("invalid stored address", e);
    }
    long boots = rs.getLong("engine_boots");
    long engineBoots = rs.wasNull() ? -1 : boots;
    int bits = rs.getInt("counter_bits");
    return new NdmDevice(
        rs.getObject("id", UUID.class),
        rs.getLong("entity_id"),
        rs.getString("identity_key"),
        rs.getString("namespace"),
        address,
        rs.getInt("port"),
        rs.getString("display_name"),
        rs.getObject("credential_id", UUID.class),
        rs.getObject("credential_learnt", UUID.class),
        rs.getString("profile_pin"),
        items(rs.getString("items")),
        ping(rs.getString("ping")),
        rules(rs.getString("interface_rules")),
        tags(rs.getString("tags")),
        rs.getBoolean("enabled"),
        rs.getString("source"),
        rs.getBoolean("pinned"),
        rs.getObject("discovery_range_id", UUID.class),
        new Inventory(
            rs.getString("sys_object_id"),
            rs.getString("sys_name"),
            rs.getString("sys_descr"),
            rs.getString("sys_contact"),
            rs.getString("sys_location"),
            rs.getString("vendor"),
            rs.getString("model"),
            rs.getString("os_version"),
            rs.getString("serial")),
        rs.getString("engine_id"),
        engineBoots,
        rs.getString("profile_name"),
        rs.getInt("profile_version"),
        bits,
        rs.getString("state"),
        instant(rs, "state_since"),
        instant(rs, "last_poll_at"),
        instant(rs, "last_inventory_at"),
        rs.getInt("missing_count"),
        instant(rs, "inactive_since"),
        rs.getTimestamp("created_at").toInstant(),
        rs.getTimestamp("updated_at").toInstant());
  }

  private static @Nullable Instant instant(ResultSet rs, String column) throws SQLException {
    Timestamp t = rs.getTimestamp(column);
    return t == null ? null : t.toInstant();
  }
}
