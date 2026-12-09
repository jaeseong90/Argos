/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.metrics;

import java.util.Set;

/**
 * Link down, flaps, speed degradation and critical interfaces (docs/24 section 6.5). Change-based:
 * a port that never had a link raises nothing.
 */
public final class LinkRules {

  /**
   * Ethernet ifTypes of docs/24 section 6.5: ethernetCsmacd 6, fastEther 62, fastEtherFX 69,
   * gigabitEthernet 117.
   */
  public static final Set<Integer> ETHERNET_TYPES = Set.of(6, 62, 69, 117);

  /** ieee8023adLag. */
  public static final int LAG_TYPE = 161;

  /** softwareLoopback. */
  public static final int LOOPBACK_TYPE = 24;

  /**
   * WAN-like types: tunnel 131, ppp 23, propPointToPointSerial 22, frameRelay 32, frDlciEndPt 193,
   * atm 37, sonet 39, ds1 18, e1 19, hdlc 118, mpls 166.
   */
  public static final Set<Integer> WAN_TYPES =
      Set.of(131, 23, 22, 32, 193, 37, 39, 18, 19, 118, 166);

  private LinkRules() {}

  /**
   * {@code snmp_if_link_down}: admin up, oper down (or lowerLayerDown) and the interface was up at
   * least once.
   */
  public static boolean linkDown(int admin, int oper, boolean everUp) {
    return everUp && admin == InterfaceStatus.ADMIN_UP && (oper == 2 || oper == 7);
  }

  /**
   * Flaps between two polls: 1 per status change; when the status is the same but ifLastChange
   * moved, the link went away and back at least once (2).
   *
   * @param previousOperUp the previous oper status was up
   * @param operUp the current oper status is up
   * @param previousLastChange the previous ifLastChange, or -1
   * @param lastChange the current ifLastChange, or -1
   */
  public static int flaps(
      boolean previousOperUp, boolean operUp, long previousLastChange, long lastChange) {
    if (previousOperUp != operUp) {
      return 1;
    }
    if (previousLastChange >= 0 && lastChange >= 0 && previousLastChange != lastChange) {
      return 2;
    }
    return 0;
  }

  /**
   * {@code snmp_if_speed_degraded}: an Ethernet interface that is up runs below its expected speed
   * (the operator's, else the highest speed seen while up in 30 days).
   *
   * @param ifType the ifType
   * @param operUp oper status up
   * @param speed the current speed in bit/s, or -1
   * @param expected the operator's expected speed, or -1
   * @param max30d the 30-day maximum while up, or -1
   */
  public static boolean speedDegraded(
      int ifType, boolean operUp, long speed, long expected, long max30d) {
    if (!ETHERNET_TYPES.contains(ifType) || !operUp || speed <= 0) {
      return false;
    }
    long want = expected > 0 ? expected : max30d;
    return want > 0 && speed < want;
  }

  /**
   * Whether an interface is critical by default: a LAG, a WAN-like type, one with an IP address or
   * one whose LLDP/CDP neighbour is a device Argos polls (an uplink).
   */
  public static boolean criticalAuto(
      int ifType, boolean hasIpAddress, boolean neighbourIsPolledDevice) {
    return ifType == LAG_TYPE
        || WAN_TYPES.contains(ifType)
        || hasIpAddress
        || neighbourIsPolledDevice;
  }
}
