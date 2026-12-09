/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.runner;

import io.argos.server.ndm.inventory.InterfaceRecord;
import io.argos.server.ndm.metrics.InterfaceRates;
import io.argos.server.ndm.profile.ProfileEvaluator;
import java.time.Instant;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * What the runner remembers of one device between runs (docs/24 section 5.7: at most about 64 KiB
 * for 100 interfaces): the uptime baseline, the interfaces of the last inventory with their counter
 * baselines and states, and the profile evaluator's memory. Touched by one worker at a time (the
 * runner runs one device on one worker).
 */
public final class DeviceState {

  /** One interface's memory; the counter baseline is the {@link InterfaceRates} it extends. */
  public static final class Interface extends InterfaceRates {
    /** The inventory row. */
    public InterfaceRecord record;

    /** The previous oper status (0 before the first state poll). */
    public int operStatus;

    /** The previous ifLastChange, or -1. */
    public long lastChange = -1;

    /** The previous derived status key, or null. */
    public @Nullable String status;

    /**
     * The rates of the last interface poll that produced any (the API's interface rows), or null.
     */
    public volatile @Nullable LastRates lastRates;

    Interface(InterfaceRecord record) {
      this.record = record;
      this.operStatus = record.operStatus();
      this.lastChange = record.lastChange();
      this.status = record.status();
    }
  }

  /**
   * The rates of an interface's last interface poll as the API shows them (docs/14 {@code
   * Interface.rates}), with the run's time slot. Kept as 32-bit floats (about 7 significant digits)
   * for the section 5.7 budget; the metric store has the full values. NaN where not computable.
   */
  public static final class LastRates {
    /** The run's time slot. */
    public final Instant at;

    /** Bits per second in. */
    public final float bpsIn;

    /** Bits per second out. */
    public final float bpsOut;

    /** Utilisation in, percent. */
    public final float utilIn;

    /** Utilisation out, percent. */
    public final float utilOut;

    /** Packets per second in. */
    public final float ppsIn;

    /** Packets per second out. */
    public final float ppsOut;

    /** Error percentage in. */
    public final float errorPercentIn;

    /** Error percentage out. */
    public final float errorPercentOut;

    /** Discard percentage in. */
    public final float discardPercentIn;

    /** Discard percentage out. */
    public final float discardPercentOut;

    /** The API's part of {@code r}, computed in the run of slot {@code at}. */
    public LastRates(Instant at, InterfaceRates.Rates r) {
      this.at = at;
      this.bpsIn = (float) r.bpsIn();
      this.bpsOut = (float) r.bpsOut();
      this.utilIn = (float) r.utilIn();
      this.utilOut = (float) r.utilOut();
      this.ppsIn = (float) r.ppsIn();
      this.ppsOut = (float) r.ppsOut();
      this.errorPercentIn = (float) r.errorPercentIn();
      this.errorPercentOut = (float) r.errorPercentOut();
      this.discardPercentIn = (float) r.discardPercentIn();
      this.discardPercentOut = (float) r.discardPercentOut();
    }
  }

  /** sysUpTime of the previous reachability poll, or -1. */
  public long uptimeTicks = -1;

  /** Number of 32-bit sysUpTime wraps since the device started. */
  public long uptimeWraps;

  /** engineBoots of the previous poll, or -1. */
  public long engineBoots = -1;

  /** Monotonic receive time of the previous reachability poll. */
  public long uptimeNanos;

  /** sysObjectID of the previous reachability poll, or null. */
  public @Nullable String sysObjectId;

  /** ifNumber of the previous state poll, or -1. */
  public long ifNumber = -1;

  /** ifTableLastChange of the previous state poll, or -1. */
  public long ifTableLastChange = -1;

  /** entLastChangeTime of the previous poll, or -1. */
  public long entLastChange = -1;

  /** The device restarted since the interface counters were last read. */
  public boolean restartedSinceCounters;

  /** Reachability failures in a row. */
  public int reachabilityFailures;

  /** SNMP is unresponsive (two reachability failures in a row, docs/24 section 5.5). */
  public boolean unresponsive;

  /** {@code snmp_device_down} of the last reachability run. */
  public boolean down;

  /** The last ping answered; null when there is no ping (off, ICMP unavailable) or none yet. */
  public @Nullable Boolean pingOk;

  /** Monotonic time of the last ping result. */
  public long pingNanos;

  /** The interface state poll's flap and status memory is valid (an inventory ran). */
  public boolean statesKnown;

  /** The last response time in ms (the device list), or NaN. */
  public volatile double responseMs = Double.NaN;

  /** The last uptime in seconds, or NaN. */
  public volatile double uptimeSeconds = Double.NaN;

  /** The highest CPU utilisation of the last health run, or NaN. */
  public volatile double cpuPercent = Double.NaN;

  /** The highest memory utilisation of the last health run, or NaN. */
  public volatile double memoryPercent = Double.NaN;

  /** The profile evaluator's memory. */
  public final ProfileEvaluator.State profile = new ProfileEvaluator.State();

  /** Common line rates in bit/s (see {@link #speed}). */
  private static final Map<Long, Long> SPEEDS = speeds();

  /**
   * Interfaces sorted by ifIndex. An array, not a map: no entry or boxed key per interface (section
   * 5.7 budget); replaced as a whole by an inventory, so readers see one inventory's interfaces.
   */
  private volatile Interface[] interfaces = new Interface[0];

  /**
   * Replaces the interfaces after an inventory, keeping baselines of the same identity basis. The
   * runner keeps the rows {@link #slim slim}: ifAlias and the MAC address are read from PostgreSQL
   * where they are needed, and values equal across rows are shared (docs/24 section 5.7 memory
   * budget).
   */
  public void replaceInterfaces(List<InterfaceRecord> records) {
    Map<String, Interface> byBasis = new HashMap<>();
    for (Interface i : interfaces) {
      byBasis.put(i.record.basis(), i);
    }
    Map<Object, Object> shared = new HashMap<>();
    Interface[] next = new Interface[records.size()];
    int n = 0;
    for (InterfaceRecord full : records) {
      InterfaceRecord r = slim(full, shared);
      Interface old = byBasis.get(r.basis());
      if (old != null && old.record.ifIndex() == r.ifIndex()) {
        old.record = r;
        next[n++] = old;
      } else {
        // A renumbered or new interface starts a new baseline (docs/24 section 6.3 rule 4).
        Interface fresh = new Interface(r);
        if (old != null) {
          fresh.status = old.status;
          fresh.operStatus = old.operStatus;
        }
        next[n++] = fresh;
      }
    }
    Arrays.sort(next, Comparator.comparingLong(i -> i.record.ifIndex()));
    interfaces = next;
  }

  /**
   * The row the runner keeps: without ifAlias and the MAC address (polling, topology and the API's
   * memory reads do not use them; the inventory stores them), with ifDescr sharing ifName when the
   * two are equal (most vendors other than Cisco IOS) and with common speeds shared.
   */
  static InterfaceRecord slim(InterfaceRecord r, Map<Object, Object> shared) {
    boolean shareName = r.ifDescr() != null && r.ifDescr().equals(r.ifName());
    String descr = shareName ? r.ifName() : r.ifDescr();
    return new InterfaceRecord(
        r.deviceId(),
        r.basis(),
        r.ifIndex(),
        r.entityId(),
        r.ifName(),
        descr,
        null,
        r.ifType(),
        null,
        r.speed(),
        r.highSpeed(),
        speed(r.customSpeedIn()),
        speed(r.customSpeedOut()),
        r.counterBits(),
        r.monitored(),
        r.monitorOverride(),
        share(shared, r.filterReason()),
        r.adminStatus(),
        r.operStatus(),
        share(shared, r.status()),
        r.everUp(),
        speed(r.maxSpeed30d()),
        share(shared, r.maxSpeedAt()),
        speed(r.expectedSpeed()),
        r.lastChange(),
        r.criticalAuto(),
        r.criticalOverride(),
        share(shared, r.metricGroups()),
        share(shared, r.firstSeen()),
        share(shared, r.lastSeen()));
  }

  /** {@code value}, or the equal value already in {@code shared}. */
  @SuppressWarnings("unchecked") // shared maps a value to an equal one of the same class
  private static <T> @Nullable T share(Map<Object, Object> shared, @Nullable T value) {
    return value == null ? null : (T) shared.computeIfAbsent(value, v -> v);
  }

  /**
   * A speed in bit/s as a shared instance when it is a common line rate (Ethernet 10 Mbit/s to 800
   * Gbit/s, T1, E1), else {@code speed} itself: most rows of a device hold the same few speeds.
   */
  public static @Nullable Long speed(@Nullable Long speed) {
    if (speed == null) {
      return null;
    }
    Long shared = SPEEDS.get(speed);
    return shared != null ? shared : speed;
  }

  /** The interface of an ifIndex, or null. */
  public @Nullable Interface byIndex(long ifIndex) {
    Interface[] all = interfaces;
    int lo = 0;
    int hi = all.length - 1;
    while (lo <= hi) {
      int mid = (lo + hi) >>> 1;
      long at = all[mid].record.ifIndex();
      if (at < ifIndex) {
        lo = mid + 1;
      } else if (at > ifIndex) {
        hi = mid - 1;
      } else {
        return all[mid];
      }
    }
    return null;
  }

  /** Every interface, by ifIndex. */
  public List<Interface> interfaces() {
    return List.of(interfaces);
  }

  /** Whether an inventory filled the interfaces. */
  public boolean hasInterfaces() {
    return interfaces.length > 0;
  }

  private static Map<Long, Long> speeds() {
    Map<Long, Long> out = new HashMap<>();
    for (long mbps :
        new long[] {
          10, 100, 1_000, 2_500, 5_000, 10_000, 20_000, 25_000, 40_000, 50_000, 100_000, 200_000,
          400_000, 800_000
        }) {
      Long v = mbps * 1_000_000L;
      out.put(v, v);
    }
    for (long bits : new long[] {1_544_000L, 2_048_000L}) {
      out.put(bits, bits);
    }
    return Map.copyOf(out);
  }
}
