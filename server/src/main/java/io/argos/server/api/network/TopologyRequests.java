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

  /** Area boxes, text notes and sub-map nodes of a map at most, each (docs/26 section 3.4). */
  static final int MAX_ANNOTATIONS = 50;

  /** Characters of an area box name. */
  static final int MAX_AREA_NAME = 64;

  /** Characters of a text note. */
  static final int MAX_NOTE_TEXT = 256;

  /** Characters of a manual link description. */
  static final int MAX_LINK_DESCRIPTION = 128;

  /** The colours of an area box. */
  static final Set<String> AREA_COLORS = Set.of("blue", "green", "orange", "red", "purple", "gray");

  private static final Pattern ANNOTATION_ID = Pattern.compile(TopologyDtos.ANNOTATION_ID_PATTERN);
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
   * @param annotations the area boxes, notes and sub-map nodes
   */
  record MapDraft(
      String name,
      @Nullable String description,
      TopologyScope scope,
      String layoutMode,
      Map<String, int[]> layout,
      @Nullable Integer version,
      TopologyDtos.Annotations annotations) {}

  /**
   * A validated manual link request.
   *
   * @param aDevice the first NETWORK_DEVICE entity
   * @param aIfIndex the interface of the first device, or null
   * @param bDevice the second NETWORK_DEVICE entity
   * @param bIfIndex the interface of the second device, or null
   * @param description the description, or null
   * @param version the version read (replace), or null (create)
   */
  record LinkDraft(
      long aDevice,
      @Nullable Long aIfIndex,
      long bDevice,
      @Nullable Long bIfIndex,
      @Nullable String description,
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
    TopologyDtos.Annotations annotations = annotations(body.annotations(), e);
    e.throwIfAny();
    return new MapDraft(name, description, scope, mode, layout, body.version(), annotations);
  }

  /** The annotations of a map request (docs/26 section 3.3). */
  static TopologyDtos.Annotations annotations(
      TopologyDtos.@Nullable AnnotationsRequest a, Errors e) {
    if (a == null) {
      return TopologyDtos.Annotations.NONE;
    }
    Set<String> ids = new LinkedHashSet<>();
    List<TopologyDtos.AreaBox> areas = new ArrayList<>();
    if (a.areas() != null) {
      if (a.areas().size() > MAX_ANNOTATIONS) {
        throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "A map holds at most 50 area boxes")
            .detail("annotations.areas", "too_many");
      }
      for (int i = 0; i < a.areas().size(); i++) {
        TopologyDtos.AreaBoxRequest r = a.areas().get(i);
        String f = "annotations.areas[" + i + "]";
        if (r == null) {
          e.add(f, "required");
          continue;
        }
        String id = annotationId(r.id(), f + ".id", ids, e);
        int x = coordinate(r.x(), f + ".x", 0, e);
        int y = coordinate(r.y(), f + ".y", 0, e);
        int w = coordinate(r.w(), f + ".w", 1, e);
        int h = coordinate(r.h(), f + ".h", 1, e);
        String n = name(r.name(), f + ".name", MAX_AREA_NAME, e);
        String color = r.color() == null ? "blue" : r.color();
        if (!AREA_COLORS.contains(color)) {
          e.add(f + ".color", "invalid");
        }
        areas.add(new TopologyDtos.AreaBox(id, x, y, w, h, n, color));
      }
    }
    List<TopologyDtos.TextNote> notes = new ArrayList<>();
    if (a.notes() != null) {
      if (a.notes().size() > MAX_ANNOTATIONS) {
        throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "A map holds at most 50 text notes")
            .detail("annotations.notes", "too_many");
      }
      for (int i = 0; i < a.notes().size(); i++) {
        TopologyDtos.TextNoteRequest r = a.notes().get(i);
        String f = "annotations.notes[" + i + "]";
        if (r == null) {
          e.add(f, "required");
          continue;
        }
        String id = annotationId(r.id(), f + ".id", ids, e);
        int x = coordinate(r.x(), f + ".x", 0, e);
        int y = coordinate(r.y(), f + ".y", 0, e);
        String text = r.text() == null ? null : r.text().strip();
        if (text == null || text.isEmpty() || text.length() > MAX_NOTE_TEXT) {
          e.add(f + ".text", text == null ? "required" : "length");
          text = "";
        } else if (controlMultiline(text)) {
          e.add(f + ".text", "control_character");
        }
        notes.add(new TopologyDtos.TextNote(id, x, y, text));
      }
    }
    List<TopologyDtos.SubmapNode> submaps = new ArrayList<>();
    if (a.submaps() != null) {
      if (a.submaps().size() > MAX_ANNOTATIONS) {
        throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "A map holds at most 50 sub-map nodes")
            .detail("annotations.submaps", "too_many");
      }
      for (int i = 0; i < a.submaps().size(); i++) {
        TopologyDtos.SubmapNodeRequest r = a.submaps().get(i);
        String f = "annotations.submaps[" + i + "]";
        if (r == null) {
          e.add(f, "required");
          continue;
        }
        String id = annotationId(r.id(), f + ".id", ids, e);
        int x = coordinate(r.x(), f + ".x", 0, e);
        int y = coordinate(r.y(), f + ".y", 0, e);
        String mapId = r.mapId() == null ? "" : r.mapId().strip();
        try {
          if (mapId.length() != 36) {
            throw new IllegalArgumentException("map_id");
          }
          mapId = java.util.UUID.fromString(mapId).toString();
        } catch (IllegalArgumentException ex) {
          e.add(f + ".map_id", "invalid");
        }
        submaps.add(new TopologyDtos.SubmapNode(id, x, y, mapId));
      }
    }
    return new TopologyDtos.Annotations(
        List.copyOf(areas),
        List.copyOf(notes),
        List.copyOf(submaps),
        Boolean.TRUE.equals(a.utilizationLabels()));
  }

  private static String annotationId(@Nullable String id, String field, Set<String> ids, Errors e) {
    if (id == null || !ANNOTATION_ID.matcher(id).matches()) {
      e.add(field, "invalid");
      return id == null ? "" : id;
    }
    if (!ids.add(id)) {
      e.add(field, "duplicate");
    }
    return id;
  }

  private static int coordinate(@Nullable Integer v, String field, int min, Errors e) {
    if (v == null) {
      e.add(field, "required");
      return min;
    }
    if (v < min || v > MAX_COORDINATE) {
      e.add(field, "out_of_range");
      return min;
    }
    return v;
  }

  /** A manual link request; {@code replace} requires the version. */
  static LinkDraft link(TopologyDtos.@Nullable ManualLinkRequest body, boolean replace) {
    if (body == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("body", "required");
    }
    Errors e = new Errors();
    long a = device(body.aDevice(), "a_device", e);
    long b = device(body.bDevice(), "b_device", e);
    if (body.aIfIndex() != null && body.aIfIndex() < 0) {
      e.add("a_if_index", "invalid");
    }
    if (body.bIfIndex() != null && body.bIfIndex() < 0) {
      e.add("b_if_index", "invalid");
    }
    String description = optionalText(body.description(), "description", MAX_LINK_DESCRIPTION, e);
    if (description != null && control(description)) {
      e.add("description", "control_character");
    }
    if (replace && body.version() == null) {
      e.add("version", "required");
    }
    e.throwIfAny();
    if (a == b) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("b_device", "same_device");
    }
    return new LinkDraft(a, body.aIfIndex(), b, body.bIfIndex(), description, body.version());
  }

  private static long device(@Nullable String id, String field, Errors e) {
    if (id == null || id.isBlank()) {
      e.add(field, "required");
      return -1;
    }
    try {
      return EntityIds.parse(id.strip());
    } catch (IllegalArgumentException ex) {
      e.add(field, "invalid");
      return -1;
    }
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
