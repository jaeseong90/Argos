/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.snmp;

import java.util.List;
import java.util.Locale;

/**
 * Entity tags and metric labels of network device monitoring (docs/24 sections 6, 9.1). The first
 * five are reserved unified tags (ADR-0011 C-307 (13) PD-2, {@code MetricTags.RESERVED}): in a
 * query or an inhibition rule they refer to the series' entity, so "device down suppresses the
 * alerts of the same device" is a same-label rule.
 */
public final class NdmTags {

  private NdmTags() {}

  /** Reserved: the device's display name (devices and their interfaces). */
  public static final String DEVICE = "device";

  /** Reserved: the device namespace. */
  public static final String DEVICE_NAMESPACE = "device_namespace";

  /** Reserved: the vendor (from the sysObjectID enterprise number or the profile). */
  public static final String DEVICE_VENDOR = "device_vendor";

  /** Reserved: the device type ({@link DeviceType}). */
  public static final String DEVICE_TYPE = "device_type";

  /** Reserved: the interface name (interfaces). */
  public static final String INTERFACE = "interface";

  /** The device model (entity tag, not reserved). */
  public static final String DEVICE_MODEL = "device_model";

  /** The interface type name (entity tag of interfaces). */
  public static final String IF_TYPE = "if_type";

  /** {@code true} or {@code false}: the interface is critical (docs/24 section 6.5). */
  public static final String INTERFACE_CRITICAL = "interface_critical";

  /** The reserved keys added by PD-2. */
  public static final List<String> RESERVED =
      List.of(DEVICE, DEVICE_NAMESPACE, DEVICE_VENDOR, DEVICE_TYPE, INTERFACE);

  /** Device types of profiles and the device list. */
  public enum DeviceType {
    ROUTER,
    SWITCH,
    FIREWALL,
    LOAD_BALANCER,
    WIRELESS,
    SERVER,
    STORAGE,
    UPS,
    PRINTER,
    OTHER;

    /** The stored and API name. */
    public String key() {
      return name().toLowerCase(Locale.ROOT);
    }

    /** The type of a name; {@link #OTHER} for an unknown or empty one. */
    public static DeviceType ofOrOther(String key) {
      String k = key == null ? "" : key.strip().toLowerCase(Locale.ROOT);
      for (DeviceType t : values()) {
        if (t.key().equals(k)) {
          return t;
        }
      }
      return OTHER;
    }
  }
}
