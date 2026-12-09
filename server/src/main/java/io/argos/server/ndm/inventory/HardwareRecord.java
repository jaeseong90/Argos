/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.inventory;

import org.jspecify.annotations.Nullable;

/**
 * One ENTITY-MIB physical entity ({@code ndm_hardware}, V035).
 *
 * @param entIndex entPhysicalIndex
 * @param entClass entPhysicalClass (3 chassis, 4 backplane, 5 container, 6 powerSupply, 7 fan, 8
 *     sensor, 9 module, 10 port, 11 stack, 12 cpu), or 0
 * @param name entPhysicalName
 * @param descr entPhysicalDescr
 * @param model entPhysicalModelName
 * @param serial entPhysicalSerialNum
 * @param firmware entPhysicalFirmwareRev
 * @param software entPhysicalSoftwareRev
 * @param hardwareRev entPhysicalHardwareRev
 * @param parentIndex entPhysicalContainedIn, or 0
 * @param fru entPhysicalIsFRU, or null
 */
public record HardwareRecord(
    long entIndex,
    int entClass,
    @Nullable String name,
    @Nullable String descr,
    @Nullable String model,
    @Nullable String serial,
    @Nullable String firmware,
    @Nullable String software,
    @Nullable String hardwareRev,
    long parentIndex,
    @Nullable Boolean fru) {}
