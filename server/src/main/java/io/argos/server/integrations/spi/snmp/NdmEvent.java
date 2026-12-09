/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.spi.snmp;

import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * A device or interface state event (ClickHouse {@code ndm_event}, docs/24 section 9.3).
 *
 * @param ts when it happened (server time)
 * @param deviceEntityId the NETWORK_DEVICE entity
 * @param interfaceEntityId the NETWORK_INTERFACE entity, or 0
 * @param type the event type
 * @param from the state before (a short code such as {@code up}), or null
 * @param to the state after, or null
 * @param detail a short English detail (cut to {@link #MAX_DETAIL} characters), or null
 */
public record NdmEvent(
    Instant ts,
    long deviceEntityId,
    long interfaceEntityId,
    Type type,
    @Nullable String from,
    @Nullable String to,
    @Nullable String detail) {

  /** Longest detail (1 KiB of ASCII). */
  public static final int MAX_DETAIL = 1024;

  /** Checks and cuts. */
  public NdmEvent {
    Objects.requireNonNull(ts, "ts");
    Objects.requireNonNull(type, "type");
    from = cut(from, 64);
    to = cut(to, 64);
    detail = cut(detail, MAX_DETAIL);
  }

  private static @Nullable String cut(@Nullable String s, int max) {
    return s == null || s.length() <= max ? s : s.substring(0, max);
  }

  /** Event types (stored names). */
  public enum Type {
    /** {@code snmp_device_down} became 1. */
    DEVICE_DOWN,
    /** {@code snmp_device_down} became 0. */
    DEVICE_UP,
    /** SNMP stopped answering while ping still works. */
    SNMP_UNRESPONSIVE,
    /** sysUpTime went back or engineBoots went up, or a coldStart/warmStart trap. */
    REBOOT,
    /** An interface's derived status changed (docs/24 section 6.4). */
    IF_STATE,
    /** An interface's speed changed. */
    SPEED_CHANGE,
    /** Another profile was selected. */
    PROFILE_CHANGED,
    /** Interfaces or hardware were added or removed. */
    INVENTORY_CHANGED,
    /** The v3 engine ID changed (device replaced). */
    ENGINE_ID_CHANGED,
    /** Discovery found the device. */
    DISCOVERED,
    /** Discovery did not find the device three times in a row. */
    MISSING;

    /** The stored name. */
    public String key() {
      return name().toLowerCase(Locale.ROOT);
    }
  }
}
