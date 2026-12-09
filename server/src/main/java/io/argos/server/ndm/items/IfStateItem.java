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
import io.argos.server.integrations.spi.snmp.VarBind;
import io.argos.server.ndm.inventory.InterfaceRecord;
import io.argos.server.ndm.metrics.InterfaceStatus;
import io.argos.server.ndm.metrics.LinkRules;
import io.argos.server.ndm.runner.DeviceRun;
import io.argos.server.ndm.runner.DeviceState;
import io.argos.server.storage.postgres.ndm.NdmInventoryRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * {@code snmp_if_state} (docs/24 sections 6.4, 6.5): ifAdminStatus, ifOperStatus and ifLastChange
 * of the monitored interfaces: {@code snmp_if_status}, change-based {@code snmp_if_link_down},
 * flaps, speed degradation; {@code if_state} events on change; the inventory runs early when
 * ifNumber or ifTableLastChange moved (section 5.8).
 */
public final class IfStateItem implements SnmpItem {

  /** The item id. */
  public static final String ID = "snmp_if_state";

  private static final List<Oid> COLUMNS =
      List.of(
          Mib.IF_ADMIN_STATUS,
          Mib.IF_OPER_STATUS,
          Mib.IF_LAST_CHANGE,
          Mib.IF_SPEED,
          Mib.IF_HIGH_SPEED);

  private final NdmInventoryRepository inventory;

  public IfStateItem(NdmInventoryRepository inventory) {
    this.inventory = inventory;
  }

  @Override
  public String id() {
    return ID;
  }

  @Override
  public Duration defaultInterval() {
    return Duration.ofSeconds(30);
  }

  @Override
  public Duration minimumInterval() {
    return Duration.ofSeconds(15);
  }

  /** The interface tables need room for 1,024 monitored interfaces (docs/24 section 5.3). */
  @Override
  public int varBindCap() {
    return SnmpSession.HARD_VARBIND_CAP;
  }

  @Override
  public ItemResult collect(SnmpContext context) throws SnmpException {
    DeviceRun run = (DeviceRun) context;
    DeviceState s = run.state();
    if (!s.hasInterfaces()) {
      return ItemResult.unknown("no_inventory", "Waiting for the first inventory.");
    }
    SnmpSession session = run.session();
    List<VarBind> head =
        session.get(List.of(Mib.IF_NUMBER, Mib.IF_TABLE_LAST_CHANGE, Mib.ENT_LAST_CHANGE));
    long ifNumber = InventoryItem.number(head.get(0).value());
    long tableChange = InventoryItem.number(head.get(1).value());
    long entChange = InventoryItem.number(head.get(2).value());
    if ((s.ifNumber >= 0 && ifNumber >= 0 && ifNumber != s.ifNumber)
        || (s.ifTableLastChange >= 0 && tableChange >= 0 && tableChange != s.ifTableLastChange)
        || (s.entLastChange >= 0 && entChange >= 0 && entChange != s.entLastChange)) {
      run.requestInventory("interfaces_changed");
    }
    List<DeviceState.Interface> monitored = new ArrayList<>();
    for (DeviceState.Interface i : s.interfaces()) {
      if (i.record.monitored()) {
        monitored.add(i);
      }
    }
    SnmpTable table = read(session, COLUMNS, monitored, s.interfaces().size());
    long device = run.device().entityId();
    boolean deviceExtended = run.record().interfaceRules().extended();
    Instant now = run.clock().instant();
    Points p = new Points(run.slot());
    List<InterfaceRecord> changed = new ArrayList<>();
    for (DeviceState.Interface i : monitored) {
      SnmpTable.Row row = table.row(Oid.of((int) i.record.ifIndex()));
      if (row == null) {
        continue;
      }
      long entity = i.record.entityId() == null ? 0 : i.record.entityId();
      int admin = (int) InventoryItem.number(row.get(Mib.IF_ADMIN_STATUS));
      int oper = (int) InventoryItem.number(row.get(Mib.IF_OPER_STATUS));
      long lastChange = InventoryItem.number(row.get(Mib.IF_LAST_CHANGE));
      InterfaceStatus status = InterfaceStatus.of(admin, oper);
      boolean operUp = oper == InterfaceStatus.OPER_UP;
      boolean everUp = i.record.everUp() || operUp;
      long high = InventoryItem.number(row.get(Mib.IF_HIGH_SPEED));
      long ifSpeed = InventoryItem.number(row.get(Mib.IF_SPEED));
      long speed =
          high > 0 ? high * 1_000_000L : ifSpeed > 0 && ifSpeed < 4_294_967_295L ? ifSpeed : -1;
      p.gauge(entity, "snmp_if_status", null, status.value());
      p.gauge(entity, "snmp_if_link_down", null, LinkRules.linkDown(admin, oper, everUp) ? 1 : 0);
      boolean extended =
          i.record.metricGroups() == null
              ? deviceExtended
              : i.record.metricGroups().contains("extended");
      if (extended) {
        int flaps =
            i.operStatus == 0
                ? 0
                : LinkRules.flaps(
                    i.operStatus == InterfaceStatus.OPER_UP, operUp, i.lastChange, lastChange);
        p.counter(entity, "snmp_if_flaps", Map.of(), null, flaps);
        long expected = i.record.expectedSpeed() == null ? -1 : i.record.expectedSpeed();
        long max = i.record.maxSpeed30d() == null ? -1 : i.record.maxSpeed30d();
        p.gauge(
            entity,
            "snmp_if_speed_degraded",
            null,
            LinkRules.speedDegraded(i.record.ifType(), operUp, speed, expected, max) ? 1 : 0);
      }
      if (i.status != null && !i.status.equals(status.key())) {
        run.ndm()
            .event(
                new NdmEvent(
                    now, device, entity, NdmEvent.Type.IF_STATE, i.status, status.key(), null));
      }
      boolean differs =
          !status.key().equals(i.record.status())
              || everUp != i.record.everUp()
              || lastChange != i.record.lastChange()
              || (operUp
                  && speed > 0
                  && (i.record.maxSpeed30d() == null || speed > i.record.maxSpeed30d()));
      i.status = status.key();
      i.operStatus = oper;
      i.lastChange = lastChange;
      if (differs) {
        Long max = i.record.maxSpeed30d();
        Instant maxAt = i.record.maxSpeedAt();
        if (operUp && speed > 0 && (max == null || speed > max)) {
          max = DeviceState.speed(speed);
          maxAt = now;
        }
        InterfaceRecord r =
            withState(i.record, admin, oper, status.key(), everUp, lastChange, max, maxAt);
        i.record = r;
        changed.add(r);
      }
    }
    int dropped = p.write(run.metrics());
    if (!changed.isEmpty()) {
      inventory.updateStates(run.record().id(), changed);
    }
    s.ifNumber = ifNumber;
    s.ifTableLastChange = tableChange;
    s.entLastChange = entChange;
    Map<String, String> facts = Map.of("interfaces", Integer.toString(monitored.size()));
    if (table.truncated()) {
      return ItemResult.warning(
          "poll_varbind_cap",
          "The interface table was larger than the varbind cap of one poll; some interfaces were"
              + " not read.",
          null,
          facts);
    }
    if (dropped > 0) {
      return ItemResult.warning(
          "series_cap", "The metric store's series cap dropped interface metrics.", null, facts);
    }
    return ItemResult.ok(facts);
  }

  /**
   * Per-row GET for a few interfaces of a large device, else column walks (docs/24 section 5.3).
   */
  static SnmpTable read(
      SnmpSession session, List<Oid> columns, List<DeviceState.Interface> monitored, int total)
      throws SnmpException {
    if (InterfaceSelection.perIndexReads(monitored.size(), total)) {
      List<Oid> indexes = new ArrayList<>();
      for (DeviceState.Interface i : monitored) {
        indexes.add(Oid.of((int) i.record.ifIndex()));
      }
      return session.getRows(columns, indexes);
    }
    return session.bulkTable(
        columns, Math.min(total * columns.size() + 10, SnmpSession.HARD_VARBIND_CAP));
  }

  private static InterfaceRecord withState(
      InterfaceRecord r,
      int admin,
      int oper,
      String status,
      boolean everUp,
      long lastChange,
      @Nullable Long max,
      @Nullable Instant maxAt) {
    return new InterfaceRecord(
        r.deviceId(),
        r.basis(),
        r.ifIndex(),
        r.entityId(),
        r.ifName(),
        r.ifDescr(),
        r.ifAlias(),
        r.ifType(),
        r.mac(),
        r.speed(),
        r.highSpeed(),
        r.customSpeedIn(),
        r.customSpeedOut(),
        r.counterBits(),
        r.monitored(),
        r.monitorOverride(),
        r.filterReason(),
        admin,
        oper,
        status,
        everUp,
        max,
        maxAt,
        r.expectedSpeed(),
        lastChange,
        r.criticalAuto(),
        r.criticalOverride(),
        r.metricGroups(),
        r.firstSeen(),
        r.lastSeen());
  }
}
