/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.network;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.integrations.spi.snmp.NdmTags;
import io.argos.server.ndm.topology.TopologyScope;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The input rules of the topology API (docs/25 sections 1 and 2.4): scope filters, map names,
 * descriptions and layouts. Every invalid field answers {@code 400 invalid_request} with one detail
 * per field; the map count and the layout size beyond their limits answer {@code limit_exceeded}.
 */
final class TopologyRequests {

  private TopologyRequests() {}

  /** Characters of a map name. */
  static final int MAX_NAME = 64;

  /** Characters of a map description. */
  static final int MAX_DESCRIPTION = 256;

  /** Positions of a layout. */
  static final int MAX_POSITIONS = 600;

  /** The highest coordinate. */
  static final int MAX_COORDINATE = 10_000;

  /** Characters of a filter value. */
  static final int MAX_VALUE = 160;

  private static final Pattern NODE_ID = Pattern.compile(TopologyDtos.NODE_ID_PATTERN);
  private static final Set<String> TYPES = deviceTypes();

  /**
   * A validated map request.
   *
   * @param name the name
   * @param description the description, or null
   * @param scope the scope
   * @param layoutMode auto or manual
   * @param layout node id to [x, y]
   * @param version the version read (replace), or null (create)
   */
  record MapDraft(
      String name,
      @Nullable String description,
      TopologyScope scope,
      String layoutMode,
      Map<String, int[]> layout,
      @Nullable Integer version) {}

  /** The scope of the graph's query parameters. */
  static TopologyScope scope(
      @Nullable List<String> team,
      @Nullable List<String> namespace,
      @Nullable List<String> type,
      @Nullable List<String> tag,
      @Nullable List<String> device,
      @Nullable Boolean includeUnmanaged,
      @Nullable Boolean includeDependencies,
      @Nullable Integer utilThreshold) {
    Errors e = new Errors();
    TopologyScope s =
        scope(
            "",
            team,
            namespace,
            type,
            tag,
            device,
            includeUnmanaged,
            includeDependencies,
            utilThreshold,
            e,
            Map.of(
                "teams",
                "team",
                "namespaces",
                "namespace",
                "device_types",
                "type",
                "tags",
                "tag",
                "devices",
                "device"));
    e.throwIfAny();
    return s;
  }

  /** A threshold of 50 to 99. */
  static int threshold(int value, String field) {
    if (value < TopologyScope.MIN_UTIL_THRESHOLD || value > TopologyScope.MAX_UTIL_THRESHOLD) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail(field, "out_of_range");
    }
    return value;
  }

  /** A map request; {@code replace} requires the version. */
  static MapDraft map(TopologyDtos.@Nullable MapRequest body, boolean replace) {
    if (body == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("body", "required");
    }
    Errors e = new Errors();
    String name = name(body.name(), "name", MAX_NAME, e);
    String description = optionalText(body.description(), "description", MAX_DESCRIPTION, e);
    TopologyDtos.ScopeRequest s = body.scope();
    TopologyScope scope =
        s == null
            ? TopologyScope.ALL
            : scope(
                "scope.",
                s.teams(),
                s.namespaces(),
                s.deviceTypes(),
                s.tags(),
                s.devices(),
                s.includeUnmanaged(),
                s.includeDependencies(),
                s.utilThreshold(),
                e,
                Map.of());
    String mode = body.layoutMode() == null ? "auto" : body.layoutMode();
    if (!mode.equals("auto") && !mode.equals("manual")) {
      e.add("layout_mode", "invalid");
    }
    Map<String, int[]> layout = new LinkedHashMap<>();
    if (body.layout() != null) {
      if (body.layout().size() > MAX_POSITIONS) {
        throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "A map holds at most 600 positions")
            .detail("layout", "too_many");
      }
      for (Map.Entry<String, List<Integer>> p : body.layout().entrySet()) {
        if (p.getKey() == null || !NODE_ID.matcher(p.getKey()).matches()) {
          e.add("layout", "invalid_node_id");
          break;
        }
        List<Integer> xy = p.getValue();
        if (xy == null
            || xy.size() != 2
            || xy.get(0) == null
            || xy.get(1) == null
            || xy.get(0) < 0
            || xy.get(1) < 0
            || xy.get(0) > MAX_COORDINATE
            || xy.get(1) > MAX_COORDINATE) {
          e.add("layout." + p.getKey(), "invalid_position");
          continue;
        }
        layout.put(p.getKey(), new int[] {xy.get(0), xy.get(1)});
      }
    }
    if (replace && body.version() == null) {
      e.add("version", "required");
    }
    e.throwIfAny();
    return new MapDraft(name, description, scope, mode, layout, body.version());
  }

  private static TopologyScope scope(
      String prefix,
      @Nullable List<String> teams,
      @Nullable List<String> namespaces,
      @Nullable List<String> types,
      @Nullable List<String> tags,
      @Nullable List<String> devices,
      @Nullable Boolean includeUnmanaged,
      @Nullable Boolean includeDependencies,
      @Nullable Integer utilThreshold,
      Errors e,
      Map<String, String> paramNames) {
    List<String> t = values(prefix, "teams", teams, e, paramNames);
    List<String> n = values(prefix, "namespaces", namespaces, e, paramNames);
    List<String> y = values(prefix, "device_types", types, e, paramNames);
    for (String type : y) {
      if (!TYPES.contains(type)) {
        e.add(field(prefix, "device_types", paramNames), "unknown_type");
        break;
      }
    }
    List<String> g = values(prefix, "tags", tags, e, paramNames);
    List<Long> d = new ArrayList<>();
    if (devices != null) {
      Set<Long> seen = new LinkedHashSet<>();
      for (String id : devices) {
        if (id == null || id.isBlank()) {
          continue;
        }
        try {
          seen.add(EntityIds.parse(id.strip()));
        } catch (IllegalArgumentException ex) {
          e.add(field(prefix, "devices", paramNames), "invalid_id");
          break;
        }
      }
      if (seen.size() > TopologyScope.MAX_DEVICES) {
        e.add(field(prefix, "devices", paramNames), "too_many");
      }
      d.addAll(seen);
    }
    int threshold = TopologyScope.DEFAULT_UTIL_THRESHOLD;
    if (utilThreshold != null) {
      if (utilThreshold < TopologyScope.MIN_UTIL_THRESHOLD
          || utilThreshold > TopologyScope.MAX_UTIL_THRESHOLD) {
        e.add(field(prefix, "util_threshold", paramNames), "out_of_range");
      } else {
        threshold = utilThreshold;
      }
    }
    return new TopologyScope(
        t,
        n,
        y,
        g,
        d,
        includeUnmanaged == null || includeUnmanaged,
        includeDependencies == null || includeDependencies,
        threshold);
  }

  private static List<String> values(
      String prefix,
      String name,
      @Nullable List<String> values,
      Errors e,
      Map<String, String> paramNames) {
    List<String> out = new ArrayList<>();
    if (values == null) {
      return out;
    }
    Set<String> seen = new LinkedHashSet<>();
    for (String v : values) {
      if (v == null || v.isBlank()) {
        continue;
      }
      String s = v.strip();
      if (s.length() > MAX_VALUE || control(s)) {
        e.add(field(prefix, name, paramNames), "invalid_value");
        return out;
      }
      seen.add(s);
    }
    if (seen.size() > TopologyScope.MAX_VALUES) {
      e.add(field(prefix, name, paramNames), "too_many");
    }
    out.addAll(seen);
    return out;
  }

  private static String field(String prefix, String name, Map<String, String> paramNames) {
    return prefix + paramNames.getOrDefault(name, name);
  }

  static String name(@Nullable String value, String field, int max, Errors e) {
    if (value == null) {
      e.add(field, "required");
      return "";
    }
    String s = value.strip();
    if (s.isEmpty() || s.length() > max) {
      e.add(field, "length");
    } else if (control(s)) {
      e.add(field, "control_character");
    }
    return s;
  }

  static @Nullable String optionalText(@Nullable String value, String field, int max, Errors e) {
    if (value == null || value.isBlank()) {
      return null;
    }
    String s = value.strip();
    if (s.length() > max) {
      e.add(field, "length");
    } else if (controlMultiline(s)) {
      e.add(field, "control_character");
    }
    return s;
  }

  /** Control characters (U+0000 to U+001F, U+007F). */
  static boolean control(String s) {
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c < 0x20 || c == 0x7f) {
        return true;
      }
    }
    return false;
  }

  private static boolean controlMultiline(String s) {
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if ((c < 0x20 || c == 0x7f) && c != '\n' && c != '\t' && c != '\r') {
        return true;
      }
    }
    return false;
  }

  private static Set<String> deviceTypes() {
    Set<String> s = new LinkedHashSet<>();
    for (NdmTags.DeviceType t : NdmTags.DeviceType.values()) {
      s.add(t.key());
    }
    return Set.copyOf(s);
  }

  /** Field errors, the first reason per field. */
  static final class Errors {
    private final Map<String, String> byField = new LinkedHashMap<>();

    void add(String field, String reason) {
      if (byField.size() < 100) {
        byField.putIfAbsent(field, reason);
      }
    }

    void throwIfAny() {
      if (byField.isEmpty()) {
        return;
      }
      ApiException ex = new ApiException(ErrorCode.INVALID_REQUEST);
      byField.forEach(ex::detail);
      throw ex;
    }
  }
}
