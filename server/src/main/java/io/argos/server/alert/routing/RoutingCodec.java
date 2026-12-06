/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.routing;

import io.argos.server.alert.rule.RuleCodec;
import io.argos.server.alert.rule.RuleDurations;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The JSON of notification policies and inhibition rules (14 §4.13 {@code /alerts/routing/*},
 * ADR-0010 C-274): strict parsing with validation and the canonical form, which is also the stored
 * {@code spec}. Validation errors answer {@code 400 invalid_request} with one detail per field
 * ({@code field} in the JSON path spelling, {@code reason} snake_case), as the rule codec does.
 * Response-only fields ({@link #READ_ONLY_FIELDS}) are accepted and ignored on input.
 *
 * <p>A matcher is {@code {"label": "team", "op": "=", "value": "payments"}} ({@code =}, {@code !=},
 * {@code glob}) or {@code {"label": "env", "op": "in", "values": ["prod", "stage"]}}.
 */
public final class RoutingCodec {

  /** Characters of a name at most. */
  public static final int MAX_NAME_CHARS = 128;

  /** Matchers of a policy, a source or a target at most. */
  public static final int MAX_MATCHERS = 8;

  /** Values of an {@code in} matcher at most. */
  public static final int MAX_IN_VALUES = 20;

  /** Characters of a matcher value at most ({@code =}, {@code !=}, {@code in}). */
  public static final int MAX_MATCH_VALUE_CHARS = 256;

  /** Channels of a policy at most. */
  public static final int MAX_CHANNELS = 10;

  /** Teams of a policy at most (ADR-0010 C-284 (5)). */
  public static final int MAX_TEAMS = 10;

  /** Users of a policy at most (ADR-0010 C-284 (5)). */
  public static final int MAX_USERS = 20;

  /** Labels of {@code group_by} and {@code equal} at most. */
  public static final int MAX_LABEL_LIST = 10;

  /** Labels of a preview's label set at most. */
  public static final int MAX_PREVIEW_LABELS = 20;

  /** Fields of a policy. */
  public static final Set<String> POLICY_FIELDS =
      Set.of(
          "name",
          "enabled",
          "matchers",
          "channels",
          "continue",
          "group_by",
          "renotify_interval",
          "teams",
          "users",
          "escalation",
          "renotify_max");

  /** Fields of an inhibition rule. */
  public static final Set<String> INHIBITION_FIELDS =
      Set.of("name", "enabled", "source", "target", "equal");

  /** Response fields accepted and ignored on input. */
  public static final Set<String> READ_ONLY_FIELDS =
      Set.of(
          "policy_id",
          "inhibition_id",
          "position",
          "version",
          "created_at",
          "updated_at",
          "created_by",
          "updated_by",
          "updated_by_name");

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private RoutingCodec() {}

  /**
   * A policy without its id and position.
   *
   * @param name the name
   * @param enabled whether it is evaluated
   * @param matchers its conditions
   * @param channels its channels
   * @param continueMatching whether evaluation continues after it
   * @param groupBy its grouping labels, or null for the default
   * @param renotifyInterval its renotify interval, or null for the rule's
   * @param teams its team targets (C-284 (5))
   * @param users its user targets (C-284 (5))
   * @param escalation its escalation steps (ADR-0010 C-285 (3))
   * @param renotifyMax its renotify limit per firing, 0: unlimited (C-285 (3))
   */
  public record PolicySpec(
      String name,
      boolean enabled,
      List<LabelMatcher> matchers,
      List<UUID> channels,
      boolean continueMatching,
      List<String> groupBy,
      Duration renotifyInterval,
      List<UUID> teams,
      List<UUID> users,
      List<EscalationStep> escalation,
      int renotifyMax) {

    /** Copies. */
    public PolicySpec {
      teams = teams == null ? List.of() : List.copyOf(teams);
      users = users == null ? List.of() : List.copyOf(users);
      escalation = escalation == null ? List.of() : List.copyOf(escalation);
    }

    /** A policy spec without escalation steps and renotify limit (before C-285). */
    public PolicySpec(
        String name,
        boolean enabled,
        List<LabelMatcher> matchers,
        List<UUID> channels,
        boolean continueMatching,
        List<String> groupBy,
        Duration renotifyInterval,
        List<UUID> teams,
        List<UUID> users) {
      this(
          name,
          enabled,
          matchers,
          channels,
          continueMatching,
          groupBy,
          renotifyInterval,
          teams,
          users,
          List.of(),
          0);
    }

    /** A policy spec with channels only (before C-284). */
    public PolicySpec(
        String name,
        boolean enabled,
        List<LabelMatcher> matchers,
        List<UUID> channels,
        boolean continueMatching,
        List<String> groupBy,
        Duration renotifyInterval) {
      this(
          name,
          enabled,
          matchers,
          channels,
          continueMatching,
          groupBy,
          renotifyInterval,
          List.of(),
          List.of(),
          List.of(),
          0);
    }

    /** The policy at {@code position}. */
    public NotificationPolicy toPolicy(UUID id, int position) {
      return new NotificationPolicy(
          id,
          position,
          name,
          enabled,
          matchers,
          channels,
          continueMatching,
          groupBy,
          renotifyInterval,
          teams,
          users,
          escalation,
          renotifyMax);
    }
  }

  /**
   * An inhibition rule without its id.
   *
   * @param name the name
   * @param enabled whether it is applied
   * @param source conditions on the inhibiting alert
   * @param target conditions on the inhibited alert
   * @param equal the labels both share
   */
  public record InhibitionSpec(
      String name,
      boolean enabled,
      List<LabelMatcher> source,
      List<LabelMatcher> target,
      List<String> equal) {

    /** The rule of {@code id}. */
    public InhibitionRule toRule(UUID id) {
      return new InhibitionRule(id, name, enabled, source, target, equal);
    }
  }

  // --- policies -------------------------------------------------------------------------------

  /** Parses and validates a policy. */
  public static PolicySpec parsePolicy(JsonNode node) {
    Errors e = new Errors("The notification policy is invalid");
    object(node, "policy");
    unknown(node, POLICY_FIELDS, e);
    String name = name(node, e);
    boolean enabled = bool(node, "enabled", true, e);
    List<LabelMatcher> matchers = matchers(node.get("matchers"), "matchers", 0, e);
    List<UUID> channels = ids(node.get("channels"), "channels", MAX_CHANNELS, "channel", e);
    List<UUID> teams = ids(node.get("teams"), "teams", MAX_TEAMS, "team", e);
    List<UUID> users = ids(node.get("users"), "users", MAX_USERS, "user", e);
    boolean cont = bool(node, "continue", false, e);
    List<String> groupBy = null;
    JsonNode g = node.get("group_by");
    if (g != null && !g.isNull()) {
      groupBy = labelList(g, "group_by", e);
    }
    Duration renotify = null;
    JsonNode r = node.get("renotify_interval");
    if (r != null && !r.isNull()) {
      renotify = r.isString() ? RuleDurations.parse(r.asString()) : null;
      if (renotify == null) {
        e.add("renotify_interval", "invalid_duration");
      } else if (!renotify.isZero() && renotify.compareTo(RuleCodec.MIN_RENOTIFY) < 0) {
        e.add("renotify_interval", "out_of_range");
        renotify = null;
      }
    }
    int renotifyMax = 0;
    JsonNode rm = node.get("renotify_max");
    if (rm != null && !rm.isNull()) {
      if (!rm.isIntegralNumber() || rm.intValue() < 0 || rm.intValue() > 100) {
        e.add("renotify_max", "out_of_range");
      } else {
        renotifyMax = rm.intValue();
      }
    }
    e.throwIfAny();
    List<EscalationStep> escalation =
        EscalationStep.parse(node.get("escalation"), "escalation", EscalationStep.MAX_POLICY_STEPS);
    return new PolicySpec(
        name.strip(),
        enabled,
        matchers,
        channels,
        cont,
        groupBy,
        renotify,
        teams,
        users,
        escalation,
        renotifyMax);
  }

  /** Parses a stored policy {@code spec}. */
  public static PolicySpec parseStoredPolicy(String json) {
    return parsePolicy(JSON.readTree(json));
  }

  /** The canonical JSON of a policy (the stored {@code spec}). */
  public static ObjectNode toJson(PolicySpec p) {
    ObjectNode o = JSON.createObjectNode();
    o.put("name", p.name());
    o.put("enabled", p.enabled());
    o.set("matchers", toJson(p.matchers()));
    ArrayNode ch = o.putArray("channels");
    p.channels().forEach(id -> ch.add(id.toString()));
    o.put("continue", p.continueMatching());
    if (p.groupBy() == null) {
      o.putNull("group_by");
    } else {
      ArrayNode gb = o.putArray("group_by");
      p.groupBy().forEach(gb::add);
    }
    if (p.renotifyInterval() == null) {
      o.putNull("renotify_interval");
    } else {
      o.put("renotify_interval", RuleDurations.format(p.renotifyInterval()));
    }
    ArrayNode teams = o.putArray("teams");
    p.teams().forEach(id -> teams.add(id.toString()));
    ArrayNode users = o.putArray("users");
    p.users().forEach(id -> users.add(id.toString()));
    o.set("escalation", EscalationStep.toJson(p.escalation()));
    o.put("renotify_max", p.renotifyMax());
    return o;
  }

  /** The policy fields of a stored policy. */
  public static PolicySpec spec(NotificationPolicy p) {
    return new PolicySpec(
        p.name(),
        p.enabled(),
        p.matchers(),
        p.channels(),
        p.continueMatching(),
        p.groupBy(),
        p.renotifyInterval(),
        p.teams(),
        p.users(),
        p.escalation(),
        p.renotifyMax());
  }

  // --- inhibition rules -----------------------------------------------------------------------

  /** Parses and validates an inhibition rule. */
  public static InhibitionSpec parseInhibition(JsonNode node) {
    Errors e = new Errors("The inhibition rule is invalid");
    object(node, "inhibition");
    unknown(node, INHIBITION_FIELDS, e);
    String name = name(node, e);
    boolean enabled = bool(node, "enabled", true, e);
    List<LabelMatcher> source = matchers(node.get("source"), "source", 1, e);
    List<LabelMatcher> target = matchers(node.get("target"), "target", 1, e);
    List<String> equal = List.of();
    JsonNode eq = node.get("equal");
    if (eq != null && !eq.isNull()) {
      equal = labelList(eq, "equal", e);
    }
    e.throwIfAny();
    return new InhibitionSpec(name.strip(), enabled, source, target, equal);
  }

  /** Parses a stored inhibition {@code spec}. */
  public static InhibitionSpec parseStoredInhibition(String json) {
    return parseInhibition(JSON.readTree(json));
  }

  /** The canonical JSON of an inhibition rule (the stored {@code spec}). */
  public static ObjectNode toJson(InhibitionSpec r) {
    ObjectNode o = JSON.createObjectNode();
    o.put("name", r.name());
    o.put("enabled", r.enabled());
    o.set("source", toJson(r.source()));
    o.set("target", toJson(r.target()));
    ArrayNode eq = o.putArray("equal");
    r.equal().forEach(eq::add);
    return o;
  }

  /** The fields of a stored inhibition rule. */
  public static InhibitionSpec spec(InhibitionRule r) {
    return new InhibitionSpec(r.name(), r.enabled(), r.source(), r.target(), r.equal());
  }

  // --- preview and order ----------------------------------------------------------------------

  /**
   * A label set of a preview request: at most {@value #MAX_PREVIEW_LABELS} keys, valid keys, values
   * of 1 to {@value #MAX_MATCH_VALUE_CHARS} characters.
   */
  public static Map<String, String> parseLabelSet(JsonNode node, String field) {
    Errors e = new Errors("The label set is invalid");
    Map<String, String> out = new TreeMap<>();
    if (node == null || node.isNull()) {
      return out;
    }
    if (!node.isObject() || node.size() > MAX_PREVIEW_LABELS) {
      e.add(field, node.isObject() ? "too_many" : "invalid");
      e.throwIfAny();
    }
    for (Map.Entry<String, JsonNode> entry : node.properties()) {
      String key = entry.getKey();
      JsonNode v = entry.getValue();
      if (!AlertLabels.validKey(key)) {
        e.add(field + "." + key, "invalid_key");
      } else if (!v.isString()
          || AlertLabels.valueProblem(v.asString(), MAX_MATCH_VALUE_CHARS) != null) {
        e.add(field + "." + key, "invalid_value");
      } else {
        out.put(key, v.asString());
      }
    }
    e.throwIfAny();
    return out;
  }

  /** The policy ids of a reorder request ({@code {"policy_ids": [...]}}), each once. */
  public static List<UUID> parseOrder(JsonNode node, int max) {
    Errors e = new Errors("The order is invalid");
    object(node, "order");
    e.throwIfAny();
    unknown(node, Set.of("policy_ids"), e);
    JsonNode ids = node.get("policy_ids");
    List<UUID> out = new ArrayList<>();
    if (ids == null || !ids.isArray()) {
      e.add("policy_ids", "required");
    } else if (ids.size() > max) {
      e.add("policy_ids", "too_many");
    } else {
      for (JsonNode id : ids.values()) {
        UUID u = uuid(id);
        if (u == null) {
          e.add("policy_ids", "invalid_id");
          break;
        }
        if (out.contains(u)) {
          e.add("policy_ids", "duplicate");
          break;
        }
        out.add(u);
      }
    }
    e.throwIfAny();
    return out;
  }

  // --- parts ----------------------------------------------------------------------------------

  /** The JSON of matchers. */
  public static ArrayNode toJson(List<LabelMatcher> matchers) {
    ArrayNode a = JSON.createArrayNode();
    for (LabelMatcher m : matchers) {
      ObjectNode o = a.addObject();
      o.put("label", m.label());
      o.put("op", m.op().symbol());
      if (m.op() == LabelMatcher.Op.IN) {
        ArrayNode vs = o.putArray("values");
        m.values().forEach(vs::add);
      } else {
        o.put("value", m.values().get(0));
      }
    }
    return a;
  }

  private static List<LabelMatcher> matchers(JsonNode a, String field, int min, Errors e) {
    List<LabelMatcher> out = new ArrayList<>();
    if (a == null || a.isNull()) {
      if (min > 0) {
        e.add(field, "required");
      }
      return out;
    }
    if (!a.isArray()) {
      e.add(field, "invalid");
      return out;
    }
    if (a.size() > MAX_MATCHERS) {
      e.add(field, "too_many");
      return out;
    }
    if (a.size() < min) {
      e.add(field, "required");
      return out;
    }
    int i = 0;
    for (JsonNode m : a.values()) {
      String p = field + "[" + i++ + "]";
      if (!m.isObject()) {
        e.add(p, "invalid");
        continue;
      }
      for (String f : m.propertyNames()) {
        if (!Set.of("label", "op", "value", "values").contains(f)) {
          e.add(p + "." + f, "unknown_field");
        }
      }
      JsonNode l = m.get("label");
      String label = l != null && l.isString() ? l.asString() : null;
      if (!AlertLabels.validKey(label)) {
        e.add(p + ".label", label == null ? "required" : "invalid_key");
        continue;
      }
      JsonNode o = m.get("op");
      LabelMatcher.Op op = o != null && o.isString() ? LabelMatcher.Op.of(o.asString()) : null;
      if (op == null) {
        e.add(p + ".op", "invalid");
        continue;
      }
      List<String> values = new ArrayList<>();
      if (op == LabelMatcher.Op.IN) {
        JsonNode vs = m.get("values");
        if (m.get("value") != null) {
          e.add(p + ".value", "not_for_op");
          continue;
        }
        if (vs == null || !vs.isArray() || vs.isEmpty()) {
          e.add(p + ".values", "required");
          continue;
        }
        if (vs.size() > MAX_IN_VALUES) {
          e.add(p + ".values", "too_many");
          continue;
        }
        boolean ok = true;
        for (JsonNode v : vs.values()) {
          if (!v.isString()
              || AlertLabels.valueProblem(v.asString(), MAX_MATCH_VALUE_CHARS) != null) {
            e.add(p + ".values", "invalid_value");
            ok = false;
            break;
          }
          if (!values.contains(v.asString())) {
            values.add(v.asString());
          }
        }
        if (!ok) {
          continue;
        }
      } else {
        JsonNode v = m.get("value");
        if (m.get("values") != null) {
          e.add(p + ".values", "not_for_op");
          continue;
        }
        int max = op == LabelMatcher.Op.GLOB ? GlobPattern.MAX_CHARS : MAX_MATCH_VALUE_CHARS;
        if (v == null || !v.isString()) {
          e.add(p + ".value", "required");
          continue;
        }
        String text = v.asString();
        if (AlertLabels.valueProblem(text, max) != null
            || text.codePointCount(0, text.length()) > max) {
          e.add(p + ".value", "invalid_value");
          continue;
        }
        values.add(text);
      }
      out.add(LabelMatcher.of(label, op, values));
    }
    return out;
  }

  private static List<String> labelList(JsonNode a, String field, Errors e) {
    List<String> out = new ArrayList<>();
    if (!a.isArray()) {
      e.add(field, "invalid");
      return out;
    }
    if (a.size() > MAX_LABEL_LIST) {
      e.add(field, "too_many");
      return out;
    }
    Set<String> seen = new LinkedHashSet<>();
    for (JsonNode v : a.values()) {
      String key = v.isString() ? v.asString() : null;
      if (!AlertLabels.validKey(key)) {
        e.add(field, "invalid_key");
        return out;
      }
      seen.add(key);
    }
    out.addAll(seen);
    return out;
  }

  /**
   * A list of at most {@code max} ids ({@code channels}, {@code teams}, {@code users}), each once;
   * an invalid one is {@code invalid_<what>_id}.
   */
  private static List<UUID> ids(JsonNode a, String field, int max, String what, Errors e) {
    List<UUID> out = new ArrayList<>();
    if (a == null || a.isNull()) {
      return out;
    }
    if (!a.isArray()) {
      e.add(field, "invalid");
      return out;
    }
    if (a.size() > max) {
      e.add(field, "too_many");
      return out;
    }
    for (JsonNode id : a.values()) {
      UUID u = uuid(id);
      if (u == null) {
        e.add(field, "invalid_" + what + "_id");
        return out;
      }
      if (!out.contains(u)) {
        out.add(u);
      }
    }
    return out;
  }

  private static UUID uuid(JsonNode id) {
    if (id == null || !id.isString()) {
      return null;
    }
    try {
      return UUID.fromString(id.asString());
    } catch (IllegalArgumentException ex) {
      return null;
    }
  }

  private static void object(JsonNode node, String what) {
    if (node == null || !node.isObject()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "The body must be a JSON object")
          .detail(what, "not_an_object");
    }
  }

  private static void unknown(JsonNode node, Set<String> fields, Errors e) {
    for (String f : node.propertyNames()) {
      if (!fields.contains(f) && !READ_ONLY_FIELDS.contains(f)) {
        e.add(f, "unknown_field");
      }
    }
  }

  private static String name(JsonNode node, Errors e) {
    JsonNode v = node.get("name");
    if (v == null || v.isNull()) {
      e.add("name", "required");
      return "";
    }
    if (!v.isString()) {
      e.add("name", "not_a_string");
      return "";
    }
    String s = v.asString();
    if (s.isBlank() || s.length() > MAX_NAME_CHARS) {
      e.add("name", "length");
    } else if (AlertLabels.valueProblem(s, MAX_NAME_CHARS) != null) {
      e.add("name", "control_character");
    }
    return s;
  }

  private static boolean bool(JsonNode n, String field, boolean dflt, Errors e) {
    JsonNode v = n.get(field);
    if (v == null || v.isNull()) {
      return dflt;
    }
    if (!v.isBoolean()) {
      e.add(field, "not_a_boolean");
      return dflt;
    }
    return v.booleanValue();
  }

  /** Collected validation errors. */
  private static final class Errors {
    private final String message;
    private final Map<String, String> byField = new LinkedHashMap<>();

    Errors(String message) {
      this.message = message;
    }

    void add(String field, String reason) {
      byField.putIfAbsent(field, reason);
    }

    void throwIfAny() {
      if (byField.isEmpty()) {
        return;
      }
      ApiException ex = new ApiException(ErrorCode.INVALID_REQUEST, message);
      byField.forEach(ex::detail);
      throw ex;
    }
  }
}
