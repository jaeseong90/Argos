/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.customdashboard;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.stats.ErrorStatsService;
import io.argos.server.api.stats.ExternalStatsService;
import io.argos.server.api.stats.ServiceStatsService;
import io.argos.server.api.stats.SqlStatsService;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The input rules of a user-defined dashboard (15 §9.14, ADR-0010 C-266; 14 §4.18): the title,
 * description and visibility, and the definition JSON with its layout grid and widgets.
 *
 * <p>The definition is parsed strictly: unknown fields, wrong types, values outside their range and
 * widget types or data choices outside the closed lists answer {@code 400 invalid_request} with one
 * detail per field (the JSON path, e.g. {@code definition.widgets[2].options.series}). Widget data
 * is picked from what Argos collects (the dashboard API series, the instance metric names, the
 * statistics sort fields, and the metric queries of the generic metric store: a metric name with
 * tag filters, aggregations and group-by keys, ADR-0011 C-295 (2)); there is no query language.
 * More than {@value #MAX_WIDGETS} widgets answer {@code 400 limit_exceeded}, a definition above
 * {@value #MAX_DEFINITION_BYTES} bytes of compact UTF-8 JSON {@code 400 payload_too_large}.
 * Application and instance ids are not checked against the catalogue: a widget of a deleted
 * application shows that it has no data.
 *
 * <pre>{@code
 * {"version": 1,
 *  "variables": {"apps": [3, 5], "env": "prod", "instance": null},
 *  "widgets": [
 *    {"id": "w1", "type": "timeseries", "title": "TPS", "x": 0, "y": 0, "w": 6, "h": 2,
 *     "options": {"source": "app", "app": "$apps", "series": ["tps"]}},
 *    {"id": "w2", "type": "note", "title": "", "x": 6, "y": 0, "w": 6, "h": 1,
 *     "options": {"text": "Runbook: call the on-duty DBA"}}]}
 * }</pre>
 */
public final class DashboardDefinitions {

  /** The definition format version this server writes and reads. */
  public static final int DEFINITION_VERSION = 1;

  /** Characters of a dashboard title (V015 {@code VARCHAR(120)}). */
  public static final int MAX_TITLE_CHARS = 120;

  /** Characters of a dashboard description (V015 {@code VARCHAR(500)}). */
  public static final int MAX_DESCRIPTION_CHARS = 500;

  /** Bytes of the definition as compact UTF-8 JSON. */
  public static final int MAX_DEFINITION_BYTES = 256 * 1024;

  /** Widgets of a definition. */
  public static final int MAX_WIDGETS = 50;

  /** Columns of the layout grid. */
  public static final int GRID_COLUMNS = 12;

  /** Narrowest widget, in columns. */
  public static final int MIN_WIDTH = 2;

  /** Lowest widget, in rows. */
  public static final int MIN_HEIGHT = 1;

  /** Highest widget, in rows. */
  public static final int MAX_HEIGHT = 4;

  /**
   * Highest view widget ({@code network_topology}, {@code facility_room}, {@code facility_rack},
   * {@code status_grid}: docs/25 section 4.1), in rows: a map or a rack needs the height.
   */
  public static final int VIEW_MAX_HEIGHT = 8;

  /**
   * Largest top row (50 widgets of the ordinary largest height stacked fit; a view widget may reach
   * {@link #VIEW_MAX_HEIGHT} - 1 rows below it). Kept at 199 (docs/14 section 4.18: y 0-199).
   */
  public static final int MAX_ROW = MAX_WIDGETS * MAX_HEIGHT - 1;

  /** Racks of a {@code facility_rack} widget at most. */
  public static final int MAX_WIDGET_RACKS = 4;

  /**
   * The smallest size of the view widgets (docs/25 section 4.1): {@code {columns, rows}}; other
   * widgets keep {@link #MIN_WIDTH} by {@link #MIN_HEIGHT}.
   */
  public static final Map<String, int[]> VIEW_MIN_SIZE =
      Map.of(
          "network_topology", new int[] {6, 4},
          "facility_room", new int[] {4, 3},
          "facility_rack", new int[] {3, 4},
          "status_grid", new int[] {3, 2});

  /** The entity kinds of a {@code status_grid} widget. */
  public static final Set<String> STATUS_GRID_KINDS = Set.of("network_device", "host", "database");

  /** Label modes of a {@code network_topology} widget. */
  public static final Set<String> TOPOLOGY_LABELS = Set.of("always", "auto", "never");

  /** Faces of a {@code facility_rack} widget. */
  public static final Set<String> RACK_FACES = Set.of("front", "rear", "both");

  /** Sorts of a {@code status_grid} widget. */
  public static final Set<String> STATUS_GRID_SORTS = Set.of("problems_first", "name");

  /** The {@code map} of a {@code network_topology} widget that shows every device. */
  public static final String ALL_DEVICES_MAP = "all";

  /** Values of one {@code status_grid} filter at most. */
  public static final int MAX_GRID_FILTER_VALUES = 20;

  /** Characters of one {@code status_grid} filter value. */
  public static final int MAX_GRID_FILTER_VALUE_CHARS = 160;

  /** Characters of a widget title. */
  public static final int MAX_WIDGET_TITLE_CHARS = 120;

  /** Characters of a note widget's text. */
  public static final int MAX_NOTE_CHARS = 2_000;

  /** Characters of an instance metric series name. */
  public static final int MAX_METRIC_NAME_CHARS = 256;

  /** Series of an application time series widget. */
  public static final int MAX_APP_SERIES = 4;

  /** Instance metrics of an instance time series widget. */
  public static final int MAX_INSTANCE_METRICS = 8;

  /** Applications of the application variable's default. */
  public static final int MAX_VARIABLE_APPS = 20;

  /** Rows of a top list widget. */
  public static final int MAX_TOPLIST_ROWS = 20;

  /** Rows of a table widget. */
  public static final int MAX_TABLE_ROWS = 50;

  /** The application variable, usable wherever a widget names an application. */
  public static final String APPS_VARIABLE = "$apps";

  /** The instance variable, usable wherever a widget names an instance. */
  public static final String INSTANCE_VARIABLE = "$instance";

  /** Queries of a metric query widget (ADR-0011 C-295 (2)). */
  public static final int MAX_METRIC_QUERIES = 4;

  /** Filter keys of one metric query (the limit of the metric query API). */
  public static final int MAX_METRIC_FILTER_KEYS = 20;

  /** Values of one filter key of a metric query. */
  public static final int MAX_METRIC_FILTER_VALUES = 32;

  /** Group-by keys of one metric query. */
  public static final int MAX_METRIC_GROUP_BY = 4;

  /** Characters of a metric query filter value. */
  public static final int MAX_METRIC_FILTER_VALUE_CHARS = 256;

  /** Widget types (15 §9.14; {@code metric_query}: ADR-0011 C-295 (2)). */
  public static final Set<String> WIDGET_TYPES =
      Set.of(
          "timeseries",
          "number",
          "toplist",
          "table",
          "xlog",
          "active",
          "alerts",
          "note",
          "metric_query",
          "network_topology",
          "facility_room",
          "facility_rack",
          "status_grid");

  /** Time aggregations of a metric query (POST /metrics/query). */
  public static final Set<String> METRIC_TIME_AGGREGATIONS =
      Set.of("avg", "sum", "min", "max", "last");

  /** Space aggregations of a metric query. */
  public static final Set<String> METRIC_SPACE_AGGREGATIONS =
      Set.of("avg", "sum", "min", "max", "count");

  /** Displays of a metric query widget. */
  public static final Set<String> METRIC_DISPLAYS = Set.of("line", "area", "bars");

  /**
   * Series of {@code GET /apps/{appId}/dashboard} a time series widget may draw ({@code
   * data.series}, 14 §4.4).
   */
  public static final Set<String> APP_SERIES =
      Set.of(
          "tps",
          "count",
          "avg_ms",
          "p95_ms",
          "p99_ms",
          "error_rate",
          "active",
          "cpu",
          "system_cpu",
          "heap_used",
          "heap_max",
          "gc_pause_ms",
          "tomcat_busy_ratio",
          "pool_usage_ratio",
          "ext_time_ms",
          "ext_errors");

  /** Values of the dashboard API's {@code data.tiles} a number widget may show (14 §4.4). */
  public static final Set<String> NUMBER_METRICS =
      Set.of("tps", "count", "avg_ms", "p95_ms", "p99_ms", "error_rate", "active");

  /** Statistics lists of a top list widget with their sort fields (14 §4.8). */
  public static final Map<String, Set<String>> TOPLIST_SORTS =
      Map.of(
          "services", ServiceStatsService.SORT.keySet(),
          "sql", SqlStatsService.SORT.keySet(),
          "external", ExternalStatsService.SORT.keySet());

  /** Statistics lists of a table widget with their sort fields (14 §4.8). */
  public static final Map<String, Set<String>> TABLE_SORTS =
      Map.of(
          "services", ServiceStatsService.SORT.keySet(),
          "sql", SqlStatsService.SORT.keySet(),
          "external", ExternalStatsService.SORT.keySet(),
          "errors", ErrorStatsService.SORT.keySet());

  private static final Set<String> DEFINITION_FIELDS = Set.of("version", "variables", "widgets");
  private static final Set<String> VARIABLE_FIELDS = Set.of("apps", "env", "instance");
  private static final Set<String> WIDGET_FIELDS =
      Set.of("id", "type", "title", "x", "y", "w", "h", "options");
  private static final Map<String, Set<String>> OPTION_FIELDS =
      Map.ofEntries(
          Map.entry("timeseries", Set.of("source", "app", "series", "instance", "metrics")),
          Map.entry("number", Set.of("app", "metric", "warn", "critical", "direction")),
          Map.entry("toplist", Set.of("app", "stats", "sort", "limit")),
          Map.entry("table", Set.of("app", "stats", "sort", "limit")),
          Map.entry("xlog", Set.of("app")),
          Map.entry("active", Set.of("app")),
          Map.entry("alerts", Set.of("app")),
          Map.entry("note", Set.of("text")),
          Map.entry("metric_query", Set.of("queries", "display")),
          Map.entry("network_topology", Set.of("map", "labels", "problems_only")),
          Map.entry("facility_room", Set.of("room")),
          Map.entry("facility_rack", Set.of("racks", "face")),
          Map.entry("status_grid", Set.of("kind", "team", "namespace", "type", "tag", "sort")));

  private static final Set<String> METRIC_QUERY_FIELDS =
      Set.of("name", "filters", "time_aggregation", "space_aggregation", "group_by");
  private static final Pattern METRIC_NAME = Pattern.compile("[a-z_][a-z0-9_]{0,127}");
  private static final Pattern TAG_KEY = Pattern.compile("[a-z_][a-z0-9_]{0,31}");

  private static final Pattern WIDGET_ID = Pattern.compile("[A-Za-z0-9_-]{1,32}");
  private static final Pattern UUID_TEXT =
      Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
  private static final Pattern ENV = Pattern.compile("[A-Za-z0-9._-]{1,32}");
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private DashboardDefinitions() {}

  /** The visibility values. */
  public enum Visibility {
    /** Read by the owner only. */
    PRIVATE,
    /** Read by every signed-in user. */
    SHARED,
    /**
     * Read by the members of the chosen teams (1 to 10), the owner and administrators (ADR-0010
     * C-284 (3)).
     */
    TEAM;

    /** The wire and column value. */
    public String wire() {
      return name().toLowerCase(Locale.ROOT);
    }

    /** The visibility of a wire value, or null. */
    public static @Nullable Visibility of(@Nullable String value) {
      for (Visibility v : values()) {
        if (v.wire().equals(value)) {
          return v;
        }
      }
      return null;
    }
  }

  /**
   * A dashboard title: 1 to {@value #MAX_TITLE_CHARS} characters after stripping, no control
   * characters.
   *
   * @throws ApiException 400 {@code invalid_request} with the detail {@code title}
   */
  public static String title(@Nullable String value) {
    if (value == null) {
      throw invalid("title", "required");
    }
    String t = value.strip();
    if (t.isEmpty() || t.length() > MAX_TITLE_CHARS) {
      throw invalid("title", "length");
    }
    if (hasControl(t, false)) {
      throw invalid("title", "control_character");
    }
    return t;
  }

  /**
   * A description: at most {@value #MAX_DESCRIPTION_CHARS} characters after stripping, line breaks
   * and tabs allowed, no other control characters; blank is none.
   *
   * @throws ApiException 400 {@code invalid_request} with the detail {@code description}
   */
  public static @Nullable String description(@Nullable String value) {
    if (value == null) {
      return null;
    }
    String d = value.strip();
    if (d.isEmpty()) {
      return null;
    }
    if (d.length() > MAX_DESCRIPTION_CHARS) {
      throw invalid("description", "length");
    }
    if (hasControl(d, true)) {
      throw invalid("description", "control_character");
    }
    return d;
  }

  /**
   * A visibility; absent is {@code private}.
   *
   * @throws ApiException 400 {@code invalid_request} with the detail {@code visibility}
   */
  public static Visibility visibility(@Nullable String value) {
    if (value == null) {
      return Visibility.PRIVATE;
    }
    Visibility v = Visibility.of(value);
    if (v == null) {
      throw invalid("visibility", "invalid");
    }
    return v;
  }

  /**
   * Validates a definition and returns its compact JSON text, the stored form.
   *
   * @throws ApiException 400 {@code invalid_request} with one detail per invalid field, {@code
   *     limit_exceeded} for more than {@value #MAX_WIDGETS} widgets, {@code payload_too_large}
   *     above {@value #MAX_DEFINITION_BYTES} bytes
   */
  public static String validate(@Nullable JsonNode definition) {
    if (definition == null || definition.isNull()) {
      throw invalid("definition", "required");
    }
    if (!definition.isObject()) {
      throw invalid("definition", "not_an_object");
    }
    String json = JSON.writeValueAsString(definition);
    if (json.getBytes(StandardCharsets.UTF_8).length > MAX_DEFINITION_BYTES) {
      throw new ApiException(
              ErrorCode.PAYLOAD_TOO_LARGE, "The dashboard definition exceeds the limit of 256 KB")
          .detail("definition", "too_large");
    }
    JsonNode widgets = definition.get("widgets");
    if (widgets != null && widgets.isArray() && widgets.size() > MAX_WIDGETS) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "A dashboard has at most 50 widgets")
          .detail("definition.widgets", "too_many");
    }
    Errors e = new Errors();
    unknownFields(definition, DEFINITION_FIELDS, "definition", e);
    JsonNode version = definition.get("version");
    if (version == null || version.isNull()) {
      e.add("definition.version", "required");
    } else if (!version.isIntegralNumber() || version.asLong() != DEFINITION_VERSION) {
      e.add("definition.version", "unsupported");
    }
    variables(definition.get("variables"), e);
    if (widgets == null || widgets.isNull()) {
      e.add("definition.widgets", "required");
    } else if (!widgets.isArray()) {
      e.add("definition.widgets", "not_an_array");
    } else {
      Set<String> ids = new HashSet<>();
      for (int i = 0; i < widgets.size(); i++) {
        widget(widgets.get(i), "definition.widgets[" + i + "]", ids, e);
      }
    }
    e.throwIfAny();
    return json;
  }

  /** Widgets of a validated definition. */
  public static int widgetCount(JsonNode definition) {
    JsonNode widgets = definition.get("widgets");
    return widgets != null && widgets.isArray() ? widgets.size() : 0;
  }

  /** Parses a stored definition (JSON text this class wrote). */
  public static JsonNode parseStored(String json) {
    return JSON.readTree(json);
  }

  private static void variables(@Nullable JsonNode node, Errors e) {
    String path = "definition.variables";
    if (node == null || node.isNull()) {
      return;
    }
    if (!node.isObject()) {
      e.add(path, "not_an_object");
      return;
    }
    unknownFields(node, VARIABLE_FIELDS, path, e);
    JsonNode apps = node.get("apps");
    if (apps != null && !apps.isNull()) {
      if (!apps.isArray()) {
        e.add(path + ".apps", "not_an_array");
      } else if (apps.size() > MAX_VARIABLE_APPS) {
        e.add(path + ".apps", "too_many");
      } else {
        Set<Long> seen = new HashSet<>();
        for (JsonNode app : apps) {
          if (!positiveInt(app)) {
            e.add(path + ".apps", "invalid_id");
            break;
          }
          if (!seen.add(app.asLong())) {
            e.add(path + ".apps", "duplicate");
            break;
          }
        }
      }
    }
    JsonNode env = node.get("env");
    if (env != null
        && !env.isNull()
        && (!env.isString() || !ENV.matcher(env.asString()).matches())) {
      e.add(path + ".env", "invalid");
    }
    JsonNode instance = node.get("instance");
    if (instance != null && !instance.isNull() && !positiveInt(instance)) {
      e.add(path + ".instance", "invalid_id");
    }
  }

  private static void widget(JsonNode node, String path, Set<String> ids, Errors e) {
    if (node == null || !node.isObject()) {
      e.add(path, "not_an_object");
      return;
    }
    unknownFields(node, WIDGET_FIELDS, path, e);
    JsonNode id = node.get("id");
    if (id == null || !id.isString() || !WIDGET_ID.matcher(id.asString()).matches()) {
      e.add(path + ".id", "invalid");
    } else if (!ids.add(id.asString())) {
      e.add(path + ".id", "duplicate");
    }
    JsonNode typeNode = node.get("type");
    String type = null;
    if (typeNode == null || !typeNode.isString()) {
      e.add(path + ".type", "required");
    } else if (!WIDGET_TYPES.contains(typeNode.asString())) {
      e.add(path + ".type", "unknown_type");
    } else {
      type = typeNode.asString();
    }
    text(node, "title", path, MAX_WIDGET_TITLE_CHARS, false, false, e);
    int[] min = type == null ? null : VIEW_MIN_SIZE.get(type);
    Integer x = integer(node, "x", path, 0, GRID_COLUMNS - 1, e);
    integer(node, "y", path, 0, MAX_ROW, e);
    Integer w = integer(node, "w", path, min == null ? MIN_WIDTH : min[0], GRID_COLUMNS, e);
    integer(
        node,
        "h",
        path,
        min == null ? MIN_HEIGHT : min[1],
        min == null ? MAX_HEIGHT : VIEW_MAX_HEIGHT,
        e);
    if (x != null && w != null && x + w > GRID_COLUMNS) {
      e.add(path + ".w", "outside_grid");
    }
    JsonNode options = node.get("options");
    String optionsPath = path + ".options";
    if (options == null || options.isNull()) {
      e.add(optionsPath, "required");
      return;
    }
    if (!options.isObject()) {
      e.add(optionsPath, "not_an_object");
      return;
    }
    if (type == null) {
      return;
    }
    unknownFields(options, OPTION_FIELDS.get(type), optionsPath, e);
    switch (type) {
      case "timeseries" -> timeseries(options, optionsPath, e);
      case "number" -> number(options, optionsPath, e);
      case "toplist" -> stats(options, optionsPath, TOPLIST_SORTS, MAX_TOPLIST_ROWS, e);
      case "table" -> stats(options, optionsPath, TABLE_SORTS, MAX_TABLE_ROWS, e);
      case "xlog", "active" -> appRef(options, "app", optionsPath, true, e);
      case "alerts" -> appRef(options, "app", optionsPath, false, e);
      case "note" -> text(options, "text", optionsPath, MAX_NOTE_CHARS, true, true, e);
      case "metric_query" -> metricQuery(options, optionsPath, e);
      case "network_topology" -> networkTopology(options, optionsPath, e);
      case "facility_room" -> uuidRef(options, "room", optionsPath, e);
      case "facility_rack" -> facilityRack(options, optionsPath, e);
      case "status_grid" -> statusGrid(options, optionsPath, e);
      default -> throw new IllegalStateException("unhandled widget type " + type);
    }
  }

  /**
   * A topology widget (docs/25 section 4.1): {@code map} a saved map id or {@code "all"} (every
   * device), {@code labels} always, auto (default) or never, {@code problems_only} (default false).
   * A map that does not exist (deleted) still saves: the widget shows that it was deleted.
   */
  private static void networkTopology(JsonNode o, String path, Errors e) {
    JsonNode map = o.get("map");
    if (map == null || map.isNull()) {
      e.add(path + ".map", "required");
    } else if (!map.isString()
        || !(map.asString().equals(ALL_DEVICES_MAP)
            || UUID_TEXT.matcher(map.asString()).matches())) {
      e.add(path + ".map", "invalid_id");
    }
    choice(o, "labels", path, TOPOLOGY_LABELS, e);
    JsonNode p = o.get("problems_only");
    if (p != null && !p.isNull() && !p.isBoolean()) {
      e.add(path + ".problems_only", "not_a_boolean");
    }
  }

  /** A required facility object id (lower-case UUID); a deleted object still saves. */
  private static void uuidRef(JsonNode o, String field, String path, Errors e) {
    JsonNode v = o.get(field);
    if (v == null || v.isNull()) {
      e.add(path + "." + field, "required");
    } else if (!v.isString() || !UUID_TEXT.matcher(v.asString()).matches()) {
      e.add(path + "." + field, "invalid_id");
    }
  }

  /** A rack widget: 1 to 4 distinct rack ids, {@code face} front (default), rear or both. */
  private static void facilityRack(JsonNode o, String path, Errors e) {
    JsonNode racks = o.get("racks");
    String p = path + ".racks";
    if (racks == null || racks.isNull()) {
      e.add(p, "required");
    } else if (!racks.isArray()) {
      e.add(p, "not_an_array");
    } else if (racks.isEmpty()) {
      e.add(p, "required");
    } else if (racks.size() > MAX_WIDGET_RACKS) {
      e.add(p, "too_many");
    } else {
      Set<String> seen = new HashSet<>();
      for (JsonNode r : racks) {
        if (!r.isString() || !UUID_TEXT.matcher(r.asString()).matches()) {
          e.add(p, "invalid_id");
          break;
        }
        if (!seen.add(r.asString())) {
          e.add(p, "duplicate");
          break;
        }
      }
    }
    choice(o, "face", path, RACK_FACES, e);
  }

  /**
   * A status grid widget: {@code kind} network_device, host or database (required), the filters
   * {@code team}, {@code namespace} and {@code type} (both network devices only) and {@code tag}:
   * lists of at most {@value #MAX_GRID_FILTER_VALUES} values, {@code sort} problems_first (default)
   * or name.
   */
  private static void statusGrid(JsonNode o, String path, Errors e) {
    JsonNode kind = o.get("kind");
    if (kind == null || kind.isNull()) {
      e.add(path + ".kind", "required");
    } else if (!kind.isString() || !STATUS_GRID_KINDS.contains(kind.asString())) {
      e.add(path + ".kind", "invalid");
    } else if (!kind.asString().equals("network_device")) {
      forbidden(o, "type", path, e);
      forbidden(o, "namespace", path, e);
    }
    for (String f : List.of("team", "namespace", "type", "tag")) {
      JsonNode v = o.get(f);
      String p = path + "." + f;
      if (v == null || v.isNull()) {
        continue;
      }
      if (!v.isArray()) {
        e.add(p, "not_an_array");
        continue;
      }
      if (v.size() > MAX_GRID_FILTER_VALUES) {
        e.add(p, "too_many");
        continue;
      }
      for (JsonNode s : v) {
        if (!s.isString()
            || s.asString().isBlank()
            || s.asString().length() > MAX_GRID_FILTER_VALUE_CHARS
            || hasControl(s.asString(), false)) {
          e.add(p, "invalid_value");
          break;
        }
      }
    }
    choice(o, "sort", path, STATUS_GRID_SORTS, e);
  }

  private static void timeseries(JsonNode o, String path, Errors e) {
    JsonNode source = o.get("source");
    if (source == null || !source.isString()) {
      e.add(path + ".source", "required");
      return;
    }
    switch (source.asString()) {
      case "app" -> {
        appRef(o, "app", path, true, e);
        forbidden(o, "metrics", path, e);
        instanceRef(o, path, false, e);
        names(o, "series", path, MAX_APP_SERIES, e, APP_SERIES);
      }
      case "instance" -> {
        forbidden(o, "app", path, e);
        forbidden(o, "series", path, e);
        instanceRef(o, path, true, e);
        names(o, "metrics", path, MAX_INSTANCE_METRICS, e, null);
      }
      default -> e.add(path + ".source", "invalid");
    }
  }

  /**
   * A metric query widget (ADR-0011 C-295 (2)): 1 to {@value #MAX_METRIC_QUERIES} queries of the
   * metric query API (name, filters of tag or label keys to 1 to 32 values, aggregations, at most 4
   * group-by keys) and a display. Names and keys are checked by form only: a metric that does not
   * exist (yet) shows that it has no data.
   */
  private static void metricQuery(JsonNode o, String path, Errors e) {
    JsonNode display = o.get("display");
    if (display != null
        && !display.isNull()
        && (!display.isString() || !METRIC_DISPLAYS.contains(display.asString()))) {
      e.add(path + ".display", "invalid");
    }
    JsonNode queries = o.get("queries");
    String qp = path + ".queries";
    if (queries == null || queries.isNull()) {
      e.add(qp, "required");
      return;
    }
    if (!queries.isArray()) {
      e.add(qp, "not_an_array");
      return;
    }
    if (queries.isEmpty()) {
      e.add(qp, "required");
      return;
    }
    if (queries.size() > MAX_METRIC_QUERIES) {
      e.add(qp, "too_many");
      return;
    }
    for (int i = 0; i < queries.size(); i++) {
      JsonNode q = queries.get(i);
      String p = qp + "[" + i + "]";
      if (q == null || !q.isObject()) {
        e.add(p, "not_an_object");
        continue;
      }
      unknownFields(q, METRIC_QUERY_FIELDS, p, e);
      JsonNode name = q.get("name");
      if (name == null || !name.isString()) {
        e.add(p + ".name", "required");
      } else if (!METRIC_NAME.matcher(name.asString()).matches()) {
        e.add(p + ".name", "invalid_name");
      }
      choice(q, "time_aggregation", p, METRIC_TIME_AGGREGATIONS, e);
      choice(q, "space_aggregation", p, METRIC_SPACE_AGGREGATIONS, e);
      metricFilters(q.get("filters"), p + ".filters", e);
      JsonNode groupBy = q.get("group_by");
      if (groupBy != null && !groupBy.isNull()) {
        if (!groupBy.isArray()) {
          e.add(p + ".group_by", "not_an_array");
        } else if (groupBy.size() > MAX_METRIC_GROUP_BY) {
          e.add(p + ".group_by", "too_many");
        } else {
          Set<String> seen = new HashSet<>();
          for (JsonNode key : groupBy) {
            if (!key.isString() || !TAG_KEY.matcher(key.asString()).matches()) {
              e.add(p + ".group_by", "invalid_key");
              break;
            }
            if (!seen.add(key.asString())) {
              e.add(p + ".group_by", "duplicate");
              break;
            }
          }
        }
      }
    }
  }

  private static void metricFilters(@Nullable JsonNode filters, String path, Errors e) {
    if (filters == null || filters.isNull()) {
      return;
    }
    if (!filters.isObject()) {
      e.add(path, "not_an_object");
      return;
    }
    if (filters.size() > MAX_METRIC_FILTER_KEYS) {
      e.add(path, "too_many_keys");
      return;
    }
    for (String key : filters.propertyNames()) {
      String p = path + "." + key;
      if (!TAG_KEY.matcher(key).matches()) {
        e.add(path, "invalid_key");
        return;
      }
      JsonNode values = filters.get(key);
      if (values == null || !values.isArray() || values.isEmpty()) {
        e.add(p, "required");
        continue;
      }
      if (values.size() > MAX_METRIC_FILTER_VALUES) {
        e.add(p, "too_many_values");
        continue;
      }
      for (JsonNode v : values) {
        if (!v.isString()
            || v.asString().isEmpty()
            || v.asString().length() > MAX_METRIC_FILTER_VALUE_CHARS
            || hasControl(v.asString(), false)) {
          e.add(p, "invalid_value");
          break;
        }
      }
    }
  }

  private static void choice(JsonNode o, String field, String path, Set<String> allowed, Errors e) {
    JsonNode v = o.get(field);
    if (v != null && !v.isNull() && (!v.isString() || !allowed.contains(v.asString()))) {
      e.add(path + "." + field, "invalid");
    }
  }

  private static void number(JsonNode o, String path, Errors e) {
    appRef(o, "app", path, true, e);
    JsonNode metric = o.get("metric");
    if (metric == null || !metric.isString()) {
      e.add(path + ".metric", "required");
    } else if (!NUMBER_METRICS.contains(metric.asString())) {
      e.add(path + ".metric", "unknown_metric");
    }
    Double warn = threshold(o, "warn", path, e);
    Double critical = threshold(o, "critical", path, e);
    boolean below = false;
    JsonNode direction = o.get("direction");
    if (direction != null && !direction.isNull()) {
      if (!direction.isString()
          || !(direction.asString().equals("above") || direction.asString().equals("below"))) {
        e.add(path + ".direction", "invalid");
      } else {
        below = direction.asString().equals("below");
      }
    }
    if (warn != null && critical != null && (below ? warn < critical : warn > critical)) {
      e.add(path + ".critical", "thresholds_order");
    }
  }

  private static void stats(
      JsonNode o, String path, Map<String, Set<String>> sorts, int maxRows, Errors e) {
    appRef(o, "app", path, true, e);
    JsonNode stats = o.get("stats");
    Set<String> allowed = null;
    if (stats == null || !stats.isString()) {
      e.add(path + ".stats", "required");
    } else {
      allowed = sorts.get(stats.asString());
      if (allowed == null) {
        e.add(path + ".stats", "invalid");
      }
    }
    JsonNode sort = o.get("sort");
    if (sort == null || !sort.isString()) {
      e.add(path + ".sort", "required");
    } else if (allowed != null && !allowed.contains(sort.asString())) {
      e.add(path + ".sort", "unsupported_sort");
    }
    integer(o, "limit", path, 1, maxRows, e);
  }

  private static void appRef(JsonNode o, String field, String path, boolean required, Errors e) {
    JsonNode v = o.get(field);
    if (v == null || v.isNull()) {
      if (required) {
        e.add(path + "." + field, "required");
      }
      return;
    }
    if (v.isString() ? !v.asString().equals(APPS_VARIABLE) : !positiveInt(v)) {
      e.add(path + "." + field, "invalid_app");
    }
  }

  private static void instanceRef(JsonNode o, String path, boolean required, Errors e) {
    JsonNode v = o.get("instance");
    if (v == null || v.isNull()) {
      if (required) {
        e.add(path + ".instance", "required");
      }
      return;
    }
    if (v.isString() ? !v.asString().equals(INSTANCE_VARIABLE) : !positiveInt(v)) {
      e.add(path + ".instance", "invalid_instance");
    }
  }

  /** A list of 1 to {@code max} distinct names, from {@code allowed} when that is not null. */
  private static void names(
      JsonNode o, String field, String path, int max, Errors e, @Nullable Set<String> allowed) {
    String p = path + "." + field;
    JsonNode v = o.get(field);
    if (v == null || v.isNull()) {
      e.add(p, "required");
      return;
    }
    if (!v.isArray()) {
      e.add(p, "not_an_array");
      return;
    }
    if (v.isEmpty()) {
      e.add(p, "required");
      return;
    }
    if (v.size() > max) {
      e.add(p, "too_many");
      return;
    }
    Set<String> seen = new HashSet<>();
    for (JsonNode item : v) {
      if (!item.isString()) {
        e.add(p, "not_a_string");
        return;
      }
      String s = item.asString();
      if (allowed != null ? !allowed.contains(s) : !validMetricName(s)) {
        e.add(p, allowed != null ? "unknown_series" : "invalid_name");
        return;
      }
      if (!seen.add(s)) {
        e.add(p, "duplicate");
        return;
      }
    }
  }

  private static boolean validMetricName(String s) {
    return !s.isBlank() && s.length() <= MAX_METRIC_NAME_CHARS && !hasControl(s, false);
  }

  private static void forbidden(JsonNode o, String field, String path, Errors e) {
    JsonNode v = o.get(field);
    if (v != null && !v.isNull()) {
      e.add(path + "." + field, "not_for_source");
    }
  }

  private static @Nullable Double threshold(JsonNode o, String field, String path, Errors e) {
    JsonNode v = o.get(field);
    if (v == null || v.isNull()) {
      return null;
    }
    if (!v.isNumber() || !Double.isFinite(v.asDouble())) {
      e.add(path + "." + field, "not_a_number");
      return null;
    }
    return v.asDouble();
  }

  private static @Nullable Integer integer(
      JsonNode o, String field, String path, int min, int max, Errors e) {
    JsonNode v = o.get(field);
    String p = path + "." + field;
    if (v == null || v.isNull()) {
      e.add(p, "required");
      return null;
    }
    if (!v.isIntegralNumber() || !v.canConvertToInt()) {
      e.add(p, "not_an_integer");
      return null;
    }
    int n = v.asInt();
    if (n < min || n > max) {
      e.add(p, "out_of_range");
      return null;
    }
    return n;
  }

  private static void text(
      JsonNode o,
      String field,
      String path,
      int maxChars,
      boolean required,
      boolean multiline,
      Errors e) {
    JsonNode v = o.get(field);
    String p = path + "." + field;
    if (v == null || v.isNull()) {
      if (required) {
        e.add(p, "required");
      }
      return;
    }
    if (!v.isString()) {
      e.add(p, "not_a_string");
      return;
    }
    String s = v.asString();
    if (s.length() > maxChars) {
      e.add(p, "length");
    } else if (hasControl(s, multiline)) {
      e.add(p, "control_character");
    }
  }

  private static boolean positiveInt(JsonNode v) {
    return v.isIntegralNumber() && v.canConvertToInt() && v.asInt() >= 1;
  }

  private static void unknownFields(JsonNode node, Set<String> allowed, String path, Errors e) {
    for (String f : node.propertyNames()) {
      if (!allowed.contains(f)) {
        e.add(path + "." + f, "unknown_field");
      }
    }
  }

  /** Control characters (U+0000 to U+001F and U+007F); line breaks and tabs when multiline. */
  static boolean hasControl(String s, boolean multiline) {
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if ((c < 0x20 || c == 0x7f) && !(multiline && (c == '\n' || c == '\t' || c == '\r'))) {
        return true;
      }
    }
    return false;
  }

  private static ApiException invalid(String field, String reason) {
    return new ApiException(ErrorCode.INVALID_REQUEST, "The dashboard is invalid")
        .detail(field, reason);
  }

  /** Field errors, the first reason per field, in the order found (at most 100 reported). */
  private static final class Errors {
    private static final int MAX_DETAILS = 100;
    private final Map<String, String> byField = new LinkedHashMap<>();

    void add(String field, String reason) {
      if (byField.size() < MAX_DETAILS) {
        byField.putIfAbsent(field, reason);
      }
    }

    void throwIfAny() {
      if (byField.isEmpty()) {
        return;
      }
      ApiException ex = new ApiException(ErrorCode.INVALID_REQUEST, "The dashboard is invalid");
      byField.forEach(ex::detail);
      throw ex;
    }
  }
}
