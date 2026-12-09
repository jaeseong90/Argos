/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.discovery;

import io.argos.server.integrations.spi.snmp.AddressRange;
import java.net.InetAddress;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** The stored shapes of network discovery (V036; docs/24 section 7). */
public final class DiscoveryModel {

  private DiscoveryModel() {}

  /**
   * A range set.
   *
   * @param id the id
   * @param name the name
   * @param cidrs the ranges
   * @param excludes the exclusions
   * @param publicRanges the administrator confirmed public ranges
   * @param pps probes per second
   * @param port the UDP port probed (161 by default; devices found are registered with it)
   * @param intervalHours the schedule, or null for manual runs only
   * @param credentialIds credentials to try, or empty for scope and priority
   * @param autoMonitor register found devices
   * @param namespace the namespace of registered devices
   * @param enabled whether the schedule runs
   * @param lastRunAt the last run, or null
   * @param nextRunAt the next scheduled run, or null
   * @param createdAt created
   * @param updatedAt updated
   */
  public record Range(
      UUID id,
      String name,
      List<AddressRange> cidrs,
      List<AddressRange> excludes,
      boolean publicRanges,
      int pps,
      int port,
      @Nullable Integer intervalHours,
      List<UUID> credentialIds,
      boolean autoMonitor,
      String namespace,
      boolean enabled,
      @Nullable Instant lastRunAt,
      @Nullable Instant nextRunAt,
      Instant createdAt,
      Instant updatedAt) {

    /** Copies the lists. */
    public Range {
      cidrs = List.copyOf(cidrs);
      excludes = List.copyOf(excludes);
      credentialIds = List.copyOf(credentialIds);
    }
  }

  /**
   * A run.
   *
   * @param id the id
   * @param rangeId the range set
   * @param trigger {@code manual} or {@code schedule}
   * @param status {@code running}, {@code done}, {@code failed} or {@code cancelled}
   * @param addresses addresses to probe
   * @param probed addresses probed
   * @param found addresses that answered
   * @param newDevices devices registered
   * @param missing known discovered devices that did not answer
   * @param reason why it failed, or null
   * @param startedAt started
   * @param finishedAt finished, or null
   */
  public record Run(
      UUID id,
      UUID rangeId,
      String trigger,
      String status,
      int addresses,
      int probed,
      int found,
      int newDevices,
      int missing,
      @Nullable String reason,
      Instant startedAt,
      @Nullable Instant finishedAt) {}

  /**
   * One address of a run.
   *
   * @param address the address
   * @param outcome {@code new}, {@code known}, {@code duplicate} or {@code missing}
   * @param sysObjectId sysObjectID, or null
   * @param sysName sysName, or null
   * @param sysDescr sysDescr, or null
   * @param engineId the v3 engine ID, or null
   * @param credentialId the credential that answered, or null
   * @param deviceId the registered or matched device, or null
   * @param seenAt when
   */
  public record Result(
      InetAddress address,
      String outcome,
      @Nullable String sysObjectId,
      @Nullable String sysName,
      @Nullable String sysDescr,
      @Nullable String engineId,
      @Nullable UUID credentialId,
      @Nullable UUID deviceId,
      Instant seenAt) {}
}
