/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.inventory;

import java.net.InetAddress;
import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * One LLDP or CDP neighbour ({@code ndm_neighbors}, V035).
 *
 * @param protocol {@code lldp} or {@code cdp}
 * @param localIfIndex the local interface (ifIndex; LLDP local port numbers are mapped to ifIndex
 *     when the device says so)
 * @param remoteChassisId the chassis id (text or hex)
 * @param remotePortId the port id (text or hex)
 * @param remoteSysName the neighbour's system name, or null
 * @param remotePortDesc the neighbour's port description per the privacy mode, or null
 * @param remoteMgmtAddress the neighbour's management address, or null
 * @param matchedDeviceId the polled device it is, or null
 * @param lastSeen last seen (null when reading what a poll found)
 */
public record NeighborRecord(
    String protocol,
    long localIfIndex,
    String remoteChassisId,
    String remotePortId,
    @Nullable String remoteSysName,
    @Nullable String remotePortDesc,
    @Nullable InetAddress remoteMgmtAddress,
    @Nullable UUID matchedDeviceId,
    @Nullable Instant lastSeen) {}
