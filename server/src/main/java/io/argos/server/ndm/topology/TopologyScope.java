/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.topology;

import java.util.List;
import java.util.Locale;
import java.util.TreeSet;

/**
 * The devices a topology graph covers (docs/25 sections 1 and 2.4): values of one filter are
 * alternatives, filters combine; an empty filter does not restrict. Unmanaged neighbours and
 * administrator dependencies are drawn when their switches are on; {@code utilThreshold} is the
 * high utilisation threshold of the links.
 *
 * @param teams team names (case ignored)
 * @param namespaces device namespaces
 * @param deviceTypes profile device types ({@code router}, {@code switch}, ...)
 * @param tags {@code key} or {@code key:value}
 * @param devices NETWORK_DEVICE entity ids
 * @param includeUnmanaged draw LLDP and CDP neighbours that are not Argos devices
 * @param includeDependencies draw administrator dependencies between devices without a link
 * @param utilThreshold percent, 50 to 99
 */
public record TopologyScope(
    List<String> teams,
    List<String> namespaces,
    List<String> deviceTypes,
    List<String> tags,
    List<Long> devices,
    boolean includeUnmanaged,
    boolean includeDependencies,
    int utilThreshold) {

  /** The default high utilisation threshold, percent. */
  public static final int DEFAULT_UTIL_THRESHOLD = 80;

  /** The lowest threshold. */
  public static final int MIN_UTIL_THRESHOLD = 50;

  /** The highest threshold. */
  public static final int MAX_UTIL_THRESHOLD = 99;

  /** Devices a scope names at most. */
  public static final int MAX_DEVICES = 500;

  /** Values of one other filter at most. */
  public static final int MAX_VALUES = 50;

  /** Every device, with unmanaged neighbours and dependencies, threshold 80. */
  public static final TopologyScope ALL =
      new TopologyScope(
          List.of(),
          List.of(),
          List.of(),
          List.of(),
          List.of(),
          true,
          true,
          DEFAULT_UTIL_THRESHOLD);

  /** Copies the lists. */
  public TopologyScope {
    teams = teams == null ? List.of() : List.copyOf(teams);
    namespaces = namespaces == null ? List.of() : List.copyOf(namespaces);
    deviceTypes = deviceTypes == null ? List.of() : List.copyOf(deviceTypes);
    tags = tags == null ? List.of() : List.copyOf(tags);
    devices = devices == null ? List.of() : List.copyOf(devices);
  }

  /** Whether no filter restricts the devices. */
  public boolean unfiltered() {
    return teams.isEmpty()
        && namespaces.isEmpty()
        && deviceTypes.isEmpty()
        && tags.isEmpty()
        && devices.isEmpty();
  }

  /**
   * Whether a device matches every filter.
   *
   * @param entityId its entity
   * @param namespace its namespace
   * @param type its device type, or null
   * @param teamNames its teams by name
   * @param deviceTags its tags
   */
  public boolean matches(
      long entityId,
      String namespace,
      String type,
      List<String> teamNames,
      java.util.Map<String, String> deviceTags) {
    if (!devices.isEmpty() && !devices.contains(entityId)) {
      return false;
    }
    if (!namespaces.isEmpty() && !namespaces.contains(namespace)) {
      return false;
    }
    if (!deviceTypes.isEmpty() && (type == null || !deviceTypes.contains(type))) {
      return false;
    }
    if (!teams.isEmpty()) {
      boolean any = false;
      for (String t : teamNames) {
        for (String want : teams) {
          if (want.equalsIgnoreCase(t)) {
            any = true;
            break;
          }
        }
      }
      if (!any) {
        return false;
      }
    }
    if (!tags.isEmpty()) {
      boolean any = false;
      for (String tag : tags) {
        int colon = tag.indexOf(':');
        String key = colon < 0 ? tag : tag.substring(0, colon);
        String value = colon < 0 ? null : tag.substring(colon + 1);
        String v = deviceTags == null ? null : deviceTags.get(key);
        if (v != null && (value == null || value.equals(v))) {
          any = true;
          break;
        }
      }
      if (!any) {
        return false;
      }
    }
    return true;
  }

  /** A canonical text of the scope (a cache key part: order and case of values ignored). */
  public String key() {
    StringBuilder b = new StringBuilder();
    b.append("t=").append(sorted(teams, true));
    b.append(";n=").append(sorted(namespaces, false));
    b.append(";y=").append(sorted(deviceTypes, false));
    b.append(";g=").append(sorted(tags, false));
    b.append(";d=").append(new TreeSet<>(devices));
    b.append(";u=").append(includeUnmanaged);
    b.append(";p=").append(includeDependencies);
    b.append(";h=").append(utilThreshold);
    return b.toString();
  }

  private static String sorted(List<String> values, boolean lower) {
    TreeSet<String> s = new TreeSet<>();
    for (String v : values) {
      s.add(lower ? v.toLowerCase(Locale.ROOT) : v);
    }
    return s.toString();
  }
}
