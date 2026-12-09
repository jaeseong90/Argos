/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.items;

import io.argos.server.integrations.spi.ItemResult;
import io.argos.server.integrations.spi.snmp.NdmEvent;
import io.argos.server.integrations.spi.snmp.SnmpContext;
import io.argos.server.integrations.spi.snmp.SnmpException;
import io.argos.server.integrations.spi.snmp.SnmpItem;
import io.argos.server.integrations.spi.snmp.SnmpValue;
import io.argos.server.integrations.spi.snmp.VarBind;
import io.argos.server.ndm.metrics.CounterMath;
import io.argos.server.ndm.runner.DeviceRun;
import io.argos.server.ndm.runner.DeviceState;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * {@code snmp_reachability} (docs/24 sections 5.1, 5.5, 6.6, 6.7): sysUpTime and sysObjectID GET,
 * the response time, restarts, and the down decision: {@code snmp_device_down} = 1 when SNMP is
 * unresponsive (two failures in a row) and the ping failed or there is no ping. Writes its points
 * on failure too.
 */
public final class ReachabilityItem implements SnmpItem {

  /** The item id. */
  public static final String ID = "snmp_reachability";

  /** A ping result older than this does not count (two ping intervals). */
  static final Duration PING_FRESH = Duration.ofSeconds(90);

  @Override
  public String id() {
    return ID;
  }

  @Override
  public Duration defaultInterval() {
    return Duration.ofSeconds(15);
  }

  @Override
  public Duration minimumInterval() {
    return Duration.ofSeconds(10);
  }

  @Override
  public boolean optional() {
    return false;
  }

  @Override
  public ItemResult collect(SnmpContext context) throws SnmpException {
    DeviceRun run = (DeviceRun) context;
    DeviceState s = run.state();
    long entity = run.device().entityId();
    Points p = new Points(run.slot());
    long t0 = System.nanoTime();
    List<VarBind> r;
    try {
      r = run.session().get(List.of(Mib.SYS_UPTIME, Mib.SYS_OBJECT_ID));
    } catch (SnmpException e) {
      if (!e.isTimeout()) {
        throw e;
      }
      s.reachabilityFailures++;
      boolean wasUnresponsive = s.unresponsive;
      s.unresponsive = unresponsive(s.reachabilityFailures);
      boolean pingFresh =
          s.pingOk != null && System.nanoTime() - s.pingNanos < PING_FRESH.toNanos();
      boolean down = down(s.unresponsive, s.pingOk, pingFresh);
      p.gauge(entity, "snmp_device_reachable", null, 0);
      p.gauge(entity, "snmp_device_snmp_unresponsive", null, s.unresponsive ? 1 : 0);
      p.gauge(entity, "snmp_device_down", null, down ? 1 : 0);
      p.write(run.metrics());
      if (s.unresponsive && !wasUnresponsive && !down) {
        run.ndm()
            .event(
                new NdmEvent(
                    run.clock().instant(),
                    entity,
                    0,
                    NdmEvent.Type.SNMP_UNRESPONSIVE,
                    "up",
                    "unresponsive",
                    null));
      }
      transition(run, s, down);
      throw e;
    }
    double ms = (System.nanoTime() - t0) / 1e6;
    SnmpValue uptime = r.get(0).value();
    SnmpValue sysObjectId = r.get(1).value();
    boolean wasUnresponsive = s.unresponsive;
    s.reachabilityFailures = 0;
    s.unresponsive = false;
    p.gauge(entity, "snmp_device_reachable", null, 1);
    p.gauge(entity, "snmp_device_response_ms", "ms", ms);
    s.responseMs = ms;
    p.gauge(entity, "snmp_device_snmp_unresponsive", null, 0);
    p.gauge(entity, "snmp_device_down", null, 0);
    long boots = run.session().engineBoots();
    double reboots = 0;
    if (uptime.type() == SnmpValue.Type.TIMETICKS) {
      long ticks = uptime.longValue();
      long now = System.nanoTime();
      if (s.uptimeTicks >= 0) {
        double elapsed = (now - s.uptimeNanos) / 1e9;
        boolean restarted =
            CounterMath.restarted(s.uptimeTicks, ticks, s.engineBoots, boots, elapsed);
        if (restarted) {
          reboots = 1;
          s.uptimeWraps = 0;
          s.restartedSinceCounters = true;
          s.profile.resetCounters();
          run.ndm()
              .event(
                  new NdmEvent(
                      run.clock().instant(),
                      entity,
                      0,
                      NdmEvent.Type.REBOOT,
                      null,
                      null,
                      "sysUpTime or engineBoots"));
          run.requestInventory("reboot");
        } else if (ticks < s.uptimeTicks) {
          s.uptimeWraps++;
        }
      }
      s.uptimeTicks = ticks;
      s.uptimeNanos = now;
      s.uptimeSeconds = CounterMath.uptimeSeconds(ticks, s.uptimeWraps);
      p.gauge(
          entity,
          "snmp_device_uptime_seconds",
          "seconds",
          CounterMath.uptimeSeconds(ticks, s.uptimeWraps));
      p.counter(entity, "snmp_device_reboots", Map.of(), null, reboots);
    }
    if (boots >= 0) {
      s.engineBoots = boots;
    }
    String oid = sysObjectId.oidValue() == null ? null : sysObjectId.oidValue().toString();
    if (oid != null && s.sysObjectId != null && !oid.equals(s.sysObjectId)) {
      run.requestInventory("sys_object_id");
    }
    if (oid != null) {
      s.sysObjectId = oid;
    }
    if (wasUnresponsive) {
      // docs/24 section 5.5: after a recovery the inventory runs first (was it a restart?).
      run.requestInventory("recovered");
    }
    p.write(run.metrics());
    transition(run, s, false);
    return ItemResult.ok(Map.of("response_ms", Long.toString(Math.round(ms))));
  }

  /** Timeouts in a row after which SNMP counts as not answering (docs/24 section 5.5). */
  static final int UNRESPONSIVE_AFTER = 2;

  /** Whether {@code failures} timeouts in a row make the device SNMP-unresponsive. */
  static boolean unresponsive(int failures) {
    return failures >= UNRESPONSIVE_AFTER;
  }

  /**
   * Whether the device is down (docs/24 section 5.5): SNMP does not answer and no ping answered
   * within {@link #PING_FRESH} ({@code pingOk} null: no ping item result).
   */
  static boolean down(boolean unresponsive, @Nullable Boolean pingOk, boolean pingFresh) {
    return unresponsive && !(pingFresh && Boolean.TRUE.equals(pingOk));
  }

  private static void transition(DeviceRun run, DeviceState s, boolean down) {
    if (down != s.down) {
      run.ndm()
          .event(
              new NdmEvent(
                  run.clock().instant(),
                  run.device().entityId(),
                  0,
                  down ? NdmEvent.Type.DEVICE_DOWN : NdmEvent.Type.DEVICE_UP,
                  down ? "up" : "down",
                  down ? "down" : "up",
                  null));
      s.down = down;
    }
  }
}
