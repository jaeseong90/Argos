/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.device;

import io.argos.server.integrations.ItemSetting;
import io.argos.server.integrations.spi.snmp.Oid;
import java.net.InetAddress;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * A registered network device ({@code ndm_devices}, V034): the operator's settings and the last
 * inventory.
 *
 * @param id the device id
 * @param entityId the NETWORK_DEVICE entity
 * @param identityKey the identity key
 * @param namespace the namespace
 * @param address the management address
 * @param port the UDP port
 * @param displayName the display name
 * @param credentialId the pinned credential, or null (automatic)
 * @param credentialLearnt the credential automatic selection found, or null
 * @param profilePin the pinned profile, or null
 * @param items per item id
 * @param ping the ping settings
 * @param interfaceRules the interface selection rules
 * @param tags operator tags
 * @param enabled whether it is polled
 * @param source manual, csv or discovery
 * @param pinned kept by the operator (discovery lifecycle)
 * @param discoveryRangeId the discovery range that found it, or null
 * @param inventory the last inventory
 * @param engineId the v3 engine ID (hex), or null
 * @param engineBoots the v3 engine boots, or -1
 * @param profileName the selected profile, or null
 * @param profileVersion its version, or 0
 * @param counterBits 64, 32 or 0 (unknown)
 * @param state unknown, up, unresponsive or down
 * @param stateSince when the state began, or null
 * @param lastPollAt the last poll, or null
 * @param lastInventoryAt the last inventory, or null
 * @param missingCount discovery misses in a row
 * @param inactiveSince when discovery made it inactive, or null
 * @param createdAt created
 * @param updatedAt last changed by an operator
 */
public record NdmDevice(
    UUID id,
    long entityId,
    String identityKey,
    String namespace,
    InetAddress address,
    int port,
    String displayName,
    @Nullable UUID credentialId,
    @Nullable UUID credentialLearnt,
    @Nullable String profilePin,
    Map<String, ItemSetting> items,
    PingSettings ping,
    InterfaceRules interfaceRules,
    Map<String, String> tags,
    boolean enabled,
    String source,
    boolean pinned,
    @Nullable UUID discoveryRangeId,
    Inventory inventory,
    @Nullable String engineId,
    long engineBoots,
    @Nullable String profileName,
    int profileVersion,
    int counterBits,
    String state,
    @Nullable Instant stateSince,
    @Nullable Instant lastPollAt,
    @Nullable Instant lastInventoryAt,
    int missingCount,
    @Nullable Instant inactiveSince,
    Instant createdAt,
    Instant updatedAt) {

  /** Copies the maps. */
  public NdmDevice {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(address, "address");
    items = java.util.Collections.unmodifiableMap(new TreeMap<>(items));
    tags = java.util.Collections.unmodifiableMap(new TreeMap<>(tags));
    Objects.requireNonNull(ping, "ping");
    Objects.requireNonNull(interfaceRules, "interfaceRules");
    Objects.requireNonNull(inventory, "inventory");
  }

  /** The parsed sysObjectID, or null. */
  public @Nullable Oid sysObjectIdOid() {
    String s = inventory.sysObjectId();
    return s == null || !Oid.isValid(s) ? null : Oid.parse(s);
  }

  /**
   * The ping settings (C-307 (13) PD-7: no ICMP in v1).
   *
   * @param method {@code auto} (ICMP when available, else none), {@code tcp} or {@code off}
   * @param tcpPorts the operator's TCP ports (at most 4)
   */
  public record PingSettings(String method, List<Integer> tcpPorts) {

    /** The default. */
    public static final PingSettings DEFAULT = new PingSettings("auto", List.of());

    /** Copies the list. */
    public PingSettings {
      Objects.requireNonNull(method, "method");
      tcpPorts = List.copyOf(tcpPorts);
    }
  }

  /**
   * Interface selection rules of one device (docs/24 section 5.6), on top of the defaults.
   *
   * @param includeTypes ifTypes to include (empty: all)
   * @param excludeTypes ifTypes to exclude
   * @param includeName ifName pattern to include, or null
   * @param excludeName ifName pattern to exclude, or null
   * @param includeAlias ifAlias pattern to include, or null
   * @param excludeAlias ifAlias pattern to exclude, or null
   * @param extended whether the extended metric group is on (default true)
   */
  public record InterfaceRules(
      List<Integer> includeTypes,
      List<Integer> excludeTypes,
      @Nullable String includeName,
      @Nullable String excludeName,
      @Nullable String includeAlias,
      @Nullable String excludeAlias,
      boolean extended) {

    /** No rules. */
    public static final InterfaceRules DEFAULT =
        new InterfaceRules(List.of(), List.of(), null, null, null, null, true);

    /** Copies the lists. */
    public InterfaceRules {
      includeTypes = List.copyOf(includeTypes);
      excludeTypes = List.copyOf(excludeTypes);
    }
  }

  /**
   * The last inventory of the system group and the profile metadata.
   *
   * @param sysObjectId sysObjectID
   * @param sysName sysName
   * @param sysDescr sysDescr
   * @param sysContact sysContact per the privacy mode (null by default)
   * @param sysLocation sysLocation per the privacy mode (masked by default)
   * @param vendor the vendor key
   * @param model the model
   * @param osVersion the OS version
   * @param serial the serial number
   */
  public record Inventory(
      @Nullable String sysObjectId,
      @Nullable String sysName,
      @Nullable String sysDescr,
      @Nullable String sysContact,
      @Nullable String sysLocation,
      @Nullable String vendor,
      @Nullable String model,
      @Nullable String osVersion,
      @Nullable String serial) {

    /** Nothing known. */
    public static final Inventory EMPTY =
        new Inventory(null, null, null, null, null, null, null, null, null);
  }
}
