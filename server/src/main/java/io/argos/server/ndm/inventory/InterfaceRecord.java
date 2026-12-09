/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.inventory;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * One interface of a device ({@code ndm_interfaces}, V035): what the inventory read and the
 * operator's overrides.
 *
 * @param deviceId the device
 * @param basis the identity basis ({@code name:...}, {@code descr:...} or {@code idx:...})
 * @param ifIndex the current ifIndex
 * @param entityId the NETWORK_INTERFACE entity when monitored, else null
 * @param ifName ifName
 * @param ifDescr ifDescr
 * @param ifAlias ifAlias per the privacy mode
 * @param ifType ifType, or 0
 * @param mac the physical address (colon hex), or null
 * @param speed ifSpeed bit/s, or -1
 * @param highSpeed ifHighSpeed Mbit/s, or -1
 * @param customSpeedIn operator speed in, or null
 * @param customSpeedOut operator speed out, or null
 * @param counterBits 64 or 32
 * @param monitored whether it is monitored
 * @param monitorOverride the operator's decision, or null
 * @param filterReason why it is not monitored, or null
 * @param adminStatus ifAdminStatus, or 0
 * @param operStatus ifOperStatus, or 0
 * @param status the derived status key
 * @param everUp was up at least once
 * @param maxSpeed30d the 30-day maximum while up, or null
 * @param maxSpeedAt when that maximum was seen, or null
 * @param expectedSpeed the operator's expected speed, or null
 * @param lastChange ifLastChange ticks, or -1
 * @param criticalAuto the automatic critical decision
 * @param criticalOverride the operator's decision, or null
 * @param metricGroups {@code core} or {@code core,extended}, or null (device default)
 * @param firstSeen first seen
 * @param lastSeen last seen
 */
public record InterfaceRecord(
    UUID deviceId,
    String basis,
    long ifIndex,
    @Nullable Long entityId,
    @Nullable String ifName,
    @Nullable String ifDescr,
    @Nullable String ifAlias,
    int ifType,
    @Nullable String mac,
    long speed,
    long highSpeed,
    @Nullable Long customSpeedIn,
    @Nullable Long customSpeedOut,
    int counterBits,
    boolean monitored,
    @Nullable Boolean monitorOverride,
    @Nullable String filterReason,
    int adminStatus,
    int operStatus,
    String status,
    boolean everUp,
    @Nullable Long maxSpeed30d,
    @Nullable Instant maxSpeedAt,
    @Nullable Long expectedSpeed,
    long lastChange,
    boolean criticalAuto,
    @Nullable Boolean criticalOverride,
    @Nullable String metricGroups,
    Instant firstSeen,
    Instant lastSeen) {

  /** Checks the keys. */
  public InterfaceRecord {
    Objects.requireNonNull(deviceId, "deviceId");
    Objects.requireNonNull(basis, "basis");
    Objects.requireNonNull(status, "status");
  }

  /** Whether the interface is critical (the override wins). */
  public boolean critical() {
    return criticalOverride != null ? criticalOverride : criticalAuto;
  }

  /** The display name: ifName, else ifDescr, else the index. */
  public String displayName() {
    if (ifName != null && !ifName.isBlank()) {
      return ifName;
    }
    if (ifDescr != null && !ifDescr.isBlank()) {
      return ifDescr;
    }
    return "ifIndex " + ifIndex;
  }
}
