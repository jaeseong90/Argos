/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.items;

import io.argos.server.integrations.spi.ItemResult;
import io.argos.server.integrations.spi.snmp.DeviceDirectory;
import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.SnmpContext;
import io.argos.server.integrations.spi.snmp.SnmpException;
import io.argos.server.integrations.spi.snmp.SnmpItem;
import io.argos.server.integrations.spi.snmp.SnmpTable;
import io.argos.server.integrations.spi.snmp.SnmpValue;
import io.argos.server.ndm.NdmEntities;
import io.argos.server.ndm.NdmPrivacy;
import io.argos.server.ndm.inventory.InterfaceRecord;
import io.argos.server.ndm.inventory.NeighborRecord;
import io.argos.server.ndm.runner.DeviceRun;
import io.argos.server.ndm.runner.DeviceState;
import io.argos.server.storage.postgres.ndm.NdmInventoryRepository;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * {@code snmp_topology} (docs/24 sections 5.1, 9.1): LLDP and CDP neighbours. A neighbour whose
 * management address or system name is a polled device is matched; when its port is a monitored
 * interface of that device the two interface entities get {@code connected_to}. The remote port
 * description goes through the ifAlias privacy mode.
 */
public final class TopologyItem implements SnmpItem {

  /** The item id. */
  public static final String ID = "snmp_topology";

  /** Neighbours kept per device. */
  public static final int MAX_NEIGHBORS = 2048;

  private final NdmInventoryRepository inventory;
  private final DeviceDirectory directory;
  private final NdmEntities entities;
  private final NdmPrivacy privacy;
  private final Supplier<Map<String, UUID>> devicesBySysName;

  /**
   * The item.
   *
   * @param devicesBySysName lower-case sysName to device id of the polled devices
   */
  public TopologyItem(
      NdmInventoryRepository inventory,
      DeviceDirectory directory,
      NdmEntities entities,
      NdmPrivacy privacy,
      Supplier<Map<String, UUID>> devicesBySysName) {
    this.inventory = inventory;
    this.directory = directory;
    this.entities = entities;
    this.privacy = privacy;
    this.devicesBySysName = devicesBySysName;
  }

  @Override
  public String id() {
    return ID;
  }

  @Override
  public Duration defaultInterval() {
    return Duration.ofMinutes(15);
  }

  @Override
  public Duration minimumInterval() {
    return Duration.ofMinutes(5);
  }

  @Override
  public ItemResult collect(SnmpContext context) throws SnmpException {
    DeviceRun run = (DeviceRun) context;
    DeviceState s = run.state();
    NdmPrivacy.Mode mode = privacy.modes().ifAlias();
    List<NeighborRecord> found = new ArrayList<>();
    // LLDP: index timeMark.localPortNum.remIndex.
    SnmpTable lldp =
        run.session()
            .bulkTable(
                List.of(
                    Mib.LLDP_REM_CHASSIS_ID,
                    Mib.LLDP_REM_PORT_ID,
                    Mib.LLDP_REM_PORT_DESC,
                    Mib.LLDP_REM_SYS_NAME),
                MAX_NEIGHBORS * 4);
    Map<String, InetAddress> lldpAddress = lldpAddresses(run);
    Map<Long, String> localPortDesc = new HashMap<>();
    if (lldp.size() > 0) {
      for (SnmpTable.Row r :
          run.session().bulkTable(List.of(Mib.LLDP_LOC_PORT_DESC), 4096).rows()) {
        String d = InventoryItem.text(r.get(Mib.LLDP_LOC_PORT_DESC));
        if (r.index().size() == 1 && d != null) {
          localPortDesc.put(r.index().last(), d);
        }
      }
    }
    for (SnmpTable.Row r : lldp.rows()) {
      if (r.index().size() != 3 || found.size() >= MAX_NEIGHBORS) {
        continue;
      }
      long port = r.index().get(1);
      long ifIndex = localIfIndex(s, port, localPortDesc.get(port));
      String key = r.index().get(1) + "." + r.index().get(2);
      found.add(
          neighbor(
              "lldp",
              ifIndex,
              id(r.get(Mib.LLDP_REM_CHASSIS_ID)),
              id(r.get(Mib.LLDP_REM_PORT_ID)),
              InventoryItem.text(r.get(Mib.LLDP_REM_SYS_NAME)),
              NdmPrivacy.apply(mode, InventoryItem.text(r.get(Mib.LLDP_REM_PORT_DESC))),
              lldpAddress.get(key)));
    }
    // CDP: index ifIndex.deviceIndex.
    SnmpTable cdp =
        run.session()
            .bulkTable(
                List.of(Mib.CDP_CACHE_ADDRESS, Mib.CDP_CACHE_DEVICE_ID, Mib.CDP_CACHE_DEVICE_PORT),
                MAX_NEIGHBORS * 3);
    for (SnmpTable.Row r : cdp.rows()) {
      if (r.index().size() != 2 || found.size() >= MAX_NEIGHBORS) {
        continue;
      }
      String deviceId = InventoryItem.text(r.get(Mib.CDP_CACHE_DEVICE_ID));
      String port = InventoryItem.text(r.get(Mib.CDP_CACHE_DEVICE_PORT));
      if (deviceId == null || port == null) {
        continue;
      }
      found.add(
          neighbor(
              "cdp",
              r.index().get(0),
              deviceId,
              port,
              deviceId,
              null,
              ipv4(r.get(Mib.CDP_CACHE_ADDRESS))));
    }
    Instant now = run.clock().instant();
    inventory.upsertNeighbors(run.record().id(), found, now);
    int links = 0;
    for (NeighborRecord n : found) {
      if (n.matchedDeviceId() == null) {
        continue;
      }
      DeviceState.Interface local = s.byIndex(n.localIfIndex());
      if (local == null || local.record.entityId() == null) {
        continue;
      }
      Long remote = remoteInterface(n);
      if (remote != null) {
        entities.connected(local.record.entityId(), remote);
        links++;
      }
    }
    return ItemResult.ok(
        Map.of("neighbors", Integer.toString(found.size()), "links", Integer.toString(links)));
  }

  private NeighborRecord neighbor(
      String protocol,
      long ifIndex,
      String chassis,
      String port,
      @Nullable String sysName,
      @Nullable String portDesc,
      @Nullable InetAddress mgmt) {
    UUID matched = null;
    if (mgmt != null) {
      List<DeviceDirectory.DeviceRef> refs = directory.byManagementAddress(mgmt);
      if (refs.isEmpty()) {
        refs = directory.byInterfaceAddress(mgmt);
      }
      if (refs.size() == 1) {
        matched = refs.get(0).deviceId();
      }
    }
    if (matched == null && sysName != null) {
      matched = devicesBySysName.get().get(sysName.toLowerCase(java.util.Locale.ROOT));
    }
    return new NeighborRecord(
        protocol, ifIndex, chassis, port, sysName, portDesc, mgmt, matched, null);
  }

  private @Nullable Long remoteInterface(NeighborRecord n) {
    for (InterfaceRecord r : inventory.interfaces(n.matchedDeviceId())) {
      if (r.entityId() == null) {
        continue;
      }
      if (n.remotePortId().equals(r.ifName()) || n.remotePortId().equals(r.ifDescr())) {
        return r.entityId();
      }
    }
    return null;
  }

  /** LLDP local port number to ifIndex: by the port description, else the same number. */
  private static long localIfIndex(DeviceState s, long port, @Nullable String desc) {
    if (desc != null) {
      for (DeviceState.Interface i : s.interfaces()) {
        if (desc.equals(i.record.ifName()) || desc.equals(i.record.ifDescr())) {
          return i.record.ifIndex();
        }
      }
    }
    return port;
  }

  /** LLDP management addresses: key localPortNum.remIndex to the address (IPv4 or IPv6). */
  private static Map<String, InetAddress> lldpAddresses(DeviceRun run) throws SnmpException {
    Map<String, InetAddress> out = new HashMap<>();
    SnmpTable t = run.session().bulkTable(List.of(Mib.LLDP_REM_MAN_ADDR_IF_SUBTYPE), MAX_NEIGHBORS);
    for (SnmpTable.Row r : t.rows()) {
      Oid idx = r.index();
      // timeMark.localPort.remIndex.addrSubtype.addrLen.addr...
      if (idx.size() < 6) {
        continue;
      }
      int subtype = (int) idx.get(3);
      int len = (int) idx.get(4);
      boolean v4 = subtype == 1 && len == 4;
      boolean v6 = subtype == 2 && len == 16;
      if (!(v4 || v6) || idx.size() != 5 + len) {
        continue;
      }
      byte[] b = new byte[len];
      for (int i = 0; i < len; i++) {
        b[i] = (byte) idx.get(5 + i);
      }
      try {
        out.putIfAbsent(idx.get(1) + "." + idx.get(2), InetAddress.getByAddress(b));
      } catch (UnknownHostException e) {
        // skipped
      }
    }
    return out;
  }

  private static @Nullable InetAddress ipv4(@Nullable SnmpValue v) {
    if (v == null || v.isException() || v.length() != 4) {
      return null;
    }
    try {
      return InetAddress.getByAddress(v.bytes());
    } catch (UnknownHostException e) {
      return null;
    }
  }

  /** A chassis or port id: its text, else hex (MAC subtypes are binary). */
  private static String id(@Nullable SnmpValue v) {
    if (v == null || v.isException()) {
      return "";
    }
    String t = v.text();
    if (t != null && !t.isBlank()) {
      return t.strip();
    }
    return v.hex();
  }
}
