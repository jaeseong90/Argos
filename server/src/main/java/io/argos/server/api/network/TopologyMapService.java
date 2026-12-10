/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.network;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.audit.AuditResult;
import io.argos.server.audit.AuditService;
import io.argos.server.audit.Target;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.ndm.topology.TopologyScope;
import io.argos.server.storage.postgres.ndm.TopologyMapRepository;
import io.argos.server.storage.postgres.ndm.TopologyMapRepository.StoredMap;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Saved topology maps (docs/25 section 2.4): at most {@value #MAX_MAPS}, unique names ignoring
 * case, optimistic locking by {@code version} (409 {@code version_conflict}), audit {@code
 * TOPOLOGY_MAP_CHANGED} (SEC-133). The stored scope names devices by entity id; a device that is
 * gone or hidden simply does not match (the graph shows what the reader may see). A reader is not
 * told which hidden devices a map names (SEC-132): their ids are left out of the scope and the
 * layout of every answer and only counted in {@code hidden_devices}, and a replace keeps them (the
 * reader cannot remove what they cannot see).
 */
@Service
public class TopologyMapService {

  /** Maps at most. */
  static final int MAX_MAPS = 100;

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final TopologyMapRepository repository;
  private final NetworkQueries queries;
  private final AuditService audit;
  private final Clock clock;

  public TopologyMapService(
      TopologyMapRepository repository, NetworkQueries queries, AuditService audit, Clock clock) {
    this.repository = repository;
    this.queries = queries;
    this.audit = audit;
    this.clock = clock;
  }

  /**
   * What a reader may see of a map: the scope and the layout without the entity ids of devices the
   * reader may not see, and how many such devices the map names.
   */
  record Seen(TopologyScope scope, Map<String, List<Integer>> layout, Set<Long> hidden) {}

  Seen seen(StoredMap m, ArgosPrincipal p) {
    TopologyScope s = scope(m);
    Map<String, List<Integer>> layout = layout(m);
    Set<Long> hidden = hidden(p, s.devices(), layout.keySet());
    if (hidden.isEmpty()) {
      return new Seen(s, layout, hidden);
    }
    Map<String, List<Integer>> shown = new LinkedHashMap<>();
    layout.forEach(
        (k, v) -> {
          Long id = entityKey(k);
          if (id == null || !hidden.contains(id)) {
            shown.put(k, v);
          }
        });
    return new Seen(withDevices(s, without(s.devices(), hidden)), shown, hidden);
  }

  /** The entity ids among {@code devices} and the layout keys that {@code p} may not see. */
  private Set<Long> hidden(ArgosPrincipal p, Collection<Long> devices, Collection<String> keys) {
    Set<Long> named = new LinkedHashSet<>(devices);
    for (String k : keys) {
      Long id = entityKey(k);
      if (id != null) {
        named.add(id);
      }
    }
    if (named.isEmpty()) {
      return Set.of();
    }
    named.removeAll(queries.visibleIds(p, named));
    return named;
  }

  /** The entity id of a device node id, or null for an unmanaged node. */
  static @Nullable Long entityKey(String nodeId) {
    if (nodeId.startsWith("u:")) {
      return null;
    }
    try {
      return EntityIds.parse(nodeId);
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  private static List<Long> without(List<Long> devices, Set<Long> hidden) {
    return devices.stream().filter(d -> !hidden.contains(d)).toList();
  }

  private static TopologyScope withDevices(TopologyScope s, List<Long> devices) {
    return new TopologyScope(
        s.teams(),
        s.namespaces(),
        s.deviceTypes(),
        s.tags(),
        devices,
        s.includeUnmanaged(),
        s.includeDependencies(),
        s.utilThreshold());
  }

  List<TopologyDtos.MapSummary> list(ArgosPrincipal p) {
    List<TopologyDtos.MapSummary> out = new ArrayList<>();
    for (StoredMap m : repository.list()) {
      Seen seen = seen(m, p);
      out.add(
          new TopologyDtos.MapSummary(
              m.id().toString(),
              m.name(),
              m.description(),
              scopeDto(seen.scope()),
              m.layoutMode(),
              seen.layout().size(),
              seen.hidden().size(),
              m.version(),
              m.updatedAt(),
              m.updatedBy()));
    }
    return out;
  }

  TopologyDtos.MapDetail get(UUID id, ArgosPrincipal p) {
    return detail(stored(id), p);
  }

  /** The stored map, or 404. */
  StoredMap stored(UUID id) {
    return repository.find(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
  }

  TopologyDtos.MapDetail create(TopologyRequests.MapDraft d, ArgosPrincipal p, Actor actor) {
    if (repository.count() >= MAX_MAPS) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "At most 100 topology maps")
          .detail("maps", "too_many");
    }
    checkSubmaps(d.annotations(), null);
    UUID id = UUID.randomUUID();
    try {
      repository.insert(
          id,
          d.name(),
          d.description(),
          scopeJson(d.scope()),
          layoutJson(d.layout()),
          annotationsJson(d.annotations()),
          d.layoutMode(),
          p.userId(),
          clock.instant());
    } catch (DuplicateKeyException e) {
      throw nameTaken();
    }
    StoredMap now = stored(id);
    audit.record(
        AuditEvent.TOPOLOGY_MAP_CHANGED,
        actor,
        target(now),
        AuditResult.success("created"),
        null,
        fields(now));
    return detail(now, p);
  }

  TopologyDtos.MapDetail update(
      UUID id, TopologyRequests.MapDraft request, ArgosPrincipal p, Actor actor) {
    StoredMap old = stored(id);
    TopologyRequests.MapDraft d = keepHidden(request, old, p);
    checkSubmaps(d.annotations(), id);
    boolean changed;
    try {
      changed =
          repository.update(
              id,
              Objects.requireNonNull(d.version()),
              d.name(),
              d.description(),
              scopeJson(d.scope()),
              layoutJson(d.layout()),
              annotationsJson(d.annotations()),
              d.layoutMode(),
              p.userId(),
              clock.instant());
    } catch (DuplicateKeyException e) {
      throw nameTaken();
    }
    if (!changed) {
      throw conflictOrGone(id);
    }
    StoredMap now = stored(id);
    Map<String, Object> before = fields(old);
    Map<String, Object> after = fields(now);
    Map<String, Object> was = new LinkedHashMap<>();
    Map<String, Object> is = new LinkedHashMap<>();
    for (String k : after.keySet()) {
      if (!Objects.equals(before.get(k), after.get(k))) {
        was.put(k, before.get(k));
        is.put(k, after.get(k));
      }
    }
    audit.record(
        AuditEvent.TOPOLOGY_MAP_CHANGED,
        actor,
        target(now),
        AuditResult.success("updated"),
        was,
        is);
    return detail(now, p);
  }

  /**
   * The replacement with the hidden devices of the stored map put back: the scope's device ids and
   * the positions of devices the reader may not see stay as they were.
   */
  private TopologyRequests.MapDraft keepHidden(
      TopologyRequests.MapDraft d, StoredMap old, ArgosPrincipal p) {
    TopologyScope was = scope(old);
    Map<String, List<Integer>> wasLayout = layout(old);
    Set<Long> hidden = hidden(p, was.devices(), wasLayout.keySet());
    if (hidden.isEmpty()) {
      return d;
    }
    List<Long> devices = new ArrayList<>(d.scope().devices());
    for (Long id : was.devices()) {
      if (hidden.contains(id) && !devices.contains(id)) {
        devices.add(id);
      }
    }
    if (devices.size() > TopologyScope.MAX_DEVICES) {
      throw new ApiException(
              ErrorCode.LIMIT_EXCEEDED,
              "A map names at most 500 devices, including those you cannot see")
          .detail("scope.devices", "too_many");
    }
    Map<String, int[]> layout = new LinkedHashMap<>(d.layout());
    wasLayout.forEach(
        (k, v) -> {
          Long id = entityKey(k);
          if (id != null && hidden.contains(id)) {
            layout.putIfAbsent(k, new int[] {v.get(0), v.get(1)});
          }
        });
    if (layout.size() > TopologyRequests.MAX_POSITIONS) {
      throw new ApiException(
              ErrorCode.LIMIT_EXCEEDED,
              "A map holds at most 600 positions, including those you cannot see")
          .detail("layout", "too_many");
    }
    return new TopologyRequests.MapDraft(
        d.name(),
        d.description(),
        withDevices(d.scope(), devices),
        d.layoutMode(),
        layout,
        d.version(),
        d.annotations());
  }

  /** Every sub-map node names a saved map (another one, or this one: {@code self}). */
  private void checkSubmaps(TopologyDtos.Annotations a, @Nullable UUID self) {
    ApiException e = null;
    for (int i = 0; i < a.submaps().size(); i++) {
      String mapId = a.submaps().get(i).mapId();
      UUID id = UUID.fromString(mapId);
      if (!id.equals(self) && repository.find(id).isEmpty()) {
        if (e == null) {
          e = new ApiException(ErrorCode.INVALID_REQUEST);
        }
        e.detail("annotations.submaps[" + i + "].map_id", "not_found");
      }
    }
    if (e != null) {
      throw e;
    }
  }

  void delete(UUID id, int version, Actor actor) {
    StoredMap old = stored(id);
    if (!repository.delete(id, version)) {
      throw conflictOrGone(id);
    }
    audit.record(
        AuditEvent.TOPOLOGY_MAP_CHANGED,
        actor,
        target(old),
        AuditResult.success("deleted"),
        fields(old),
        null);
  }

  private ApiException conflictOrGone(UUID id) {
    if (repository.find(id).isEmpty()) {
      return new ApiException(ErrorCode.NOT_FOUND);
    }
    return new ApiException(ErrorCode.VERSION_CONFLICT).detail("version", "stale");
  }

  private static ApiException nameTaken() {
    return new ApiException(ErrorCode.ALREADY_EXISTS, "A topology map with this name exists")
        .detail("name", "taken");
  }

  private static Target target(StoredMap m) {
    return new Target("topology_map", m.id().toString(), m.name());
  }

  private static Map<String, Object> fields(StoredMap m) {
    Map<String, Object> f = new LinkedHashMap<>();
    f.put("name", m.name());
    f.put("description", m.description());
    f.put("scope", scope(m).key());
    f.put("layout_mode", m.layoutMode());
    f.put("positions", layout(m).size());
    TopologyDtos.Annotations a = annotations(m);
    f.put("areas", a.areas().size());
    f.put("notes", a.notes().size());
    f.put("submaps", a.submaps().size());
    f.put("utilization_labels", a.utilizationLabels());
    return f;
  }

  TopologyDtos.MapDetail detail(StoredMap m, ArgosPrincipal p) {
    Seen seen = seen(m, p);
    return new TopologyDtos.MapDetail(
        m.id().toString(),
        m.name(),
        m.description(),
        scopeDto(seen.scope()),
        m.layoutMode(),
        seen.layout(),
        seen.hidden().size(),
        m.version(),
        annotations(m),
        m.createdAt(),
        m.updatedAt(),
        m.updatedBy());
  }

  /** The map of a graph answer: the positions the reader may see, and its sub-map states. */
  TopologyDtos.MapRef ref(StoredMap m, ArgosPrincipal p, List<TopologyDtos.SubmapStatus> submaps) {
    return new TopologyDtos.MapRef(
        m.id().toString(),
        m.name(),
        m.layoutMode(),
        seen(m, p).layout(),
        m.version(),
        annotations(m),
        submaps);
  }

  /** The stored map of a sub-map node, or null when it is gone. */
  @Nullable StoredMap submap(String mapId) {
    try {
      return repository.find(UUID.fromString(mapId)).orElse(null);
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  static TopologyDtos.Scope scopeDto(TopologyScope s) {
    return new TopologyDtos.Scope(
        s.teams(),
        s.namespaces(),
        s.deviceTypes(),
        s.tags(),
        s.devices().stream().map(EntityIds::format).toList(),
        s.includeUnmanaged(),
        s.includeDependencies(),
        s.utilThreshold());
  }

  // --- JSON of the stored columns ---

  static String annotationsJson(TopologyDtos.Annotations a) {
    ObjectNode o = JSON.createObjectNode();
    ArrayNode areas = o.putArray("areas");
    for (TopologyDtos.AreaBox b : a.areas()) {
      ObjectNode n = areas.addObject();
      n.put("id", b.id());
      n.put("x", b.x());
      n.put("y", b.y());
      n.put("w", b.w());
      n.put("h", b.h());
      n.put("name", b.name());
      n.put("color", b.color());
    }
    ArrayNode notes = o.putArray("notes");
    for (TopologyDtos.TextNote t : a.notes()) {
      ObjectNode n = notes.addObject();
      n.put("id", t.id());
      n.put("x", t.x());
      n.put("y", t.y());
      n.put("text", t.text());
    }
    ArrayNode submaps = o.putArray("submaps");
    for (TopologyDtos.SubmapNode m : a.submaps()) {
      ObjectNode n = submaps.addObject();
      n.put("id", m.id());
      n.put("x", m.x());
      n.put("y", m.y());
      n.put("map_id", m.mapId());
    }
    o.put("utilization_labels", a.utilizationLabels());
    return JSON.writeValueAsString(o);
  }

  /** The stored annotations (entries that do not read are left out). */
  static TopologyDtos.Annotations annotations(StoredMap m) {
    JsonNode o;
    try {
      o = m.annotationsJson() == null ? null : JSON.readTree(m.annotationsJson());
    } catch (RuntimeException e) {
      o = null;
    }
    if (o == null || !o.isObject()) {
      return TopologyDtos.Annotations.NONE;
    }
    List<TopologyDtos.AreaBox> areas = new ArrayList<>();
    for (JsonNode n : array(o.get("areas"))) {
      if (ints(n, "x", "y", "w", "h") && texts(n, "id", "name", "color")) {
        areas.add(
            new TopologyDtos.AreaBox(
                n.get("id").asString(),
                n.get("x").asInt(),
                n.get("y").asInt(),
                n.get("w").asInt(),
                n.get("h").asInt(),
                n.get("name").asString(),
                n.get("color").asString()));
      }
    }
    List<TopologyDtos.TextNote> notes = new ArrayList<>();
    for (JsonNode n : array(o.get("notes"))) {
      if (ints(n, "x", "y") && texts(n, "id", "text")) {
        notes.add(
            new TopologyDtos.TextNote(
                n.get("id").asString(),
                n.get("x").asInt(),
                n.get("y").asInt(),
                n.get("text").asString()));
      }
    }
    List<TopologyDtos.SubmapNode> submaps = new ArrayList<>();
    for (JsonNode n : array(o.get("submaps"))) {
      if (ints(n, "x", "y") && texts(n, "id", "map_id")) {
        submaps.add(
            new TopologyDtos.SubmapNode(
                n.get("id").asString(),
                n.get("x").asInt(),
                n.get("y").asInt(),
                n.get("map_id").asString()));
      }
    }
    JsonNode util = o.get("utilization_labels");
    return new TopologyDtos.Annotations(
        List.copyOf(areas),
        List.copyOf(notes),
        List.copyOf(submaps),
        util != null && util.isBoolean() && util.asBoolean());
  }

  private static List<JsonNode> array(@Nullable JsonNode a) {
    List<JsonNode> out = new ArrayList<>();
    if (a != null && a.isArray()) {
      for (JsonNode n : a) {
        if (n.isObject()) {
          out.add(n);
        }
      }
    }
    return out;
  }

  private static boolean ints(JsonNode n, String... fields) {
    for (String f : fields) {
      JsonNode v = n.get(f);
      if (v == null || !v.isInt()) {
        return false;
      }
    }
    return true;
  }

  private static boolean texts(JsonNode n, String... fields) {
    for (String f : fields) {
      JsonNode v = n.get(f);
      if (v == null || !v.isString()) {
        return false;
      }
    }
    return true;
  }

  static String scopeJson(TopologyScope s) {
    ObjectNode o = JSON.createObjectNode();
    o.set("teams", strings(s.teams()));
    o.set("namespaces", strings(s.namespaces()));
    o.set("device_types", strings(s.deviceTypes()));
    o.set("tags", strings(s.tags()));
    o.set("devices", strings(s.devices().stream().map(EntityIds::format).toList()));
    o.put("include_unmanaged", s.includeUnmanaged());
    o.put("include_dependencies", s.includeDependencies());
    o.put("util_threshold", s.utilThreshold());
    return JSON.writeValueAsString(o);
  }

  static String layoutJson(Map<String, int[]> layout) {
    ObjectNode o = JSON.createObjectNode();
    for (Map.Entry<String, int[]> e : layout.entrySet()) {
      ArrayNode xy = o.putArray(e.getKey());
      xy.add(e.getValue()[0]);
      xy.add(e.getValue()[1]);
    }
    return JSON.writeValueAsString(o);
  }

  /** The stored scope (unknown or broken values fall back to the defaults). */
  static TopologyScope scope(StoredMap m) {
    JsonNode o;
    try {
      o = JSON.readTree(m.scopeJson());
    } catch (RuntimeException e) {
      return TopologyScope.ALL;
    }
    List<Long> devices = new ArrayList<>();
    for (String id : list(o.get("devices"))) {
      try {
        devices.add(EntityIds.parse(id));
      } catch (IllegalArgumentException e) {
        // a broken id matches nothing
      }
    }
    JsonNode t = o.get("util_threshold");
    int threshold =
        t != null
                && t.isInt()
                && t.asInt() >= TopologyScope.MIN_UTIL_THRESHOLD
                && t.asInt() <= TopologyScope.MAX_UTIL_THRESHOLD
            ? t.asInt()
            : TopologyScope.DEFAULT_UTIL_THRESHOLD;
    return new TopologyScope(
        list(o.get("teams")),
        list(o.get("namespaces")),
        list(o.get("device_types")),
        list(o.get("tags")),
        devices,
        bool(o.get("include_unmanaged")),
        bool(o.get("include_dependencies")),
        threshold);
  }

  static Map<String, List<Integer>> layout(StoredMap m) {
    Map<String, List<Integer>> out = new LinkedHashMap<>();
    JsonNode o;
    try {
      o = JSON.readTree(m.layoutJson());
    } catch (RuntimeException e) {
      return out;
    }
    for (Map.Entry<String, JsonNode> e : o.properties()) {
      JsonNode xy = e.getValue();
      if (xy.isArray() && xy.size() == 2 && xy.get(0).isInt() && xy.get(1).isInt()) {
        out.put(e.getKey(), List.of(xy.get(0).asInt(), xy.get(1).asInt()));
      }
    }
    return out;
  }

  private static ArrayNode strings(List<String> values) {
    ArrayNode a = JSON.createArrayNode();
    values.forEach(a::add);
    return a;
  }

  private static List<String> list(@Nullable JsonNode a) {
    List<String> out = new ArrayList<>();
    if (a != null && a.isArray()) {
      for (JsonNode v : a) {
        if (v.isString()) {
          out.add(v.asString());
        }
      }
    }
    return out;
  }

  private static boolean bool(@Nullable JsonNode v) {
    return v == null || !v.isBoolean() || v.asBoolean();
  }
}
