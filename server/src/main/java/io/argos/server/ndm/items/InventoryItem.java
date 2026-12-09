/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.items;

import io.argos.server.integrations.spi.ItemResult;
import io.argos.server.integrations.spi.snmp.NdmEvent;
import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.SnmpContext;
import io.argos.server.integrations.spi.snmp.SnmpException;
import io.argos.server.integrations.spi.snmp.SnmpItem;
import io.argos.server.integrations.spi.snmp.SnmpSession;
import io.argos.server.integrations.spi.snmp.SnmpTable;
import io.argos.server.integrations.spi.snmp.SnmpValue;
import io.argos.server.integrations.spi.snmp.VarBind;
import io.argos.server.ndm.NdmEntities;
import io.argos.server.ndm.NdmPrivacy;
import io.argos.server.ndm.device.NdmDevice;
import io.argos.server.ndm.inventory.HardwareRecord;
import io.argos.server.ndm.inventory.InterfaceRecord;
import io.argos.server.ndm.inventory.NeighborRecord;
import io.argos.server.ndm.metrics.InterfaceStatus;
import io.argos.server.ndm.metrics.LinkRules;
import io.argos.server.ndm.profile.ProfileCatalog;
import io.argos.server.ndm.profile.ProfileEvaluator;
import io.argos.server.ndm.profile.ResolvedProfile;
import io.argos.server.ndm.profile.VendorTable;
import io.argos.server.ndm.runner.DeviceRun;
import io.argos.server.ndm.runner.DeviceState;
import io.argos.server.storage.postgres.ndm.NdmDeviceRepository;
import io.argos.server.storage.postgres.ndm.NdmInventoryRepository;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * {@code snmp_inventory} (docs/24 sections 4.2, 5.6, 5.8, 9.4): the system group, profile
 * selection, profile metadata, the interface list with selection and identity, interface addresses
 * (IP-MIB) and the physical entities (ENTITY-MIB). Writes the inventory to PostgreSQL and registers
 * the monitored interfaces as entities. Collected strings go through the privacy modes before they
 * are stored.
 */
public final class InventoryItem implements SnmpItem {

  /** The item id. */
  public static final String ID = "snmp_inventory";

  /** Physical entities kept per device. */
  public static final int MAX_HARDWARE = 2000;

  /** Interfaces read per device at most. */
  public static final int MAX_INTERFACES = 16_384;

  private static final List<Oid> IF_COLUMNS =
      List.of(
          Mib.IF_DESCR,
          Mib.IF_TYPE,
          Mib.IF_SPEED,
          Mib.IF_PHYS_ADDRESS,
          Mib.IF_ADMIN_STATUS,
          Mib.IF_OPER_STATUS,
          Mib.IF_LAST_CHANGE,
          Mib.IF_NAME,
          Mib.IF_HIGH_SPEED,
          Mib.IF_ALIAS);

  private static final List<Oid> ENT_COLUMNS =
      List.of(
          Mib.ENT_DESCR,
          Mib.ENT_CONTAINED_IN,
          Mib.ENT_CLASS,
          Mib.ENT_NAME,
          Mib.ENT_HARDWARE_REV,
          Mib.ENT_FIRMWARE_REV,
          Mib.ENT_SOFTWARE_REV,
          Mib.ENT_SERIAL,
          Mib.ENT_MODEL,
          Mib.ENT_IS_FRU);

  private final NdmDeviceRepository devices;
  private final NdmInventoryRepository inventory;
  private final NdmEntities entities;
  private final NdmPrivacy privacy;
  private final Supplier<ProfileCatalog> catalog;
  private final Supplier<VendorTable> vendors;
  private final Supplier<Set<java.util.UUID>> polledDevices;

  /**
   * The item.
   *
   * @param polledDevices the ids of the polled devices (critical uplinks: a neighbour that is one)
   */
  public InventoryItem(
      NdmDeviceRepository devices,
      NdmInventoryRepository inventory,
      NdmEntities entities,
      NdmPrivacy privacy,
      Supplier<ProfileCatalog> catalog,
      Supplier<VendorTable> vendors,
      Supplier<Set<java.util.UUID>> polledDevices) {
    this.devices = devices;
    this.inventory = inventory;
    this.entities = entities;
    this.privacy = privacy;
    this.catalog = catalog;
    this.vendors = vendors;
    this.polledDevices = polledDevices;
  }

  @Override
  public String id() {
    return ID;
  }

  @Override
  public Duration defaultInterval() {
    return Duration.ofHours(1);
  }

  @Override
  public Duration minimumInterval() {
    return Duration.ofMinutes(5);
  }

  /** The interface tables need room for 1,024 monitored interfaces (docs/24 section 5.3). */
  @Override
  public int varBindCap() {
    return SnmpSession.HARD_VARBIND_CAP;
  }

  @Override
  public boolean optional() {
    return false;
  }

  @Override
  public ItemResult collect(SnmpContext context) throws SnmpException {
    DeviceRun run = (DeviceRun) context;
    SnmpSession session = run.session();
    NdmDevice d = run.record();
    DeviceState state = run.state();
    Instant now = run.clock().instant();
    NdmPrivacy.Modes modes = privacy.modes();
    List<VarBind> sys =
        session.get(
            List.of(
                Mib.SYS_DESCR,
                Mib.SYS_OBJECT_ID,
                Mib.SYS_NAME,
                Mib.SYS_CONTACT,
                Mib.SYS_LOCATION,
                Mib.IF_NUMBER,
                Mib.IF_TABLE_LAST_CHANGE,
                Mib.ENT_LAST_CHANGE));
    String descr = text(sys.get(0).value());
    Oid sysObjectId = sys.get(1).value().oidValue();
    String sysName = text(sys.get(2).value());
    String contact = NdmPrivacy.apply(modes.sysContact(), text(sys.get(3).value()));
    String location = NdmPrivacy.apply(modes.sysLocation(), text(sys.get(4).value()));
    state.ifNumber = number(sys.get(5).value());
    state.ifTableLastChange = number(sys.get(6).value());
    state.entLastChange = number(sys.get(7).value());
    if (sysObjectId != null) {
      state.sysObjectId = sysObjectId.toString();
    }
    // Profile (docs/24 section 4.2).
    ProfileCatalog.Selection sel = catalog.get().select(d.profilePin(), sysObjectId, descr);
    ResolvedProfile profile = sel.profile();
    if (d.profileName() != null && !d.profileName().equals(profile.name())) {
      run.ndm()
          .event(
              new NdmEvent(
                  now,
                  d.entityId(),
                  0,
                  NdmEvent.Type.PROFILE_CHANGED,
                  d.profileName(),
                  profile.name(),
                  null));
    }
    run.selectProfile(profile);
    Map<String, String> meta = ProfileEvaluator.metadata(profile, session);
    String vendor = profile.vendor();
    if (meta.containsKey("vendor")) {
      vendor = meta.get("vendor");
    }
    if (vendor == null) {
      vendor = vendors.get().vendorOf(sysObjectId).map(VendorTable.Vendor::key).orElse(null);
    }
    // Interfaces. The 64-bit probe reads one varbind and goes first, so a large interface table
    // cannot leave it nothing.
    int counterBits = session.walk(Mib.IF_HC_IN_OCTETS, 1).isEmpty() ? 32 : 64;
    int limit = Math.min(MAX_INTERFACES * IF_COLUMNS.size(), SnmpSession.HARD_VARBIND_CAP);
    SnmpTable ifTable = session.bulkTable(IF_COLUMNS, limit);
    // A table cut by the varbind cap or the budget does not list every interface, and the reads
    // after it get what is left of the cap (often nothing): the stored interfaces, addresses and
    // hardware are kept rather than removed (their entities and history stay), and the run is a
    // WARNING (docs/24 section 5.3).
    boolean cut = ifTable.truncated();
    Addresses read = addresses(session);
    Map<InetAddress, Long> addresses = read.byAddress();
    Set<Long> ifWithIp = new HashSet<>(addresses.values());
    List<InterfaceRecord> previous = inventory.interfaces(d.id());
    boolean keepInterfaces = cut && !previous.isEmpty();
    Map<Long, InterfaceRecord> prevByIndex = new HashMap<>();
    Map<Long, String> prevBasis = new HashMap<>();
    Map<String, InterfaceRecord> prevByBasis = new HashMap<>();
    for (InterfaceRecord r : previous) {
      prevByIndex.put(r.ifIndex(), r);
      prevBasis.put(r.ifIndex(), r.basis());
      prevByBasis.put(r.basis(), r);
    }
    Set<Long> uplinks = uplinkIndexes(d);
    List<InterfaceSelection.Candidate> candidates = new ArrayList<>();
    for (SnmpTable.Row row : ifTable.rows()) {
      if (row.index().size() != 1) {
        continue;
      }
      long idx = row.index().last();
      InterfaceRecord prev = prevByIndex.get(idx);
      int type = (int) number(row.get(Mib.IF_TYPE));
      boolean critical =
          (prev != null && prev.criticalOverride() != null)
              ? prev.criticalOverride()
              : LinkRules.criticalAuto(type, ifWithIp.contains(idx), uplinks.contains(idx));
      int oper = (int) number(row.get(Mib.IF_OPER_STATUS));
      candidates.add(
          new InterfaceSelection.Candidate(
              idx,
              text(row.get(Mib.IF_NAME)),
              text(row.get(Mib.IF_DESCR)),
              text(row.get(Mib.IF_ALIAS)),
              type,
              (int) number(row.get(Mib.IF_ADMIN_STATUS)),
              oper,
              (prev != null && prev.everUp()) || oper == InterfaceStatus.OPER_UP,
              prev == null ? null : prev.monitorOverride(),
              critical));
    }
    Map<Long, String> bases = InterfaceSelection.bases(candidates, prevBasis);
    List<InterfaceSelection.Candidate> monitored = new ArrayList<>();
    Map<Long, String> reasons = new HashMap<>();
    for (InterfaceSelection.Candidate c : candidates) {
      String why = InterfaceSelection.filterReason(c, d.interfaceRules());
      if (why == null) {
        monitored.add(c);
      } else {
        reasons.put(c.ifIndex(), why);
      }
    }
    for (Long over : InterfaceSelection.overCap(monitored, InterfaceSelection.DEFAULT_CAP)) {
      reasons.put(over, "cap");
    }
    List<InterfaceRecord> records = new ArrayList<>();
    int monitoredCount = 0;
    for (InterfaceSelection.Candidate c : candidates) {
      SnmpTable.Row row = ifTable.row(Oid.of((int) c.ifIndex()));
      String basis = bases.get(c.ifIndex());
      InterfaceRecord prev = prevByBasis.get(basis);
      boolean isMonitored = !reasons.containsKey(c.ifIndex());
      long speed = row == null ? -1 : number(row.get(Mib.IF_SPEED));
      long high = row == null ? -1 : number(row.get(Mib.IF_HIGH_SPEED));
      long current =
          high > 0 ? high * 1_000_000L : speed > 0 && speed < 4_294_967_295L ? speed : -1;
      Long max = prev == null ? null : prev.maxSpeed30d();
      Instant maxAt = prev == null ? null : prev.maxSpeedAt();
      if (maxAt != null && maxAt.isBefore(now.minus(Duration.ofDays(30)))) {
        max = null;
        maxAt = null;
      }
      if (c.oper() == InterfaceStatus.OPER_UP && current > 0 && (max == null || current > max)) {
        max = current;
        maxAt = now;
      }
      InterfaceRecord r =
          new InterfaceRecord(
              d.id(),
              basis,
              c.ifIndex(),
              isMonitored ? NdmEntities.interfaceId(d.identityKey(), basis) : null,
              c.name(),
              c.descr(),
              NdmPrivacy.apply(modes.ifAlias(), c.alias()),
              c.type(),
              row == null ? null : mac(row.get(Mib.IF_PHYS_ADDRESS)),
              speed,
              high,
              prev == null ? null : prev.customSpeedIn(),
              prev == null ? null : prev.customSpeedOut(),
              counterBits,
              isMonitored,
              prev == null ? null : prev.monitorOverride(),
              reasons.get(c.ifIndex()),
              c.admin(),
              c.oper(),
              InterfaceStatus.of(c.admin(), c.oper()).key(),
              c.everUp(),
              max,
              maxAt,
              prev == null ? null : prev.expectedSpeed(),
              row == null ? -1 : number(row.get(Mib.IF_LAST_CHANGE)),
              LinkRules.criticalAuto(
                  c.type(), ifWithIp.contains(c.ifIndex()), uplinks.contains(c.ifIndex())),
              prev == null ? null : prev.criticalOverride(),
              prev == null ? null : prev.metricGroups(),
              prev == null ? now : prev.firstSeen(),
              now);
      records.add(r);
      if (isMonitored) {
        monitoredCount++;
      }
    }
    // Hardware.
    SnmpTable ent = session.bulkTable(ENT_COLUMNS, MAX_HARDWARE * ENT_COLUMNS.size());
    List<HardwareRecord> hardware = new ArrayList<>();
    for (SnmpTable.Row row : ent.rows()) {
      if (hardware.size() >= MAX_HARDWARE || row.index().size() != 1) {
        break;
      }
      long fru = number(row.get(Mib.ENT_IS_FRU));
      hardware.add(
          new HardwareRecord(
              row.index().last(),
              (int) number(row.get(Mib.ENT_CLASS)),
              text(row.get(Mib.ENT_NAME)),
              text(row.get(Mib.ENT_DESCR)),
              text(row.get(Mib.ENT_MODEL)),
              text(row.get(Mib.ENT_SERIAL)),
              text(row.get(Mib.ENT_FIRMWARE_REV)),
              text(row.get(Mib.ENT_SOFTWARE_REV)),
              text(row.get(Mib.ENT_HARDWARE_REV)),
              Math.max(0, number(row.get(Mib.ENT_CONTAINED_IN))),
              fru == 1 ? Boolean.TRUE : fru == 2 ? Boolean.FALSE : null));
    }
    String model = meta.get("model");
    if (model == null && cut && ent.truncated()) {
      model = d.inventory().model();
    }
    if (model == null) {
      for (HardwareRecord h : hardware) {
        if (h.entClass() == 3 && h.model() != null && !h.model().isBlank()) {
          model = h.model();
          break;
        }
      }
    }
    String serial = meta.get("serial");
    if (serial == null && cut && ent.truncated()) {
      serial = d.inventory().serial();
    }
    if (serial == null) {
      for (HardwareRecord h : hardware) {
        if (h.entClass() == 3 && h.serial() != null && !h.serial().isBlank()) {
          serial = h.serial();
          break;
        }
      }
    }
    NdmDevice.Inventory inv =
        new NdmDevice.Inventory(
            sysObjectId == null ? null : sysObjectId.toString(),
            sysName,
            descr,
            contact,
            location,
            vendor,
            model,
            meta.get("os_version"),
            serial);
    // Store.
    devices.updateInventory(d.id(), inv, profile.name(), profile.version(), counterBits, now);
    if (keepInterfaces) {
      records = previous;
      monitoredCount = (int) previous.stream().filter(InterfaceRecord::monitored).count();
    } else {
      inventory.replaceInterfaces(d.id(), records, now);
    }
    if (!cut || !read.truncated()) {
      inventory.replaceAddresses(d.id(), addresses, now);
    }
    if (!cut || !ent.truncated()) {
      inventory.replaceHardware(d.id(), hardware, now);
    }
    NdmDevice refreshed = withInventory(d, inv);
    String type = profile.type() == null ? null : profile.type().key();
    entities.device(refreshed, type);
    for (InterfaceRecord r : records) {
      if (r.monitored()) {
        entities.interfaceEntity(refreshed, r);
      }
    }
    if (!keepInterfaces && !previous.isEmpty() && (previous.size() != records.size())) {
      run.ndm()
          .event(
              new NdmEvent(
                  now,
                  d.entityId(),
                  0,
                  NdmEvent.Type.INVENTORY_CHANGED,
                  Integer.toString(previous.size()),
                  Integer.toString(records.size()),
                  "interfaces"));
    }
    state.replaceInterfaces(records);
    state.statesKnown = true;
    Map<String, String> facts = new LinkedHashMap<>();
    facts.put("profile", profile.name());
    facts.put("profile_reason", sel.reason());
    facts.put("interfaces", Integer.toString(records.size()));
    facts.put("monitored_interfaces", Integer.toString(monitoredCount));
    facts.put("hardware", Integer.toString(hardware.size()));
    facts.put("counter_bits", Integer.toString(counterBits));
    if (cut) {
      facts.put("interfaces_kept", Boolean.toString(keepInterfaces));
      facts.put("addresses_kept", Boolean.toString(read.truncated()));
      facts.put("hardware_kept", Boolean.toString(ent.truncated()));
      return ItemResult.warning(
          "poll_varbind_cap",
          keepInterfaces
              ? "The interface table was larger than the varbind cap of one poll; the stored"
                  + " interfaces were kept."
              : "The interface table was larger than the varbind cap of one poll; only the"
                  + " interfaces read are listed.",
          null,
          facts);
    }
    if (sel.warning() != null) {
      return ItemResult.warning("profile_tie", sel.warning(), null, facts);
    }
    if (monitored.size() > InterfaceSelection.DEFAULT_CAP) {
      return ItemResult.warning(
          "interface_cap",
          "More interfaces match than the monitoring cap; critical interfaces were kept first.",
          null,
          facts);
    }
    return ItemResult.ok(facts);
  }

  /** The interfaces whose neighbour is a polled device (uplinks), from the stored neighbours. */
  private Set<Long> uplinkIndexes(NdmDevice d) {
    Set<Long> out = new HashSet<>();
    Set<java.util.UUID> polled = polledDevices.get();
    for (NeighborRecord n : inventory.neighbors(d.id())) {
      if (n.matchedDeviceId() != null && polled.contains(n.matchedDeviceId())) {
        out.add(n.localIfIndex());
      }
    }
    return out;
  }

  /** The addresses read and whether a read was cut (by its limit, the varbind cap or budget). */
  record Addresses(Map<InetAddress, Long> byAddress, boolean truncated) {}

  /** Interface addresses from IP-MIB (ipAddressTable, else ipAddrTable). */
  static Addresses addresses(SnmpSession session) throws SnmpException {
    Map<InetAddress, Long> out = new LinkedHashMap<>();
    SnmpTable v6 = session.bulkTable(List.of(Mib.IP_ADDRESS_IF_INDEX), 4096);
    boolean truncated = v6.truncated();
    for (SnmpTable.Row r : v6.rows()) {
      Oid idx = r.index();
      // type (1 ipv4, 2 ipv6), length, bytes
      if (idx.size() < 3) {
        continue;
      }
      int len = (int) idx.get(1);
      if ((len != 4 && len != 16) || idx.size() != 2 + len) {
        continue;
      }
      byte[] b = new byte[len];
      for (int i = 0; i < len; i++) {
        b[i] = (byte) idx.get(2 + i);
      }
      put(out, b, number(r.get(Mib.IP_ADDRESS_IF_INDEX)));
    }
    if (out.isEmpty()) {
      SnmpTable v4 = session.bulkTable(List.of(Mib.IP_AD_ENT_IF_INDEX), 4096);
      truncated |= v4.truncated();
      for (SnmpTable.Row r : v4.rows()) {
        Oid idx = r.index();
        if (idx.size() != 4) {
          continue;
        }
        byte[] b = {(byte) idx.get(0), (byte) idx.get(1), (byte) idx.get(2), (byte) idx.get(3)};
        put(out, b, number(r.get(Mib.IP_AD_ENT_IF_INDEX)));
      }
    }
    return new Addresses(out, truncated);
  }

  private static void put(Map<InetAddress, Long> out, byte[] b, long ifIndex) {
    try {
      InetAddress a = InetAddress.getByAddress(b);
      if (!a.isLoopbackAddress() && !a.isAnyLocalAddress() && out.size() < 4096) {
        out.put(a, ifIndex);
      }
    } catch (UnknownHostException e) {
      // a malformed index: skipped
    }
  }

  private static NdmDevice withInventory(NdmDevice d, NdmDevice.Inventory inv) {
    return new NdmDevice(
        d.id(),
        d.entityId(),
        d.identityKey(),
        d.namespace(),
        d.address(),
        d.port(),
        d.displayName(),
        d.credentialId(),
        d.credentialLearnt(),
        d.profilePin(),
        d.items(),
        d.ping(),
        d.interfaceRules(),
        d.tags(),
        d.enabled(),
        d.source(),
        d.pinned(),
        d.discoveryRangeId(),
        inv,
        d.engineId(),
        d.engineBoots(),
        d.profileName(),
        d.profileVersion(),
        d.counterBits(),
        d.state(),
        d.stateSince(),
        d.lastPollAt(),
        d.lastInventoryAt(),
        d.missingCount(),
        d.inactiveSince(),
        d.createdAt(),
        d.updatedAt());
  }

  static @Nullable String text(@Nullable SnmpValue v) {
    if (v == null || v.isException()) {
      return null;
    }
    String t = v.text();
    if (t == null) {
      return null;
    }
    t = t.strip();
    return t.isEmpty() ? null : t;
  }

  static long number(@Nullable SnmpValue v) {
    return v != null && v.isNumeric() ? v.longValue() : -1;
  }

  private static @Nullable String mac(@Nullable SnmpValue v) {
    if (v == null || v.isException() || v.length() != 6) {
      return null;
    }
    byte[] b = v.bytes();
    StringBuilder sb = new StringBuilder(17);
    for (int i = 0; i < b.length; i++) {
      if (i > 0) {
        sb.append(':');
      }
      sb.append(String.format(java.util.Locale.ROOT, "%02x", b[i] & 0xFF));
    }
    return sb.toString();
  }
}
