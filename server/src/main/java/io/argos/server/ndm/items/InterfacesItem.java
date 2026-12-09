/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.items;

import io.argos.server.integrations.spi.ItemResult;
import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.SnmpContext;
import io.argos.server.integrations.spi.snmp.SnmpException;
import io.argos.server.integrations.spi.snmp.SnmpItem;
import io.argos.server.integrations.spi.snmp.SnmpSession;
import io.argos.server.integrations.spi.snmp.SnmpTable;
import io.argos.server.integrations.spi.snmp.SnmpValue;
import io.argos.server.ndm.inventory.InterfaceRecord;
import io.argos.server.ndm.metrics.InterfaceRates;
import io.argos.server.ndm.runner.DeviceRun;
import io.argos.server.ndm.runner.DeviceState;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import org.jspecify.annotations.Nullable;

/**
 * {@code snmp_interfaces} (docs/24 sections 6.2, 6.3): the counters and speeds of the monitored
 * interfaces, the bandwidth rules 1 to 8, and the metric groups core (always) and extended.
 */
public final class InterfacesItem implements SnmpItem {

  /** The item id. */
  public static final String ID = "snmp_interfaces";

  private static final List<Oid> HC =
      List.of(
          Mib.IF_HC_IN_OCTETS,
          Mib.IF_HC_OUT_OCTETS,
          Mib.IF_HC_IN_UCAST,
          Mib.IF_HC_IN_MULTICAST,
          Mib.IF_HC_IN_BROADCAST,
          Mib.IF_HC_OUT_UCAST,
          Mib.IF_HC_OUT_MULTICAST,
          Mib.IF_HC_OUT_BROADCAST,
          Mib.IF_IN_ERRORS,
          Mib.IF_OUT_ERRORS,
          Mib.IF_IN_DISCARDS,
          Mib.IF_OUT_DISCARDS,
          Mib.IF_SPEED,
          Mib.IF_HIGH_SPEED,
          Mib.IF_COUNTER_DISCONTINUITY);

  private static final List<Oid> LOW =
      List.of(
          Mib.IF_IN_OCTETS,
          Mib.IF_OUT_OCTETS,
          Mib.IF_IN_UCAST,
          Mib.IF_IN_NUCAST,
          Mib.IF_OUT_UCAST,
          Mib.IF_OUT_NUCAST,
          Mib.IF_IN_ERRORS,
          Mib.IF_OUT_ERRORS,
          Mib.IF_IN_DISCARDS,
          Mib.IF_OUT_DISCARDS,
          Mib.IF_SPEED,
          Mib.IF_HIGH_SPEED,
          Mib.IF_COUNTER_DISCONTINUITY);

  private static final Map<String, String> IN = Map.of("direction", "in");
  private static final Map<String, String> OUT = Map.of("direction", "out");

  private final LongAdder clamped;
  private final LongAdder counterResets;

  /**
   * The item.
   *
   * @param clamped counts rule 7 cuts ({@code argos_ndm_utilization_clamped_total})
   * @param counterResets counts skipped intervals ({@code
   *     argos_ndm_dropped_total{reason=counter_reset}})
   */
  public InterfacesItem(LongAdder clamped, LongAdder counterResets) {
    this.clamped = clamped;
    this.counterResets = counterResets;
  }

  @Override
  public String id() {
    return ID;
  }

  @Override
  public Duration defaultInterval() {
    return Duration.ofSeconds(60);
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
    List<DeviceState.Interface> monitored = new ArrayList<>();
    int bits = 32;
    for (DeviceState.Interface i : s.interfaces()) {
      if (i.record.monitored()) {
        monitored.add(i);
        if (i.record.counterBits() == 64) {
          bits = 64;
        }
      }
    }
    if (monitored.isEmpty()) {
      return ItemResult.ok(Map.of("interfaces", "0"));
    }
    List<Oid> columns = bits == 64 ? HC : LOW;
    SnmpTable table = IfStateItem.read(run.session(), columns, monitored, s.interfaces().size());
    long nanos = System.nanoTime();
    boolean restarted = s.restartedSinceCounters;
    s.restartedSinceCounters = false;
    boolean deviceExtended = run.record().interfaceRules().extended();
    Points p = new Points(run.slot());
    boolean mismatch = false;
    int skipped = 0;
    for (DeviceState.Interface i : monitored) {
      SnmpTable.Row row = table.row(Oid.of((int) i.record.ifIndex()));
      if (row == null) {
        continue;
      }
      InterfaceRecord r = i.record;
      long entity = r.entityId() == null ? 0 : r.entityId();
      long high = InventoryItem.number(row.get(Mib.IF_HIGH_SPEED));
      long ifSpeed = InventoryItem.number(row.get(Mib.IF_SPEED));
      long auto =
          high > 0 ? high * 1_000_000L : ifSpeed > 0 && ifSpeed < 4_294_967_295L ? ifSpeed : -1;
      long speedIn = r.customSpeedIn() != null ? r.customSpeedIn() : auto;
      long speedOut = r.customSpeedOut() != null ? r.customSpeedOut() : auto;
      InterfaceRates.Sample sample;
      if (bits == 64) {
        sample =
            new InterfaceRates.Sample(
                nanos,
                64,
                raw(row.get(Mib.IF_HC_IN_OCTETS)),
                raw(row.get(Mib.IF_HC_OUT_OCTETS)),
                sum(
                    row.get(Mib.IF_HC_IN_UCAST),
                    row.get(Mib.IF_HC_IN_MULTICAST),
                    row.get(Mib.IF_HC_IN_BROADCAST)),
                sum(
                    row.get(Mib.IF_HC_OUT_UCAST),
                    row.get(Mib.IF_HC_OUT_MULTICAST),
                    row.get(Mib.IF_HC_OUT_BROADCAST)),
                raw(row.get(Mib.IF_IN_ERRORS)),
                raw(row.get(Mib.IF_OUT_ERRORS)),
                raw(row.get(Mib.IF_IN_DISCARDS)),
                raw(row.get(Mib.IF_OUT_DISCARDS)),
                speedIn,
                speedOut,
                InventoryItem.number(row.get(Mib.IF_COUNTER_DISCONTINUITY)),
                false,
                restarted);
      } else {
        sample =
            new InterfaceRates.Sample(
                nanos,
                32,
                raw(row.get(Mib.IF_IN_OCTETS)),
                raw(row.get(Mib.IF_OUT_OCTETS)),
                sum32(row.get(Mib.IF_IN_UCAST), row.get(Mib.IF_IN_NUCAST)),
                sum32(row.get(Mib.IF_OUT_UCAST), row.get(Mib.IF_OUT_NUCAST)),
                raw(row.get(Mib.IF_IN_ERRORS)),
                raw(row.get(Mib.IF_OUT_ERRORS)),
                raw(row.get(Mib.IF_IN_DISCARDS)),
                raw(row.get(Mib.IF_OUT_DISCARDS)),
                speedIn,
                speedOut,
                InventoryItem.number(row.get(Mib.IF_COUNTER_DISCONTINUITY)),
                false,
                restarted);
      }
      InterfaceRates.Result res = i.update(sample);
      if (res.skip() == InterfaceRates.Skip.COUNTER_RESET
          || res.skip() == InterfaceRates.Skip.RESET) {
        skipped++;
      }
      InterfaceRates.Rates rates = res.rates();
      if (auto > 0 || r.customSpeedIn() != null) {
        p.gauge(entity, "snmp_if_speed_bits_per_second", "bits_per_second", (double) speedIn);
      }
      if (rates == null) {
        continue;
      }
      i.lastRates = new DeviceState.LastRates(run.slot(), rates);
      clamped.add(rates.clamped());
      mismatch |= rates.speedMismatch();
      p.gauge(entity, "snmp_if_bits_per_second", IN, "bits_per_second", rates.bpsIn());
      p.gauge(entity, "snmp_if_bits_per_second", OUT, "bits_per_second", rates.bpsOut());
      p.gauge(entity, "snmp_if_utilization_percent", IN, "percent", rates.utilIn());
      p.gauge(entity, "snmp_if_utilization_percent", OUT, "percent", rates.utilOut());
      p.counter(entity, "snmp_if_errors", IN, null, rates.errorsIn());
      p.counter(entity, "snmp_if_errors", OUT, null, rates.errorsOut());
      p.counter(entity, "snmp_if_discards", IN, null, rates.discardsIn());
      p.counter(entity, "snmp_if_discards", OUT, null, rates.discardsOut());
      boolean extended =
          r.metricGroups() == null ? deviceExtended : r.metricGroups().contains("extended");
      if (extended) {
        p.gauge(entity, "snmp_if_packets_per_second", IN, "1", rates.ppsIn());
        p.gauge(entity, "snmp_if_packets_per_second", OUT, "1", rates.ppsOut());
        p.gauge(entity, "snmp_if_error_percent", IN, "percent", rates.errorPercentIn());
        p.gauge(entity, "snmp_if_error_percent", OUT, "percent", rates.errorPercentOut());
        p.gauge(entity, "snmp_if_discard_percent", IN, "percent", rates.discardPercentIn());
        p.gauge(entity, "snmp_if_discard_percent", OUT, "percent", rates.discardPercentOut());
      }
    }
    counterResets.add(skipped);
    int dropped = p.write(run.metrics());
    Map<String, String> facts =
        Map.of(
            "interfaces",
            Integer.toString(monitored.size()),
            "counter_bits",
            Integer.toString(bits));
    if (table.truncated()) {
      return ItemResult.warning(
          "poll_varbind_cap",
          "The interface counters were larger than the varbind cap of one poll; some interfaces"
              + " were not read.",
          null,
          facts);
    }
    if (dropped > 0) {
      return ItemResult.warning(
          "series_cap",
          "The metric store's series cap dropped interface metrics; turn off the extended group or"
              + " monitor fewer interfaces.",
          null,
          facts);
    }
    if (mismatch) {
      return ItemResult.warning(
          "speed_mismatch",
          "An interface carries more than 110 % of its speed; set the interface speed.",
          null,
          facts);
    }
    return ItemResult.ok(facts);
  }

  private static long raw(@Nullable SnmpValue v) {
    return v != null && v.isNumeric() ? v.longValue() : InterfaceRates.MISSING;
  }

  private static long sum(@Nullable SnmpValue a, @Nullable SnmpValue b, @Nullable SnmpValue c) {
    long x = raw(a);
    if (x == InterfaceRates.MISSING) {
      return InterfaceRates.MISSING;
    }
    long y = raw(b);
    long z = raw(c);
    return x + (y == InterfaceRates.MISSING ? 0 : y) + (z == InterfaceRates.MISSING ? 0 : z);
  }

  private static long sum32(@Nullable SnmpValue a, @Nullable SnmpValue b) {
    long x = raw(a);
    long y = raw(b);
    if (x == InterfaceRates.MISSING) {
      return InterfaceRates.MISSING;
    }
    // Two Counter32 summed: wraps of either are folded into the 32-bit range of the sum.
    return (x + (y == InterfaceRates.MISSING ? 0 : y)) & 0xFFFF_FFFFL;
  }
}
