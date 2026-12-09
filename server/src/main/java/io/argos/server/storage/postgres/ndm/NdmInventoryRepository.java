/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.ndm;

import io.argos.server.ndm.inventory.HardwareRecord;
import io.argos.server.ndm.inventory.InterfaceRecord;
import io.argos.server.ndm.inventory.NeighborRecord;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Inventory of network devices (V035; ADR-0011 C-307): interfaces, interface addresses, hardware,
 * neighbours and dependencies. Collected strings arrive already masked per the privacy mode.
 */
@Repository
public class NdmInventoryRepository {

  static final int QUERY_TIMEOUT_SECONDS = 20;

  private static final String IF_COLUMNS =
      "device_id, basis, if_index, entity_id, if_name, if_descr, if_alias, if_type, mac, speed,"
          + " high_speed, custom_speed_in, custom_speed_out, counter_bits, monitored,"
          + " monitor_override, filter_reason, admin_status, oper_status, status, ever_up,"
          + " max_speed_30d, max_speed_at, expected_speed, last_change, critical_auto,"
          + " critical_override, metric_groups, first_seen, last_seen";

  /**
   * A dependency.
   *
   * @param childDeviceId the downstream device
   * @param parentDeviceId the upstream device
   * @param source {@code admin} or {@code lldp_suggested}
   */
  public record Dependency(UUID childDeviceId, UUID parentDeviceId, String source) {}

  /** A dependency refused by the cycle and depth trigger. */
  public static final class DependencyRefused extends RuntimeException {
    private static final long serialVersionUID = 1L;

    DependencyRefused() {
      super("dependency refused");
    }
  }

  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;

  public NdmInventoryRepository(DataSource dataSource) {
    this.jdbc = new JdbcTemplate(dataSource);
    this.jdbc.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
    this.tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
  }

  // --- interfaces ---

  /** The interfaces of a device in ifIndex order. */
  public List<InterfaceRecord> interfaces(UUID deviceId) {
    return jdbc.query(
        "SELECT " + IF_COLUMNS + " FROM argos.ndm_interfaces WHERE device_id = ? ORDER BY if_index",
        (rs, n) -> interfaceRow(rs),
        deviceId);
  }

  /**
   * The interfaces of the given devices in ifIndex order (the topology graph, docs/25 section 2:
   * one query for every device in scope).
   */
  public Map<UUID, List<InterfaceRecord>> interfacesOf(Collection<UUID> deviceIds) {
    Map<UUID, List<InterfaceRecord>> out = new HashMap<>();
    if (deviceIds.isEmpty()) {
      return out;
    }
    jdbc.query(
        "SELECT device_id AS owner, "
            + IF_COLUMNS
            + " FROM argos.ndm_interfaces WHERE device_id = ANY (?) ORDER BY device_id, if_index",
        (PreparedStatement ps) ->
            ps.setArray(1, ps.getConnection().createArrayOf("uuid", deviceIds.toArray())),
        (ResultSet rs) -> {
          out.computeIfAbsent(rs.getObject("owner", UUID.class), k -> new ArrayList<>())
              .add(interfaceRow(rs));
        });
    return out;
  }

  /** The interface of a NETWORK_INTERFACE entity. */
  public Optional<InterfaceRecord> interfaceByEntity(long entityId) {
    List<InterfaceRecord> r =
        jdbc.query(
            "SELECT " + IF_COLUMNS + " FROM argos.ndm_interfaces WHERE entity_id = ?",
            (rs, n) -> interfaceRow(rs),
            entityId);
    return r.isEmpty() ? Optional.empty() : Optional.of(r.get(0));
  }

  /**
   * Writes what an inventory found: inserts new interfaces, updates the collected columns of known
   * ones (operator overrides are kept) and deletes those no longer present.
   */
  public void replaceInterfaces(UUID deviceId, List<InterfaceRecord> found, Instant at) {
    tx.executeWithoutResult(
        s -> {
          List<String> keep = new ArrayList<>();
          for (InterfaceRecord r : found) {
            keep.add(r.basis());
          }
          jdbc.batchUpdate(
              "INSERT INTO argos.ndm_interfaces ("
                  + IF_COLUMNS
                  + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,"
                  + " ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (device_id, basis) DO UPDATE SET if_index ="
                  + " EXCLUDED.if_index, entity_id = EXCLUDED.entity_id, if_name = EXCLUDED.if_name,"
                  + " if_descr = EXCLUDED.if_descr, if_alias = EXCLUDED.if_alias, if_type ="
                  + " EXCLUDED.if_type, mac = EXCLUDED.mac, speed = EXCLUDED.speed, high_speed ="
                  + " EXCLUDED.high_speed, counter_bits = EXCLUDED.counter_bits, monitored ="
                  + " EXCLUDED.monitored, filter_reason = EXCLUDED.filter_reason, admin_status ="
                  + " EXCLUDED.admin_status, oper_status = EXCLUDED.oper_status, status ="
                  + " EXCLUDED.status, ever_up = argos.ndm_interfaces.ever_up OR EXCLUDED.ever_up,"
                  + " max_speed_30d = EXCLUDED.max_speed_30d, max_speed_at = EXCLUDED.max_speed_at,"
                  + " last_change = EXCLUDED.last_change, critical_auto = EXCLUDED.critical_auto,"
                  + " last_seen = EXCLUDED.last_seen",
              found,
              500,
              (ps, r) -> bindInterface(ps, r));
          if (keep.isEmpty()) {
            jdbc.update("DELETE FROM argos.ndm_interfaces WHERE device_id = ?", deviceId);
          } else {
            jdbc.update(
                "DELETE FROM argos.ndm_interfaces WHERE device_id = ? AND NOT (basis = ANY (?))",
                ps -> {
                  ps.setObject(1, deviceId);
                  ps.setArray(2, ps.getConnection().createArrayOf("varchar", keep.toArray()));
                });
          }
        });
  }

  /** Updates the state columns of interfaces after a state poll (status, ever up, last change). */
  public void updateStates(UUID deviceId, List<InterfaceRecord> states) {
    jdbc.batchUpdate(
        "UPDATE argos.ndm_interfaces SET admin_status = ?, oper_status = ?, status = ?, ever_up ="
            + " ever_up OR ?, last_change = ?, max_speed_30d = ?, max_speed_at = ? WHERE device_id"
            + " = ? AND basis = ?",
        states,
        500,
        (ps, r) -> {
          ps.setInt(1, r.adminStatus());
          ps.setInt(2, r.operStatus());
          ps.setString(3, r.status());
          ps.setBoolean(4, r.everUp());
          ps.setLong(5, r.lastChange());
          setLong(ps, 6, r.maxSpeed30d());
          ps.setTimestamp(7, r.maxSpeedAt() == null ? null : Timestamp.from(r.maxSpeedAt()));
          ps.setObject(8, deviceId);
          ps.setString(9, r.basis());
        });
  }

  /**
   * Stores the operator's overrides of one interface (null clears one).
   *
   * @return whether the interface exists
   */
  public boolean updateOverrides(
      UUID deviceId,
      String basis,
      @Nullable Boolean monitor,
      @Nullable Long speedIn,
      @Nullable Long speedOut,
      @Nullable Long expectedSpeed,
      @Nullable Boolean critical,
      @Nullable String metricGroups) {
    return jdbc.update(
            "UPDATE argos.ndm_interfaces SET monitor_override = ?, custom_speed_in = ?,"
                + " custom_speed_out = ?, expected_speed = ?, critical_override = ?, metric_groups"
                + " = ? WHERE device_id = ? AND basis = ?",
            monitor,
            speedIn,
            speedOut,
            expectedSpeed,
            critical,
            metricGroups,
            deviceId,
            basis)
        > 0;
  }

  // --- interface addresses ---

  /** Replaces the device's interface addresses (IP-MIB). */
  public void replaceAddresses(UUID deviceId, Map<InetAddress, Long> addresses, Instant at) {
    tx.executeWithoutResult(
        s -> {
          jdbc.update("DELETE FROM argos.ndm_ip_addresses WHERE device_id = ?", deviceId);
          List<Map.Entry<InetAddress, Long>> rows = new ArrayList<>(addresses.entrySet());
          jdbc.batchUpdate(
              "INSERT INTO argos.ndm_ip_addresses (device_id, address, if_index, last_seen) VALUES"
                  + " (?, ?::inet, ?, ?) ON CONFLICT DO NOTHING",
              rows,
              500,
              (ps, e) -> {
                ps.setObject(1, deviceId);
                ps.setString(2, e.getKey().getHostAddress());
                setLong(ps, 3, e.getValue());
                ps.setTimestamp(4, Timestamp.from(at));
              });
        });
  }

  /** Every interface address of every device: address to device. */
  public List<Map.Entry<InetAddress, UUID>> allAddresses() {
    return jdbc.query(
        "SELECT host(address) AS a, device_id FROM argos.ndm_ip_addresses",
        (rs, n) -> Map.entry(address(rs.getString("a")), rs.getObject("device_id", UUID.class)));
  }

  /** The interface addresses of one device: address to ifIndex (or null). */
  public List<Map.Entry<InetAddress, Long>> addresses(UUID deviceId) {
    return jdbc.query(
        "SELECT host(address) AS a, if_index FROM argos.ndm_ip_addresses WHERE device_id = ?",
        (rs, n) -> {
          long i = rs.getLong("if_index");
          return Map.entry(address(rs.getString("a")), rs.wasNull() ? -1L : i);
        },
        deviceId);
  }

  // --- hardware ---

  /** The hardware of a device in index order. */
  public List<HardwareRecord> hardware(UUID deviceId) {
    return jdbc.query(
        "SELECT ent_index, class, name, descr, model, serial, firmware, software, hardware_rev,"
            + " parent_index, fru FROM argos.ndm_hardware WHERE device_id = ? ORDER BY ent_index",
        (rs, n) -> {
          boolean fru = rs.getBoolean("fru");
          Boolean f = rs.wasNull() ? null : fru;
          return new HardwareRecord(
              rs.getLong("ent_index"),
              rs.getInt("class"),
              rs.getString("name"),
              rs.getString("descr"),
              rs.getString("model"),
              rs.getString("serial"),
              rs.getString("firmware"),
              rs.getString("software"),
              rs.getString("hardware_rev"),
              rs.getLong("parent_index"),
              f);
        },
        deviceId);
  }

  /** Replaces the hardware of a device. */
  public void replaceHardware(UUID deviceId, List<HardwareRecord> rows, Instant at) {
    tx.executeWithoutResult(
        s -> {
          jdbc.update("DELETE FROM argos.ndm_hardware WHERE device_id = ?", deviceId);
          jdbc.batchUpdate(
              "INSERT INTO argos.ndm_hardware (device_id, ent_index, class, name, descr, model,"
                  + " serial, firmware, software, hardware_rev, parent_index, fru, last_seen) VALUES"
                  + " (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
              rows,
              500,
              (ps, h) -> {
                ps.setObject(1, deviceId);
                ps.setLong(2, h.entIndex());
                ps.setInt(3, h.entClass());
                ps.setString(4, cut(h.name()));
                ps.setString(5, cut(h.descr()));
                ps.setString(6, cut(h.model()));
                ps.setString(7, cut(h.serial()));
                ps.setString(8, cut(h.firmware()));
                ps.setString(9, cut(h.software()));
                ps.setString(10, cut(h.hardwareRev()));
                ps.setLong(11, h.parentIndex());
                if (h.fru() == null) {
                  ps.setNull(12, Types.BOOLEAN);
                } else {
                  ps.setBoolean(12, h.fru());
                }
                ps.setTimestamp(13, Timestamp.from(at));
              });
        });
  }

  // --- neighbours ---

  /** The neighbours of a device. */
  public List<NeighborRecord> neighbors(UUID deviceId) {
    return jdbc.query(
        "SELECT protocol, local_if_index, remote_chassis_id, remote_port_id, remote_sys_name,"
            + " remote_port_desc, host(remote_mgmt_addr) AS mgmt, matched_device_id, last_seen FROM"
            + " argos.ndm_neighbors WHERE device_id = ? ORDER BY local_if_index, protocol",
        (rs, n) -> {
          String mgmt = rs.getString("mgmt");
          return new NeighborRecord(
              rs.getString("protocol"),
              rs.getLong("local_if_index"),
              rs.getString("remote_chassis_id"),
              rs.getString("remote_port_id"),
              rs.getString("remote_sys_name"),
              rs.getString("remote_port_desc"),
              mgmt == null ? null : address(mgmt),
              rs.getObject("matched_device_id", UUID.class),
              rs.getTimestamp("last_seen").toInstant());
        },
        deviceId);
  }

  /**
   * The neighbours of the given devices (the topology graph, docs/25 section 2), by observing
   * device.
   */
  public Map<UUID, List<NeighborRecord>> neighborsOf(Collection<UUID> deviceIds) {
    Map<UUID, List<NeighborRecord>> out = new HashMap<>();
    if (deviceIds.isEmpty()) {
      return out;
    }
    jdbc.query(
        "SELECT device_id, protocol, local_if_index, remote_chassis_id, remote_port_id,"
            + " remote_sys_name, remote_port_desc, host(remote_mgmt_addr) AS mgmt,"
            + " matched_device_id, last_seen FROM argos.ndm_neighbors WHERE device_id = ANY (?)"
            + " ORDER BY device_id, local_if_index, protocol, remote_chassis_id, remote_port_id",
        (PreparedStatement ps) ->
            ps.setArray(1, ps.getConnection().createArrayOf("uuid", deviceIds.toArray())),
        (ResultSet rs) -> {
          String mgmt = rs.getString("mgmt");
          out.computeIfAbsent(rs.getObject("device_id", UUID.class), k -> new ArrayList<>())
              .add(
                  new NeighborRecord(
                      rs.getString("protocol"),
                      rs.getLong("local_if_index"),
                      rs.getString("remote_chassis_id"),
                      rs.getString("remote_port_id"),
                      rs.getString("remote_sys_name"),
                      rs.getString("remote_port_desc"),
                      mgmt == null ? null : address(mgmt),
                      rs.getObject("matched_device_id", UUID.class),
                      rs.getTimestamp("last_seen").toInstant()));
        });
    return out;
  }

  /**
   * Upserts what a topology poll found and deletes neighbours not seen for 30 days (docs/24 section
   * 9.5).
   */
  public void upsertNeighbors(UUID deviceId, List<NeighborRecord> found, Instant at) {
    tx.executeWithoutResult(
        s -> {
          jdbc.batchUpdate(
              "INSERT INTO argos.ndm_neighbors (device_id, protocol, local_if_index,"
                  + " remote_chassis_id, remote_port_id, remote_sys_name, remote_port_desc,"
                  + " remote_mgmt_addr, matched_device_id, first_seen, last_seen) VALUES (?, ?, ?,"
                  + " ?, ?, ?, ?, ?::inet, ?, ?, ?) ON CONFLICT (device_id, protocol,"
                  + " local_if_index, remote_chassis_id, remote_port_id) DO UPDATE SET"
                  + " remote_sys_name = EXCLUDED.remote_sys_name, remote_port_desc ="
                  + " EXCLUDED.remote_port_desc, remote_mgmt_addr = EXCLUDED.remote_mgmt_addr,"
                  + " matched_device_id = EXCLUDED.matched_device_id, last_seen ="
                  + " EXCLUDED.last_seen",
              found,
              500,
              (ps, r) -> {
                ps.setObject(1, deviceId);
                ps.setString(2, r.protocol());
                ps.setLong(3, r.localIfIndex());
                ps.setString(4, cut(r.remoteChassisId()));
                ps.setString(5, cut(r.remotePortId()));
                ps.setString(6, cut(r.remoteSysName()));
                ps.setString(7, cut(r.remotePortDesc()));
                ps.setString(
                    8,
                    r.remoteMgmtAddress() == null ? null : r.remoteMgmtAddress().getHostAddress());
                ps.setObject(9, r.matchedDeviceId());
                ps.setTimestamp(10, Timestamp.from(at));
                ps.setTimestamp(11, Timestamp.from(at));
              });
          jdbc.update(
              "DELETE FROM argos.ndm_neighbors WHERE device_id = ? AND last_seen < ?",
              deviceId,
              Timestamp.from(at.minus(java.time.Duration.ofDays(30))));
        });
  }

  // --- dependencies ---

  /** Dependencies where the device is the child or the parent. */
  public List<Dependency> dependencies(UUID deviceId) {
    return jdbc.query(
        "SELECT child_device_id, parent_device_id, source FROM argos.ndm_dependencies WHERE"
            + " child_device_id = ? OR parent_device_id = ? ORDER BY source, parent_device_id",
        (rs, n) ->
            new Dependency(
                rs.getObject("child_device_id", UUID.class),
                rs.getObject("parent_device_id", UUID.class),
                rs.getString("source")),
        deviceId,
        deviceId);
  }

  /** Every administrator dependency (topology inhibition, entity relations). */
  public List<Dependency> adminDependencies() {
    return jdbc.query(
        "SELECT child_device_id, parent_device_id, source FROM argos.ndm_dependencies WHERE source"
            + " = 'admin'",
        (rs, n) ->
            new Dependency(
                rs.getObject("child_device_id", UUID.class),
                rs.getObject("parent_device_id", UUID.class),
                rs.getString("source")));
  }

  /**
   * Replaces the administrator parents of a device.
   *
   * @throws DependencyRefused for a cycle or a chain deeper than 8
   */
  public void replaceParents(UUID childId, List<UUID> parents, @Nullable UUID userId) {
    try {
      tx.executeWithoutResult(
          s -> {
            jdbc.update(
                "DELETE FROM argos.ndm_dependencies WHERE child_device_id = ? AND source ="
                    + " 'admin'",
                childId);
            for (UUID p : parents) {
              jdbc.update(
                  "INSERT INTO argos.ndm_dependencies (child_device_id, parent_device_id, source,"
                      + " created_by) VALUES (?, ?, 'admin', ?) ON CONFLICT (child_device_id,"
                      + " parent_device_id) DO UPDATE SET source = 'admin', created_by ="
                      + " EXCLUDED.created_by",
                  childId,
                  p,
                  userId);
            }
          });
    } catch (org.springframework.dao.DataIntegrityViolationException e) {
      throw new DependencyRefused();
    }
  }

  // --- helpers ---

  private static void bindInterface(PreparedStatement ps, InterfaceRecord r) throws SQLException {
    ps.setObject(1, r.deviceId());
    ps.setString(2, r.basis());
    ps.setLong(3, r.ifIndex());
    setLong(ps, 4, r.entityId());
    ps.setString(5, cut(r.ifName()));
    ps.setString(6, cut(r.ifDescr()));
    ps.setString(7, cut(r.ifAlias()));
    ps.setInt(8, r.ifType());
    ps.setString(9, r.mac());
    ps.setLong(10, r.speed());
    ps.setLong(11, r.highSpeed());
    setLong(ps, 12, r.customSpeedIn());
    setLong(ps, 13, r.customSpeedOut());
    ps.setObject(
        14,
        r.counterBits() == 32 || r.counterBits() == 64 ? r.counterBits() : null,
        Types.SMALLINT);
    ps.setBoolean(15, r.monitored());
    setBool(ps, 16, r.monitorOverride());
    ps.setString(17, r.filterReason());
    ps.setInt(18, r.adminStatus());
    ps.setInt(19, r.operStatus());
    ps.setString(20, r.status());
    ps.setBoolean(21, r.everUp());
    setLong(ps, 22, r.maxSpeed30d());
    ps.setTimestamp(23, r.maxSpeedAt() == null ? null : Timestamp.from(r.maxSpeedAt()));
    setLong(ps, 24, r.expectedSpeed());
    ps.setLong(25, r.lastChange());
    ps.setBoolean(26, r.criticalAuto());
    setBool(ps, 27, r.criticalOverride());
    ps.setString(28, r.metricGroups());
    ps.setTimestamp(29, Timestamp.from(r.firstSeen()));
    ps.setTimestamp(30, Timestamp.from(r.lastSeen()));
  }

  private static InterfaceRecord interfaceRow(ResultSet rs) throws SQLException {
    long entity = rs.getLong("entity_id");
    Long entityId = rs.wasNull() ? null : entity;
    Timestamp maxAt = rs.getTimestamp("max_speed_at");
    return new InterfaceRecord(
        rs.getObject("device_id", UUID.class),
        rs.getString("basis"),
        rs.getLong("if_index"),
        entityId,
        rs.getString("if_name"),
        rs.getString("if_descr"),
        rs.getString("if_alias"),
        rs.getInt("if_type"),
        rs.getString("mac"),
        longOr(rs, "speed", -1),
        longOr(rs, "high_speed", -1),
        nullableLong(rs, "custom_speed_in"),
        nullableLong(rs, "custom_speed_out"),
        rs.getInt("counter_bits"),
        rs.getBoolean("monitored"),
        nullableBool(rs, "monitor_override"),
        rs.getString("filter_reason"),
        rs.getInt("admin_status"),
        rs.getInt("oper_status"),
        rs.getString("status") == null ? "unknown" : rs.getString("status"),
        rs.getBoolean("ever_up"),
        nullableLong(rs, "max_speed_30d"),
        maxAt == null ? null : maxAt.toInstant(),
        nullableLong(rs, "expected_speed"),
        longOr(rs, "last_change", -1),
        rs.getBoolean("critical_auto"),
        nullableBool(rs, "critical_override"),
        rs.getString("metric_groups"),
        rs.getTimestamp("first_seen").toInstant(),
        rs.getTimestamp("last_seen").toInstant());
  }

  private static long longOr(ResultSet rs, String c, long dflt) throws SQLException {
    long v = rs.getLong(c);
    return rs.wasNull() ? dflt : v;
  }

  private static @Nullable Long nullableLong(ResultSet rs, String c) throws SQLException {
    long v = rs.getLong(c);
    return rs.wasNull() ? null : v;
  }

  private static @Nullable Boolean nullableBool(ResultSet rs, String c) throws SQLException {
    boolean v = rs.getBoolean(c);
    return rs.wasNull() ? null : v;
  }

  private static void setLong(PreparedStatement ps, int i, @Nullable Long v) throws SQLException {
    if (v == null) {
      ps.setNull(i, Types.BIGINT);
    } else {
      ps.setLong(i, v);
    }
  }

  private static void setBool(PreparedStatement ps, int i, @Nullable Boolean v)
      throws SQLException {
    if (v == null) {
      ps.setNull(i, Types.BOOLEAN);
    } else {
      ps.setBoolean(i, v);
    }
  }

  private static @Nullable String cut(@Nullable String s) {
    return s == null || s.length() <= 255 ? s : s.substring(0, 255);
  }

  private static InetAddress address(String literal) {
    try {
      return InetAddress.getByName(literal);
    } catch (UnknownHostException e) {
      throw new IllegalStateException("invalid stored address", e);
    }
  }
}
