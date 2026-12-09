/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.profile;

import io.argos.server.integrations.spi.snmp.NdmTags.DeviceType;
import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricTags;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import org.jspecify.annotations.Nullable;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

/**
 * Parses and validates one profile file (docs/24 sections 4.1, 4.5): the schema, numeric OIDs, name
 * rules, regular expression length and compilation, reserved label keys. Unknown keys are errors. A
 * file with an error is skipped as a whole; the errors say where ({@code metrics[3].column: ...}).
 * Never echoes a value of the file in an error beyond its own field path.
 */
public final class ProfileParser {

  /** Largest profile file. */
  public static final int MAX_FILE_BYTES = 1 << 20;

  /** Metric definitions of one profile, inheritance included. */
  public static final int MAX_METRICS = 500;

  /** Longest regular expression. */
  public static final int MAX_REGEX = 256;

  /** Labels of one metric. */
  public static final int MAX_LABELS = 8;

  /** Profile names. */
  public static final Pattern NAME = Pattern.compile("[a-z0-9-]{1,64}");

  /** Metric names of profiles. */
  public static final Pattern METRIC_NAME = Pattern.compile("snmp_[a-z0-9_]{1,120}");

  private static final Pattern VENDOR = Pattern.compile("[a-z0-9-]{1,64}");

  private static final Set<String> TOP =
      Set.of(
          "profile", "version", "description", "extends", "match", "device", "metadata", "metrics");
  private static final Set<String> MATCH = Set.of("sys_object_id", "sys_descr_contains");
  private static final Set<String> DEVICE = Set.of("vendor", "type");
  private static final Set<String> META = Set.of("oid", "value", "extract", "map");
  private static final Set<String> METRIC =
      Set.of(
          "name",
          "source",
          "ref",
          "scalar",
          "table",
          "column",
          "kind",
          "unit",
          "scale",
          "offset",
          "scale_column",
          "filter",
          "status_map",
          "value_map",
          "transform",
          "percent_of",
          "difference",
          "down_after_up",
          "labels");
  private static final Set<String> FILTER = Set.of("column", "equals", "in", "not_in");
  private static final Set<String> LABEL =
      Set.of("index", "index_part", "column", "lookup", "value", "extract", "map");
  private static final Set<String> LOOKUP = Set.of("column", "index_from");
  private static final Set<String> STATUS =
      Set.of("ok", "warning", "critical", "unknown", "absent");

  /**
   * The outcome of one file.
   *
   * @param definition the definition, or null when there were errors
   * @param errors the errors (empty when the file is valid)
   */
  public record Result(@Nullable ProfileDefinition definition, List<String> errors) {

    /** Copies the list. */
    public Result {
      errors = List.copyOf(errors);
    }
  }

  private final List<String> errors = new ArrayList<>();

  private ProfileParser() {}

  /** Parses {@code text} of {@code file}. */
  public static Result parse(String file, String text, ProfileDefinition.Origin origin) {
    ProfileParser p = new ProfileParser();
    ProfileDefinition d = p.doParse(file, text, origin);
    return new Result(p.errors.isEmpty() ? d : null, p.errors);
  }

  private @Nullable ProfileDefinition doParse(
      String file, String text, ProfileDefinition.Origin origin) {
    if (text.length() > MAX_FILE_BYTES) {
      errors.add("file: larger than 1 MiB");
      return null;
    }
    Object root;
    try {
      root = yaml().load(text);
    } catch (YAMLException e) {
      errors.add("file: not valid YAML" + yamlLocation(e));
      return null;
    }
    if (!(root instanceof Map<?, ?> top)) {
      errors.add("file: the document must be a mapping");
      return null;
    }
    unknownKeys("", top, TOP);
    String name = string("profile", top.get("profile"), true);
    if (name != null && !NAME.matcher(name).matches()) {
      errors.add("profile: must match [a-z0-9-]{1,64}");
    }
    int version = integer("version", top.get("version"), true, 1, Integer.MAX_VALUE);
    String description = string("description", top.get("description"), false);
    if (description != null && description.length() > 256) {
      errors.add("description: longer than 256 characters");
    }
    List<String> parents = new ArrayList<>();
    Object ext = top.get("extends");
    if (ext != null) {
      List<?> list = list("extends", ext);
      if (list.size() > 8) {
        errors.add("extends: more than 8 profiles");
      }
      for (int i = 0; i < list.size(); i++) {
        String parent = string("extends[" + i + "]", list.get(i), true);
        if (parent != null && !NAME.matcher(parent).matches()) {
          errors.add("extends[" + i + "]: not a profile name");
        } else if (parent != null) {
          parents.add(parent);
        }
      }
    }
    List<OidPattern> patterns = new ArrayList<>();
    List<String> descr = new ArrayList<>();
    Object match = top.get("match");
    if (match != null) {
      Map<?, ?> m = map("match", match);
      unknownKeys("match.", m, MATCH);
      Object ids = m.get("sys_object_id");
      if (ids == null) {
        errors.add("match.sys_object_id: required when match is present");
      } else {
        List<?> list = list("match.sys_object_id", ids);
        if (list.isEmpty() || list.size() > 100) {
          errors.add("match.sys_object_id: 1 to 100 patterns");
        }
        for (int i = 0; i < list.size(); i++) {
          String path = "match.sys_object_id[" + i + "]";
          String s = string(path, list.get(i), true);
          if (s != null) {
            try {
              patterns.add(OidPattern.parse(s));
            } catch (IllegalArgumentException e) {
              errors.add(path + ": not a numeric OID or OID.* prefix");
            }
          }
        }
      }
      Object d = m.get("sys_descr_contains");
      if (d != null) {
        List<?> list = d instanceof String ? List.of(d) : list("match.sys_descr_contains", d);
        for (int i = 0; i < list.size(); i++) {
          String s = string("match.sys_descr_contains[" + i + "]", list.get(i), true);
          if (s != null && (s.isBlank() || s.length() > 128)) {
            errors.add("match.sys_descr_contains[" + i + "]: 1 to 128 characters");
          } else if (s != null) {
            descr.add(s.toLowerCase(Locale.ROOT));
          }
        }
      }
    }
    String vendor = null;
    DeviceType type = null;
    Object device = top.get("device");
    if (device != null) {
      Map<?, ?> dm = map("device", device);
      unknownKeys("device.", dm, DEVICE);
      vendor = string("device.vendor", dm.get("vendor"), false);
      if (vendor != null && !VENDOR.matcher(vendor).matches()) {
        errors.add("device.vendor: must match [a-z0-9-]{1,64}");
      }
      String t = string("device.type", dm.get("type"), false);
      if (t != null) {
        DeviceType dt = DeviceType.ofOrOther(t);
        if (dt == DeviceType.OTHER && !"other".equals(t)) {
          errors.add("device.type: unknown device type");
        } else {
          type = dt;
        }
      }
    }
    Map<String, MetadataDef> metadata = new LinkedHashMap<>();
    Object meta = top.get("metadata");
    if (meta != null) {
      Map<?, ?> mm = map("metadata", meta);
      for (Map.Entry<?, ?> e : mm.entrySet()) {
        String key = String.valueOf(e.getKey());
        if (!MetadataDef.KEYS.contains(key)) {
          errors.add("metadata." + key + ": unknown metadata key");
          continue;
        }
        MetadataDef md = metadataDef("metadata." + key, e.getValue());
        if (md != null) {
          metadata.put(key, md);
        }
      }
    }
    List<MetricDef> metrics = new ArrayList<>();
    Object ms = top.get("metrics");
    if (ms != null) {
      List<?> list = list("metrics", ms);
      if (list.size() > MAX_METRICS) {
        errors.add("metrics: more than " + MAX_METRICS + " definitions");
      }
      for (int i = 0; i < list.size() && i < MAX_METRICS; i++) {
        MetricDef md = metric("metrics[" + i + "]", list.get(i), name == null ? "" : name);
        if (md != null) {
          metrics.add(md);
        }
      }
    }
    if (!errors.isEmpty() || name == null) {
      return null;
    }
    return new ProfileDefinition(
        name,
        version,
        description,
        origin,
        file,
        parents,
        patterns,
        descr,
        vendor,
        type,
        metadata,
        metrics);
  }

  private @Nullable MetadataDef metadataDef(String path, Object raw) {
    if (!(raw instanceof Map<?, ?> m)) {
      errors.add(path + ": must be a mapping");
      return null;
    }
    unknownKeys(path + ".", m, META);
    Oid oid = oid(path + ".oid", m.get("oid"), false);
    String value = string(path + ".value", m.get("value"), false);
    if ((oid == null) == (value == null)) {
      errors.add(path + ": exactly one of oid and value");
    }
    Pattern extract = regex(path + ".extract", m.get("extract"));
    Map<String, String> map = textMap(path + ".map", m.get("map"));
    return new MetadataDef(oid, value, extract, map);
  }

  private @Nullable MetricDef metric(String path, Object raw, String profile) {
    if (!(raw instanceof Map<?, ?> m)) {
      errors.add(path + ": must be a mapping");
      return null;
    }
    int before = errors.size();
    unknownKeys(path + ".", m, METRIC);
    String name = string(path + ".name", m.get("name"), true);
    if (name != null && !METRIC_NAME.matcher(name).matches()) {
      errors.add(path + ".name: must match snmp_[a-z0-9_]{1,120}");
    }
    String source = string(path + ".source", m.get("source"), true);
    if (source != null && (source.isBlank() || source.length() > 200)) {
      errors.add(path + ".source: 1 to 200 characters");
    }
    String ref = string(path + ".ref", m.get("ref"), false);
    if (ref != null && (!ref.startsWith("https://") || ref.length() > 512)) {
      errors.add(path + ".ref: an https URL of at most 512 characters");
    }
    Oid scalar = oid(path + ".scalar", m.get("scalar"), false);
    Oid table = oid(path + ".table", m.get("table"), false);
    Oid column = oid(path + ".column", m.get("column"), false);
    if (scalar != null && (table != null || column != null)) {
      errors.add(path + ": scalar and table/column exclude each other");
    } else if (scalar == null && (table == null || column == null)) {
      errors.add(path + ": either scalar, or table and column");
    } else if (table != null && column != null && !column.startsWith(table)) {
      errors.add(path + ".column: must start with the table OID");
    }
    boolean isTable = table != null;
    String kindText = string(path + ".kind", m.get("kind"), true);
    MetricKind kind = MetricKind.GAUGE;
    if ("counter".equals(kindText)) {
      kind = MetricKind.COUNTER;
    } else if (kindText != null && !"gauge".equals(kindText)) {
      errors.add(path + ".kind: gauge or counter");
    }
    String unit = string(path + ".unit", m.get("unit"), false);
    if (unit != null && (unit.isBlank() || unit.length() > 32)) {
      errors.add(path + ".unit: 1 to 32 characters");
    }
    double scale = number(path + ".scale", m.get("scale"), 1.0);
    double offset = number(path + ".offset", m.get("offset"), 0.0);
    Oid scaleColumn = oid(path + ".scale_column", m.get("scale_column"), false);
    if (scaleColumn != null && !isTable) {
      errors.add(path + ".scale_column: only for table metrics");
    }
    MetricDef.Filter filter = null;
    if (m.get("filter") != null) {
      filter = filter(path + ".filter", m.get("filter"));
      if (!isTable) {
        errors.add(path + ".filter: only for table metrics");
      }
    }
    Map<String, String> statusMap = new LinkedHashMap<>();
    if (m.get("status_map") != null) {
      Map<?, ?> sm = map(path + ".status_map", m.get("status_map"));
      for (Map.Entry<?, ?> e : sm.entrySet()) {
        String v = String.valueOf(e.getValue());
        if (!STATUS.contains(v)) {
          errors.add(path + ".status_map: values are ok, warning, critical, unknown or absent");
        }
        statusMap.put(String.valueOf(e.getKey()), v);
      }
      if (sm.isEmpty()) {
        errors.add(path + ".status_map: empty");
      }
    }
    Map<String, Double> valueMap = new LinkedHashMap<>();
    if (m.get("value_map") != null) {
      Map<?, ?> vm = map(path + ".value_map", m.get("value_map"));
      for (Map.Entry<?, ?> e : vm.entrySet()) {
        if (e.getValue() instanceof Number n && Double.isFinite(n.doubleValue())) {
          valueMap.put(String.valueOf(e.getKey()), n.doubleValue());
        } else {
          errors.add(path + ".value_map: values must be numbers");
        }
      }
      if (vm.isEmpty()) {
        errors.add(path + ".value_map: empty");
      }
    }
    if (!statusMap.isEmpty() && !valueMap.isEmpty()) {
      errors.add(path + ": status_map and value_map exclude each other");
    }
    MetricDef.Transform transform = null;
    String tt = string(path + ".transform", m.get("transform"), false);
    if (tt != null) {
      transform = MetricDef.Transform.of(tt);
      if (transform == null) {
        errors.add(path + ".transform: unknown transform");
      }
    }
    MetricDef.PercentOf percentOf = null;
    MetricDef.Difference difference = null;
    MetricDef.DownAfterUp downAfterUp = null;
    if (m.get("percent_of") != null) {
      Map<?, ?> pm = map(path + ".percent_of", m.get("percent_of"));
      unknownKeys(path + ".percent_of.", pm, Set.of("total", "used", "free"));
      Oid total = oid(path + ".percent_of.total", pm.get("total"), false);
      Oid used = oid(path + ".percent_of.used", pm.get("used"), false);
      Oid free = oid(path + ".percent_of.free", pm.get("free"), false);
      int given = (total != null ? 1 : 0) + (used != null ? 1 : 0) + (free != null ? 1 : 0);
      if (given != 2) {
        errors.add(path + ".percent_of: exactly two of total, used and free");
      } else {
        percentOf = new MetricDef.PercentOf(total, used, free);
      }
    }
    if (m.get("difference") != null) {
      Map<?, ?> dm = map(path + ".difference", m.get("difference"));
      unknownKeys(path + ".difference.", dm, Set.of("minuend", "subtrahend"));
      Oid a = oid(path + ".difference.minuend", dm.get("minuend"), true);
      Oid b = oid(path + ".difference.subtrahend", dm.get("subtrahend"), true);
      if (a != null && b != null) {
        difference = new MetricDef.Difference(a, b);
      }
    }
    if (m.get("down_after_up") != null) {
      Map<?, ?> dm = map(path + ".down_after_up", m.get("down_after_up"));
      unknownKeys(path + ".down_after_up.", dm, Set.of("up", "admin"));
      List<String> up = new ArrayList<>();
      Object u = dm.get("up");
      if (u == null) {
        errors.add(path + ".down_after_up.up: required");
      } else {
        for (Object o : list(path + ".down_after_up.up", u)) {
          up.add(String.valueOf(o));
        }
      }
      MetricDef.Filter admin = null;
      if (dm.get("admin") != null) {
        admin = filter(path + ".down_after_up.admin", dm.get("admin"));
      }
      downAfterUp = new MetricDef.DownAfterUp(up, admin);
    }
    if (transform == MetricDef.Transform.PERCENT_OF && percentOf == null) {
      errors.add(path + ": transform percent_of needs percent_of");
    }
    if (transform == MetricDef.Transform.DIFFERENCE && difference == null) {
      errors.add(path + ": transform difference needs difference");
    }
    if (transform == MetricDef.Transform.DOWN_AFTER_UP && downAfterUp == null) {
      errors.add(path + ": transform down_after_up needs down_after_up");
    }
    boolean stray =
        (transform != MetricDef.Transform.PERCENT_OF && percentOf != null)
            || (transform != MetricDef.Transform.DIFFERENCE && difference != null)
            || (transform != MetricDef.Transform.DOWN_AFTER_UP && downAfterUp != null);
    if (stray) {
      errors.add(path + ": transform parameters without their transform");
    }
    if (transform == MetricDef.Transform.CHANGE_COUNT && kind != MetricKind.COUNTER) {
      errors.add(path + ": change_count needs kind counter");
    }
    boolean tableOnly =
        transform == MetricDef.Transform.ENTITY_SENSOR
            || transform == MetricDef.Transform.PERCENT_OF
            || transform == MetricDef.Transform.DIFFERENCE;
    if (tableOnly && !isTable) {
      errors.add(path + ".transform: only for table metrics");
    }
    Map<String, LabelDef> labels = new LinkedHashMap<>();
    if (m.get("labels") != null) {
      Map<?, ?> lm = map(path + ".labels", m.get("labels"));
      if (lm.size() > MAX_LABELS) {
        errors.add(path + ".labels: more than " + MAX_LABELS + " labels");
      }
      for (Map.Entry<?, ?> e : lm.entrySet()) {
        String key = String.valueOf(e.getKey());
        String lp = path + ".labels." + key;
        if (!MetricTags.KEY.matcher(key).matches()) {
          errors.add(lp + ": invalid label key");
          continue;
        }
        if (MetricTags.RESERVED.contains(key)) {
          errors.add(lp + ": reserved tag key");
          continue;
        }
        LabelDef ld = label(lp, e.getValue(), isTable);
        if (ld != null) {
          labels.put(key, ld);
        }
      }
    }
    if (errors.size() > before || name == null || source == null) {
      return null;
    }
    return new MetricDef(
        name,
        source,
        ref,
        scalar,
        table,
        column,
        kind,
        unit,
        scale,
        offset,
        scaleColumn,
        filter,
        statusMap,
        valueMap,
        transform,
        percentOf,
        difference,
        downAfterUp,
        labels,
        profile);
  }

  private MetricDef.@Nullable Filter filter(String path, Object raw) {
    Map<?, ?> fm = map(path, raw);
    unknownKeys(path + ".", fm, FILTER);
    Oid column = oid(path + ".column", fm.get("column"), true);
    int given =
        (fm.get("equals") != null ? 1 : 0)
            + (fm.get("in") != null ? 1 : 0)
            + (fm.get("not_in") != null ? 1 : 0);
    if (given != 1) {
      errors.add(path + ": exactly one of equals, in and not_in");
      return null;
    }
    List<String> values = new ArrayList<>();
    boolean negate = false;
    if (fm.get("equals") != null) {
      values.add(String.valueOf(fm.get("equals")));
    } else {
      Object l = fm.get("in") != null ? fm.get("in") : fm.get("not_in");
      negate = fm.get("not_in") != null;
      for (Object o : list(path, l)) {
        values.add(String.valueOf(o));
      }
    }
    return column == null ? null : new MetricDef.Filter(column, values, negate);
  }

  private @Nullable LabelDef label(String path, Object raw, boolean isTable) {
    if (!(raw instanceof Map<?, ?> m)) {
      errors.add(path + ": must be a mapping");
      return null;
    }
    unknownKeys(path + ".", m, LABEL);
    boolean index = Boolean.TRUE.equals(m.get("index"));
    if (m.get("index") != null && !(m.get("index") instanceof Boolean)) {
      errors.add(path + ".index: must be true");
    }
    int indexPart =
        m.get("index_part") == null
            ? 0
            : integer(path + ".index_part", m.get("index_part"), true, 1, 16);
    Oid column = oid(path + ".column", m.get("column"), false);
    Oid lookupColumn = null;
    Oid lookupFrom = null;
    if (m.get("lookup") != null) {
      Map<?, ?> lm = map(path + ".lookup", m.get("lookup"));
      unknownKeys(path + ".lookup.", lm, LOOKUP);
      lookupColumn = oid(path + ".lookup.column", lm.get("column"), true);
      lookupFrom = oid(path + ".lookup.index_from", lm.get("index_from"), false);
    }
    String value = string(path + ".value", m.get("value"), false);
    int sources =
        (index ? 1 : 0)
            + (indexPart > 0 ? 1 : 0)
            + (column != null ? 1 : 0)
            + (m.get("lookup") != null ? 1 : 0)
            + (value != null ? 1 : 0);
    if (sources != 1) {
      errors.add(path + ": exactly one of index, index_part, column, lookup and value");
    }
    if (!isTable && value == null) {
      errors.add(path + ": a scalar metric takes constant labels only");
    }
    if (value != null && (value.isEmpty() || value.length() > MetricTags.MAX_VALUE_LENGTH)) {
      errors.add(path + ".value: 1 to 256 characters");
    }
    Pattern extract = regex(path + ".extract", m.get("extract"));
    Map<String, String> map = textMap(path + ".map", m.get("map"));
    return new LabelDef(index, indexPart, column, lookupColumn, lookupFrom, value, extract, map);
  }

  // --- helpers ---

  private void unknownKeys(String prefix, Map<?, ?> m, Set<String> allowed) {
    for (Object k : m.keySet()) {
      String key = String.valueOf(k);
      if (!allowed.contains(key)) {
        errors.add(prefix + key + ": unknown key");
      }
    }
  }

  private @Nullable String string(String path, @Nullable Object raw, boolean required) {
    if (raw == null) {
      if (required) {
        errors.add(path + ": required");
      }
      return null;
    }
    if (raw instanceof String s) {
      return s;
    }
    if (raw instanceof Number || raw instanceof Boolean) {
      return String.valueOf(raw);
    }
    errors.add(path + ": must be a string");
    return null;
  }

  private int integer(String path, @Nullable Object raw, boolean required, int min, int max) {
    if (raw == null) {
      if (required) {
        errors.add(path + ": required");
      }
      return min;
    }
    if (raw instanceof Integer i && i >= min && i <= max) {
      return i;
    }
    errors.add(path + ": an integer from " + min + " to " + max);
    return min;
  }

  private double number(String path, @Nullable Object raw, double dflt) {
    if (raw == null) {
      return dflt;
    }
    if (raw instanceof Number n && Double.isFinite(n.doubleValue())) {
      return n.doubleValue();
    }
    errors.add(path + ": must be a number");
    return dflt;
  }

  private @Nullable Oid oid(String path, @Nullable Object raw, boolean required) {
    String s = string(path, raw, required);
    if (s == null) {
      return null;
    }
    try {
      return Oid.parse(s);
    } catch (IllegalArgumentException e) {
      errors.add(path + ": not a numeric OID");
      return null;
    }
  }

  private @Nullable Pattern regex(String path, @Nullable Object raw) {
    String s = string(path, raw, false);
    if (s == null) {
      return null;
    }
    if (s.isEmpty() || s.length() > MAX_REGEX) {
      errors.add(path + ": 1 to " + MAX_REGEX + " characters");
      return null;
    }
    try {
      Pattern p = Pattern.compile(s);
      if (p.matcher("").groupCount() < 1) {
        errors.add(path + ": needs a capturing group");
        return null;
      }
      return p;
    } catch (PatternSyntaxException e) {
      errors.add(path + ": invalid regular expression");
      return null;
    }
  }

  private Map<String, String> textMap(String path, @Nullable Object raw) {
    if (raw == null) {
      return Map.of();
    }
    Map<?, ?> m = map(path, raw);
    Map<String, String> out = new LinkedHashMap<>();
    for (Map.Entry<?, ?> e : m.entrySet()) {
      String v = String.valueOf(e.getValue());
      if (v.length() > MetricTags.MAX_VALUE_LENGTH) {
        errors.add(path + ": values of at most 256 characters");
      }
      out.put(String.valueOf(e.getKey()), v);
    }
    return out;
  }

  private Map<?, ?> map(String path, Object raw) {
    if (raw instanceof Map<?, ?> m) {
      return m;
    }
    errors.add(path + ": must be a mapping");
    return Map.of();
  }

  private List<?> list(String path, Object raw) {
    if (raw instanceof List<?> l) {
      return l;
    }
    errors.add(path + ": must be a list");
    return List.of();
  }

  private static String yamlLocation(YAMLException e) {
    if (e instanceof org.yaml.snakeyaml.error.MarkedYAMLException m && m.getProblemMark() != null) {
      return " (line " + (m.getProblemMark().getLine() + 1) + ")";
    }
    return "";
  }

  private static Yaml yaml() {
    LoaderOptions options = new LoaderOptions();
    options.setAllowDuplicateKeys(false);
    options.setMaxAliasesForCollections(10);
    options.setAllowRecursiveKeys(false);
    options.setCodePointLimit(MAX_FILE_BYTES);
    return new Yaml(new SafeConstructor(options));
  }
}
